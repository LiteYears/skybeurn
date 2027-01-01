package de.baumann.browser.ai

import de.baumann.browser.ai.model.DomSnapshot
import de.baumann.browser.ai.runtime.InterfaceState
import de.baumann.browser.ai.runtime.LoginAuthTracker
import de.baumann.browser.ai.security.CredentialVault
import de.baumann.browser.ai.security.VaultCipher
import de.baumann.browser.ai.security.VaultDomainMatcher
import de.baumann.browser.ai.security.VaultSecretResolution
import de.baumann.browser.ai.security.VaultStorage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class CredentialVaultTest {

    private class MemoryVaultStorage : VaultStorage {
        var json: String? = null
        override fun readJson(): String? = json
        override fun writeJson(json: String) {
            this.json = json
        }
    }

    private class TestXorCipher : VaultCipher {
        private val key = 0x5A
        override fun encrypt(plainText: String): String {
            val enc = plainText.toByteArray(Charsets.UTF_8).map { (it.toInt() xor key).toByte() }.toByteArray()
            return "ENC:" + Base64.getEncoder().encodeToString(enc)
        }

        override fun decrypt(cipherText: String): String {
            val raw = Base64.getDecoder().decode(cipherText.removePrefix("ENC:"))
            val dec = raw.map { (it.toInt() xor key).toByte() }.toByteArray()
            return String(dec, Charsets.UTF_8)
        }
    }

    @Test
    fun domainMatcher_allowsExactAndSubdomainHttpsOnly() {
        assertTrue(VaultDomainMatcher.matches("https://github.com/login", "github.com"))
        assertTrue(VaultDomainMatcher.matches("https://www.github.com/login", "github.com"))
        assertTrue(VaultDomainMatcher.matches("https://app.github.com/settings", "github.com"))
        assertTrue(VaultDomainMatcher.matches("http://localhost:8080/login", "localhost"))

        // Reject spoofed/lookalike hosts and cleartext non-local HTTP
        assertFalse(VaultDomainMatcher.matches("https://github.com.evil.example/login", "github.com"))
        assertFalse(VaultDomainMatcher.matches("https://notgithub.com/login", "github.com"))
        assertFalse(VaultDomainMatcher.matches("http://github.com/login", "github.com"))
        assertFalse(VaultDomainMatcher.matches("javascript:alert(1)", "github.com"))
    }

    @Test
    fun usernameMasking_hidesIdentifyingPrefix() {
        assertEquals("tr***@example.com", VaultDomainMatcher.maskUsername("trader@example.com"))
        assertEquals("*@b.com", VaultDomainMatcher.maskUsername("a@b.com"))
        assertEquals("jo***oe", VaultDomainMatcher.maskUsername("johndoe"))
        assertEquals("**", VaultDomainMatcher.maskUsername("ab"))
    }

    @Test
    fun vault_encryptsAtRest_andNeverLeaksPasswordInPromptSummary() {
        val storage = MemoryVaultStorage()
        val vault = CredentialVault(storage, TestXorCipher())
        val secret = "SuperSecret!9988"

        val saved = vault.saveEntry("https://www.github.com/login", "GitHub Work", "dev@example.com", secret)
        assertTrue(saved.isSuccess)

        val persistedRaw = storage.json.orEmpty()
        assertFalse("Plaintext password must never be stored on disk", persistedRaw.contains(secret))
        assertTrue("Ciphertext marker should be stored", persistedRaw.contains("ENC:"))

        val prompt = vault.buildPromptSummary("https://github.com/login")
        assertFalse("Password must never appear in AI prompt summary", prompt.contains(secret))
        assertTrue(prompt.contains("github.com"))
        assertTrue(prompt.contains("de***@example.com"))
        assertTrue(prompt.contains("fill_vault_credential"))

        val resolvedPass = vault.resolveSecret("https://app.github.com/auth", "password")
        assertTrue(resolvedPass is VaultSecretResolution.Found)
        assertEquals(secret, (resolvedPass as VaultSecretResolution.Found).value)
        assertTrue(resolvedPass.isPassword)

        // Wrong domain returns Missing
        val wrongHost = vault.resolveSecret("https://example.org/login", "password")
        assertTrue(wrongHost is VaultSecretResolution.Missing)
        assertEquals("example.org", (wrongHost as VaultSecretResolution.Missing).host)

        // Cleartext HTTP returns Blocked
        val insecure = vault.resolveSecret("http://github.com/login", "password")
        assertTrue(insecure is VaultSecretResolution.Blocked)
    }

    @Test
    fun vault_editWithBlankPasswordPreservesExistingSecret() {
        val storage = MemoryVaultStorage()
        val vault = CredentialVault(storage, TestXorCipher())
        val first = vault.saveEntry("gitlab.com", "GitLab", "me@company.com", "InitialPass#1").getOrThrow()

        val updated = vault.saveEntry("gitlab.com", "GitLab Work", "me@company.com", "", existingId = first.id)
        assertTrue(updated.isSuccess)
        assertEquals("GitLab Work", updated.getOrThrow().label)

        val resolved = vault.resolveSecret("https://gitlab.com/users/sign_in", "password")
        assertEquals("InitialPass#1", (resolved as VaultSecretResolution.Found).value)
    }

    @Test
    fun vault_oneTimeSessionEntry_staysInMemoryAndClearsCleanly() {
        val storage = MemoryVaultStorage()
        val vault = CredentialVault(storage, TestXorCipher())
        vault.saveEntry("example.com", "Saved", "saved@example.com", "SavedPass#1")

        val sessionRes = vault.setOneTimeSessionEntry("example.com", "Temp", "temp@example.com", "TempPass#2")
        assertTrue(sessionRes.isSuccess)
        assertTrue(storage.json.orEmpty().contains("saved@example.com"))
        assertFalse("Session-only user must not be written to disk", storage.json.orEmpty().contains("temp@example.com"))

        // Session overrides persistent for the same domain
        val active = vault.resolveSecret("https://example.com/login", "password")
        assertEquals("TempPass#2", (active as VaultSecretResolution.Found).value)

        vault.clearSessionEntries()
        val afterClear = vault.resolveSecret("https://example.com/login", "password")
        assertEquals("SavedPass#1", (afterClear as VaultSecretResolution.Found).value)
    }

    @Test
    fun validator_checksFillVaultCredentialField() {
        val okUser = AgentAction.Browser(BrowserOperation.FILL_VAULT_CREDENTIAL, mapOf("field" to "username"))
        val okPass = AgentAction.Browser(BrowserOperation.FILL_VAULT_CREDENTIAL, mapOf("field" to "password"))
        val bad = AgentAction.Browser(BrowserOperation.FILL_VAULT_CREDENTIAL, mapOf("field" to "credit_card"))

        assertEquals(null, ActionArgumentValidator.validateBrowser(okUser))
        assertEquals(null, ActionArgumentValidator.validateBrowser(okPass))
        assertNotNull(ActionArgumentValidator.validateBrowser(bad))
    }

    @Test
    fun loginAuthTracker_generalizesAcrossAnyPlatform() {
        val tracker = LoginAuthTracker()
        tracker.startTask("Log in to github.com and confirm my account")
        assertTrue(tracker.isActive)

        tracker.onSnapshotObserved(
            DomSnapshot(
                url = "https://github.com/dashboard",
                visibleText = "Dashboard Repositories Notifications Profile Settings"
            )
        )
        assertEquals(InterfaceState.DASHBOARD_LOADED_UNVERIFIED, tracker.interfaceState)
        assertTrue(tracker.dashboardDetected)
        assertFalse(tracker.accountIdentityVerified)
        assertTrue(tracker.toPromptSummary().contains("fill_vault_credential") || tracker.toPromptSummary().contains("Account/Profile"))

        tracker.onSnapshotObserved(
            DomSnapshot(
                url = "https://github.com/settings/profile",
                visibleText = "Account dev@example.com Sign out"
            )
        )
        assertEquals(InterfaceState.ACCOUNT_VERIFIED, tracker.interfaceState)
        assertTrue(tracker.accountIdentityVerified)
    }
}

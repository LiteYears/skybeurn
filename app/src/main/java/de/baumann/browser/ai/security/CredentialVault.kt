package de.baumann.browser.ai.security

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Safe metadata view of a vault entry for UI lists and AI planner context.
 * Intentionally NEVER holds a plaintext or encrypted password.
 */
data class VaultAccountSummary(
    val id: String,
    val domain: String,
    val label: String,
    val username: String,
    val maskedUsername: String,
    val hasPassword: Boolean,
    val isSessionOnly: Boolean = false,
    val updatedAt: Long = System.currentTimeMillis()
)

/**
 * Represents a live pause state where the agent needs the user to supply
 * credentials for [host] via the secure in-app Vault input card.
 */
data class PendingVaultRequest(
    val host: String,
    val field: String = "password",
    val reason: String = "",
    val suggestedLabel: String = "",
    val timestamp: Long = System.currentTimeMillis()
)

sealed interface VaultSecretResolution {
    data class Found(
        val value: String,
        val summary: VaultAccountSummary,
        val isPassword: Boolean
    ) : VaultSecretResolution

    data class Missing(
        val host: String,
        val field: String,
        val reason: String
    ) : VaultSecretResolution

    data class Blocked(val reason: String) : VaultSecretResolution
}

interface VaultCipher {
    fun encrypt(plainText: String): String
    fun decrypt(cipherText: String): String
}

interface VaultStorage {
    fun readJson(): String?
    fun writeJson(json: String)
}

/**
 * Hardware-backed (when available) Android Keystore AES-256-GCM cipher.
 * Available natively on API 23+ (project minSdk is 29).
 */
class AndroidKeystoreAesGcmCipher(
    private val keyAlias: String = DEFAULT_ALIAS
) : VaultCipher {

    override fun encrypt(plainText: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val iv = cipher.iv
        val encrypted = cipher.doFinal(plainText.toByteArray(Charsets.UTF_8))
        val combined = ByteArray(iv.size + encrypted.size)
        System.arraycopy(iv, 0, combined, 0, iv.size)
        System.arraycopy(encrypted, 0, combined, iv.size, encrypted.size)
        return Base64.encodeToString(combined, Base64.NO_WRAP)
    }

    override fun decrypt(cipherText: String): String {
        val combined = Base64.decode(cipherText, Base64.NO_WRAP)
        require(combined.size > IV_BYTES) { "Corrupted vault ciphertext" }
        val iv = combined.copyOfRange(0, IV_BYTES)
        val encrypted = combined.copyOfRange(IV_BYTES, combined.size)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(TAG_BITS, iv))
        return String(cipher.doFinal(encrypted), Charsets.UTF_8)
    }

    private fun getOrCreateKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = keyStore.getKey(keyAlias, null) as? SecretKey
        if (existing != null) return existing
        val keyGen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            keyAlias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        keyGen.init(spec)
        return keyGen.generateKey()
    }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val DEFAULT_ALIAS = "skybrowser_credential_vault_key_v1"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val IV_BYTES = 12
        private const val TAG_BITS = 128
    }
}

class SharedPreferencesVaultStorage(context: Context) : VaultStorage {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    override fun readJson(): String? = prefs.getString(KEY_ENTRIES, null)

    override fun writeJson(json: String) {
        prefs.edit().putString(KEY_ENTRIES, json).apply()
    }

    companion object {
        private const val PREFS_NAME = "skybrowser_credential_vault"
        private const val KEY_ENTRIES = "entries_v1"
    }
}

/**
 * Strict domain and scheme verifier preventing cross-origin or cleartext credential leakage.
 */
object VaultDomainMatcher {
    private val DOMAIN_REGEX = Regex("""^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?(?:\.[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?)+$""")
    private val LOCAL_HOSTS = setOf("localhost", "127.0.0.1", "::1")

    fun normalizeDomain(raw: String): String {
        val trimmed = raw.trim().lowercase()
        if (trimmed.isEmpty()) return ""
        val withScheme = if ("://" in trimmed) trimmed else "https://$trimmed"
        val host = runCatching { URI(withScheme).host }.getOrNull()?.lowercase().orEmpty()
            .removePrefix("www.")
            .removeSuffix(".")
        if (host in LOCAL_HOSTS) return host
        return if (DOMAIN_REGEX.matches(host)) host else ""
    }

    fun extractHost(url: String): String {
        val trimmed = url.trim()
        if (trimmed.isEmpty()) return ""
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return ""
        return uri.host?.lowercase()?.removePrefix("www.")?.removeSuffix(".").orEmpty()
    }

    fun isAllowedAutofillUrl(url: String): Boolean {
        val trimmed = url.trim()
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase().orEmpty()
        val host = uri.host?.lowercase()?.removePrefix("www.")?.removeSuffix(".").orEmpty()
        if (host.isBlank()) return false
        return when (scheme) {
            "https" -> true
            "http" -> host in LOCAL_HOSTS
            else -> false
        }
    }

    /**
     * Exact host or subdomain match ONLY (e.g. `app.github.com` matches `github.com`,
     * while `github.com.evil.com` and `notgithub.com` are rejected).
     */
    fun matches(activeUrl: String, entryDomain: String): Boolean {
        if (!isAllowedAutofillUrl(activeUrl)) return false
        val host = extractHost(activeUrl)
        val domain = normalizeDomain(entryDomain)
        if (host.isBlank() || domain.isBlank()) return false
        return host == domain || host.endsWith(".$domain")
    }

    fun maskUsername(raw: String): String {
        val clean = raw.trim()
        if (clean.isEmpty()) return ""
        val atIdx = clean.indexOf('@')
        if (atIdx > 0 && atIdx < clean.lastIndex) {
            val local = clean.substring(0, atIdx)
            val domain = clean.substring(atIdx + 1)
            val maskedLocal = when {
                local.length <= 1 -> "*"
                local.length == 2 -> "${local.first()}*"
                else -> "${local.take(2)}***"
            }
            return "$maskedLocal@$domain"
        }
        return when {
            clean.length <= 2 -> "**"
            clean.length <= 4 -> "${clean.first()}***"
            else -> "${clean.take(2)}***${clean.takeLast(2)}"
        }
    }

    fun labelFromDomain(domain: String): String {
        val normalized = normalizeDomain(domain)
        if (normalized.isBlank()) return domain.trim()
        val base = normalized.substringBefore('.')
        return base.replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
    }
}

/**
 * Domain-scoped encrypted Credential Vault for ALL platforms.
 *
 * Security guarantees:
 * - Passwords are encrypted at rest with Android Keystore AES-256-GCM.
 * - One-time session credentials live in RAM only and are cleared on stop/complete/release.
 * - AI planner prompts receive metadata ONLY (domain, label, masked username) — never passwords.
 * - Autofill strictly verifies HTTPS (or localhost) and exact/subdomain origin match.
 */
class CredentialVault(
    private val storage: VaultStorage,
    private val cipher: VaultCipher = AndroidKeystoreAesGcmCipher()
) {
    constructor(context: Context) : this(
        storage = SharedPreferencesVaultStorage(context),
        cipher = AndroidKeystoreAesGcmCipher()
    )

    private data class StoredRecord(
        val id: String,
        val domain: String,
        val label: String,
        val username: String,
        val passwordEnc: String,
        val updatedAt: Long,
        val isSessionOnly: Boolean = false
    ) {
        fun toSummary(): VaultAccountSummary = VaultAccountSummary(
            id = id,
            domain = domain,
            label = label.ifBlank { VaultDomainMatcher.labelFromDomain(domain) },
            username = username,
            maskedUsername = VaultDomainMatcher.maskUsername(username),
            hasPassword = passwordEnc.isNotBlank(),
            isSessionOnly = isSessionOnly,
            updatedAt = updatedAt
        )
    }

    private val lock = Any()
    private val persistentEntries = mutableListOf<StoredRecord>()
    private val sessionEntries = mutableListOf<StoredRecord>()

    init {
        loadFromStorage()
    }

    fun listSummaries(): List<VaultAccountSummary> = synchronized(lock) {
        (sessionEntries + persistentEntries)
            .sortedWith(compareByDescending<StoredRecord> { it.isSessionOnly }.thenBy { it.domain }.thenBy { it.label.lowercase() })
            .map { it.toSummary() }
    }

    fun saveEntry(
        domain: String,
        label: String,
        username: String,
        password: String,
        existingId: String? = null
    ): Result<VaultAccountSummary> = synchronized(lock) {
        val normalizedDomain = VaultDomainMatcher.normalizeDomain(domain)
        if (normalizedDomain.isBlank()) {
            return Result.failure(IllegalArgumentException("Enter a valid domain (e.g. github.com or app.example.com)."))
        }
        val cleanUser = username.trim()
        if (cleanUser.isEmpty()) {
            return Result.failure(IllegalArgumentException("Enter a username or email."))
        }

        val existing = existingId?.let { id -> persistentEntries.firstOrNull { it.id == id } }
        val encPassword = when {
            password.isNotEmpty() -> runCatching { cipher.encrypt(password) }
                .getOrElse { return Result.failure(IllegalStateException("Could not encrypt password on this device.")) }
            existing != null && existing.passwordEnc.isNotBlank() -> existing.passwordEnc
            else -> return Result.failure(IllegalArgumentException("Enter a password."))
        }

        val cleanLabel = label.trim().ifBlank { VaultDomainMatcher.labelFromDomain(normalizedDomain) }
        val record = StoredRecord(
            id = existing?.id ?: UUID.randomUUID().toString(),
            domain = normalizedDomain,
            label = cleanLabel,
            username = cleanUser,
            passwordEnc = encPassword,
            updatedAt = System.currentTimeMillis(),
            isSessionOnly = false
        )

        persistentEntries.removeAll { it.id == record.id }
        // Keep one entry per domain+username to prevent confusing duplicates.
        persistentEntries.removeAll {
            it.domain == normalizedDomain && it.username.equals(cleanUser, ignoreCase = true)
        }
        persistentEntries.add(record)
        persistToStorage()
        Result.success(record.toSummary())
    }

    fun setOneTimeSessionEntry(
        domain: String,
        label: String,
        username: String,
        password: String
    ): Result<VaultAccountSummary> = synchronized(lock) {
        val normalizedDomain = VaultDomainMatcher.normalizeDomain(domain)
        if (normalizedDomain.isBlank()) {
            return Result.failure(IllegalArgumentException("Enter a valid domain."))
        }
        val cleanUser = username.trim()
        if (cleanUser.isEmpty() || password.isEmpty()) {
            return Result.failure(IllegalArgumentException("Enter both username/email and password."))
        }
        val encPassword = runCatching { cipher.encrypt(password) }
            .getOrElse { return Result.failure(IllegalStateException("Could not protect session password.")) }
        val record = StoredRecord(
            id = "session-${UUID.randomUUID()}",
            domain = normalizedDomain,
            label = label.trim().ifBlank { VaultDomainMatcher.labelFromDomain(normalizedDomain) },
            username = cleanUser,
            passwordEnc = encPassword,
            updatedAt = System.currentTimeMillis(),
            isSessionOnly = true
        )
        sessionEntries.removeAll { it.domain == normalizedDomain }
        sessionEntries.add(record)
        Result.success(record.toSummary())
    }

    fun deleteEntry(id: String): Boolean = synchronized(lock) {
        val removedSession = sessionEntries.removeAll { it.id == id }
        val removedPersistent = persistentEntries.removeAll { it.id == id }
        if (removedPersistent) persistToStorage()
        removedSession || removedPersistent
    }

    fun clearSessionEntries() = synchronized(lock) {
        sessionEntries.clear()
    }

    fun findMatchingSummary(activeUrl: String): VaultAccountSummary? = synchronized(lock) {
        findMatchingRecordLocked(activeUrl)?.toSummary()
    }

    fun resolveSecret(activeUrl: String, field: String): VaultSecretResolution = synchronized(lock) {
        val normalizedField = normalizeField(field)
            ?: return VaultSecretResolution.Blocked("Unsupported vault field '$field'. Use 'username' or 'password'.")

        val host = VaultDomainMatcher.extractHost(activeUrl)
        if (!VaultDomainMatcher.isAllowedAutofillUrl(activeUrl)) {
            return VaultSecretResolution.Blocked(
                "Vault autofill blocked on non-HTTPS page (${activeUrl.take(60)}). Open the site over https:// first."
            )
        }

        val record = findMatchingRecordLocked(activeUrl)
            ?: return VaultSecretResolution.Missing(
                host = host,
                field = normalizedField,
                reason = "No saved vault credentials match '$host'. Enter credentials securely in the Vault prompt to continue."
            )

        if (normalizedField == "username") {
            return VaultSecretResolution.Found(
                value = record.username,
                summary = record.toSummary(),
                isPassword = false
            )
        }

        val decrypted = runCatching { cipher.decrypt(record.passwordEnc) }
            .getOrElse {
                return VaultSecretResolution.Blocked(
                    "Could not decrypt stored password for '${record.domain}'. Please re-save it in the Vault tab."
                )
            }
        return VaultSecretResolution.Found(
            value = decrypted,
            summary = record.toSummary(),
            isPassword = true
        )
    }

    /**
     * Metadata-only summary injected into the AI planner prompt.
     * NEVER exposes plaintext or encrypted passwords.
     */
    fun buildPromptSummary(activeUrl: String): String = synchronized(lock) {
        val host = VaultDomainMatcher.extractHost(activeUrl)
        val match = findMatchingRecordLocked(activeUrl)
        if (match != null) {
            val mode = if (match.isSessionOnly) "one-time session" else "saved encrypted"
            val label = match.label.ifBlank { VaultDomainMatcher.labelFromDomain(match.domain) }
            val masked = VaultDomainMatcher.maskUsername(match.username)
            return buildString {
                appendLine("CREDENTIAL VAULT (matching host: $host):")
                appendLine("  Match: $label (${match.domain}) | user=$masked | fields=[username, password] | mode=$mode")
                append("  Use `fill_vault_credential(field=\"username\"|\"password\", ...)` to autofill securely. Never ask for passwords in chat text.")
            }
        }
        val savedCount = persistentEntries.size + sessionEntries.size
        if (savedCount == 0 && host.isBlank()) return ""
        return buildString {
            appendLine("CREDENTIAL VAULT:")
            if (host.isNotBlank()) {
                appendLine("  No credentials saved for '$host' ($savedCount other account(s) stored).")
            } else {
                appendLine("  $savedCount encrypted account(s) stored.")
            }
            append("  If this site requires login, call `fill_vault_credential(field=\"username\")` or `fill_vault_credential(field=\"password\")` to open the secure in-app Vault input card for the user.")
        }
    }

    private fun findMatchingRecordLocked(activeUrl: String): StoredRecord? {
        if (!VaultDomainMatcher.isAllowedAutofillUrl(activeUrl)) return null
        // Session-only (one-time) entries take priority over persistent entries.
        val sessionMatch = sessionEntries
            .filter { VaultDomainMatcher.matches(activeUrl, it.domain) }
            .maxByOrNull { it.domain.length }
        if (sessionMatch != null) return sessionMatch
        return persistentEntries
            .filter { VaultDomainMatcher.matches(activeUrl, it.domain) }
            .maxByOrNull { it.domain.length }
    }

    private fun loadFromStorage() {
        val raw = storage.readJson().orEmpty()
        if (raw.isBlank()) return
        runCatching {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val id = obj.optString("id")
                val domain = VaultDomainMatcher.normalizeDomain(obj.optString("domain"))
                val username = obj.optString("username")
                val passwordEnc = obj.optString("passwordEnc")
                if (id.isBlank() || domain.isBlank() || username.isBlank() || passwordEnc.isBlank()) continue
                persistentEntries.add(
                    StoredRecord(
                        id = id,
                        domain = domain,
                        label = obj.optString("label").ifBlank { VaultDomainMatcher.labelFromDomain(domain) },
                        username = username,
                        passwordEnc = passwordEnc,
                        updatedAt = obj.optLong("updatedAt", System.currentTimeMillis()),
                        isSessionOnly = false
                    )
                )
            }
        }
    }

    private fun persistToStorage() {
        val arr = JSONArray()
        for (entry in persistentEntries) {
            arr.put(
                JSONObject()
                    .put("id", entry.id)
                    .put("domain", entry.domain)
                    .put("label", entry.label)
                    .put("username", entry.username)
                    .put("passwordEnc", entry.passwordEnc)
                    .put("updatedAt", entry.updatedAt)
            )
        }
        storage.writeJson(arr.toString())
    }

    companion object {
        fun normalizeField(raw: String): String? = when (raw.trim().lowercase()) {
            "username", "user", "email", "login", "identifier", "phone" -> "username"
            "password", "passwd", "pwd", "pass" -> "password"
            else -> null
        }
    }
}

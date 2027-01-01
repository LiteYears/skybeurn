package de.baumann.browser.ai

import de.baumann.browser.ai.model.AgentStep
import de.baumann.browser.ai.model.AgentTask
import de.baumann.browser.ai.model.ChatMessage
import de.baumann.browser.ai.model.DomSnapshot
import de.baumann.browser.ai.model.MessageRole
import de.baumann.browser.ai.model.OcrRegion
import de.baumann.browser.ai.model.TaskStatus
import de.baumann.browser.ai.model.ActionSurface
import de.baumann.browser.ai.model.VerificationStatus
import de.baumann.browser.ai.runtime.InterfaceState
import de.baumann.browser.ai.runtime.LoginAuthTracker
import de.baumann.browser.ai.runtime.LoginFlowPhase
import de.baumann.browser.ai.runtime.TaskCheckpointStore
import de.baumann.browser.ai.security.CredentialRedactor
import de.baumann.browser.ai.verification.ResultVerifier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class LoginAuthAndSecurityTest {

    @Test
    fun credentialRedactor_masksInlinePasswordsTokensAndFillFieldText() {
        val rawGoal = "Log in to Olymptrade with email user@example.com and password: SuperSecretValue99!"
        val res = CredentialRedactor.redactInlineSecretsWithMatches(rawGoal)
        assertTrue(res.hadSecrets)
        assertFalse(res.sanitizedText.contains("SuperSecretValue99!"))
        assertTrue(res.sanitizedText.contains("user@example.com"))
        assertTrue(res.sanitizedText.contains(CredentialRedactor.REDACTED_TOKEN))

        val fillArgs = mapOf("elementId" to "4", "label" to "Password", "text" to "MyPass!23")
        val redactedArgs = CredentialRedactor.redactActionArgs(fillArgs)
        assertEquals(CredentialRedactor.MASKED_FIELD, redactedArgs["text"])
        assertEquals("4", redactedArgs["elementId"])

        val emailArgs = mapOf("elementId" to "2", "label" to "Email", "text" to "user@example.com")
        val safeEmailArgs = CredentialRedactor.redactActionArgs(emailArgs)
        assertEquals("user@example.com", safeEmailArgs["text"])

        // When executor reports sensitive=true, mask text even if label is generic
        val genericSensitive = CredentialRedactor.redactActionArgs(
            mapOf("elementId" to "9", "label" to "input", "text" to "HiddenCode"),
            sensitiveFromResult = true
        )
        assertEquals(CredentialRedactor.MASKED_FIELD, genericSensitive["text"])
    }

    @Test
    fun checkpointStore_neverPersistsPlaintextPasswordsInGoalStepsOrMessages() {
        val tmp = File.createTempFile("skybrowser_redaction_", ".json").apply { deleteOnExit() }
        val store = TaskCheckpointStore(tmp)
        val task = AgentTask(
            goal = "Login to site password=TopSecret42",
            status = TaskStatus.PAUSED,
            steps = listOf(
                AgentStep(
                    index = 1,
                    surface = ActionSurface.BROWSER,
                    actionName = "FILL_FIELD",
                    arguments = mapOf("label" to "Password", "text" to "TopSecret42"),
                    resultSummary = "Typed '••••••' into 'Password'",
                    verificationStatus = VerificationStatus.VERIFIED,
                    verificationDetail = "Matched length",
                    durationMs = 120L
                )
            )
        )
        val messages = listOf(ChatMessage(role = MessageRole.USER, text = "Login with password: TopSecret42"))
        store.save(task, messages)

        val rawJson = tmp.readText(Charsets.UTF_8)
        assertFalse(rawJson.contains("TopSecret42"))
        assertTrue(rawJson.contains(CredentialRedactor.REDACTED_TOKEN))
        val loaded = store.load()
        assertEquals(CredentialRedactor.MASKED_FIELD, loaded.task!!.steps.first().arguments["text"])
        assertFalse(loaded.task!!.goal.contains("TopSecret42"))
        assertFalse(loaded.messages.first().text.contains("TopSecret42"))
    }

    @Test
    fun loginAuthTracker_distinguishesTradingDashboardFromVerifiedAccountIdentity() {
        val tracker = LoginAuthTracker()
        tracker.startTask("Log in to Olymptrade as trader@example.com and verify account without trading")
        assertTrue(tracker.isActive)
        assertEquals("trader@example.com", tracker.expectedEmail)

        // Dynamic/canvas interface: 0 DOM elements, OCR sees trading workspace markers
        val dashboardSnap = DomSnapshot(
            url = "https://olymptrade.com/platform",
            elements = emptyList(),
            visibleText = "",
            ocrRegions = listOf(
                OcrRegion("USDT Account", 0.72f, 0.06f, 0.62f, 0.04f, 0.82f, 0.08f),
                OcrRegion("Fixed Time", 0.20f, 0.14f, 0.10f, 0.12f, 0.30f, 0.16f),
                OcrRegion("InZone", 0.42f, 0.14f, 0.35f, 0.12f, 0.50f, 0.16f),
                OcrRegion("Forex", 0.60f, 0.14f, 0.55f, 0.12f, 0.65f, 0.16f),
                OcrRegion("Stocks", 0.78f, 0.14f, 0.72f, 0.12f, 0.84f, 0.16f),
                OcrRegion("5s", 0.88f, 0.70f, 0.84f, 0.68f, 0.92f, 0.72f)
            )
        )
        tracker.onSnapshotObserved(dashboardSnap)
        assertEquals(InterfaceState.DASHBOARD_LOADED_UNVERIFIED, tracker.interfaceState)
        assertEquals(LoginFlowPhase.VERIFY_ACCOUNT_IDENTITY, tracker.phase)
        assertTrue(tracker.dashboardDetected)
        assertFalse(tracker.accountIdentityVerified)

        val incompleteAudit = tracker.auditCompletion()
        assertFalse(incompleteAudit.passed)
        assertTrue(incompleteAudit.missingSummary.contains("trader@example.com"))

        // Opening the Profile/Account panel reveals the expected email via OCR -> verified!
        val profileSnap = dashboardSnap.copy(
            ocrRegions = dashboardSnap.ocrRegions + OcrRegion("trader@example.com", 0.70f, 0.24f, 0.55f, 0.22f, 0.85f, 0.26f)
        )
        tracker.onSnapshotObserved(profileSnap)
        assertEquals(InterfaceState.ACCOUNT_VERIFIED, tracker.interfaceState)
        assertEquals(LoginFlowPhase.AUTHENTICATED_COMPLETE, tracker.phase)
        assertTrue(tracker.accountIdentityVerified)
        assertTrue(tracker.auditCompletion().passed)
    }

    @Test
    fun loginAuthTracker_blocksFinancialControlsWhileAllowingAccountMenuInspection() {
        val tracker = LoginAuthTracker()
        tracker.startTask("Log in to Olymptrade and verify my account")

        val snap = DomSnapshot(
            url = "https://olymptrade.com/platform",
            ocrRegions = listOf(
                OcrRegion("USDT Account", 0.75f, 0.06f, 0.65f, 0.04f, 0.85f, 0.08f),
                OcrRegion("Up", 0.85f, 0.82f, 0.78f, 0.78f, 0.92f, 0.86f),
                OcrRegion("Deposit", 0.90f, 0.06f, 0.86f, 0.04f, 0.95f, 0.08f)
            )
        )
        tracker.onSnapshotObserved(snap)

        // Safe account menu tap is allowed
        val accountTap = tracker.checkFinancialSafety("CLICK_AT", mapOf("x" to "0.75", "y" to "0.06", "label" to "USDT Account"), snap)
        assertTrue(accountTap.allowed)

        // Trading & deposit taps are blocked
        val upTap = tracker.checkFinancialSafety("CLICK_AT", mapOf("x" to "0.85", "y" to "0.82"), snap)
        assertFalse(upTap.allowed)
        assertTrue(upTap.matchedLabel.equals("Up", ignoreCase = true))

        val depositTap = tracker.checkFinancialSafety("CLICK_ELEMENT", mapOf("text" to "Deposit"), snap)
        assertFalse(depositTap.allowed)

        val tradeTap = tracker.checkFinancialSafety("CLICK_ELEMENT", mapOf("label" to "Open Trade"), snap)
        assertFalse(tradeTap.allowed)
    }

    @Test
    fun resultVerifier_usesOcrDiffOnDynamicCanvasAppAndFlagsNoOpTaps() {
        val verifier = ResultVerifier()
        val before = DomSnapshot(
            url = "https://olymptrade.com/platform",
            elements = emptyList(),
            visibleText = "",
            ocrRegions = listOf(
                OcrRegion("USDT Account", 0.75f, 0.06f),
                OcrRegion("Fixed Time", 0.25f, 0.14f)
            )
        )
        val sameAfter = before.copy()
        val tapAction = AgentAction.Browser(BrowserOperation.CLICK_AT, mapOf("x" to "0.75", "y" to "0.06"))
        val okTapResult = ActionResult.Success("Tapped 'USDT Account' at (0.75, 0.06)")

        // Tap succeeded, but neither DOM nor OCR changed -> NOT verified as menu opened!
        val noOp = verifier.verify(tapAction, okTapResult, before, sameAfter)
        assertFalse(noOp.passed)
        assertTrue(noOp.actual.contains("NO DOM, OCR, or visual change"))

        // Tap caused new OCR text (account panel opened) -> verified with OCR evidence!
        val menuOpenedAfter = before.copy(
            ocrRegions = before.ocrRegions + OcrRegion("Profile", 0.72f, 0.18f) + OcrRegion("Log out", 0.72f, 0.42f)
        )
        val changed = verifier.verify(tapAction, okTapResult, before, menuOpenedAfter)
        assertTrue(changed.passed)
        assertTrue(changed.actual.contains("OCR updated"))
    }
}

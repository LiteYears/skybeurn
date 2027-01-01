package de.baumann.browser.ai.runtime

import de.baumann.browser.ai.model.DomSnapshot
import de.baumann.browser.ai.model.OcrRegion
import kotlin.math.hypot

enum class InterfaceState {
    UNKNOWN,
    OVERLAY_BLOCKED,
    LOGIN_FORM,
    AUTH_LOADING,
    DASHBOARD_LOADED_UNVERIFIED,
    ACCOUNT_VERIFIED
}

enum class LoginFlowPhase(val order: Int, val label: String) {
    OPEN_SITE(1, "Open target website"),
    DISMISS_OVERLAY(2, "Dismiss initial overlay if blocking login"),
    ENTER_CREDENTIALS(3, "Enter login credentials securely"),
    SUBMIT_LOGIN(4, "Submit login form"),
    WAIT_DASHBOARD(5, "Wait for authenticated dashboard"),
    VERIFY_ACCOUNT_IDENTITY(6, "Open account/profile panel and verify identity"),
    AUTHENTICATED_COMPLETE(7, "Account identity verified — stop without touching financial controls")
}

data class FinancialSafetyDecision(
    val allowed: Boolean,
    val reason: String = "",
    val matchedLabel: String = ""
)

data class LoginCompletionAudit(
    val passed: Boolean,
    val interfaceState: InterfaceState,
    val dashboardDetected: Boolean,
    val accountIdentityVerified: Boolean,
    val missingReasons: List<String> = emptyList()
) {
    val missingSummary: String get() = missingReasons.joinToString("; ")
}

/**
 * Maintains continuous state for login & account-verification workflows across
 * all web platforms (including dynamic/canvas apps where DOM is sparse and
 * OCR/accessibility text is the primary observation source).
 *
 * Guarantees:
 * - Never stores plaintext passwords (only optional expected email/handle).
 * - Never treats generic dashboard text alone as proof of account identity.
 * - Blocks accidental clicks on financial execution controls during login/verification tasks.
 * - Prevents losing the login objective and repeatedly dismissing overlays after submission.
 */
class LoginAuthTracker {

    var isActive: Boolean = false
        private set

    var expectedEmail: String = ""
        private set

    var phase: LoginFlowPhase = LoginFlowPhase.OPEN_SITE
        private set

    var interfaceState: InterfaceState = InterfaceState.UNKNOWN
        private set

    var emailEntered: Boolean = false
        private set

    var passwordSubmitted: Boolean = false
        private set

    var dashboardDetected: Boolean = false
        private set

    var accountIdentityVerified: Boolean = false
        private set

    var verifiedIdentityHint: String = ""
        private set

    var postLoginOverlayDismissCount: Int = 0
        private set

    fun reset() {
        isActive = false
        expectedEmail = ""
        phase = LoginFlowPhase.OPEN_SITE
        interfaceState = InterfaceState.UNKNOWN
        emailEntered = false
        passwordSubmitted = false
        dashboardDetected = false
        accountIdentityVerified = false
        verifiedIdentityHint = ""
        postLoginOverlayDismissCount = 0
    }

    fun startTask(sanitizedGoal: String) {
        reset()
        isActive = isLoginVerificationGoal(sanitizedGoal)
        if (!isActive) return
        expectedEmail = EMAIL_REGEX.find(sanitizedGoal)?.value?.lowercase().orEmpty()
        phase = LoginFlowPhase.OPEN_SITE
    }

    /**
     * Updates interface state and login workflow phase from the latest DOM + OCR snapshot.
     */
    fun onSnapshotObserved(snapshot: DomSnapshot) {
        if (!isActive) return
        val classified = classifyInterfaceState(snapshot, expectedEmail)
        interfaceState = classified

        when (classified) {
            InterfaceState.ACCOUNT_VERIFIED -> {
                dashboardDetected = true
                accountIdentityVerified = true
                verifiedIdentityHint = extractVerifiedIdentityHint(snapshot, expectedEmail)
                phase = LoginFlowPhase.AUTHENTICATED_COMPLETE
            }
            InterfaceState.DASHBOARD_LOADED_UNVERIFIED -> {
                dashboardDetected = true
                if (phase.order < LoginFlowPhase.VERIFY_ACCOUNT_IDENTITY.order) {
                    phase = LoginFlowPhase.VERIFY_ACCOUNT_IDENTITY
                }
            }
            InterfaceState.LOGIN_FORM -> {
                if (!dashboardDetected && phase.order <= LoginFlowPhase.ENTER_CREDENTIALS.order) {
                    phase = LoginFlowPhase.ENTER_CREDENTIALS
                }
            }
            InterfaceState.OVERLAY_BLOCKED -> {
                if (!passwordSubmitted && !dashboardDetected && phase.order <= LoginFlowPhase.DISMISS_OVERLAY.order) {
                    phase = LoginFlowPhase.DISMISS_OVERLAY
                }
            }
            InterfaceState.AUTH_LOADING -> {
                if (passwordSubmitted && !dashboardDetected) {
                    phase = LoginFlowPhase.WAIT_DASHBOARD
                }
            }
            InterfaceState.UNKNOWN -> {
                if (snapshot.url.startsWith("http") && phase == LoginFlowPhase.OPEN_SITE) {
                    phase = LoginFlowPhase.ENTER_CREDENTIALS
                }
            }
        }
    }

    fun onFieldFilled(
        fieldLabel: String,
        isSensitive: Boolean,
        submitted: Boolean
    ) {
        if (!isActive) return
        val lower = fieldLabel.lowercase()
        if (lower.contains("email") || lower.contains("mail") || lower.contains("login") || lower.contains("user")) {
            emailEntered = true
        }
        if (isSensitive && submitted) {
            passwordSubmitted = true
            phase = LoginFlowPhase.WAIT_DASHBOARD
        } else if (isSensitive) {
            phase = LoginFlowPhase.SUBMIT_LOGIN
        } else if (emailEntered && phase.order < LoginFlowPhase.ENTER_CREDENTIALS.order) {
            phase = LoginFlowPhase.ENTER_CREDENTIALS
        }
    }

    fun onLoginSubmitClicked() {
        if (!isActive) return
        passwordSubmitted = true
        if (!dashboardDetected) {
            phase = LoginFlowPhase.WAIT_DASHBOARD
        }
    }

    fun onOverlayDismissAttempted() {
        if (!isActive) return
        if (passwordSubmitted || dashboardDetected) {
            postLoginOverlayDismissCount++
        }
    }

    /**
     * Guards financial/trading execution controls during login/account-verification tasks
     * so the agent never places trades, deposits, or withdraws funds while inspecting the UI.
     */
    fun checkFinancialSafety(
        operationName: String,
        args: Map<String, String>,
        snapshot: DomSnapshot
    ): FinancialSafetyDecision {
        if (!isActive) return FinancialSafetyDecision(allowed = true)
        if (operationName !in setOf("CLICK_ELEMENT", "CLICK_AT", "PRESS_ENTER")) {
            return FinancialSafetyDecision(allowed = true)
        }
        if (operationName == "DISMISS_OVERLAY") {
            return FinancialSafetyDecision(allowed = true)
        }

        val candidates = mutableListOf<String>()
        args["label"]?.takeIf { it.isNotBlank() }?.let { candidates.add(it) }
        args["text"]?.takeIf { it.isNotBlank() }?.let { candidates.add(it) }
        args["selector"]?.takeIf { it.isNotBlank() }?.let { candidates.add(it) }

        if (operationName == "CLICK_ELEMENT") {
            val id = args["elementId"]?.toIntOrNull()
            if (id != null) {
                snapshot.elements.firstOrNull { it.id == id }?.displayLabel?.let { candidates.add(it) }
            }
        } else if (operationName == "CLICK_AT") {
            val x = args["x"]?.toFloatOrNull()
            val y = args["y"]?.toFloatOrNull()
            if (x != null && y != null) {
                nearestOcrLabel(snapshot.ocrRegions, x, y)?.let { candidates.add(it) }
                snapshot.elements.minByOrNull { hypot((it.normX - x).toDouble(), (it.normY - y).toDouble()) }
                    ?.takeIf { hypot((it.normX - x).toDouble(), (it.normY - y).toDouble()) <= 0.08 }
                    ?.displayLabel
                    ?.let { candidates.add(it) }
            }
        }

        for (raw in candidates) {
            val clean = raw.replace(Regex("\\s+"), " ").trim()
            if (clean.isEmpty()) continue
            // Always allow safe account/profile/navigation inspection controls.
            if (SAFE_ACCOUNT_CONTROL_REGEX.containsMatchIn(clean)) continue
            if (FINANCIAL_ACTION_REGEX.containsMatchIn(clean)) {
                return FinancialSafetyDecision(
                    allowed = false,
                    reason = "Blocked tap on financial control '$clean' during login/account verification task. Inspect profile/account menu only and never touch trading or payment buttons.",
                    matchedLabel = clean
                )
            }
        }
        return FinancialSafetyDecision(allowed = true)
    }

    /**
     * Prevents calling `complete_task` just because dashboard text loaded when the
     * actual authenticated account identity was never verified.
     */
    fun auditCompletion(): LoginCompletionAudit {
        val missing = buildList {
            if (!dashboardDetected && interfaceState == InterfaceState.LOGIN_FORM) {
                add("Still on login form — authentication not completed")
            } else if (!dashboardDetected && !accountIdentityVerified) {
                add("Authenticated dashboard not confirmed via DOM or OCR")
            }
            if (!accountIdentityVerified) {
                if (expectedEmail.isNotBlank()) {
                    add("Account identity ($expectedEmail) not verified inside profile/account panel")
                } else {
                    add("Account identity/profile state not verified (dashboard markers alone do not prove identity)")
                }
            }
        }
        return LoginCompletionAudit(
            passed = missing.isEmpty(),
            interfaceState = interfaceState,
            dashboardDetected = dashboardDetected,
            accountIdentityVerified = accountIdentityVerified,
            missingReasons = missing
        )
    }

    fun toPromptSummary(): String {
        if (!isActive) return ""
        val sb = StringBuilder()
        sb.appendLine("LOGIN & ACCOUNT VERIFICATION STATE:")
        sb.appendLine("  Phase: ${phase.name} (${phase.label})")
        sb.appendLine("  Interface: ${interfaceState.name} | emailEntered=$emailEntered | passwordSubmitted=$passwordSubmitted | dashboard=$dashboardDetected | accountVerified=$accountIdentityVerified")
        if (expectedEmail.isNotBlank()) {
            sb.appendLine("  Expected Account: $expectedEmail")
        }
        if (verifiedIdentityHint.isNotBlank()) {
            sb.appendLine("  Verified Identity: $verifiedIdentityHint")
        }
        sb.appendLine("  SAFETY: NEVER click trading/financial controls (Up/Down/Buy/Sell/Trade/Deposit/Withdraw/Invest).")
        val directive = when {
            accountIdentityVerified ->
                "Account identity verified! Call complete_task now without touching any financial/payment controls."
            dashboardDetected ->
                "Dashboard is loaded, NOT identity-verified yet. Stop dismissing overlays and stop clicking generic buttons — open the Account/Profile/Avatar menu (e.g. via ocr_screen + click_at) and verify account identity/email/ID."
            passwordSubmitted ->
                "Login already submitted — run ocr_screen or wait_for_idle to detect dashboard transition. Do NOT re-submit blindly."
            interfaceState == InterfaceState.LOGIN_FORM ->
                "Use `fill_vault_credential(field=\"username\"|\"password\")` to securely autofill or open the in-app Vault prompt. Never ask for or echo passwords in chat text or logs."
            else ->
                "Inspect DOM/OCR to locate the login screen or account menu."
        }
        sb.appendLine("  NEXT: $directive")
        return sb.toString().trim()
    }

    companion object {
        private val EMAIL_REGEX = Regex("""[A-Za-z0-9._%+\-]+@[A-Za-z0-9.\-]+\.[A-Za-z]{2,}""")
        private val ACCOUNT_ID_REGEX = Regex("""\b(?:account\s*(?:id|#)|uid|id\s*:)\s*([A-Z0-9\-]{5,20})\b""", RegexOption.IGNORE_CASE)

        private val LOGIN_GOAL_REGEX = Regex(
            """\b(log\s*in|login|sign\s*in|signin|sign\s*up|authenticate|verify\s+(?:my\s+|the\s+)?account|confirm\s+(?:my\s+|the\s+)?account|open\s+(?:my\s+)?account|account\s+identity|my\s+account|dashboard)\b""",
            RegexOption.IGNORE_CASE
        )

        private val DASHBOARD_MARKERS = listOf(
            // General authenticated app/platform markers
            "log out", "sign out", "logout", "my account", "account settings",
            "profile", "dashboard", "notifications", "inbox", "orders",
            "repositories", "billing", "workspace", "subscriptions", "settings",
            // Financial / trading platform markers
            "usdt account", "demo account", "real account", "fixed time",
            "inzone", "forex", "stocks", "balance", "deposit",
            "portfolio", "open trades", "closed trades", "strike price",
            "profitability"
        )

        private val SAFE_ACCOUNT_CONTROL_REGEX = Regex(
            """\b(usdt\s+account|demo\s+account|real\s+account|my\s+account|account\s+menu|profile|avatar|settings|log\s*out|sign\s*out|close|dismiss|no\s+thanks|skip|menu|sidebar)\b""",
            RegexOption.IGNORE_CASE
        )

        private val FINANCIAL_ACTION_REGEX = Regex(
            """^(?:up|down|higher|lower|buy|sell|call|put|trade|invest|deposit|withdraw|transfer|confirm\s+trade|open\s+trade|place\s+order|checkout|pay\s+now)$|\b(deposit|withdraw|place\s+order|open\s+trade|confirm\s+trade|buy\s+now|sell\s+now)\b""",
            RegexOption.IGNORE_CASE
        )

        private val POPUP_DISMISS_CLAUSE_REGEX = Regex(
            """\b(?:if\s+(?:a|any|the)\s+)?(?:sign\s*up|signup|log\s*in|login|sign\s*in|signin)\s+(?:popup|pop-up|modal|dialog|banner|prompt|overlay)\b[^.!?]*""",
            RegexOption.IGNORE_CASE
        )

        fun isLoginVerificationGoal(goal: String): Boolean {
            val cleaned = POPUP_DISMISS_CLAUSE_REGEX.replace(goal, " ")
            return LOGIN_GOAL_REGEX.containsMatchIn(cleaned)
        }

        fun classifyInterfaceState(
            snapshot: DomSnapshot,
            expectedEmail: String = ""
        ): InterfaceState {
            val domText = snapshot.visibleText.lowercase()
            val ocrText = snapshot.ocrRegions.joinToString(" ") { it.text }.lowercase()
            val combined = "$domText $ocrText".trim()

            // 1. Explicit identity verification wins over dashboard-only state.
            val cleanExpected = expectedEmail.trim().lowercase()
            val hasLogoutSignal = combined.contains("log out") || combined.contains("sign out") || combined.contains("logout")
            val hasProfilePanelSignal = combined.contains("profile") || combined.contains("account id") ||
                combined.contains("verification status") || hasLogoutSignal

            if (cleanExpected.isNotBlank() && combined.contains(cleanExpected)) {
                return InterfaceState.ACCOUNT_VERIFIED
            }
            if (cleanExpected.isBlank() && hasLogoutSignal &&
                (EMAIL_REGEX.containsMatchIn(combined) || ACCOUNT_ID_REGEX.containsMatchIn(combined))
            ) {
                return InterfaceState.ACCOUNT_VERIFIED
            }

            // 2. Generic app/trading workspace markers indicate loaded dashboard, NOT verified identity.
            val markerHits = DASHBOARD_MARKERS.count { combined.contains(it) }
            val hasStrongAuthNav = hasLogoutSignal || combined.contains("my account") ||
                combined.contains("usdt account") || combined.contains("fixed time")
            if (markerHits >= 2 || (markerHits >= 1 && (hasProfilePanelSignal || hasStrongAuthNav))) {
                return InterfaceState.DASHBOARD_LOADED_UNVERIFIED
            }

            // 3. Blocking overlay before login/dashboard.
            if (snapshot.blockingOverlays.isNotEmpty() && markerHits == 0 && !snapshot.elements.any { it.inputType.equals("password", true) }) {
                return InterfaceState.OVERLAY_BLOCKED
            }

            // 4. Login form visible in DOM or OCR.
            val hasPasswordInput = snapshot.elements.any {
                it.inputType.equals("password", true) || it.displayLabel.contains("password", true)
            }
            val hasLoginWords = combined.contains("sign in") || combined.contains("log in") ||
                combined.contains("login") || combined.contains("forgot password")
            if (hasPasswordInput || (hasLoginWords && (combined.contains("email") || combined.contains("password")))) {
                return InterfaceState.LOGIN_FORM
            }

            // 5. Empty dynamic/canvas shell still loading or needing OCR.
            if (snapshot.elements.size <= 1 && snapshot.visibleText.length < 40 && snapshot.ocrRegions.isEmpty()) {
                return InterfaceState.AUTH_LOADING
            }

            return InterfaceState.UNKNOWN
        }

        private fun extractVerifiedIdentityHint(snapshot: DomSnapshot, expectedEmail: String): String {
            val combined = "${snapshot.visibleText} ${snapshot.ocrRegions.joinToString(" ") { it.text }}"
            if (expectedEmail.isNotBlank() && combined.contains(expectedEmail, ignoreCase = true)) {
                return expectedEmail
            }
            EMAIL_REGEX.find(combined)?.value?.let { return it }
            ACCOUNT_ID_REGEX.find(combined)?.value?.let { return it }
            return "verified-session"
        }

        private fun nearestOcrLabel(regions: List<OcrRegion>, x: Float, y: Float): String? {
            if (regions.isEmpty()) return null
            val best = regions.minByOrNull { hypot((it.normX - x).toDouble(), (it.normY - y).toDouble()) } ?: return null
            val dist = hypot((best.normX - x).toDouble(), (best.normY - y).toDouble())
            return if (dist <= 0.10) best.text else null
        }
    }
}

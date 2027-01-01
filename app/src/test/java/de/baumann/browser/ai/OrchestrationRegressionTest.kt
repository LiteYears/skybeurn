package de.baumann.browser.ai

import de.baumann.browser.ai.agent.AiProviderClient
import de.baumann.browser.ai.model.AgentConfig
import de.baumann.browser.ai.model.DomSnapshot
import de.baumann.browser.ai.model.EscalationStrategy
import de.baumann.browser.ai.model.FailureCause
import de.baumann.browser.ai.model.OverlayInfo
import de.baumann.browser.ai.model.OverlayKind
import de.baumann.browser.ai.model.ProviderPreset
import de.baumann.browser.ai.model.VerificationResult
import de.baumann.browser.ai.runtime.RecoveryEngine
import de.baumann.browser.ai.verification.ResultVerifier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression test suite covering all 10 failure modes identified in the orchestration audit:
 * 1. DeepSeek thinking / tool_choice incompatibility
 * 2. Repeated API HTTP 400 classification & non-retryability
 * 3. Planner failure handling while actions are pending
 * 4. Repeated identical DOM extraction deduplication
 * 5. Target heading extraction verification (no silent intro fallback)
 * 6. Scroll target hidden by an actual overlay -> direct extraction pivot
 * 7. False-positive overlay / non-blocking scroll target behavior
 * 8. Google redirect navigation unwrapping & error page detection
 * 9. Stale DOM snapshot refresh resets blocked targets
 * 10. StallGuard distinguishing API error, malformed tool, tool call, and tool-free response
 */
class OrchestrationRegressionTest {

    private val client = AiProviderClient()
    private val verifier = ResultVerifier()

    @Test
    fun scenario1_deepSeekThinkingToolChoiceIncompatibility_detectedAndValidated() {
        val profile = client.resolveModelProfile(
            baseUrl = "https://integrate.api.nvidia.com/v1",
            model = "deepseek-ai/deepseek-v4.1-flash-1214"
        )
        assertTrue(profile.isNvidiaNim)
        assertTrue(profile.isDeepSeek)
        assertTrue(profile.isReasoningModel)
        assertFalse(profile.supportsRequiredToolChoiceWithThinking)
        assertTrue(profile.supportsThinkingToggle)

        val config = AgentConfig(
            preset = ProviderPreset.NVIDIA_NIM,
            baseUrl = "https://integrate.api.nvidia.com/v1",
            apiKey = "test-key",
            model = "deepseek-ai/deepseek-v4.1-flash-1214"
        )

        // Preflight rejects incompatible combination: required tool_choice without thinking=false
        val badPayload = client.buildRequestPayload(
            config = config,
            systemPrompt = "sys",
            userText = "usr",
            useRequiredToolChoice = true,
            disableThinking = false
        )
        val validationError = client.validateRequestPayload(badPayload, profile)
        assertNotNull(validationError)
        assertTrue(validationError!!.contains("tool_choice"))

        // Compatible config: tool_choice=auto passes preflight
        val autoPayload = client.buildRequestPayload(
            config = config,
            systemPrompt = "sys",
            userText = "usr",
            useRequiredToolChoice = false,
            disableThinking = false
        )
        assertNull(client.validateRequestPayload(autoPayload, profile))
        assertEquals("auto", autoPayload.optString("tool_choice"))

        // Compatible config: required + thinking disabled passes preflight
        val forcedNoThinkPayload = client.buildRequestPayload(
            config = config,
            systemPrompt = "sys",
            userText = "usr",
            useRequiredToolChoice = true,
            disableThinking = true
        )
        assertNull(client.validateRequestPayload(forcedNoThinkPayload, profile))
        assertEquals(false, forcedNoThinkPayload.optJSONObject("chat_template_kwargs")?.optBoolean("thinking"))
    }

    @Test
    fun scenario2_repeatedApiHttp400_classifiedAsNonRetryable() {
        val conflictMsg = "Thinking mode does not support this tool_choice"
        val kind = client.classifyHttpError(400, conflictMsg)
        assertEquals(AiProviderClient.ApiErrorKind.TOOL_CHOICE_THINKING_CONFLICT, kind)
        assertTrue(kind.isNonRetryable)

        val generic400 = client.classifyHttpError(400, "Invalid parameter: max_tokens")
        assertEquals(AiProviderClient.ApiErrorKind.INVALID_REQUEST_400, generic400)
        assertTrue(generic400.isNonRetryable)

        val formatted = client.formatHttpError(400, conflictMsg)
        assertTrue(formatted.contains("HTTP 400"))
        assertTrue(formatted.contains("tool_choice"))

        val ex = AiProviderClient.ApiErrorException(400, kind, conflictMsg)
        assertTrue(ex.isNonRetryable)
    }

    @Test
    fun scenario3_plannerFailure_recordedSeparatelyWithoutTriggeringToolFreeStall() {
        val recovery = RecoveryEngine()
        val snap = DomSnapshot(url = "https://example.com/article", title = "Article")
        recovery.onStateObserved(snap)

        recovery.onApiError(400, "Thinking mode does not support this tool_choice")
        val state = recovery.buildStructuredTaskState("Compare phones", snap)
        assertTrue(state.traceLines.any { it.contains("[API_ERROR]") })
        assertFalse(state.traceLines.any { it.contains("Tool-free response") })
    }

    @Test
    fun scenario4_repeatedIdenticalDomExtraction_detectedAndDeduplicated() {
        val recovery = RecoveryEngine()
        val snap = DomSnapshot(url = "https://example.com/phone", title = "Phone Review", scrollY = 0, maxScrollY = 4000)
        recovery.onStateObserved(snap)

        val extractAction = AgentAction.Browser(BrowserOperation.EXTRACT_CONTENT, emptyMap())
        val introExcerpt = "Intro paragraph about the smartphone..."
        val result = ActionResult.Success(
            summary = "Extracted 3600 chars scope=page (0..3600)",
            data = mapOf(
                "scope" to "page",
                "foundTarget" to "true",
                "charCount" to "3600",
                "startOffset" to "0",
                "endOffset" to "3600",
                "excerpt" to introExcerpt
            )
        )
        val okVerify = VerificationResult(passed = true, expected = "Extract DOM", actual = "Extracted 3600 chars", confidence = 0.9f)

        // First extraction succeeds
        val d1 = recovery.evaluateAndRecord(extractAction, "Get specs", result, snap, snap, okVerify)
        assertEquals(FailureCause.NONE, d1.failureCause)
        assertFalse(d1.shouldDeduplicate)

        // Second identical extraction is flagged as duplicate non-progress
        val d2 = recovery.evaluateAndRecord(extractAction, "Get specs", result, snap, snap, okVerify)
        assertTrue(d2.shouldDeduplicate)
        assertEquals(FailureCause.NO_DOM_CHANGE, d2.failureCause)
        assertTrue(d2.guidance.contains("identical content", ignoreCase = true))
        assertTrue(d2.guidance.contains("example.com", ignoreCase = true))
    }

    @Test
    fun scenario5_targetHeadingExtraction_failsWhenTargetMissingInsteadOfSilentIntro() {
        val snap = DomSnapshot(url = "https://example.com/phone", title = "Phone Review")
        val action = AgentAction.Browser(BrowserOperation.EXTRACT_CONTENT, mapOf("query" to "Specifications"))
        val missResult = ActionResult.Success(
            summary = "Extracted 3600 chars",
            data = mapOf(
                "scope" to "section",
                "foundTarget" to "false",
                "targetHeading" to "Specifications",
                "charCount" to "3600",
                "excerpt" to "Unrelated intro text"
            )
        )
        val v = verifier.verify(action, missResult, snap, snap)
        assertFalse(v.passed)
        assertEquals(FailureCause.ELEMENT_NOT_FOUND, v.failureCause)
        assertTrue(v.actual.contains("HEADING_NOT_FOUND"))

        val hitResult = ActionResult.Success(
            summary = "Extracted 420 chars section='Specifications' (0..420)",
            data = mapOf(
                "scope" to "section",
                "foundTarget" to "true",
                "targetHeading" to "Specifications",
                "charCount" to "420",
                "startOffset" to "0",
                "endOffset" to "420",
                "truncated" to "false",
                "excerpt" to "Display: 6.7 inch OLED, Battery: 5000 mAh"
            )
        )
        val vHit = verifier.verify(action, hitResult, snap, snap)
        assertTrue(vHit.passed)
        assertTrue(vHit.actual.contains("Specifications"))
    }

    @Test
    fun scenario6_scrollTargetHiddenByOverlay_pivotsOnceToDirectExtractionAndBlocksRepeat() {
        val recovery = RecoveryEngine()
        val snap = DomSnapshot(
            url = "https://example.com/phone",
            title = "Phone Review",
            scrollY = 400,
            maxScrollY = 4000
        )
        recovery.onStateObserved(snap)

        val scrollAction = AgentAction.Browser(
            BrowserOperation.SCROLL,
            mapOf("direction" to "down", "heading" to "Specifications")
        )
        val failedVerify = VerificationResult(
            passed = false,
            expected = "Reveal target",
            actual = "scrollY 400 -> 400 [target occluded/hidden]",
            confidence = 0.85f,
            failureCause = FailureCause.OVERLAY_BLOCKING,
            retryable = false
        )
        val decision = recovery.evaluateAndRecord(
            action = scrollAction,
            objective = "Find specifications",
            result = ActionResult.Success("Scrolled to 'Specifications' (occluded by div#paywall[overlay])"),
            before = snap,
            after = snap,
            verification = failedVerify
        )
        assertEquals(FailureCause.OVERLAY_BLOCKING, decision.failureCause)
        assertEquals(EscalationStrategy.DIRECT_DOM_EXTRACTION, decision.recommendedStrategy)
        assertEquals(BrowserOperation.EXTRACT_CONTENT, decision.autoRecoveryAction?.operation)
        assertEquals("Specifications", decision.autoRecoveryAction?.arguments?.get("query"))

        // Target is now marked blocked on this unchanged state
        assertTrue(recovery.isBlockedScrollTarget(scrollAction, snap))
    }

    @Test
    fun scenario7_nonBlockingOverlayInfo_notFlaggedAsPrimaryBlocker() {
        val controller = de.baumann.browser.ai.browser.OverlayController()
        val benignBanner = OverlayInfo(
            id = 1,
            kind = OverlayKind.STICKY_HEADER,
            containerSelector = "header.site-nav",
            textPreview = "Menu",
            zIndex = 10,
            viewportCoverage = 0.08f,
            blocksCenter = false
        )
        val snap = DomSnapshot(
            url = "https://example.com/article",
            overlayInfos = listOf(benignBanner)
        )
        assertNull(controller.primaryBlockingOverlay(snap))
    }

    @Test
    fun scenario8_googleRedirectUnwrapping_andErrorPageDetection() {
        val gotoUrl = "https://www.google.com/goto?url=https%3A%2F%2Fwww.gsmarena.com%2Fpixel_9-13219.php"
        assertEquals(
            "https://www.gsmarena.com/pixel_9-13219.php",
            ActionArgumentValidator.resolveRedirectUrl(gotoUrl)
        )

        val googleUrl = "https://www.google.com/url?q=https%3A%2F%2Fexample.com%2Fspecs&sa=U"
        assertEquals(
            "https://example.com/specs",
            ActionArgumentValidator.resolveRedirectUrl(googleUrl)
        )

        // Unsafe schemes must never be unwrapped
        val badRedirect = "https://www.google.com/url?q=javascript%3Aalert(1)"
        assertEquals(badRedirect, ActionArgumentValidator.resolveRedirectUrl(badRedirect))

        // Error page detection
        assertTrue(ResultVerifier.isErrorPage("Error 400 (Bad Request)!!1", "https://www.google.com/goto?url=abc"))
        assertTrue(ResultVerifier.isErrorPage("404 Not Found", "https://example.com/missing"))
        assertTrue(ResultVerifier.isErrorPage("Page", "chrome-error://chromewebdata/"))
        assertFalse(ResultVerifier.isErrorPage("Pixel 9 - Full phone specifications", "https://www.gsmarena.com/pixel_9-13219.php"))

        // Verifier must fail NEW_TAB/NAVIGATE on error pages
        val navAction = AgentAction.Browser(BrowserOperation.NAVIGATE, mapOf("url" to "https://example.com/bad"))
        val errSnap = DomSnapshot(url = "https://www.google.com/goto?url=x", title = "Error 400 (Bad Request)!!1")
        val navRes = ActionResult.Success("ok", mapOf("targetUrl" to "https://example.com/bad", "url" to errSnap.url, "title" to errSnap.title))
        val vNav = verifier.verify(navAction, navRes, DomSnapshot(url = "https://www.google.com"), errSnap)
        assertFalse(vNav.passed)
    }

    @Test
    fun scenario9_staleSnapshotStateChange_clearsBlockedScrollTarget() {
        val recovery = RecoveryEngine()
        val before = DomSnapshot(url = "https://example.com/a", scrollY = 100, revision = 1)
        val after = DomSnapshot(url = "https://example.com/a", scrollY = 900, revision = 2)
        recovery.onStateObserved(before)

        val scrollAction = AgentAction.Browser(BrowserOperation.SCROLL, mapOf("direction" to "down", "heading" to "Camera"))
        val failedVerify = VerificationResult(false, "Reveal Camera", "occluded", confidence = 0.85f, failureCause = FailureCause.OVERLAY_BLOCKING)
        recovery.evaluateAndRecord(scrollAction, "Check camera", ActionResult.Success("ok"), before, before, failedVerify)
        assertTrue(recovery.isBlockedScrollTarget(scrollAction, before))

        // After material state change (scroll/revision update), blocked target clears
        recovery.onStateObserved(after)
        assertFalse(recovery.isBlockedScrollTarget(scrollAction, after))
    }

    @Test
    fun scenario10_stallGuard_distinguishesApiErrorMalformedToolAndToolCall() {
        val recovery = RecoveryEngine()
        val snap = DomSnapshot(url = "https://example.com", title = "Test")
        recovery.onStateObserved(snap)

        // API error does not increment tool-free counter
        recovery.onApiError(400, "Thinking mode does not support this tool_choice")
        recovery.onMalformedToolCall("Unsupported tool requested: bogus_tool")

        // First real tool-free response is still #1 (not #3)
        val s1 = recovery.onNoToolResponse("Thinking about next step...", snap, "Goal")
        assertTrue(s1.traceLine.contains("#1"))
        assertFalse(s1.shouldPauseAsBlocked)

        // Invoking a tool resets the counter
        recovery.onToolInvoked()
        val s2 = recovery.onNoToolResponse("Thinking again...", snap, "Goal")
        assertTrue(s2.traceLine.contains("#1"))
    }
}

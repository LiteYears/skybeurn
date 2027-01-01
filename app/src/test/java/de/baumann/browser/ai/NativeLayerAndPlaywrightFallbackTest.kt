package de.baumann.browser.ai

import de.baumann.browser.ai.browser.ExecutionSurface
import de.baumann.browser.ai.browser.ExecutionSurfaceSelector
import de.baumann.browser.ai.browser.OcrFallbackPolicy
import de.baumann.browser.ai.browser.RemotePlaywrightClient
import de.baumann.browser.ai.model.AgentConfig
import de.baumann.browser.ai.model.DetectionMethod
import de.baumann.browser.ai.model.DomElement
import de.baumann.browser.ai.model.DomSnapshot
import de.baumann.browser.ai.model.FailureCause
import de.baumann.browser.ai.model.HeadingNode
import de.baumann.browser.ai.model.IframeInfo
import de.baumann.browser.ai.model.NormalizedBox
import de.baumann.browser.ai.model.ScreenTarget
import de.baumann.browser.ai.model.VerificationResult
import de.baumann.browser.ai.runtime.PageActionCache
import de.baumann.browser.ai.runtime.RecoveryEngine
import de.baumann.browser.ai.shizuku.ShizukuConnection
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tests for:
 * 1. Strict OCR fallback policy (DOM & Accessibility first).
 * 2. Blocking repeated actions (both failed AND zero-change) when page state hasn't changed.
 * 3. Optional secondary remote Playwright routing while keeping Android WebView primary.
 */
class NativeLayerAndPlaywrightFallbackTest {

    private fun element(id: Int, tag: String = "button", text: String = "Save", stateFlags: String = "") = DomElement(
        id = id,
        tag = tag,
        role = tag,
        label = "",
        text = text,
        href = "",
        inputType = "",
        selector = "#el-$id",
        disabled = false,
        isSensitive = false,
        left = 10f,
        top = 100f * id,
        right = 200f,
        bottom = 100f * id + 48f,
        stateFlags = stateFlags
    )

    private fun richDomSnapshot(
        url: String = "https://example.com/article",
        scrollY: Int = 0,
        hasCanvas: Boolean = false,
        iframes: List<IframeInfo> = emptyList(),
        a11y: List<ScreenTarget> = emptyList(),
        elements: List<DomElement> = (1..8).map { element(it, text = "Item $it") }
    ) = DomSnapshot(
        url = url,
        title = "Example Article",
        scrollY = scrollY,
        maxScrollY = 2400,
        docHeight = 3200,
        viewportWidth = 1080,
        viewportHeight = 800,
        visibleText = "This article contains full structured DOM content with multiple paragraphs and headings.",
        headingNodes = listOf(
            HeadingNode(1, "Main Title", "#title", 40f, true),
            HeadingNode(2, "History", "#history", 1100f, false)
        ),
        elements = elements,
        hasCanvas = hasCanvas,
        iframes = iframes,
        accessibilityTargets = a11y,
        readyState = "complete"
    )

    private fun dominantCrossOriginIframe() = IframeInfo(
        id = "xframe-1",
        origin = "https://external.embed.example",
        accessible = false,
        inaccessibleReason = "cross-origin",
        box = NormalizedBox(0.05f, 0.1f, 0.95f, 0.9f),
        viewportCoverage = 0.72f
    )

    @Test
    fun ocrFallbackPolicy_skipsNormalDomPagesAndSmallAdsOrCharts() {
        val smallAdIframe = IframeInfo(
            id = "ad-1",
            origin = "https://ads.example",
            accessible = false,
            inaccessibleReason = "cross-origin",
            box = NormalizedBox(0f, 0.85f, 1f, 0.98f),
            viewportCoverage = 0.13f
        )

        val richWithAdAndCanvas = richDomSnapshot(
            hasCanvas = true,
            iframes = listOf(smallAdIframe)
        )

        val autoDecision = OcrFallbackPolicy.shouldAutoRunOcr(richWithAdAndCanvas)
        assertFalse("Small ad iframe and chart canvas must NOT trigger auto OCR", autoDecision.shouldRunOcr)
        assertFalse(
            "Visual signature capture should be skipped on DOM-rich page without cached OCR",
            OcrFallbackPolicy.shouldCaptureVisualSignature(richWithAdAndCanvas, hasCachedOcr = false)
        )

        // Blank page never runs OCR.
        assertFalse(OcrFallbackPolicy.shouldAutoRunOcr(DomSnapshot(url = "about:blank")).shouldRunOcr)

        // Dominant cross-origin iframe WITH usable a11y targets still prefers a11y first.
        val a11yTarget = ScreenTarget(
            targetId = "a11y-1",
            label = "Continue",
            box = NormalizedBox(0.3f, 0.6f, 0.7f, 0.7f),
            detectionMethod = DetectionMethod.ACCESSIBILITY
        )
        val xframeWithA11y = richDomSnapshot(iframes = listOf(dominantCrossOriginIframe()), a11y = listOf(a11yTarget))
        assertFalse(OcrFallbackPolicy.shouldAutoRunOcr(xframeWithA11y).shouldRunOcr)

        // Dominant cross-origin iframe WITHOUT a11y targets falls back to OCR.
        val xframeNoA11y = richDomSnapshot(iframes = listOf(dominantCrossOriginIframe()))
        assertTrue(OcrFallbackPolicy.shouldAutoRunOcr(xframeNoA11y).shouldRunOcr)

        // Barren DOM falls back to OCR.
        val barren = DomSnapshot(url = "https://game.example", visibleText = "", elements = emptyList())
        assertTrue(OcrFallbackPolicy.shouldAutoRunOcr(barren).shouldRunOcr)

        // Canvas-dominated page falls back to OCR.
        val canvasApp = DomSnapshot(
            url = "https://canvas.example",
            visibleText = "App",
            hasCanvas = true,
            elements = listOf(element(1, text = "Menu"))
        )
        assertTrue(OcrFallbackPolicy.shouldAutoRunOcr(canvasApp).shouldRunOcr)

        // Explicit fallback after CROSS_ORIGIN_IFRAME failure when no a11y exists.
        assertTrue(
            OcrFallbackPolicy.shouldAutoRunOcr(
                richDomSnapshot(),
                lastFailureCause = FailureCause.CROSS_ORIGIN_IFRAME
            ).shouldRunOcr
        )
    }

    @Test
    fun ocrFallbackPolicy_resolvesExplicitOcrQueriesViaDomCacheOrA11yFirst() {
        val cache = PageActionCache()
        val snap = richDomSnapshot(
            elements = listOf(
                element(1, text = "Submit Order"),
                element(2, text = "Cancel"),
                element(3, text = "Settings"),
                element(4, text = "Profile"),
                element(5, text = "Help")
            ),
            a11y = listOf(
                ScreenTarget(
                    targetId = "a11y-pay",
                    label = "Pay via Wallet",
                    box = NormalizedBox(0.2f, 0.7f, 0.8f, 0.8f),
                    detectionMethod = DetectionMethod.ACCESSIBILITY
                )
            )
        )
        cache.onSnapshotObserved(snap)

        val headingHit = OcrFallbackPolicy.tryResolveQueryWithoutOcr("History", snap, cache)
        assertNotNull(headingHit)
        assertTrue(headingHit!!.summary.contains("History"))

        val domElemHit = OcrFallbackPolicy.tryResolveQueryWithoutOcr("Submit Order", snap, cache)
        assertNotNull(domElemHit)
        assertEquals("DOM_ELEMENT", domElemHit?.source)

        val a11yHit = OcrFallbackPolicy.tryResolveQueryWithoutOcr("Pay via Wallet", snap, cache)
        assertNotNull(a11yHit)
        assertEquals("A11Y", a11yHit?.source)

        // Blank OCR call on healthy DOM-rich page is skipped.
        assertNotNull(OcrFallbackPolicy.tryResolveQueryWithoutOcr("", snap, cache))

        // Dominant cross-origin iframe permits OCR fallback.
        val xframeSnap = richDomSnapshot(iframes = listOf(dominantCrossOriginIframe()))
        assertNull(OcrFallbackPolicy.tryResolveQueryWithoutOcr("Submit Order", xframeSnap, cache))
    }

    @Test
    fun recoveryEngine_blocksRepeatedNoChangeAndFailedActionsUntilStateChanges() {
        val recovery = RecoveryEngine()
        val baseSnap = richDomSnapshot(scrollY = 0)
        recovery.onStateObserved(baseSnap)

        // Passing zero-change action (e.g., wait_for_idle / no-op click) is recorded and blocked from repeating.
        val noOpClick = AgentAction.Browser(BrowserOperation.CLICK_ELEMENT, mapOf("elementId" to "1"))
        val okNoChange = VerificationResult(
            passed = true,
            expected = "click",
            actual = "dispatched with no state change",
            confidence = 0.8f,
            stateChanged = false
        )
        recovery.evaluateAndRecord(
            action = noOpClick,
            objective = "Click button",
            result = ActionResult.Success("Clicked"),
            before = baseSnap,
            after = baseSnap,
            verification = okNoChange
        )

        val blockedRepeat = recovery.checkDuplicateActionOnUnchangedState(noOpClick, baseSnap)
        assertNotNull("Zero-change action must be blocked from repeating on unchanged state", blockedRepeat)
        assertFalse(blockedRepeat!!.wasFailure)

        // Fragment-only URL change does NOT unlock duplicate repeat.
        val fragSnap = baseSnap.copy(url = "${baseSnap.url}#section")
        assertNotNull(recovery.checkDuplicateActionOnUnchangedState(noOpClick, fragSnap))

        // Material state change (e.g. checkbox flag or scroll >= 24px) clears per-state dedup cleanly.
        val changedSnap = baseSnap.copy(
            elements = baseSnap.elements.mapIndexed { idx, el ->
                if (idx == 0) el.copy(stateFlags = "CHECKED") else el
            }
        )
        recovery.onStateObserved(changedSnap)
        assertNull(recovery.checkDuplicateActionOnUnchangedState(noOpClick, changedSnap))

        // Failed action is also blocked on unchanged state.
        val badClick = AgentAction.Browser(BrowserOperation.CLICK_ELEMENT, mapOf("elementId" to "2"))
        val failedVer = VerificationResult(
            passed = false,
            expected = "click",
            actual = "no change",
            confidence = 0.9f,
            failureCause = FailureCause.NO_DOM_CHANGE,
            stateChanged = false
        )
        recovery.evaluateAndRecord(badClick, "Click item 2", ActionResult.Failed("no change"), changedSnap, changedSnap, failedVer)
        val blockedFail = recovery.checkDuplicateActionOnUnchangedState(badClick, changedSnap)
        assertNotNull(blockedFail)
        assertTrue(blockedFail!!.wasFailure)
    }

    @Test
    fun executionSurfaceSelector_keepsWebViewPrimaryAndEscalatesOnlyWhenNeeded() = runBlocking {
        val disabledCfg = AgentConfig(remotePlaywrightEnabled = false)
        val enabledCfg = AgentConfig(
            remotePlaywrightEnabled = true,
            remotePlaywrightEndpoint = "https://pw-bridge.example.com",
            remotePlaywrightAutoEscalate = true
        )

        val click = AgentAction.Browser(BrowserOperation.CLICK_ELEMENT, mapOf("elementId" to "1"))
        val vault = AgentAction.Browser(BrowserOperation.FILL_VAULT_CREDENTIAL, mapOf("field" to "password", "surface" to "remote_playwright"))
        val scroll = AgentAction.Browser(BrowserOperation.SCROLL, mapOf("direction" to "down"))
        val normalSnap = richDomSnapshot()
        val xframeSnap = richDomSnapshot(iframes = listOf(dominantCrossOriginIframe()))

        // Disabled -> always native.
        assertEquals(ExecutionSurface.NATIVE_WEBVIEW, ExecutionSurfaceSelector.selectSurface(click, xframeSnap, disabledCfg).surface)

        // Normal DOM-rich page -> stays native even when remote Playwright is enabled.
        assertEquals(ExecutionSurface.NATIVE_WEBVIEW, ExecutionSurfaceSelector.selectSurface(click, normalSnap, enabledCfg).surface)

        // Security invariant: vault credentials NEVER go remote, even with explicit surface flag.
        assertEquals(ExecutionSurface.NATIVE_WEBVIEW, ExecutionSurfaceSelector.selectSurface(vault, xframeSnap, enabledCfg).surface)

        // Dominant cross-origin iframe -> escalates to secondary remote Playwright.
        assertEquals(ExecutionSurface.REMOTE_PLAYWRIGHT, ExecutionSurfaceSelector.selectSurface(click, xframeSnap, enabledCfg).surface)

        // Repeated cross-origin failures -> escalates.
        assertEquals(ExecutionSurface.REMOTE_PLAYWRIGHT, ExecutionSurfaceSelector.selectSurface(click, normalSnap, enabledCfg, crossOriginFailureCount = 2).surface)

        // Exhausted native scroll strategies -> escalates scroll.
        assertEquals(ExecutionSurface.REMOTE_PLAYWRIGHT, ExecutionSurfaceSelector.selectSurface(scroll, normalSnap, enabledCfg, nativeScrollExhausted = true).surface)

        // Endpoint validator rejects unsafe/invalid schemes.
        assertNotNull(RemotePlaywrightClient.validateEndpoint(""))
        assertNotNull(RemotePlaywrightClient.validateEndpoint("file:///tmp/pw"))
        assertNotNull(RemotePlaywrightClient.validateEndpoint("javascript:alert(1)"))
        assertNull(RemotePlaywrightClient.validateEndpoint("https://pw-bridge.example.com"))

        // HybridActionRouter routes native vs remote cleanly.
        var nativeCalls = 0
        var remoteCalls = 0
        val router = HybridActionRouter(
            shizuku = ShizukuConnection {},
            browserExecutor = BrowserActionExecutor {
                nativeCalls++
                ActionResult.Success("native")
            },
            deviceExecutor = DeviceActionExecutor { ActionResult.Failed("unused") },
            remotePlaywrightExecutor = BrowserActionExecutor {
                remoteCalls++
                ActionResult.Success("remote")
            },
            surfaceSelector = { act -> ExecutionSurfaceSelector.selectSurface(act, xframeSnap, enabledCfg) }
        )

        val remoteRes = router.execute(click) as ActionResult.Success
        assertEquals("remote", remoteRes.summary)
        assertEquals(1, remoteCalls)
        assertEquals(0, nativeCalls)

        val vaultRes = router.execute(vault) as ActionResult.Success
        assertEquals("native", vaultRes.summary)
        assertEquals(1, nativeCalls)
        assertEquals(1, remoteCalls)
    }
}

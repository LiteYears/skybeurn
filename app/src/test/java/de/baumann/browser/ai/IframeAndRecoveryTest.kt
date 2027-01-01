package de.baumann.browser.ai

import de.baumann.browser.ai.browser.DomObserver
import de.baumann.browser.ai.model.CoordinateCalibration
import de.baumann.browser.ai.model.CoordinateSpace
import de.baumann.browser.ai.model.DetectionMethod
import de.baumann.browser.ai.model.DomElement
import de.baumann.browser.ai.model.DomSnapshot
import de.baumann.browser.ai.model.FailureCause
import de.baumann.browser.ai.model.IframeInfo
import de.baumann.browser.ai.model.NormalizedBox
import de.baumann.browser.ai.model.OcrRegion
import de.baumann.browser.ai.model.ScreenTarget
import de.baumann.browser.ai.model.ScreenTargetResolver
import de.baumann.browser.ai.runtime.RecoveryEngine
import de.baumann.browser.ai.verification.ResultVerifier
import de.baumann.browser.ai.vision.VisualDeltaVerifier
import de.baumann.browser.ai.vision.VisualSignature
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class IframeAndRecoveryTest {

    @Test
    fun calibrationTransformsAndNestedIframeResolution() {
        val calibration = CoordinateCalibration(
            cssViewportWidth = 400f,
            cssViewportHeight = 800f,
            devicePixelRatio = 2.75f,
            visualViewportOffsetX = 0f,
            visualViewportOffsetY = 0f,
            visualViewportScale = 1f,
            webViewWidthPx = 1080,
            webViewHeightPx = 2160
        )
        val (px, py) = calibration.normalizedToWebViewPx(0.5f, 0.25f)
        assertEquals(540f, px, 1f)
        assertEquals(540f, py, 1f)

        val zoomed = calibration.copy(visualViewportOffsetX = 40f, visualViewportOffsetY = 100f, visualViewportScale = 2f)
        val (cssX, cssY) = zoomed.normalizedToCssViewportPx(0.5f, 0.5f)
        assertEquals(140f, cssX, 0.5f)
        assertEquals(300f, cssY, 0.5f)

        val outer = IframeInfo(
            id = "outer",
            depth = 0,
            origin = "https://portal.example",
            accessible = true,
            box = NormalizedBox(0.0f, 0.1f, 1.0f, 0.9f),
            viewportCoverage = 0.8f
        )
        val inner = IframeInfo(
            id = "inner",
            parentId = "outer",
            depth = 1,
            origin = "https://isolated.vendor.example",
            accessible = false,
            inaccessibleReason = "cross-origin",
            box = NormalizedBox(0.1f, 0.2f, 0.9f, 0.8f),
            viewportCoverage = 0.48f
        )
        val (vx, vy) = calibration.iframeLocalToViewport(0.5f, 0.5f, inner)
        assertEquals(0.5f, vx, 0.001f)
        assertEquals(0.5f, vy, 0.001f)

        val deepest = calibration.resolveDeepestIframeAt(0.5f, 0.5f, listOf(outer, inner))
        assertNotNull(deepest)
        assertEquals("inner", deepest?.id)
        assertFalse(deepest!!.accessible)

        val outsideInner = calibration.resolveDeepestIframeAt(0.05f, 0.5f, listOf(outer, inner))
        assertEquals("outer", outsideInner?.id)
    }

    @Test
    fun screenTargetResolverFusesDomA11yAndTagsCrossOriginOcr() {
        val xFrame = IframeInfo(
            id = "f1",
            depth = 0,
            title = "Embedded Player",
            origin = "https://widget.thirdparty.example",
            accessible = false,
            inaccessibleReason = "cross-origin",
            box = NormalizedBox(0.0f, 0.15f, 1.0f, 0.95f),
            viewportCoverage = 0.8f
        )
        val snapshot = DomSnapshot(
            url = "https://app.example/page",
            viewportWidth = 400,
            viewportHeight = 800,
            elements = listOf(
                DomElement(
                    id = 1,
                    tag = "button",
                    role = "button",
                    label = "Menu",
                    text = "Menu",
                    href = "",
                    inputType = "",
                    selector = "button#menu",
                    disabled = false,
                    isSensitive = false,
                    left = 20f,
                    top = 20f,
                    right = 100f,
                    bottom = 60f,
                    normX = 0.15f,
                    normY = 0.05f
                ),
                DomElement(
                    id = 2,
                    tag = "iframe",
                    role = "",
                    label = "Embedded Player",
                    text = "",
                    href = "",
                    inputType = "",
                    selector = "iframe#player",
                    disabled = false,
                    isSensitive = false,
                    left = 0f,
                    top = 120f,
                    right = 400f,
                    bottom = 760f,
                    normX = 0.5f,
                    normY = 0.55f
                )
            ),
            iframes = listOf(xFrame),
            accessibilityTargets = listOf(
                ScreenTarget(
                    targetId = "a11y:0",
                    label = "Option A",
                    tag = "RadioButton",
                    role = "radio",
                    box = NormalizedBox(0.1f, 0.40f, 0.8f, 0.46f),
                    coordinateSpace = CoordinateSpace.VIEWPORT_NORMALIZED,
                    detectionMethod = DetectionMethod.ACCESSIBILITY,
                    confidence = 0.9f
                )
            ),
            ocrRegions = listOf(
                // Overlaps DOM button -> should fuse into HYBRID
                OcrRegion(
                    text = "Menu",
                    normX = 0.15f,
                    normY = 0.05f,
                    left = 0.05f,
                    top = 0.025f,
                    right = 0.25f,
                    bottom = 0.075f,
                    confidence = 0.95f,
                    isActionable = true
                ),
                // Inside cross-origin iframe -> tagged inaccessible with frameId
                OcrRegion(
                    text = "Option B",
                    normX = 0.42f,
                    normY = 0.56f,
                    left = 0.20f,
                    top = 0.54f,
                    right = 0.64f,
                    bottom = 0.58f,
                    confidence = 0.91f,
                    isActionable = true
                )
            )
        )

        val targets = ScreenTargetResolver.buildTargets(snapshot)
        val menu = targets.first { it.elementId == 1 }
        assertEquals(DetectionMethod.HYBRID, menu.detectionMethod)

        val iframeContainer = targets.first { it.elementId == 2 }
        assertTrue(iframeContainer.isContainer)
        assertFalse(iframeContainer.isActionable)
        assertFalse(iframeContainer.iframeAccessible)

        val a11y = targets.first { it.targetId == "a11y:0" }
        assertEquals("f1", a11y.iframeId)
        assertFalse(a11y.iframeAccessible)

        val ocrB = targets.first { it.label == "Option B" }
        assertEquals("f1", ocrB.iframeId)
        assertEquals("https://widget.thirdparty.example", ocrB.iframeOrigin)
        assertFalse(ocrB.iframeAccessible)

        val summary = snapshot.toPromptSummary(maxTextChars = 400, maxElements = 20)
        assertTrue(summary.contains("IFRAMES DETECTED"))
        assertTrue(summary.contains("X-IFRAME:f1"))
        assertTrue(summary.contains("Accessibility-exposed controls"))
    }

    @Test
    fun domObserverParsesIframesCalibrationAndFrameId() {
        val json = """
        {
          "url": "https://host.example/view",
          "title": "Host",
          "viewportWidth": 412,
          "viewportHeight": 915,
          "dpr": 2.625,
          "vvOffsetX": 0,
          "vvOffsetY": 0,
          "vvScale": 1,
          "iframes": [
            {
              "id": "f1",
              "parentId": "",
              "depth": 0,
              "name": "frameA",
              "title": "External Module",
              "src": "https://vendor.example/embed",
              "origin": "https://vendor.example",
              "accessible": false,
              "inaccessibleReason": "cross-origin",
              "left": 0,
              "top": 100,
              "right": 412,
              "bottom": 850,
              "coverage": 0.82,
              "sandboxed": false
            }
          ],
          "elements": [
            {
              "id": 1,
              "tag": "button",
              "label": "Inside Same Origin",
              "frameId": "f0",
              "deep": true,
              "left": 10,
              "top": 20,
              "right": 100,
              "bottom": 60
            }
          ],
          "scrollContainers": [],
          "headings": [],
          "overlays": [],
          "overlayInfos": [],
          "validationErrors": [],
          "offscreenLinks": [],
          "visibleText": "Host"
        }
        """.trimIndent()

        val snap = DomObserver().parseSnapshot(json)
        assertEquals(2.625f, snap.calibration.devicePixelRatio, 0.01f)
        assertEquals(1, snap.iframes.size)
        assertTrue(snap.hasInaccessibleIframe)
        assertEquals("f1", snap.dominantInaccessibleIframe?.id)
        assertEquals("https://vendor.example", snap.dominantInaccessibleIframe?.origin)
        assertEquals("f0", snap.elements.first().frameId)
    }

    @Test
    fun visualDeltaVerifierDetectsLocalRadioChangeOnly() {
        val grid = 24
        val base = IntArray(grid * grid) { 0xFFFFFFFF.toInt() }
        val same = base.copyOf()
        val sameRes = VisualDeltaVerifier.compare(
            VisualSignature(grid, base),
            VisualSignature(grid, same),
            targetX = 0.5f,
            targetY = 0.5f
        )
        assertNotNull(sameRes)
        assertFalse(sameRes!!.significant)
        assertFalse(sameRes.localSignificant)

        // Simulate a small filled radio button near (0.5, 0.5)
        val after = base.copyOf()
        for (y in 11..12) {
            for (x in 11..12) {
                after[y * grid + x] = 0xFF1976D2.toInt()
            }
        }
        val localRes = VisualDeltaVerifier.compare(
            VisualSignature(grid, base),
            VisualSignature(grid, after),
            targetX = 0.5f,
            targetY = 0.5f
        )
        assertNotNull(localRes)
        assertTrue(localRes!!.localSignificant)
        assertTrue(localRes.significant)
    }

    @Test
    fun resultVerifierFlagsIsolatedIframeAndPassesOnLocalVisualDelta() {
        val verifier = ResultVerifier()
        val grid = 24
        val flat = VisualSignature(grid, IntArray(grid * grid) { 0xFFFFFFFF.toInt() })
        val frame = IframeInfo(
            id = "f1",
            origin = "https://isolated.example",
            accessible = false,
            inaccessibleReason = "cross-origin",
            box = NormalizedBox(0f, 0f, 1f, 1f),
            viewportCoverage = 1f
        )
        val before = DomSnapshot(url = "https://host.example", iframes = listOf(frame), visualSignature = flat)
        val afterUnchanged = before.copy(revision = 2)
        val action = AgentAction.Browser(BrowserOperation.CLICK_AT, mapOf("x" to "0.42", "y" to "0.56"))
        val execResult = ActionResult.Success(
            summary = "Dispatched calibrated touch",
            data = mapOf(
                "tapX" to "0.42",
                "tapY" to "0.56",
                "tag" to "iframe",
                "isIframeContainer" to "true",
                "iframeAccessible" to "false",
                "iframeOrigin" to "https://isolated.example"
            )
        )

        val failed = verifier.verify(action, execResult, before, afterUnchanged)
        assertFalse(failed.passed)
        assertFalse(failed.retryable)
        assertEquals(FailureCause.CROSS_ORIGIN_IFRAME, failed.failureCause)

        // Now simulate a local visual highlight at (0.42, 0.56) -> passes with honest 0.72f confidence
        val changedCells = flat.cells.copyOf()
        val tx = (0.42f * grid).toInt()
        val ty = (0.56f * grid).toInt()
        for (y in (ty - 1)..(ty + 1)) {
            for (x in (tx - 1)..(tx + 1)) {
                changedCells[y * grid + x] = 0xFF1565C0.toInt()
            }
        }
        val afterVisual = before.copy(revision = 3, visualSignature = VisualSignature(grid, changedCells))
        val passed = verifier.verify(action, execResult, before, afterVisual)
        assertTrue(passed.passed)
        assertEquals(0.72f, passed.confidence, 0.01f)
        assertTrue(passed.actual.contains("visual change"))
    }

    @Test
    fun recoveryEngineClustersFailedCoordsAndShortCircuitsEmptyIframeExtraction() {
        val recovery = RecoveryEngine()
        val frame = IframeInfo(
            id = "f1",
            title = "Isolated Frame",
            origin = "https://isolated.example",
            accessible = false,
            inaccessibleReason = "cross-origin",
            box = NormalizedBox(0f, 0.1f, 1f, 0.95f),
            viewportCoverage = 0.85f
        )
        val snap = DomSnapshot(
            url = "https://host.example/app",
            iframes = listOf(frame)
        )
        recovery.onStateObserved(snap)

        val firstTap = AgentAction.Browser(BrowserOperation.CLICK_AT, mapOf("x" to "0.42", "y" to "0.56"))
        val execRes = ActionResult.Success(
            summary = "Dispatched calibrated touch",
            data = mapOf(
                "tapX" to "0.42",
                "tapY" to "0.56",
                "tag" to "iframe",
                "isIframeContainer" to "true",
                "iframeAccessible" to "false",
                "iframeOrigin" to "https://isolated.example"
            )
        )
        val verification = ResultVerifier().verify(firstTap, execRes, snap, snap)
        val decision = recovery.evaluateAndRecord(firstTap, "Select option", execRes, snap, snap, verification)

        assertEquals(FailureCause.CROSS_ORIGIN_IFRAME, decision.failureCause)
        assertFalse(decision.shouldRetrySameAction)
        assertTrue(decision.shouldDeduplicate)
        assertNull(decision.autoRecoveryAction)
        assertEquals(1, recovery.failedClusters().size)

        // Near-identical coordinates MUST be blocked as duplicate
        val nearTap = AgentAction.Browser(BrowserOperation.CLICK_AT, mapOf("x" to "0.43", "y" to "0.55"))
        assertTrue(recovery.isDuplicateFailedAction(nearTap, snap))

        // Distant coordinates are still allowed
        val farTap = AgentAction.Browser(BrowserOperation.CLICK_AT, mapOf("x" to "0.80", "y" to "0.20"))
        assertFalse(recovery.isDuplicateFailedAction(farTap, snap))

        val taskState = recovery.buildStructuredTaskState("Select option", snap)
        assertTrue(taskState.currentBlockers.any { it.contains("AVOID COORDS @(0.42,0.56)") })

        // EMPTY_PAGE on cross-origin iframe short-circuits extraction loops
        val extractAction = AgentAction.Browser(BrowserOperation.EXTRACT_PAGE_CONTENT, emptyMap())
        val emptyFail = ActionResult.Failed("EMPTY_PAGE: cross-origin iframe isolated")
        val emptyVer = ResultVerifier().verify(extractAction, emptyFail, snap, snap)
        val emptyDecision = recovery.evaluateAndRecord(extractAction, "Read page", emptyFail, snap, snap, emptyVer)
        assertEquals(FailureCause.CROSS_ORIGIN_IFRAME, emptyDecision.failureCause)
        assertTrue(emptyDecision.guidance.contains("Do NOT call `extract_page_content` again"))
    }
}

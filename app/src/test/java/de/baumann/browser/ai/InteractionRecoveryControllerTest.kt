package de.baumann.browser.ai

import de.baumann.browser.ai.browser.BrowserStateSynchronizer
import de.baumann.browser.ai.browser.DomObserver
import de.baumann.browser.ai.browser.OverlayController
import de.baumann.browser.ai.model.DomElement
import de.baumann.browser.ai.model.DomSnapshot
import de.baumann.browser.ai.model.EscalationStrategy
import de.baumann.browser.ai.model.FailureCause
import de.baumann.browser.ai.model.HeadingNode
import de.baumann.browser.ai.model.InvalidationReason
import de.baumann.browser.ai.model.OcrRegion
import de.baumann.browser.ai.model.OverlayControl
import de.baumann.browser.ai.model.OverlayInfo
import de.baumann.browser.ai.model.OverlayKind
import de.baumann.browser.ai.model.RecoveryState
import de.baumann.browser.ai.model.ScrollContainer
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
 * Automated regression suite for Browser State Synchronization, Overlay Detection & Escalation,
 * Action Verification, Recovery State Machine, Scrolling/Lazy-loading, Stall Monitoring, and
 * the Tom's Guide modal integration scenario.
 */
class InteractionRecoveryControllerTest {

    private val overlayController = OverlayController()
    private val verifier = ResultVerifier()

    // 1. Full-screen newsletter modal
    @Test
    fun fullScreenNewsletterModal_detectedClassifiedAndDismissedSemantically() {
        val snap = DomSnapshot(
            url = "https://www.tomsguide.com/phones/sample-phone-review",
            title = "Sample Phone Review | Tom's Guide",
            revision = 1L,
            viewportWidth = 412,
            viewportHeight = 915,
            overlayInfos = listOf(
                OverlayInfo(
                    id = 1,
                    kind = OverlayKind.NEWSLETTER,
                    containerSelector = "#newsletter-modal",
                    textPreview = "Get the best tech news in your inbox. Subscribe to our newsletter.",
                    zIndex = 9999,
                    position = "fixed",
                    viewportCoverage = 0.88f,
                    blocksCenter = true,
                    dismissControls = listOf(
                        OverlayControl(
                            label = "Close newsletter signup",
                            tag = "button",
                            role = "button",
                            selector = "button[aria-label=\"Close newsletter signup\"]",
                            elementId = 14,
                            matchKind = "semantic",
                            confidence = 0.95f,
                            inCorner = true
                        )
                    )
                )
            )
        )

        val plan = overlayController.planResolution(snap, emptySet(), requestedGoal = "Specifications")
        assertEquals(EscalationStrategy.ACCESSIBLE_ROLE_LOOKUP, plan.strategy)
        assertNotNull(plan.action)
        assertEquals(BrowserOperation.DISMISS_OVERLAY, plan.action!!.operation)
        assertEquals("semantic", plan.action!!.arguments["strategy"])
        assertEquals("14", plan.action!!.arguments["elementId"])
        assertTrue(plan.traceLines.any { it.contains("[OBSERVE]") })
        assertTrue(plan.traceLines.any { it.contains("[INSPECT]") })
        assertTrue(plan.traceLines.any { it.contains("[ACTION]") })

        val after = snap.copy(revision = 2L, overlayInfos = emptyList(), overlays = emptyList())
        val verification = verifier.verify(
            plan.action!!,
            ActionResult.Success("Dismissed overlay", mapOf("strategy" to "semantic", "removed" to "true")),
            snap,
            after
        )
        assertTrue(verification.passed)
        assertTrue(verification.overlayRemoved)
    }

    // 2. Modal with an unlabeled SVG close button
    @Test
    fun modalWithUnlabeledSvgCloseButton_selectsSvgStrategyWithoutGuessingCoords() {
        val snap = DomSnapshot(
            url = "https://example.com/article",
            revision = 1L,
            overlayInfos = listOf(
                OverlayInfo(
                    id = 2,
                    kind = OverlayKind.DIALOG,
                    containerSelector = ".promo-dialog",
                    textPreview = "Limited time offer",
                    zIndex = 5000,
                    position = "fixed",
                    viewportCoverage = 0.65f,
                    blocksCenter = true,
                    dismissControls = listOf(
                        OverlayControl(
                            label = "svg-close-icon",
                            tag = "button",
                            selector = "button",
                            elementId = 22,
                            matchKind = "svg_icon",
                            confidence = 0.72f,
                            isUnlabeledSvg = true,
                            normX = 0.89f,
                            normY = 0.14f,
                            inCorner = true
                        )
                    )
                )
            )
        )

        val plan = overlayController.planResolution(snap, emptySet())
        assertEquals(EscalationStrategy.UNLABELED_SVG_INSPECTION, plan.strategy)
        assertNotNull(plan.action)
        assertEquals(BrowserOperation.DISMISS_OVERLAY, plan.action!!.operation)
        assertEquals("svg", plan.action!!.arguments["strategy"])
        assertEquals("22", plan.action!!.arguments["elementId"])
        assertTrue(plan.traceLines.any { it.contains("SVG") })
    }

    // 3. Cookie banner
    @Test
    fun cookieBanner_prefersRejectOrDismissControlAndVerifiesRemoval() {
        val snap = DomSnapshot(
            url = "https://example.com/news",
            revision = 3L,
            overlayInfos = listOf(
                OverlayInfo(
                    id = 1,
                    kind = OverlayKind.COOKIE_CONSENT,
                    containerSelector = "#onetrust-banner-sdk",
                    textPreview = "We use cookies to improve your experience.",
                    zIndex = 1000,
                    position = "fixed",
                    viewportCoverage = 0.30f,
                    blocksCenter = false,
                    dismissControls = listOf(
                        OverlayControl(
                            label = "Reject all",
                            tag = "button",
                            selector = "#onetrust-reject-all-handler",
                            elementId = 5,
                            matchKind = "semantic",
                            confidence = 0.95f
                        ),
                        OverlayControl(
                            label = "Accept all",
                            tag = "button",
                            selector = "#onetrust-accept-btn-handler",
                            elementId = 4,
                            matchKind = "semantic",
                            confidence = 0.85f
                        )
                    )
                )
            )
        )

        val plan = overlayController.planResolution(snap, emptySet())
        assertEquals(EscalationStrategy.ACCESSIBLE_ROLE_LOOKUP, plan.strategy)
        assertEquals("Reject all", plan.control?.label)

        val after = snap.copy(revision = 4L, overlayInfos = emptyList())
        val v = verifier.verify(
            plan.action!!,
            ActionResult.Success("ok", mapOf("strategy" to "semantic", "removed" to "true")),
            snap,
            after
        )
        assertTrue(v.passed)
        assertTrue(v.overlayRemoved)
    }

    // 4. Stale accessibility tree / stale DOM snapshot invalidation
    @Test
    fun stateSynchronizer_invalidatesStaleSnapshotAfterClickScrollAndNav() {
        var now = 1000L
        val sync = BrowserStateSynchronizer(staleTimeoutMs = 1200L, clock = { now })

        val s1 = sync.commitSnapshot(
            DomSnapshot(url = "https://example.com", title = "Home", scrollY = 0, maxScrollY = 2000),
            tabIndex = 0,
            tabCount = 2
        )
        assertEquals(1L, s1.meta.revision)
        assertTrue(s1.isFresh)
        assertNotNull(sync.getFreshSnapshotOrNull())

        // Invalidate after click
        sync.invalidate(InvalidationReason.CLICK)
        assertTrue(sync.isStale())
        assertNull(sync.getFreshSnapshotOrNull())
        assertTrue(sync.current.snapshot.stale)
        assertEquals("CLICK", sync.current.snapshot.invalidationReason)

        // Commit fresh revision
        now += 100L
        val s2 = sync.commitSnapshot(
            DomSnapshot(url = "https://example.com", title = "Home", scrollY = 450, maxScrollY = 2000),
            tabIndex = 0,
            tabCount = 2
        )
        assertEquals(2L, s2.meta.revision)
        assertFalse(sync.isStale())

        // Timeout staleness
        now += 1500L
        assertTrue(sync.isStale())
        assertNull(sync.getFreshSnapshotOrNull())
    }

    // 5. Modal disappearing without DOM snapshot refresh
    @Test
    fun modalDisappearingOnRefresh_clearsBlockerAndTestedStrategies() {
        val engine = RecoveryEngine(overlayController)
        val modal = OverlayInfo(
            id = 1,
            kind = OverlayKind.NEWSLETTER,
            containerSelector = "#nl",
            textPreview = "Subscribe now",
            viewportCoverage = 0.8f,
            blocksCenter = true
        )
        val withModal = DomSnapshot(url = "https://example.com", revision = 1L, overlayInfos = listOf(modal))
        engine.onStateObserved(withModal)
        engine.recordStrategyAttempt(withModal, EscalationStrategy.ACCESSIBLE_ROLE_LOOKUP)
        assertTrue(EscalationStrategy.ACCESSIBLE_ROLE_LOOKUP in engine.testedStrategiesFor(withModal))

        val modalGone = DomSnapshot(url = "https://example.com", revision = 2L, overlayInfos = emptyList())
        engine.onStateObserved(modalGone)
        assertTrue(engine.testedStrategiesFor(modalGone).isEmpty())
        assertTrue(engine.recentTraces().any { it.contains("Overlay removed") })
        assertTrue(engine.recentTraces().any { it.contains("Browser snapshot refreshed") })
    }

    // 6. Nested scroll containers
    @Test
    fun nestedScrollContainer_verifiedIndependentlyOfWindowScroll() {
        val before = DomSnapshot(
            url = "https://example.com/app",
            scrollY = 0,
            maxScrollY = 0,
            scrollContainers = listOf(
                ScrollContainer(id = 3, label = "specs-panel", axis = "y", scrollTop = 0, maxScrollTop = 900, scrollLeft = 0, maxScrollLeft = 0, isDialog = false)
            )
        )
        val after = before.copy(
            scrollContainers = listOf(
                ScrollContainer(id = 3, label = "specs-panel", axis = "y", scrollTop = 420, maxScrollTop = 900, scrollLeft = 0, maxScrollLeft = 0, isDialog = false)
            )
        )
        val action = AgentAction.Browser(BrowserOperation.SCROLL, mapOf("direction" to "down", "containerId" to "3"))
        val res = ActionResult.Success(
            "Scrolled down [specs-panel] (y: 0 -> 420 / 900)",
            mapOf("axis" to "y", "beforePos" to "0", "afterPos" to "420", "maxPos" to "900", "container" to "specs-panel")
        )
        val v = verifier.verify(action, res, before, after)
        assertTrue(v.passed)
        assertTrue(v.stateChanged)
        assertTrue(v.actual.contains("0 -> 420"))
    }

    // 7. Lazy-loaded article sections
    @Test
    fun lazyLoadedSectionAndHeadingScroll_detectsHeightGrowthAndVisibility() {
        val before = DomSnapshot(
            url = "https://example.com/review",
            scrollY = 0,
            maxScrollY = 1200,
            docHeight = 2000,
            headingNodes = listOf(
                HeadingNode(level = 1, text = "Phone Review", top = 120f, inViewport = true),
                HeadingNode(level = 2, text = "Specifications", top = 1850f, inViewport = false)
            )
        )
        val after = before.copy(
            scrollY = 1650,
            maxScrollY = 2600,
            docHeight = 3400,
            headingNodes = listOf(
                HeadingNode(level = 1, text = "Phone Review", top = 120f, inViewport = false),
                HeadingNode(level = 2, text = "Specifications", top = 1850f, inViewport = true)
            )
        )
        val action = AgentAction.Browser(BrowserOperation.SCROLL, mapOf("direction" to "down", "heading" to "Specifications"))
        val res = ActionResult.Success(
            "Scrolled to 'Specifications' (visible)",
            mapOf(
                "scrolledToTarget" to "true",
                "targetVisible" to "true",
                "beforePos" to "0",
                "afterPos" to "1650",
                "maxPos" to "2600",
                "contentExpanded" to "true"
            )
        )
        val v = verifier.verify(action, res, before, after)
        assertTrue(v.passed)
        assertTrue(v.contentExpanded)
        assertTrue(v.targetVisible)
        assertTrue(v.actual.contains("lazy-loaded"))
        assertTrue(v.actual.contains("target visible"))
    }

    // 8. Failed click followed by deduplication and successful alternative interaction
    @Test
    fun failedClickOnOverlay_notRetriedBlindly_andEscalatesThroughLadder() {
        val engine = RecoveryEngine(overlayController)
        val overlay = OverlayInfo(
            id = 1,
            kind = OverlayKind.PROMOTIONAL,
            containerSelector = "#promo",
            textPreview = "Special deal",
            viewportCoverage = 0.7f,
            blocksCenter = true,
            dismissControls = listOf(
                OverlayControl(label = "Close", tag = "button", elementId = 9, matchKind = "semantic", confidence = 0.9f),
                OverlayControl(label = "btn-close", tag = "div", selector = ".btn-close", elementId = 10, matchKind = "attribute", confidence = 0.8f),
                OverlayControl(label = "svg-close", tag = "button", elementId = 11, matchKind = "svg_icon", confidence = 0.72f, isUnlabeledSvg = true, inCorner = true)
            )
        )
        val snap = DomSnapshot(
            url = "https://example.com/deal",
            revision = 1L,
            overlayInfos = listOf(overlay),
            ocrRegions = listOf(OcrRegion(text = "Close", normX = 0.9f, normY = 0.1f))
        )
        engine.onStateObserved(snap)

        // Failed Escape must NOT pass verification when overlay remains
        val escAction = AgentAction.Browser(BrowserOperation.PRESS_KEY, mapOf("key" to "Escape"))
        val escVerify = verifier.verify(escAction, ActionResult.Success("Pressed Escape"), snap, snap)
        assertFalse(escVerify.passed)
        assertEquals(FailureCause.OVERLAY_NOT_DISMISSED, escVerify.failureCause)
        assertFalse(escVerify.retryable)

        val dEsc = engine.evaluateAndRecord(escAction, "Read specs", ActionResult.Success("Pressed Escape"), snap, snap, escVerify)
        assertTrue(engine.isDuplicateFailedAction(escAction, snap))
        assertEquals(RecoveryState.ESCALATING_STRATEGY, dEsc.nextState)
        assertEquals(EscalationStrategy.ACCESSIBLE_ROLE_LOOKUP, dEsc.recommendedStrategy)

        // Failed click with no DOM change must NOT pass verification
        val clickAction = AgentAction.Browser(BrowserOperation.CLICK_ELEMENT, mapOf("elementId" to "9"))
        val clickRes = ActionResult.Success("Clicked 'Close' (covered by 'backdrop')", mapOf("coveredBy" to "backdrop"))
        val clickVerify = verifier.verify(clickAction, clickRes, snap, snap)
        assertFalse(clickVerify.passed)
        assertEquals(FailureCause.OVERLAY_BLOCKING, clickVerify.failureCause)

        val d1 = engine.evaluateAndRecord(clickAction, "Read specs", clickRes, snap, snap, clickVerify)
        assertEquals(EscalationStrategy.DOM_OVERLAY_INSPECTION, d1.recommendedStrategy)
        assertTrue(engine.isDuplicateFailedAction(clickAction, snap))

        // Exhaust DOM -> escalates to SVG
        val d2 = engine.evaluateAndRecord(d1.autoRecoveryAction!!, "Read specs", clickRes, snap, snap, clickVerify)
        assertEquals(EscalationStrategy.UNLABELED_SVG_INSPECTION, d2.recommendedStrategy)

        // Exhaust SVG -> escalates to Visual OCR targeting
        val d3 = engine.evaluateAndRecord(d2.autoRecoveryAction!!, "Read specs", clickRes, snap, snap, clickVerify)
        assertEquals(EscalationStrategy.VISUAL_TARGETING, d3.recommendedStrategy)

        // Exhaust Visual -> Escape was already tested, so jumps straight to DIRECT_DOM_EXTRACTION!
        val d4 = engine.evaluateAndRecord(d3.autoRecoveryAction!!, "Read specs", clickRes, snap, snap, clickVerify)
        assertEquals(EscalationStrategy.DIRECT_DOM_EXTRACTION, d4.recommendedStrategy)
        assertEquals(BrowserOperation.EXTRACT_PAGE_CONTENT, d4.autoRecoveryAction?.operation)

        // Exhaust Extraction -> ALTERNATIVE_SOURCE and pauses cleanly as BLOCKED
        val d5 = engine.evaluateAndRecord(d4.autoRecoveryAction!!, "Read specs", ActionResult.Failed("empty"), snap, snap, VerificationResult(false, "extract", "empty", 0.8f))
        assertEquals(EscalationStrategy.ALTERNATIVE_SOURCE, d5.recommendedStrategy)
        assertTrue(d5.shouldPauseAsBlocked)
        assertEquals(RecoveryState.BLOCKED, engine.state)
    }

    // 9. Repeated reasoning without tool invocation
    @Test
    fun stallMonitor_autoRecoversOnOverlayAndPausesCleanlyWithoutInfiniteLoop() {
        val engine = RecoveryEngine(overlayController, maxConsecutiveNoToolResponses = 2)
        val snapWithModal = DomSnapshot(
            url = "https://www.tomsguide.com/test",
            revision = 1L,
            overlayInfos = listOf(
                OverlayInfo(
                    id = 1,
                    kind = OverlayKind.NEWSLETTER,
                    containerSelector = "#nl-modal",
                    textPreview = "Sign up for Tom's Guide",
                    viewportCoverage = 0.85f,
                    blocksCenter = true,
                    dismissControls = listOf(
                        OverlayControl(label = "Close", tag = "button", elementId = 3, matchKind = "semantic", confidence = 0.95f)
                    )
                )
            )
        )

        // Stall #1 with blocking overlay -> deterministically triggers DISMISS_OVERLAY
        val s1 = engine.onNoToolResponse("I see a newsletter modal, maybe I should close it.", snapWithModal, "Find specs")
        assertTrue(s1.stalled)
        assertNotNull(s1.autoAction)
        assertEquals(BrowserOperation.DISMISS_OVERLAY, s1.autoAction!!.operation)
        assertFalse(s1.shouldPauseAsBlocked)

        // Stall #2 on clean page -> escalates with forced tool choice
        val cleanSnap = DomSnapshot(url = "https://www.tomsguide.com/test", revision = 2L)
        val s2 = engine.onNoToolResponse("Now let me think about specifications.", cleanSnap, "Find specs")
        assertTrue(s2.stalled)
        assertTrue(s2.forceToolChoice)
        assertFalse(s2.shouldPauseAsBlocked)

        // Stall #3 repeated identical reasoning -> pauses cleanly as genuine blocker (no infinite loop!)
        val s3 = engine.onNoToolResponse("Now let me think about specifications.", cleanSnap, "Find specs")
        assertTrue(s3.stalled)
        assertTrue(s3.shouldPauseAsBlocked)
        assertTrue(s3.blockerMessage.isNotBlank())
        assertEquals(RecoveryState.BLOCKED, engine.state)
    }

    // 10. Tom's Guide modal reproducible integration test
    @Test
    fun tomsGuideModalScenario_endToEndObserveInspectActionVerifyExtract() {
        val sync = BrowserStateSynchronizer()
        val engine = RecoveryEngine(overlayController)
        val observer = DomObserver()
        val goal = "Extract Specifications from the Tom's Guide review"

        // Simulated JSON emitted by DomObserver.OBSERVE_SCRIPT on Tom's Guide with both
        // a cookie banner and a full-screen newsletter overlay (unlabeled SVG close button)
        val initialJson = """
            {
              "url": "https://www.tomsguide.com/computing/laptops/sample-laptop-review",
              "title": "Sample Laptop Review | Tom's Guide",
              "readyState": "complete",
              "scrollX": 0,
              "scrollY": 0,
              "maxScrollX": 0,
              "maxScrollY": 3200,
              "docWidth": 412,
              "docHeight": 4115,
              "viewportWidth": 412,
              "viewportHeight": 915,
              "text": "Get the best tech news in your inbox. Sign up to our newsletter.",
              "headings": ["H1: Sample Laptop Review", "H2: Design", "H2: Specifications"],
              "headingNodes": [
                {"level": 1, "text": "Sample Laptop Review", "selector": "h1", "top": 120, "inViewport": true},
                {"level": 2, "text": "Design", "selector": "h2", "top": 980, "inViewport": false},
                {"level": 2, "text": "Specifications", "selector": "h2", "top": 2400, "inViewport": false}
              ],
              "overlays": ["Sign up for newsletter", "Cookie consent"],
              "overlayInfos": [
                {
                  "id": 1,
                  "kind": "COOKIE_CONSENT",
                  "containerSelector": "#sp_message_container",
                  "textPreview": "We value your privacy. Cookie consent.",
                  "zIndex": 2000,
                  "position": "fixed",
                  "viewportCoverage": 0.28,
                  "blocksCenter": false,
                  "isBackdrop": false,
                  "dismissControls": [
                    {"label": "Reject", "tag": "button", "selector": ".reject-btn", "elementId": 8, "matchKind": "semantic", "confidence": 0.95}
                  ]
                },
                {
                  "id": 2,
                  "kind": "NEWSLETTER",
                  "containerSelector": ".newsletter-modal",
                  "textPreview": "Get the best tech news in your inbox.",
                  "zIndex": 9999,
                  "position": "fixed",
                  "viewportCoverage": 0.92,
                  "blocksCenter": true,
                  "isBackdrop": false,
                  "dismissControls": [
                    {"label": "svg-close-icon", "tag": "button", "selector": "button", "elementId": 12, "matchKind": "svg_icon", "confidence": 0.72, "isUnlabeledSvg": true, "normX": 0.88, "normY": 0.12, "inCorner": true}
                  ]
                }
              ],
              "elements": [
                {"id": 12, "tag": "button", "label": "icon-button", "text": "", "left": 345, "top": 92, "right": 382, "bottom": 128}
              ],
              "offscreenLinks": [],
              "scrollContainers": [],
              "validationErrors": []
            }
        """.trimIndent()

        // [OBSERVE]
        val parsedInitial = observer.parseSnapshot(initialJson)
        val synced1 = sync.commitSnapshot(parsedInitial)
        engine.onStateObserved(synced1.snapshot)
        assertEquals(2, synced1.snapshot.overlayInfos.size)
        assertEquals(3, synced1.snapshot.headingNodes.size)
        assertEquals(4115, synced1.snapshot.docHeight)

        // Prioritizes blocking NEWSLETTER modal with SVG close button over smaller cookie banner
        val step1Plan = overlayController.planResolution(synced1.snapshot, engine.testedStrategiesFor(synced1.snapshot), requestedGoal = goal)
        assertEquals(OverlayKind.NEWSLETTER, step1Plan.overlay?.kind)
        assertEquals(EscalationStrategy.UNLABELED_SVG_INSPECTION, step1Plan.strategy)
        assertEquals("12", step1Plan.action?.arguments?.get("elementId"))

        // [ACTION] + invalidate + [STATE] refresh (newsletter gone, cookie banner remains)
        sync.invalidate(InvalidationReason.MODAL_TRANSITION)
        assertTrue(sync.isStale())
        val afterNewsletter = parsedInitial.copy(
            overlayInfos = listOf(parsedInitial.overlayInfos.first()),
            overlays = listOf("Cookie consent")
        )
        val synced2 = sync.commitSnapshot(afterNewsletter)
        val v1 = verifier.verify(
            step1Plan.action!!,
            ActionResult.Success("Dismissed newsletter modal", mapOf("strategy" to "svg", "removed" to "true")),
            synced1.snapshot,
            synced2.snapshot
        )
        assertTrue(v1.passed)
        assertTrue(v1.overlayRemoved)
        engine.evaluateAndRecord(step1Plan.action!!, goal, ActionResult.Success("ok"), synced1.snapshot, synced2.snapshot, v1)

        // Dismiss remaining cookie banner semantically
        val step2Plan = overlayController.planResolution(synced2.snapshot, engine.testedStrategiesFor(synced2.snapshot), requestedGoal = goal)
        assertEquals(OverlayKind.COOKIE_CONSENT, step2Plan.overlay?.kind)
        assertEquals(EscalationStrategy.ACCESSIBLE_ROLE_LOOKUP, step2Plan.strategy)

        val cleanAfterCookies = afterNewsletter.copy(overlayInfos = emptyList(), overlays = emptyList())
        sync.invalidate(InvalidationReason.MODAL_TRANSITION)
        val synced3 = sync.commitSnapshot(cleanAfterCookies)
        val v2 = verifier.verify(
            step2Plan.action!!,
            ActionResult.Success("Dismissed cookie banner", mapOf("strategy" to "semantic", "removed" to "true")),
            synced2.snapshot,
            synced3.snapshot
        )
        assertTrue(v2.passed)
        assertTrue(v2.overlayRemoved)
        engine.evaluateAndRecord(step2Plan.action!!, goal, ActionResult.Success("ok"), synced2.snapshot, synced3.snapshot, v2)

        // [SCROLL] to Specifications heading & [VERIFY] visibility
        val scrollAction = AgentAction.Browser(BrowserOperation.SCROLL, mapOf("direction" to "down", "heading" to "Specifications"))
        val afterScroll = cleanAfterCookies.copy(
            scrollY = 2300,
            headingNodes = cleanAfterCookies.headingNodes.map {
                it.copy(inViewport = it.text == "Specifications")
            }
        )
        sync.invalidate(InvalidationReason.SCROLL)
        val synced4 = sync.commitSnapshot(afterScroll)
        val v3 = verifier.verify(
            scrollAction,
            ActionResult.Success("Scrolled to Specifications (visible)", mapOf("scrolledToTarget" to "true", "targetVisible" to "true", "beforePos" to "0", "afterPos" to "2300", "maxPos" to "3200")),
            synced3.snapshot,
            synced4.snapshot
        )
        assertTrue(v3.passed)
        assertTrue(v3.targetVisible)
        engine.evaluateAndRecord(scrollAction, goal, ActionResult.Success("ok"), synced3.snapshot, synced4.snapshot, v3)

        // [EXTRACT] Specifications collected
        val extractAction = AgentAction.Browser(BrowserOperation.EXTRACT_CONTENT, mapOf("query" to "Specifications"))
        val extractRes = ActionResult.Success("Extracted 180 chars", mapOf("charCount" to "180", "excerpt" to "CPU: Snapdragon X Elite; RAM: 16GB; Display: 14-inch OLED"))
        val v4 = verifier.verify(extractAction, extractRes, synced4.snapshot, synced4.snapshot)
        assertTrue(v4.passed)
        engine.evaluateAndRecord(extractAction, goal, extractRes, synced4.snapshot, synced4.snapshot, v4)

        val structured = engine.buildStructuredTaskState(goal, synced4.snapshot)
        assertEquals(RecoveryState.NORMAL, structured.recoveryState)
        assertTrue(structured.currentBlockers.isEmpty())
        assertEquals(4, structured.completedActions.size)
        assertTrue(structured.failedActions.isEmpty())
        assertTrue(synced4.snapshot.toPromptSummary().contains("Specifications*"))
    }
}

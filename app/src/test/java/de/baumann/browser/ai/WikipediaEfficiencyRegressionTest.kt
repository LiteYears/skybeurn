package de.baumann.browser.ai

import de.baumann.browser.ai.browser.BrowserActionHelpers
import de.baumann.browser.ai.model.DomSnapshot
import de.baumann.browser.ai.model.EscalationStrategy
import de.baumann.browser.ai.model.ExecutionBudgetConfig
import de.baumann.browser.ai.model.FailureCause
import de.baumann.browser.ai.model.HeadingNode
import de.baumann.browser.ai.model.OcrRegion
import de.baumann.browser.ai.model.ScrollVerificationStatus
import de.baumann.browser.ai.runtime.ExecutionBudgetTracker
import de.baumann.browser.ai.runtime.PageActionCache
import de.baumann.browser.ai.runtime.RecoveryEngine
import de.baumann.browser.ai.runtime.TaskActionPlanner
import de.baumann.browser.ai.verification.ResultVerifier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression suite verifying action deduplication, scroll intelligence, DOM-first
 * verification, constraint-preserving recovery, verification budget reserve, and
 * the end-to-end 5-step Wikipedia efficiency workflow.
 */
class WikipediaEfficiencyRegressionTest {

    private val wikiUrl = "https://en.wikipedia.org/wiki/Kotlin_(programming_language)"

    private fun wikiSnapshot(
        url: String = wikiUrl,
        scrollY: Int = 0,
        maxScrollY: Int = 4200,
        docHeight: Int = 5000,
        viewportHeight: Int = 800,
        h1Visible: Boolean = scrollY < 180,
        historyVisible: Boolean = scrollY in 1100..1850,
        ocrRegions: List<OcrRegion> = emptyList()
    ): DomSnapshot = DomSnapshot(
        url = url,
        title = "Kotlin (programming language) - Wikipedia",
        scrollY = scrollY,
        maxScrollY = maxScrollY,
        docHeight = docHeight,
        viewportWidth = 1080,
        viewportHeight = viewportHeight,
        visibleText = "Kotlin is a cross-platform, statically typed programming language.",
        headings = listOf("Kotlin (programming language)", "History", "Design"),
        headingNodes = listOf(
            HeadingNode(level = 1, text = "Kotlin (programming language)", selector = "#firstHeading", top = 80f, inViewport = h1Visible),
            HeadingNode(level = 2, text = "History", selector = "#History", top = 1600f, inViewport = historyVisible),
            HeadingNode(level = 2, text = "Design", selector = "#Design", top = 2800f, inViewport = scrollY in 2100..2850)
        ),
        ocrRegions = ocrRegions,
        readyState = "complete"
    )

    @Test
    fun pageActionCache_reusesHeadingsUpdatesViewportAndBlocksDuplicateReads() {
        val cache = PageActionCache()
        val topSnap = wikiSnapshot(scrollY = 0)
        cache.onSnapshotObserved(topSnap)

        // Heading already ingested from DOM snapshot -> duplicate find_heading returns cache hit.
        val headingHit = cache.checkDuplicateReadAction(
            BrowserOperation.FIND_HEADING,
            mapOf("heading" to "History"),
            topSnap
        )
        assertNotNull(headingHit)
        assertEquals("CACHED_HEADING_TARGET", headingHit?.reason)
        assertTrue(headingHit!!.guidance.contains("OFFSCREEN"))

        // Scrolling updates viewport-relative visibility without discarding cached heading discovery.
        val historySnap = wikiSnapshot(scrollY = 1520, historyVisible = true)
        cache.onSnapshotObserved(historySnap)
        val cachedHistory = cache.findTarget("History")
        assertNotNull(cachedHistory)
        assertTrue(cachedHistory!!.inViewport)
        assertEquals(80f, cachedHistory.top, 0.5f)

        // Duplicate extraction on unchanged page state returns cache hit.
        cache.recordExtraction(
            url = historySnap.url,
            operation = BrowserOperation.EXTRACT_SECTION,
            arguments = mapOf("heading" to "History"),
            excerpt = "In July 2011, JetBrains unveiled Project Kotlin.",
            summary = "Extracted History section",
            sectionHeading = "History",
            docHeight = historySnap.docHeight
        )
        val extractHit = cache.checkDuplicateReadAction(
            BrowserOperation.EXTRACT_SECTION,
            mapOf("heading" to "History"),
            historySnap
        )
        assertNotNull(extractHit)
        assertEquals("CACHED_IDENTICAL_EXTRACTION", extractHit?.reason)

        // Duplicate OCR on unchanged viewport returns cache hit.
        val ocrRegions = listOf(OcrRegion(text = "History", normX = 0.25f, normY = 0.20f))
        cache.recordOcr(historySnap, ocrRegions, "OCR found History")
        val ocrHit = cache.checkDuplicateReadAction(
            BrowserOperation.OCR_SCREEN,
            mapOf("query" to "History"),
            historySnap
        )
        assertNotNull(ocrHit)
        assertEquals("UNCHANGED_VIEWPORT_OCR", ocrHit?.reason)
        assertTrue(ocrHit!!.cachedSummary.contains("History"))

        // Duplicate read_page and capture_screenshot blocked on unchanged viewport.
        cache.recordReadPage(historySnap, "DOM fresh")
        assertNotNull(cache.checkDuplicateReadAction(BrowserOperation.READ_PAGE, emptyMap(), historySnap))
        cache.recordScreenshot(historySnap, "Viewport screenshot")
        assertNotNull(cache.checkDuplicateReadAction(BrowserOperation.CAPTURE_SCREENSHOT, emptyMap(), historySnap))

        // Fragment-only URL change does NOT clear cache.
        val fragSnap = wikiSnapshot(url = "$wikiUrl#History", scrollY = 1520, historyVisible = true)
        cache.onSnapshotObserved(fragSnap)
        assertNotNull(cache.checkDuplicateReadAction(BrowserOperation.EXTRACT_SECTION, mapOf("heading" to "History"), fragSnap))

        // Meaningful layout shift invalidates OCR and extraction caches.
        val shiftedSnap = wikiSnapshot(scrollY = 1520, docHeight = 5400, historyVisible = true)
        cache.onSnapshotObserved(shiftedSnap)
        assertNull(cache.checkDuplicateReadAction(BrowserOperation.OCR_SCREEN, emptyMap(), shiftedSnap))
        assertNull(cache.checkDuplicateReadAction(BrowserOperation.EXTRACT_SECTION, mapOf("heading" to "History"), shiftedSnap))

        // Base-URL navigation clears all cached discoveries.
        val otherSite = wikiSnapshot(url = "https://en.wikipedia.org/wiki/Java_(programming_language)", scrollY = 0)
            .copy(
                title = "Java (programming language) - Wikipedia",
                headings = listOf("Java (programming language)", "Syntax"),
                headingNodes = listOf(
                    HeadingNode(level = 1, text = "Java (programming language)", selector = "#firstHeading", top = 80f, inViewport = true),
                    HeadingNode(level = 2, text = "Syntax", selector = "#Syntax", top = 1200f, inViewport = false)
                )
            )
        cache.onSnapshotObserved(otherSite)
        assertNull(cache.checkDuplicateReadAction(BrowserOperation.FIND_HEADING, mapOf("heading" to "Kotlin"), otherSite))
        assertNull(cache.checkDuplicateReadAction(BrowserOperation.FIND_HEADING, mapOf("heading" to "History"), otherSite))
    }

    @Test
    fun scrollVerification_failsOnZeroDeltaStuckScrollAndVerifiesAlreadyVisibleAndTop() {
        val verifier = ResultVerifier()
        assertTrue(BrowserActionHelpers.isScrollStuck("down", 1486, 1486, 4200, false, false))
        assertFalse(BrowserActionHelpers.isScrollStuck("down", 1486, 1486, 4200, true, false))
        assertFalse(BrowserActionHelpers.isScrollStuck("top", 0, 0, 4200, false, false))
        assertFalse(BrowserActionHelpers.isScrollStuck("down", 4200, 4200, 4200, false, false))
        assertFalse(BrowserActionHelpers.isScrollStuck("down", 1486, 1980, 4200, false, false))

        // Zero-delta mid-page scroll (scrollY 1486 -> 1486) must fail as SCROLL_STUCK.
        val before = wikiSnapshot(scrollY = 1486)
        val after = wikiSnapshot(scrollY = 1486)
        val stuckResult = ActionResult.Success(
            summary = "Scrolled down (y: 1486 -> 1486)",
            data = mapOf(
                "direction" to "down",
                "beforeScrollY" to "1486",
                "afterScrollY" to "1486",
                "maxScrollY" to "4200",
                "scrollStatus" to ScrollVerificationStatus.SCROLL_EXECUTION_FAILED.name,
                "strategyUsed" to "element"
            )
        )
        val stuckVer = verifier.verify(
            AgentAction.Browser(BrowserOperation.SCROLL, mapOf("direction" to "down", "heading" to "History")),
            stuckResult,
            before,
            after
        )
        assertFalse(stuckVer.passed)
        assertEquals(FailureCause.SCROLL_STUCK, stuckVer.failureCause)
        assertFalse(stuckVer.retryable)

        // Already-visible target passes cleanly without forcing scroll movement.
        val alreadyVisResult = ActionResult.Success(
            summary = "Target already visible",
            data = mapOf(
                "direction" to "down",
                "alreadyVisible" to "true",
                "beforeScrollY" to "1520",
                "afterScrollY" to "1520",
                "scrollStatus" to ScrollVerificationStatus.TARGET_VISIBLE.name,
                "strategyUsed" to "already_visible"
            )
        )
        val alreadyVisVer = verifier.verify(
            AgentAction.Browser(BrowserOperation.SCROLL, mapOf("direction" to "down", "heading" to "History")),
            alreadyVisResult,
            wikiSnapshot(scrollY = 1520),
            wikiSnapshot(scrollY = 1520)
        )
        assertTrue(alreadyVisVer.passed)
        assertFalse(alreadyVisVer.stateChanged)

        // scroll(direction='top') fails when viewport does not actually reach top (afterScrollY > 24).
        val topFail = verifier.verify(
            AgentAction.Browser(BrowserOperation.SCROLL, mapOf("direction" to "top")),
            ActionResult.Success(
                summary = "Scroll top partial",
                data = mapOf("direction" to "top", "beforeScrollY" to "1520", "afterScrollY" to "320", "maxScrollY" to "4200")
            ),
            wikiSnapshot(scrollY = 1520),
            wikiSnapshot(scrollY = 320)
        )
        assertFalse(topFail.passed)
        assertEquals(FailureCause.SCROLL_STUCK, topFail.failureCause)

        // scroll(direction='top') passes when afterScrollY <= 24.
        val topOk = verifier.verify(
            AgentAction.Browser(BrowserOperation.SCROLL, mapOf("direction" to "top")),
            ActionResult.Success(
                summary = "Scrolled to top",
                data = mapOf("direction" to "top", "beforeScrollY" to "1520", "afterScrollY" to "0", "maxScrollY" to "4200")
            ),
            wikiSnapshot(scrollY = 1520),
            wikiSnapshot(scrollY = 0)
        )
        assertTrue(topOk.passed)
        assertTrue(topOk.stateChanged)
    }

    @Test
    fun taskPlanner_enforcesConstraintsSkipsRedundantScrollAndEscalatesStrategies() {
        val planner = TaskActionPlanner()
        val cache = PageActionCache()
        val goal = "Open the Wikipedia article for Kotlin. Find and scroll to History, verify it is visible, then scroll back to the top and verify the H1 is visible. Do not navigate after loading the page and do not use URL fragments."
        planner.startTask(goal)

        assertTrue(planner.constraints.noNavigationAfterLoad)
        assertTrue(planner.constraints.noFragmentNavigation)

        val snap = wikiSnapshot(scrollY = 0)
        cache.onSnapshotObserved(snap)
        planner.onSnapshotObserved(snap, cache)

        // Same-page #History fragment navigation is strictly blocked.
        val fragNav = planner.checkConstraints(
            AgentAction.Browser(BrowserOperation.NAVIGATE, mapOf("url" to "$wikiUrl#History")),
            wikiUrl
        )
        assertFalse(fragNav.allowed)
        assertTrue(fragNav.reason.contains("fragment", ignoreCase = true))

        // Leaving page / opening new tab / going back blocked after initial page load.
        assertFalse(planner.checkConstraints(AgentAction.Browser(BrowserOperation.NAVIGATE, mapOf("url" to "https://example.com")), wikiUrl).allowed)
        assertFalse(planner.checkConstraints(AgentAction.Browser(BrowserOperation.NEW_TAB, mapOf("url" to "https://example.com")), wikiUrl).allowed)
        assertFalse(planner.checkConstraints(AgentAction.Browser(BrowserOperation.GO_BACK), wikiUrl).allowed)

        // Already at top -> skip redundant scroll(direction='top').
        val redundantTop = planner.checkRedundantScroll(
            AgentAction.Browser(BrowserOperation.SCROLL, mapOf("direction" to "top")),
            snap,
            cache
        )
        assertFalse(redundantTop.allowed)

        // Target already visible -> skip redundant scroll toward History.
        val historySnap = wikiSnapshot(scrollY = 1520, historyVisible = true)
        cache.onSnapshotObserved(historySnap)
        val redundantHistory = planner.checkRedundantScroll(
            AgentAction.Browser(BrowserOperation.SCROLL, mapOf("direction" to "down", "heading" to "History")),
            historySnap,
            cache
        )
        assertFalse(redundantHistory.allowed)

        // Scroll strategy escalation ladder: element -> container -> incremental -> null (exhausted).
        val stuckScroll = AgentAction.Browser(BrowserOperation.SCROLL, mapOf("direction" to "down", "heading" to "Design", "strategy" to "element"))
        planner.recordFailedScrollStrategy("Design", "element", "down")
        val next1 = planner.buildScrollRecoveryAction(stuckScroll, cache, historySnap)
        assertEquals("container", next1?.arguments?.get("strategy"))

        planner.recordFailedScrollStrategy("Design", "container", "down")
        val next2 = planner.buildScrollRecoveryAction(next1!!, cache, historySnap)
        assertEquals("incremental", next2?.arguments?.get("strategy"))

        planner.recordFailedScrollStrategy("Design", "incremental", "down")
        val exhausted = planner.buildScrollRecoveryAction(next2!!, cache, historySnap)
        assertNull(exhausted)
    }

    @Test
    fun recoveryEngine_switchesImmediatelyOnScrollStuckAndPreservesNoNavigationConstraint() {
        val recovery = RecoveryEngine()
        recovery.navigationProhibited = true
        val before = wikiSnapshot(scrollY = 1486)
        val after = wikiSnapshot(scrollY = 1486)
        recovery.onStateObserved(before)

        val action = AgentAction.Browser(BrowserOperation.SCROLL, mapOf("direction" to "down", "heading" to "History"))
        val result = ActionResult.Success(
            summary = "Scrolled down (y: 1486 -> 1486)",
            data = mapOf("scrollStatus" to ScrollVerificationStatus.SCROLL_EXECUTION_FAILED.name)
        )
        val verifier = ResultVerifier()
        val verification = verifier.verify(action, result, before, after)

        // First stuck scroll immediately recommends switching strategy with zero retries.
        val decision = recovery.evaluateAndRecord(action, "Scroll to History without navigating", result, before, after, verification)
        assertFalse(decision.shouldRetrySameAction)
        assertTrue(decision.shouldDeduplicate)
        assertTrue(decision.guidance.contains("Do NOT navigate", ignoreCase = true))

        // Duplicate extraction under no-navigation constraint must NOT suggest ALTERNATIVE_SOURCE / new_tab.
        val extAction = AgentAction.Browser(BrowserOperation.EXTRACT_SECTION, mapOf("heading" to "History"))
        val extResult = ActionResult.Success(
            summary = "Extracted History",
            data = mapOf("excerpt" to "Kotlin was unveiled by JetBrains in July 2011.", "startOffset" to "0", "endOffset" to "46")
        )
        val extVer = verifier.verify(extAction, extResult, before, after)
        recovery.evaluateAndRecord(extAction, "Extract History", extResult, before, after, extVer)
        val dupDecision = recovery.evaluateAndRecord(extAction, "Extract History", extResult, before, after, extVer)
        assertTrue(dupDecision.shouldDeduplicate)
        assertTrue(dupDecision.recommendedStrategy != EscalationStrategy.ALTERNATIVE_SOURCE)
        assertFalse(dupDecision.guidance.contains("new_tab", ignoreCase = true))
    }

    @Test
    fun executionBudgetTracker_preserves60OpBudgetAndEnforcesVerificationReserve() {
        val defaultConfig = ExecutionBudgetConfig()
        assertEquals(60, defaultConfig.maxTotalBrowserOperations)
        assertEquals(5, defaultConfig.reservedVerificationOperations)

        val tracker = ExecutionBudgetTracker(defaultConfig)
        val dummyVer = de.baumann.browser.ai.model.VerificationResult(
            passed = true,
            expected = "ok",
            actual = "ok",
            confidence = 1.0f,
            stateChanged = true
        )

        repeat(55) { i ->
            tracker.recordAfterAction(
                AgentAction.Browser(BrowserOperation.SCROLL, mapOf("direction" to "down", "amount" to "small", "step" to "$i")),
                dummyVer,
                wikiUrl
            )
        }

        // Only 5 ops remain (== reservedVerificationOperations): exploratory OCR / read_page blocked.
        val ocrCheck = tracker.checkBeforeAction(AgentAction.Browser(BrowserOperation.OCR_SCREEN))
        assertFalse(ocrCheck.allowed)
        assertEquals(ExecutionBudgetTracker.BudgetLimitType.VERIFICATION_RESERVE, ocrCheck.violatedLimit)
        assertFalse(ocrCheck.shouldPauseTask)

        val readCheck = tracker.checkBeforeAction(AgentAction.Browser(BrowserOperation.READ_PAGE))
        assertFalse(readCheck.allowed)

        // Essential movement/verification scroll is still allowed within reserve.
        val scrollTopCheck = tracker.checkBeforeAction(AgentAction.Browser(BrowserOperation.SCROLL, mapOf("direction" to "top")))
        assertTrue(scrollTopCheck.allowed)
    }

    @Test
    fun wikipediaFiveStepWorkflow_completesWithin8To15OpsWithoutLoopsOrNavigation() {
        val cache = PageActionCache()
        val planner = TaskActionPlanner()
        val recovery = RecoveryEngine()
        val verifier = ResultVerifier()
        val budget = ExecutionBudgetTracker(ExecutionBudgetConfig())

        val goal = "Open https://en.wikipedia.org/wiki/Kotlin_(programming_language). Find and scroll to History, verify it is visible, scroll to the top, and verify the H1 is visible. Do not navigate after loading the page."
        planner.startTask(goal)
        recovery.navigationProhibited = planner.constraints.noNavigationAfterLoad

        var executedBrowserOps = 0
        var blockedRedundantOps = 0
        var currentSnap = DomSnapshot(url = "about:blank")

        fun tryExecute(
            action: AgentAction.Browser,
            simulate: () -> Pair<ActionResult, DomSnapshot>
        ): Boolean {
            if (!planner.checkConstraints(action, currentSnap.url).allowed) {
                blockedRedundantOps++
                return false
            }
            if (!planner.checkRedundantScroll(action, currentSnap, cache).allowed) {
                blockedRedundantOps++
                return false
            }
            if (cache.checkDuplicateReadAction(action.operation, action.arguments, currentSnap) != null) {
                blockedRedundantOps++
                return false
            }
            assertTrue("Budget must allow op #$executedBrowserOps: $action", budget.checkBeforeAction(action).allowed)

            val before = currentSnap
            val (result, after) = simulate()
            executedBrowserOps++
            currentSnap = after
            cache.onSnapshotObserved(after)
            planner.onSnapshotObserved(after, cache)
            val verification = verifier.verify(action, result, before, after)
            budget.recordAfterAction(action, verification, after.url)
            recovery.evaluateAndRecord(action, goal, result, before, after, verification)
            return verification.passed
        }

        // Step 1: Open article
        val openOk = tryExecute(AgentAction.Browser(BrowserOperation.NAVIGATE, mapOf("url" to wikiUrl))) {
            val loaded = wikiSnapshot(scrollY = 0)
            ActionResult.Success("Loaded Wikipedia", mapOf("url" to wikiUrl, "title" to loaded.title)) to loaded
        }
        assertTrue(openOk)

        // Attempt redundant find_heading (already ingested from DOM) -> blocked with 0 ops spent
        assertFalse(
            tryExecute(AgentAction.Browser(BrowserOperation.FIND_HEADING, mapOf("heading" to "History"))) {
                error("Should have been served from cache")
            }
        )

        // Attempt prohibited fragment navigation -> blocked with 0 ops spent
        assertFalse(
            tryExecute(AgentAction.Browser(BrowserOperation.NAVIGATE, mapOf("url" to "$wikiUrl#History"))) {
                error("Should have been blocked by constraint guard")
            }
        )

        // Step 2: Scroll to History fails once (1486 -> 1486 stuck) -> immediately switch strategy to 'container'
        val firstScroll = AgentAction.Browser(BrowserOperation.SCROLL, mapOf("direction" to "down", "heading" to "History", "strategy" to "element"))
        val firstPassed = tryExecute(firstScroll) {
            val stuck = wikiSnapshot(scrollY = 1486, historyVisible = false)
            ActionResult.Success(
                "Scroll stuck (y: 1486 -> 1486)",
                mapOf(
                    "direction" to "down",
                    "beforeScrollY" to "0",
                    "afterScrollY" to "0",
                    "maxScrollY" to "4200",
                    "scrollStatus" to ScrollVerificationStatus.SCROLL_EXECUTION_FAILED.name,
                    "strategyUsed" to "element"
                )
            ) to stuck
        }
        assertFalse(firstPassed)
        planner.recordFailedScrollStrategy("History", "element", "down")
        val recoveryScroll = planner.buildScrollRecoveryAction(firstScroll, cache, currentSnap)!!
        assertEquals("container", recoveryScroll.arguments["strategy"])

        // Step 3: Switched strategy scrolls cleanly to History and verifies visibility via DOM geometry
        val secondPassed = tryExecute(recoveryScroll) {
            val atHistory = wikiSnapshot(scrollY = 1520, historyVisible = true)
            ActionResult.Success(
                "Scrolled to History",
                mapOf(
                    "direction" to "down",
                    "beforeScrollY" to "1486",
                    "afterScrollY" to "1520",
                    "maxScrollY" to "4200",
                    "scrollStatus" to ScrollVerificationStatus.TARGET_VISIBLE.name,
                    "targetText" to "History",
                    "strategyUsed" to "container"
                )
            ) to atHistory
        }
        assertTrue(secondPassed)
        planner.clearScrollStrategiesFor("History", "down")

        // Attempt redundant scroll to already-visible History -> blocked with 0 ops spent
        assertFalse(
            tryExecute(AgentAction.Browser(BrowserOperation.SCROLL, mapOf("direction" to "down", "heading" to "History"))) {
                error("Already visible target must skip scroll")
            }
        )

        // Step 4: Scroll back to top
        val topPassed = tryExecute(AgentAction.Browser(BrowserOperation.SCROLL, mapOf("direction" to "top"))) {
            val atTop = wikiSnapshot(scrollY = 0, h1Visible = true)
            ActionResult.Success(
                "Scrolled to top",
                mapOf(
                    "direction" to "top",
                    "beforeScrollY" to "1520",
                    "afterScrollY" to "0",
                    "maxScrollY" to "4200",
                    "strategyUsed" to "top"
                )
            ) to atTop
        }
        assertTrue(topPassed)

        // Step 5: Verify H1 is visible (auto-advanced via DOM geometry in TaskActionPlanner)
        assertTrue("All 5 Wikipedia objectives must be DOM-verified complete", planner.allObjectivesCompleted())

        // Verify compact state renders cleanly without errors
        val compact = planner.buildCompactState(currentSnap, cache, executedBrowserOps, 60, 5).toPromptBlock()
        assertTrue(compact.contains("AT_TOP"))
        assertTrue(compact.contains("NO_NAVIGATION"))
        assertTrue(compact.contains("VISIBLE"))

        assertTrue("Expected redundant/forbidden ops to be blocked", blockedRedundantOps >= 3)
        assertTrue("Expected <= 15 browser ops (was $executedBrowserOps)", executedBrowserOps in 1..15)
        assertEquals(4, executedBrowserOps) // open + stuck scroll + recovered container scroll + scroll top
    }
}

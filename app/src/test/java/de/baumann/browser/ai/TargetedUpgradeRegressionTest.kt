package de.baumann.browser.ai

import de.baumann.browser.ai.browser.BrowserActionHelpers
import de.baumann.browser.ai.browser.TabNavigationTracker
import de.baumann.browser.ai.model.AgentTask
import de.baumann.browser.ai.model.ChatMessage
import de.baumann.browser.ai.model.DocumentQueryIntent
import de.baumann.browser.ai.model.DomSnapshot
import de.baumann.browser.ai.model.ExecutionBudgetConfig
import de.baumann.browser.ai.model.FailureCause
import de.baumann.browser.ai.model.MessageRole
import de.baumann.browser.ai.model.ProductSpecField
import de.baumann.browser.ai.model.ResearchPhase
import de.baumann.browser.ai.model.ScrollVerificationStatus
import de.baumann.browser.ai.model.TaskStatus
import de.baumann.browser.ai.model.VerificationResult
import de.baumann.browser.ai.model.VerificationStatus
import de.baumann.browser.ai.model.WaitTerminationReason
import de.baumann.browser.ai.research.DocumentExtractionRouter
import de.baumann.browser.ai.research.ResearchOrchestrator
import de.baumann.browser.ai.runtime.ExecutionBudgetTracker
import de.baumann.browser.ai.runtime.RecoveryEngine
import de.baumann.browser.ai.runtime.TaskCheckpointStore
import de.baumann.browser.ai.verification.ResultVerifier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class TargetedUpgradeRegressionTest {

    // --- 1. Persistent Task Execution Ledger ---

    @Test
    fun ledger_roundTripsThroughTaskCheckpointStore() {
        val tempFile = File.createTempFile("sky_ledger_test_", ".json")
        tempFile.deleteOnExit()
        val store = TaskCheckpointStore(tempFile)
        val orchestrator = ResearchOrchestrator(minDistinctSources = 4, clock = { 1_700_000_000_000L })
        orchestrator.startTask("Compare best Android smartphones under $300 in 2026 across 4 websites")
        orchestrator.recordSourceVisited("https://www.gsmarena.com/samsung-a26", "Galaxy A26", tabIndex = 0)
        orchestrator.recordContentInspected("https://www.gsmarena.com/samsung-a26", "Galaxy A26", tabIndex = 0)
        orchestrator.recordProductSpec(
            productName = "Samsung Galaxy A26",
            fieldName = "price",
            value = "$299",
            sourceUrl = "https://www.samsung.com/a26",
            evidenceText = "Starting price $299 unlocked",
            requestedVerified = true
        )
        orchestrator.recordProductSpec(
            productName = "Samsung Galaxy A26",
            fieldName = "processor",
            value = "Unknown",
            sourceUrl = "https://www.gsmarena.com/samsung-a26",
            evidenceText = "Not listed",
            requestedVerified = true
        )
        orchestrator.recordFailedOperation("SCROLL(direction=down)", "SCROLL", "TARGET_NOT_FOUND")
        orchestrator.markSubtaskCompleted("Initial search")

        val budget = ExecutionBudgetTracker()
        budget.recordAfterAction(
            action = AgentAction.Browser(BrowserOperation.NAVIGATE, mapOf("url" to "https://www.gsmarena.com/samsung-a26")),
            verification = VerificationResult(true, "loaded", "ok", confidence = 0.9f, stateChanged = true),
            currentUrl = "https://www.gsmarena.com/samsung-a26"
        )
        orchestrator.updateBudgetCounters(budget.snapshot())

        val task = AgentTask(goal = orchestrator.ledger.mainObjective, status = TaskStatus.RUNNING)
        val messages = listOf(ChatMessage(role = MessageRole.USER, text = task.goal))
        store.save(task, messages, orchestrator.ledger)

        val loaded = store.load()
        assertNotNull(loaded.ledger)
        val l = loaded.ledger!!
        assertEquals(orchestrator.ledger.mainObjective, l.mainObjective)
        assertTrue(l.isMultiSiteResearch)
        assertEquals(1, l.visitedSources.size)
        assertTrue(l.visitedSources.first().contentInspected)
        assertEquals("https://www.gsmarena.com/samsung-a26", l.tabSourceMap[0])
        assertEquals(1, l.productRecords.size)
        val phone = l.productRecords.first()
        assertEquals("$299", phone.price.value)
        assertEquals(VerificationStatus.VERIFIED, phone.price.verificationStatus)
        // Unknown spec must never be persisted as VERIFIED
        assertEquals(VerificationStatus.PENDING, phone.processor.verificationStatus)
        assertTrue(l.failedOperations.any { it.actionName == "SCROLL" && !it.resolved })
        assertEquals(1, l.budgetCounters.totalBrowserOperations)
        assertTrue(l.toPromptSummary().contains("TASK EXECUTION LEDGER"))
        assertTrue(l.toPromptSummary().contains("Samsung Galaxy A26"))
    }

    @Test
    fun checkpointStore_backwardCompatibleWithoutLedgerField() {
        val tempFile = File.createTempFile("sky_legacy_test_", ".json")
        tempFile.deleteOnExit()
        tempFile.writeText("""{"task":{"id":"t1","goal":"Legacy","status":"PAUSED","steps":[]},"messages":[]}""")
        val loaded = TaskCheckpointStore(tempFile).load()
        assertEquals("Legacy", loaded.task?.goal)
        assertEquals(null, loaded.ledger)
    }

    // --- 2. Separate Document Search From Heading Extraction ---

    @Test
    fun extractionRouter_neverRoutesMultiEntityResearchQueryToHeading() {
        val multiEntity = DocumentExtractionRouter.route(
            query = "Samsung Galaxy A26, Moto G Power, Pixel price processor RAM storage battery display",
            explicitScope = "section"
        )
        assertEquals(DocumentQueryIntent.FIND_IN_DOCUMENT, multiEntity.intent)
        assertTrue(multiEntity.keywords.contains("processor"))
        assertTrue(multiEntity.keywords.contains("battery"))

        val twoBrands = DocumentExtractionRouter.route("Pixel vs Samsung")
        assertEquals(DocumentQueryIntent.FIND_IN_DOCUMENT, twoBrands.intent)

        val shortHeading = DocumentExtractionRouter.route("Battery Life", explicitScope = "section")
        assertEquals(DocumentQueryIntent.EXTRACT_SECTION, shortHeading.intent)

        val findHeading = DocumentExtractionRouter.route("Specifications", explicitScope = "find_heading")
        assertEquals(DocumentQueryIntent.FIND_HEADING, findHeading.intent)

        val byElement = DocumentExtractionRouter.route(query = null, elementId = 12)
        assertEquals(DocumentQueryIntent.EXTRACT_ELEMENT, byElement.intent)

        val bySelector = DocumentExtractionRouter.route(query = null, selector = "table.specs")
        assertEquals(DocumentQueryIntent.EXTRACT_ELEMENT, bySelector.intent)

        val fullPage = DocumentExtractionRouter.route(query = "  ")
        assertEquals(DocumentQueryIntent.EXTRACT_PAGE_CONTENT, fullPage.intent)
    }

    // --- 3. Structured Research Collection ---

    @Test
    fun researchOrchestrator_neverVerifiesUnknownOrEvidencelessSpecsAndGeneratesGapQueries() {
        val orchestrator = ResearchOrchestrator(minDistinctSources = 4)
        orchestrator.startTask("Compare best Android smartphones under $300 in 2026")

        val unknown = orchestrator.recordProductSpec(
            productName = "Moto G Power 2026",
            fieldName = "processor",
            value = "N/A",
            sourceUrl = "https://www.motorola.com/g-power",
            evidenceText = "Specs TBD",
            requestedVerified = true
        )
        assertEquals(VerificationStatus.PENDING, unknown.verificationStatus)
        assertFalse(unknown.isKnown)

        val noEvidence = orchestrator.recordProductSpec(
            productName = "Moto G Power 2026",
            fieldName = "battery",
            value = "5000 mAh",
            sourceUrl = "https://www.motorola.com/g-power",
            evidenceText = "",
            requestedVerified = true
        )
        assertEquals(VerificationStatus.UNVERIFIED, noEvidence.verificationStatus)

        val verified = orchestrator.recordProductSpec(
            productName = "Moto G Power 2026",
            fieldName = "battery",
            value = "5000 mAh",
            sourceUrl = "https://www.motorola.com/g-power",
            evidenceText = "Battery: 5000mAh Li-Po",
            requestedVerified = true
        )
        assertEquals(VerificationStatus.VERIFIED, verified.verificationStatus)
        assertTrue(ProductSpecField.isPlaceholderValue("unknown"))

        val gapQueries = orchestrator.buildMissingFieldQueries()
        assertTrue(gapQueries.any { it.contains("Moto G Power 2026 processor") })
        assertTrue(gapQueries.any { it.contains("Moto G Power 2026 ram") })
        assertFalse(gapQueries.any { it.contains("battery") })
    }

    // --- 4. Scroll Verification Separation ---

    @Test
    fun scrollVerification_distinguishesAllFiveStatuses() {
        assertEquals(
            ScrollVerificationStatus.SCROLL_EXECUTION_FAILED,
            BrowserActionHelpers.classifyScrollStatus(executionOk = false, targetRequested = true, targetExists = false, inViewport = false, occluded = false)
        )
        assertEquals(
            ScrollVerificationStatus.TARGET_NOT_FOUND,
            BrowserActionHelpers.classifyScrollStatus(executionOk = true, targetRequested = true, targetExists = false, inViewport = false, occluded = false)
        )
        assertEquals(
            ScrollVerificationStatus.TARGET_OUTSIDE_VIEWPORT,
            BrowserActionHelpers.classifyScrollStatus(executionOk = true, targetRequested = true, targetExists = true, inViewport = false, occluded = false)
        )
        assertEquals(
            ScrollVerificationStatus.TARGET_OCCLUDED,
            BrowserActionHelpers.classifyScrollStatus(executionOk = true, targetRequested = true, targetExists = true, inViewport = true, occluded = true)
        )
        assertEquals(
            ScrollVerificationStatus.TARGET_VISIBLE,
            BrowserActionHelpers.classifyScrollStatus(executionOk = true, targetRequested = true, targetExists = true, inViewport = true, occluded = false)
        )

        val verifier = ResultVerifier()
        val scrollAction = AgentAction.Browser(BrowserOperation.SCROLL, mapOf("heading" to "Specs"))
        val snap = DomSnapshot(url = "https://example.com")

        val notFound = verifier.verify(
            scrollAction,
            ActionResult.Success("not found", mapOf("scrollStatus" to ScrollVerificationStatus.TARGET_NOT_FOUND.name, "beforePos" to "0", "afterPos" to "0")),
            snap,
            snap
        )
        assertFalse(notFound.passed)
        assertEquals(FailureCause.ELEMENT_NOT_FOUND, notFound.failureCause)

        val outsideVp = verifier.verify(
            scrollAction,
            ActionResult.Success("outside", mapOf("scrollStatus" to ScrollVerificationStatus.TARGET_OUTSIDE_VIEWPORT.name, "beforePos" to "0", "afterPos" to "400")),
            snap,
            snap
        )
        assertFalse(outsideVp.passed)
        assertEquals(FailureCause.SCROLL_STUCK, outsideVp.failureCause)

        val occluded = verifier.verify(
            scrollAction,
            ActionResult.Success("occluded", mapOf("scrollStatus" to ScrollVerificationStatus.TARGET_OCCLUDED.name, "beforePos" to "0", "afterPos" to "500")),
            snap,
            snap
        )
        assertFalse(occluded.passed)
        assertEquals(FailureCause.OVERLAY_BLOCKING, occluded.failureCause)

        val recovery = RecoveryEngine()
        val decision = recovery.evaluateAndRecord(
            action = scrollAction,
            objective = "Read Specs",
            result = ActionResult.Success("not found", mapOf("scrollStatus" to ScrollVerificationStatus.TARGET_NOT_FOUND.name)),
            before = snap,
            after = snap,
            verification = notFound
        )
        assertEquals(BrowserOperation.FIND_IN_DOCUMENT, decision.autoRecoveryAction?.operation)
    }

    // --- 5. Navigation Semantics ---

    @Test
    fun tabNavigationTracker_blocksGoBackAfterScrollAndRestoresBookmark() {
        val tracker = TabNavigationTracker()
        tracker.recordNavigation(tabIndex = 1, newUrl = "https://example.com/search")
        assertFalse(tracker.canPerformGoBack(tabIndex = 1, webViewCanGoBack = true).allowed)

        tracker.recordNavigation(tabIndex = 1, newUrl = "https://example.com/article")
        assertTrue(tracker.canPerformGoBack(tabIndex = 1, webViewCanGoBack = true).allowed)

        tracker.recordScroll(tabIndex = 1, url = "https://example.com/article", beforeY = 120, afterY = 980)
        val blockedAfterScroll = tracker.canPerformGoBack(tabIndex = 1, webViewCanGoBack = true)
        assertFalse(blockedAfterScroll.allowed)
        assertEquals(120, blockedAfterScroll.recommendedScrollY)
        assertEquals(120, tracker.popScrollBookmark(tabIndex = 1, url = "https://example.com/article"))

        // Non-scroll action while still deep-scrolled on the same URL must keep GO_BACK blocked
        tracker.recordNonScrollAction(tabIndex = 1)
        val stillBlocked = tracker.canPerformGoBack(tabIndex = 1, webViewCanGoBack = true)
        assertFalse(stillBlocked.allowed)
        assertTrue(stillBlocked.blockedByScroll)

        // After an actual new URL navigation with real history, GO_BACK is permitted again
        tracker.recordNavigation(tabIndex = 1, newUrl = "https://example.com/specs")
        assertTrue(tracker.canPerformGoBack(tabIndex = 1, webViewCanGoBack = true).allowed)
    }

    // --- 6. FILL_FIELD Reliability (Long Strings, Unicode, Truncation, Rapid Submit) ---

    @Test
    fun fillFieldHelpers_preserveLongStringsUnicodeAndBlockTruncatedSubmit() {
        val expected = "best Android smartphones under $300 in 2026"
        val observedTruncated = "best Android smartphones under $300 in 2" // exact 40-char log bug

        val exactCheck = BrowserActionHelpers.verifyFillResult(expected, expected, clearFirst = true)
        assertTrue(exactCheck.matched)
        assertFalse(exactCheck.truncated)
        assertTrue(exactCheck.shouldAllowSubmit)
        assertEquals(expected.length, exactCheck.expectedLength)
        assertEquals(expected.length, exactCheck.actualLength)

        val truncCheck = BrowserActionHelpers.verifyFillResult(expected, observedTruncated, clearFirst = true)
        assertFalse(truncCheck.matched)
        assertTrue(truncCheck.truncated)
        assertFalse(truncCheck.shouldAllowSubmit)

        val unicode = "Café €299 — Pixel 9a📱 «2026»"
        val cps = BrowserActionHelpers.splitUnicodeCodePoints(unicode)
        assertEquals(unicode, cps.joinToString(""))
        assertTrue(cps.contains("📱"))
        assertTrue(cps.contains("€"))

        val longText = "best Android smartphones under $300 in 2026 with OLED 120Hz 5000mAh battery and Snapdragon chipset comparison review specs"
        val chunks = BrowserActionHelpers.chunkForTyping(longText)
        assertEquals(longText, chunks.joinToString(""))

        val verifier = ResultVerifier()
        val snap = DomSnapshot(url = "https://duckduckgo.com")
        val fillAction = AgentAction.Browser(BrowserOperation.FILL_FIELD, mapOf("text" to expected, "submit" to "true"))
        val verifiedTrunc = verifier.verify(
            fillAction,
            ActionResult.Success(
                "truncated",
                mapOf(
                    "valueMatched" to "false",
                    "truncated" to "true",
                    "submitBlocked" to "true",
                    "expectedLength" to expected.length.toString(),
                    "actualLength" to observedTruncated.length.toString()
                )
            ),
            snap,
            snap
        )
        assertFalse(verifiedTrunc.passed)
        assertTrue(verifiedTrunc.actual.contains("truncated"))
        assertTrue(verifiedTrunc.actual.contains("blocked"))
    }

    // --- 7. Condition-Based Idle Waiting ---

    @Test
    fun idleWaitEvaluator_terminatesEarlyOnStabilityAndDistinguishesTimeout() {
        val init = BrowserActionHelpers.IdleWaitSample(50, "loading", "https://a.com", 100, 10, 2)
        val loaded = BrowserActionHelpers.IdleWaitSample(100, "complete", "https://a.com", 800, 45, 9)

        val stable = BrowserActionHelpers.evaluateIdleWait(
            initial = init,
            previous = loaded,
            current = loaded,
            elapsedMs = 600L,
            maxTimeoutMs = 5000L,
            stablePolls = 2
        )
        assertTrue(stable.shouldStop)
        assertEquals(WaitTerminationReason.DOM_STABLE, stable.reason)
        assertTrue(stable.productive)

        val unchangedComplete = BrowserActionHelpers.evaluateIdleWait(
            initial = loaded,
            previous = loaded,
            current = loaded,
            elapsedMs = 400L,
            maxTimeoutMs = 5000L,
            stablePolls = 2
        )
        assertTrue(unchangedComplete.shouldStop)
        assertEquals(WaitTerminationReason.LOAD_COMPLETE, unchangedComplete.reason)
        assertFalse(unchangedComplete.productive)

        val navChanged = BrowserActionHelpers.evaluateIdleWait(
            initial = init,
            previous = init,
            current = init.copy(url = "https://b.com"),
            elapsedMs = 200L,
            maxTimeoutMs = 5000L,
            stablePolls = 0
        )
        assertTrue(navChanged.shouldStop)
        assertEquals(WaitTerminationReason.NAVIGATION_CHANGED, navChanged.reason)

        val stalledNet = BrowserActionHelpers.evaluateIdleWait(
            initial = init,
            previous = init,
            current = init.copy(progress = 70, resourceCount = 4),
            elapsedMs = 5000L,
            maxTimeoutMs = 5000L,
            stablePolls = 0
        )
        assertTrue(stalledNet.shouldStop)
        assertEquals(WaitTerminationReason.NETWORK_STALLED, stalledNet.reason)
    }

    // --- 8. Multi-Site Research Orchestration (Phases A–G) ---

    @Test
    fun researchOrchestrator_progressesPhasesAThroughGAndIgnoresSearchEngines() {
        val orch = ResearchOrchestrator(minDistinctSources = 4)
        orch.startTask("Compare best Android smartphones under $300 in 2026 across 4 websites")
        assertEquals(ResearchPhase.PHASE_A_SEARCH, orch.ledger.researchPhase)

        // Search engine must NOT count toward Phase B distinct sources
        orch.recordSourceVisited("https://duckduckgo.com/?q=best+phones", "DuckDuckGo", tabIndex = 0)
        assertEquals(0, orch.ledger.distinctHosts.size)
        assertEquals(ResearchPhase.PHASE_A_SEARCH, orch.ledger.researchPhase)

        val sites = listOf(
            "https://www.gsmarena.com/budget-2026",
            "https://www.tomsguide.com/best-cheap-phones",
            "https://www.pcmag.com/picks/best-budget-phones",
            "https://www.samsung.com/us/smartphones/galaxy-a26"
        )
        sites.forEachIndexed { idx, url ->
            orch.recordSourceVisited(url, "Source $idx", tabIndex = idx + 1)
        }
        assertEquals(4, orch.ledger.distinctHosts.size)
        assertEquals(0, orch.ledger.inspectedHosts.size)
        // Must stay in PHASE_C until actual content is inspected!
        assertEquals(ResearchPhase.PHASE_C_INSPECT_SOURCES, orch.ledger.researchPhase)

        sites.forEachIndexed { idx, url ->
            orch.recordContentInspected(url, "Source $idx", tabIndex = idx + 1)
        }
        assertEquals(4, orch.ledger.inspectedHosts.size)
        assertEquals(ResearchPhase.PHASE_D_IDENTIFY_GAPS, orch.ledger.researchPhase)

        // Partial product spec -> PHASE_E_FILL_GAPS
        orch.recordProductSpec("Galaxy A26", "price", "$299", sites[3], "MSRP $299", requestedVerified = true)
        assertEquals(ResearchPhase.PHASE_E_FILL_GAPS, orch.ledger.researchPhase)

        // Fill remaining specs unverified -> PHASE_F_VERIFY_SPECS
        val rest = mapOf(
            "processor" to "Exynos 1380",
            "ram" to "6 GB",
            "storage" to "128 GB",
            "battery" to "5000 mAh",
            "display" to "6.7-inch Super AMOLED"
        )
        rest.forEach { (k, v) ->
            orch.recordProductSpec("Galaxy A26", k, v, sites[0], "Specs table: $v", requestedVerified = false)
        }
        assertEquals(ResearchPhase.PHASE_F_VERIFY_SPECS, orch.ledger.researchPhase)

        // Verify all specs -> PHASE_G_REPORT
        rest.forEach { (k, v) ->
            orch.recordProductSpec("Galaxy A26", k, v, sites[3], "Official spec: $v", requestedVerified = true)
        }
        assertEquals(ResearchPhase.PHASE_G_REPORT, orch.ledger.researchPhase)
        assertTrue(orch.ledger.completedPhases.contains(ResearchPhase.PHASE_A_SEARCH))
        assertTrue(orch.ledger.completedPhases.contains(ResearchPhase.PHASE_F_VERIFY_SPECS))

        val report = orch.generateComparisonReport()
        assertTrue(report.contains("Galaxy A26"))
        assertTrue(report.contains("$299 [VERIFIED]"))
        assertTrue(report.contains("Distinct Sources Opened: 4 | Inspected: 4"))
    }

    // --- 9. StallGuard False Positives ---

    @Test
    fun stallGuard_doesNotCountMalformedOrApiErrorsAndResetsOnActiveBrowserOp() {
        val recovery = RecoveryEngine()
        val snap = DomSnapshot(url = "https://example.com")

        recovery.onMalformedToolCall("Unsupported tool requested: magic_tool")
        recovery.onApiError(503, "Service unavailable")
        assertEquals(0, recovery.getConsecutiveNoToolCount())
        assertEquals(1, recovery.getConsecutiveMalformedToolCount())

        recovery.onNoToolResponse("Thinking about next step", snap, "Research phones")
        assertEquals(1, recovery.getConsecutiveNoToolCount())

        // Browser execution continues -> counter resets cleanly
        recovery.onBrowserOperationActive()
        assertEquals(0, recovery.getConsecutiveNoToolCount())
    }

    // --- 10. Execution Budgets ---

    @Test
    fun executionBudgetTracker_enforcesAllFiveLimits() {
        val tracker = ExecutionBudgetTracker(
            ExecutionBudgetConfig(
                maxRepeatedIdenticalActions = 2,
                maxRepeatedExtractions = 2,
                maxConsecutiveFailedNavigations = 2,
                maxUnproductiveWaits = 2,
                maxTotalBrowserOperations = 10
            )
        )
        val ok = VerificationResult(true, "ok", "ok", confidence = 0.9f, stateChanged = true)
        val fail = VerificationResult(false, "ok", "fail", confidence = 0.9f, stateChanged = false)

        // Repeated identical actions
        val scroll = AgentAction.Browser(BrowserOperation.SCROLL, mapOf("direction" to "down"))
        tracker.recordAfterAction(scroll, ok, "https://a.com")
        tracker.recordAfterAction(scroll, ok, "https://a.com")
        assertEquals(
            ExecutionBudgetTracker.BudgetLimitType.REPEATED_IDENTICAL_ACTION,
            tracker.checkBeforeAction(scroll).violatedLimit
        )

        // Repeated extractions
        val trackerExtract = ExecutionBudgetTracker(ExecutionBudgetConfig(maxRepeatedExtractions = 2, maxRepeatedIdenticalActions = 10))
        val extract = AgentAction.Browser(BrowserOperation.EXTRACT_PAGE_CONTENT, mapOf("offset" to "0"))
        trackerExtract.recordAfterAction(extract, ok, "https://a.com")
        trackerExtract.recordAfterAction(extract, ok, "https://a.com")
        assertEquals(
            ExecutionBudgetTracker.BudgetLimitType.REPEATED_EXTRACTION,
            trackerExtract.checkBeforeAction(extract).violatedLimit
        )

        // Unproductive waiting
        val trackerWait = ExecutionBudgetTracker(ExecutionBudgetConfig(maxUnproductiveWaits = 2, maxRepeatedIdenticalActions = 10))
        val wait = AgentAction.Browser(BrowserOperation.WAIT_FOR_IDLE, mapOf("ms" to "1000"))
        trackerWait.recordAfterAction(wait, ok.copy(stateChanged = false), "https://a.com", waitWasProductive = false)
        trackerWait.recordAfterAction(wait, ok.copy(stateChanged = false), "https://a.com", waitWasProductive = false)
        assertEquals(
            ExecutionBudgetTracker.BudgetLimitType.UNPRODUCTIVE_WAITING,
            trackerWait.checkBeforeAction(wait).violatedLimit
        )

        // Consecutive failed navigations
        val trackerNav = ExecutionBudgetTracker(ExecutionBudgetConfig(maxConsecutiveFailedNavigations = 2, maxRepeatedIdenticalActions = 10))
        val nav = AgentAction.Browser(BrowserOperation.NAVIGATE, mapOf("url" to "https://bad.example"))
        trackerNav.recordAfterAction(nav, fail, "https://bad.example")
        trackerNav.recordAfterAction(nav, fail, "https://bad.example")
        val navCheck = trackerNav.checkBeforeAction(nav)
        assertEquals(ExecutionBudgetTracker.BudgetLimitType.CONSECUTIVE_FAILED_NAVIGATIONS, navCheck.violatedLimit)
        assertTrue(navCheck.shouldPauseTask)

        // Total browser operations
        val trackerTotal = ExecutionBudgetTracker(ExecutionBudgetConfig(maxTotalBrowserOperations = 2, maxRepeatedIdenticalActions = 10))
        trackerTotal.recordAfterAction(AgentAction.Browser(BrowserOperation.READ_PAGE), ok, "https://a.com")
        trackerTotal.recordAfterAction(AgentAction.Browser(BrowserOperation.LIST_TABS), ok, "https://a.com")
        val totalCheck = trackerTotal.checkBeforeAction(AgentAction.Browser(BrowserOperation.OCR_SCREEN))
        assertEquals(ExecutionBudgetTracker.BudgetLimitType.TOTAL_BROWSER_OPERATIONS, totalCheck.violatedLimit)
        assertTrue(totalCheck.shouldPauseTask)
    }
}

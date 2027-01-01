package de.baumann.browser.ai

import de.baumann.browser.ai.agent.AiProviderClient
import de.baumann.browser.ai.browser.TabNavigationTracker
import de.baumann.browser.ai.model.AgentTask
import de.baumann.browser.ai.model.ChatMessage
import de.baumann.browser.ai.model.DomSnapshot
import de.baumann.browser.ai.model.EscalationStrategy
import de.baumann.browser.ai.model.MessageRole
import de.baumann.browser.ai.model.TaskStatus
import de.baumann.browser.ai.model.VerificationResult
import de.baumann.browser.ai.model.VerificationStatus
import de.baumann.browser.ai.research.ResearchOrchestrator
import de.baumann.browser.ai.runtime.RecoveryEngine
import de.baumann.browser.ai.runtime.TaskCheckpointStore
import de.baumann.browser.ai.verification.ResultVerifier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.File
import java.io.StringReader

class OrchestrationUpgradeRegressionTest {

    // --- 1. Dead URL blocklist, normalization, soft-404 detection, and checkpoint persistence ---

    @Test
    fun deadUrls_normalizedBlocklistSoft404AndPersistenceRoundTrip() {
        val orch = ResearchOrchestrator(minDistinctSources = 4, clock = { 1_700_000_000_000L })
        orch.startTask("Compare best Android smartphones under $300 in 2026 across 4 websites")
        orch.harvestCandidateUrls(
            listOf(
                "https://www.androidauthority.com/best-budget-phones-2026/",
                "https://www.cnet.com/tech/mobile/best-cheap-phones/"
            )
        )
        assertEquals(2, orch.ledger.candidateUrls.size)

        orch.recordSourceVisited("https://www.androidauthority.com/best-budget-phones-2026/", "404 Not Found", tabIndex = 1)
        orch.recordDeadUrl("https://www.androidauthority.com/best-budget-phones-2026/", "ERROR_PAGE: 404")

        // Matches normalized URL regardless of www prefix or trailing slash
        assertTrue(orch.isDeadUrl("https://androidauthority.com/best-budget-phones-2026"))
        assertTrue(orch.isDeadUrl("https://www.androidauthority.com/best-budget-phones-2026/"))
        assertFalse(orch.isDeadUrl("https://www.cnet.com/tech/mobile/best-cheap-phones/"))
        // Dead URL removed from candidateUrls and uninspected visitedSources
        assertFalse(orch.ledger.candidateUrls.any { it.contains("androidauthority.com") })
        assertFalse(orch.ledger.visitedSources.any { it.host == "androidauthority.com" })

        // Soft-404 body detection catches misleading 200 OK error pages
        assertTrue(ResultVerifier.isErrorPage("Android Authority", "https://www.androidauthority.com/bad", "Sorry, we couldn't find that page. Try searching."))
        assertTrue(ResultVerifier.isErrorPage("CNET", "https://www.cnet.com/bad", "The page you're looking for doesn't exist."))
        assertTrue(ResultVerifier.isErrorPage("Oops - 404", "https://example.com/missing", "Some short text"))
        assertFalse(ResultVerifier.isErrorPage("Best phones 2026", "https://www.gsmarena.com/phones", "Top picks under $300 with Snapdragon and OLED displays."))

        val prompt = orch.ledger.toPromptSummary()
        assertTrue(prompt.contains("DEAD/FAILED URLs"))
        assertTrue(prompt.contains("androidauthority.com"))
        assertTrue(prompt.contains("UNVISITED CANDIDATE URLs"))
        assertTrue(prompt.contains("NEXT REQUIRED ACTION"))

        // Round-trip through TaskCheckpointStore
        val tempFile = File.createTempFile("sky_orch_v4_", ".json").apply { deleteOnExit() }
        val store = TaskCheckpointStore(tempFile)
        val task = AgentTask(goal = orch.ledger.mainObjective, status = TaskStatus.RUNNING)
        store.save(task, listOf(ChatMessage(role = MessageRole.USER, text = task.goal)), orch.ledger)

        val loaded = store.load().ledger
        assertNotNull(loaded)
        assertEquals(orch.ledger.deadUrls, loaded!!.deadUrls)
        assertEquals(orch.ledger.candidateUrls, loaded.candidateUrls)
        assertEquals(orch.ledger.nextDirective, loaded.nextDirective)
    }

    // --- 2. Candidate harvesting & source-diversity directive ---

    @Test
    fun candidateHarvesting_filtersNoiseAndGuidesToNextDistinctDomain() {
        val orch = ResearchOrchestrator(minDistinctSources = 4)
        orch.startTask("Compare best Android smartphones under $300 in 2026 across 4 websites")
        orch.recordSourceVisited("https://www.techadvisor.com/article/best-phones", "Tech Advisor", tabIndex = 0)
        orch.recordContentInspected("https://www.techadvisor.com/article/best-phones", "Tech Advisor", tabIndex = 0)
        orch.recordDeadUrl("https://www.cnet.com/dead-link", "404")

        orch.harvestCandidateUrls(
            listOf(
                "https://duckduckgo.com/?q=phones",
                "https://www.youtube.com/watch?v=123",
                "https://www.reddit.com/r/Android/comments/abc",
                "https://www.techadvisor.com/other-article", // already visited host
                "https://www.cnet.com/dead-link", // dead URL
                "https://www.gsmarena.com/best-budget-2026",
                "https://gsmarena.com/duplicate-host", // duplicate host
                "https://www.tomsguide.com/best-cheap-phones",
                "https://www.pcmag.com/picks/best-budget-phones"
            )
        )

        assertEquals(
            listOf(
                "https://www.gsmarena.com/best-budget-2026",
                "https://www.tomsguide.com/best-cheap-phones",
                "https://www.pcmag.com/picks/best-budget-phones"
            ),
            orch.ledger.candidateUrls
        )

        val directive = orch.nextRequiredSourceAction()
        assertTrue(directive.contains("new_tab"))
        assertTrue(directive.contains("gsmarena.com"))

        // If an uninspected tab is already open, prioritize inspecting it before opening another tab
        orch.recordSourceVisited("https://www.gsmarena.com/best-budget-2026", "GSMArena", tabIndex = 2)
        val tabDirective = orch.nextRequiredSourceAction()
        assertTrue(tabDirective.contains("tab #2"))
        assertTrue(tabDirective.contains("gsmarena.com"))
    }

    // --- 3. Extraction gate blocks loops on inspected non-official host ---

    @Test
    fun extractionGate_blocksRepeatedAndNearDuplicateQueriesOnInspectedNonOfficialHost() {
        val orch = ResearchOrchestrator(minDistinctSources = 4)
        orch.startTask("Compare best Android smartphones under $300 in 2026 across 4 websites")
        val techAdvisor = "https://www.techadvisor.com/article/best-budget-phones"
        orch.recordSourceVisited(techAdvisor, "Tech Advisor", tabIndex = 0)
        orch.recordContentInspected(techAdvisor, "Tech Advisor", tabIndex = 0)
        orch.harvestCandidateUrls(listOf("https://www.gsmarena.com/budget-phones"))

        // First extraction records query tokens & excerpt hash
        val dup1 = orch.recordExtractionAttempt(
            techAdvisor,
            "Samsung Galaxy A26 price processor battery display",
            "Samsung Galaxy A26 features a 5,200mAh battery and OLED display."
        )
        assertFalse(dup1)

        // Near-duplicate reworded query (high Jaccard overlap) is blocked before hitting 4 distinct sources
        val gateNearDup = orch.checkExtractionAllowed(
            techAdvisor,
            "Galaxy A26 Samsung processor price battery display"
        )
        assertFalse(gateNearDup.allowed)
        assertTrue(gateNearDup.recommendedAction.contains("gsmarena.com"))

        // Repeated identical excerpt flags duplicate
        val dup2 = orch.recordExtractionAttempt(
            techAdvisor,
            "completely different query words",
            "Samsung Galaxy A26 features a 5,200mAh battery and OLED display."
        )
        assertTrue(dup2)

        // Distinct new-field query on same inspected host is still allowed (same domain != same evidence).
        orch.recordContentInspected(techAdvisor, "Tech Advisor", tabIndex = 0)
        orch.recordContentInspected(techAdvisor, "Tech Advisor", tabIndex = 0)
        val gateUnique = orch.checkExtractionAllowed(techAdvisor, "unique brand new keyword")
        assertTrue("Distinct query should remain allowed: ${gateUnique.reason}", gateUnique.allowed)

        // Second consecutive identical excerpt hard-blocks the host.
        val dup3 = orch.recordExtractionAttempt(
            techAdvisor,
            "another distinct keyword",
            "Samsung Galaxy A26 features a 5,200mAh battery and OLED display."
        )
        assertTrue(dup3)
        val gateDupContent = orch.checkExtractionAllowed(techAdvisor, "one more keyword")
        assertFalse(gateDupContent.allowed)
        assertTrue(gateDupContent.reason.contains("techadvisor.com"))
    }

    // --- 4. Corroborated spec verification ---

    @Test
    fun recordProductSpec_rejectsSearchDeadAndUncorroboratedEvidence() {
        val orch = ResearchOrchestrator(minDistinctSources = 4)
        orch.startTask("Compare best Android smartphones under $300 in 2026 across 4 websites")

        val deadUrl = "https://www.cnet.com/404-phone"
        orch.recordDeadUrl(deadUrl, "ERROR_PAGE")
        val fromDead = orch.recordProductSpec(
            productName = "Galaxy A26",
            fieldName = "battery",
            value = "5200 mAh",
            sourceUrl = deadUrl,
            evidenceText = "Battery: 5200 mAh",
            requestedVerified = true
        )
        assertEquals(VerificationStatus.PENDING, fromDead.verificationStatus)

        val fromSearch = orch.recordProductSpec(
            productName = "Galaxy A26",
            fieldName = "battery",
            value = "5200 mAh",
            sourceUrl = "https://duckduckgo.com/?q=galaxy+a26",
            evidenceText = "Galaxy A26 has a 5200 mAh battery",
            requestedVerified = true
        )
        assertEquals(VerificationStatus.UNVERIFIED, fromSearch.verificationStatus)

        // Real official source, but evidence only mentions battery — MUST NOT verify processor or RAM
        val officialUrl = "https://www.samsung.com/us/smartphones/galaxy-a26"
        val badProcessor = orch.recordProductSpec(
            productName = "Galaxy A26",
            fieldName = "processor",
            value = "Snapdragon 6 Gen 3",
            sourceUrl = officialUrl,
            evidenceText = "Comes with a large 5,200mAh battery for all-day use.",
            requestedVerified = true
        )
        assertEquals(VerificationStatus.UNVERIFIED, badProcessor.verificationStatus)

        val badRam = orch.recordProductSpec(
            productName = "Galaxy A26",
            fieldName = "ram",
            value = "8 GB",
            sourceUrl = officialUrl,
            evidenceText = "Comes with a large 5,200mAh battery for all-day use.",
            requestedVerified = true
        )
        assertEquals(VerificationStatus.UNVERIFIED, badRam.verificationStatus)

        // Matching official evidence IS verified
        val goodBattery = orch.recordProductSpec(
            productName = "Galaxy A26",
            fieldName = "battery",
            value = "5200 mAh",
            sourceUrl = officialUrl,
            evidenceText = "Comes with a large 5,200mAh battery for all-day use.",
            requestedVerified = true
        )
        assertEquals(VerificationStatus.VERIFIED, goodBattery.verificationStatus)
    }

    // --- 5. GO_BACK scroll protection & RESTORE_SCROLL auto-recovery ---

    @Test
    fun goBack_staysBlockedAfterScrollAndRecoveryReturnsRestoreScroll() {
        val tracker = TabNavigationTracker()
        tracker.recordNavigation(tabIndex = 0, newUrl = "https://duckduckgo.com/?q=phones")
        tracker.recordNavigation(tabIndex = 0, newUrl = "https://www.techadvisor.com/article")
        tracker.recordScroll(tabIndex = 0, url = "https://www.techadvisor.com/article", beforeY = 150, afterY = 1400)

        // Same URL reload/update must not wipe scroll flags
        tracker.recordNavigation(tabIndex = 0, newUrl = "https://www.techadvisor.com/article")

        val decision = tracker.canPerformGoBack(tabIndex = 0, webViewCanGoBack = true)
        assertFalse(decision.allowed)
        assertTrue(decision.blockedByScroll)
        assertEquals(150, decision.recommendedScrollY)

        // Even if lastActionWasScroll is cleared while scrolled deep on the page, hasScrolledOnCurrentPage protects GO_BACK
        tracker.recordNonScrollAction(tabIndex = 0)
        val deepDecision = tracker.canPerformGoBack(tabIndex = 0, webViewCanGoBack = true)
        assertFalse(deepDecision.allowed)
        assertTrue(deepDecision.blockedByScroll)

        // RecoveryEngine converts GO_BACK blocked-by-scroll into RESTORE_SCROLL
        val recovery = RecoveryEngine()
        val snap = DomSnapshot(url = "https://www.techadvisor.com/article", scrollY = 1400)
        val rec = recovery.evaluateAndRecord(
            action = AgentAction.Browser(BrowserOperation.GO_BACK),
            objective = "Leave section",
            result = ActionResult.Failed(decision.reason),
            before = snap,
            after = snap,
            verification = VerificationResult(false, "History back", decision.reason, confidence = 0.95f, retryable = false)
        )
        assertEquals(BrowserOperation.RESTORE_SCROLL, rec.autoRecoveryAction?.operation)
    }

    // --- 6. AiProviderClient truncation detection ---

    @Test
    fun aiProviderClient_marksTruncatedReasoningTurnWithoutBlamingStallGuard() {
        val client = AiProviderClient()
        val nonStreamJson = """
            {
              "choices": [{
                "finish_reason": "length",
                "message": {
                  "role": "assistant",
                  "content": "",
                  "reasoning_content": "Let me analyze the 4 websites before calling"
                }
              }]
            }
        """.trimIndent()
        val nonStreamTurn = client.parseNonStreamingResponse(nonStreamJson)
        assertTrue(nonStreamTurn.wasTruncated)
        assertTrue(nonStreamTurn.needsToolNudge)

        val sse = """
            data: {"choices":[{"delta":{"reasoning_content":"Thinking step 1 "},"finish_reason":null}]}
            data: {"choices":[{"delta":{"reasoning_content":"still thinking"},"finish_reason":"length"}]}
            data: [DONE]
        """.trimIndent()
        val sseTurn = client.parseSseStream(BufferedReader(StringReader(sse))) {}
        assertTrue(sseTurn.wasTruncated)
        assertTrue(sseTurn.needsToolNudge)
    }

    // --- 7. ResultVerifier distinguishes action vs load vs research progress ---

    @Test
    fun resultVerifier_distinguishesTabActionFromLoadAndResearchProgress() {
        val verifier = ResultVerifier()
        val before = DomSnapshot(url = "https://duckduckgo.com/?q=phones", title = "Search")
        val after = DomSnapshot(url = "https://www.gsmarena.com/phones", title = "GSMArena")

        val newSource = verifier.verify(
            AgentAction.Browser(BrowserOperation.NEW_TAB, mapOf("url" to after.url)),
            ActionResult.Success(
                "Opened tab #1",
                mapOf("url" to after.url, "title" to after.title, "loadStatus" to "LOADED_OK", "researchProgress" to "NEW_WORKING_SOURCE")
            ),
            before,
            after
        )
        assertTrue(newSource.passed)
        assertTrue(newSource.actual.contains("NOT YET INSPECTED"))

        val errorTab = verifier.verify(
            AgentAction.Browser(BrowserOperation.NEW_TAB, mapOf("url" to "https://www.cnet.com/bad")),
            ActionResult.Success(
                "Opened tab #2",
                mapOf("url" to "https://www.cnet.com/bad", "title" to "404 Not Found", "loadStatus" to "ERROR_PAGE", "errorPage" to "true")
            ),
            before,
            DomSnapshot(url = "https://www.cnet.com/bad", title = "404 Not Found")
        )
        assertFalse(errorTab.passed)
        assertTrue(errorTab.actual.contains("ERROR_PAGE"))
        assertTrue(errorTab.actual.contains("research NOT advanced"))

        val navAlready = verifier.verify(
            AgentAction.Browser(BrowserOperation.NAVIGATE, mapOf("url" to after.url)),
            ActionResult.Success(
                "Loaded",
                mapOf("targetUrl" to after.url, "url" to after.url, "loadStatus" to "LOADED_OK", "researchProgress" to "ALREADY_INSPECTED")
            ),
            before,
            after
        )
        assertTrue(navAlready.passed)
        assertTrue(navAlready.actual.contains("ALREADY_INSPECTED"))
    }

    // --- 8. RecoveryEngine duplicate extraction persists across scroll shifts & StallGuard budget ---

    @Test
    fun recoveryEngine_persistsDuplicateHashAcrossScrollAndAllowsFourNoToolResponses() {
        val recovery = RecoveryEngine()
        val excerpt = "Tech Advisor reviewed the Samsung Galaxy A26 with a 5,200mAh battery and Exynos chipset."
        val snapTop = DomSnapshot(url = "https://www.techadvisor.com/article", scrollY = 0)
        val snapScrolled = DomSnapshot(url = "https://www.techadvisor.com/article", scrollY = 850)
        val extractAction = AgentAction.Browser(BrowserOperation.FIND_IN_DOCUMENT, mapOf("query" to "Galaxy A26"))
        val extractResult = ActionResult.Success("ok", mapOf("excerpt" to excerpt, "startOffset" to "0", "endOffset" to "86"))
        val okVerify = VerificationResult(true, "extract", "ok", confidence = 0.9f)

        val first = recovery.evaluateAndRecord(extractAction, "Check specs", extractResult, snapTop, snapTop, okVerify)
        assertEquals(EscalationStrategy.ALTERNATIVE_SOURCE.takeIf { false }, first.recommendedStrategy)

        // Scroll shifts state key, yet duplicate content on same host must still trigger ALTERNATIVE_SOURCE
        recovery.onStateObserved(snapScrolled)
        val second = recovery.evaluateAndRecord(extractAction, "Check specs", extractResult, snapScrolled, snapScrolled, okVerify)
        assertEquals(EscalationStrategy.ALTERNATIVE_SOURCE, second.recommendedStrategy)
        assertTrue(second.shouldDeduplicate)
        assertTrue(second.guidance.contains("techadvisor.com"))

        // Default maxConsecutiveNoToolResponses = 4
        val stallEngine = RecoveryEngine()
        val r1 = stallEngine.onNoToolResponse("Thought A", snapTop, "Research")
        val r2 = stallEngine.onNoToolResponse("Thought B", snapTop, "Research")
        val r3 = stallEngine.onNoToolResponse("Thought C", snapTop, "Research")
        val r4 = stallEngine.onNoToolResponse("Thought D", snapTop, "Research")
        val r5 = stallEngine.onNoToolResponse("Thought E", snapTop, "Research")
        assertFalse(r1.shouldPauseAsBlocked)
        assertFalse(r2.shouldPauseAsBlocked)
        assertFalse(r3.shouldPauseAsBlocked)
        assertFalse(r4.shouldPauseAsBlocked)
        assertTrue(r5.shouldPauseAsBlocked)
    }
}

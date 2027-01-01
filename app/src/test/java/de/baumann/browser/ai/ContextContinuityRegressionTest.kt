package de.baumann.browser.ai

import de.baumann.browser.ai.agent.AgentPromptPolicy
import de.baumann.browser.ai.agent.AiProviderClient
import de.baumann.browser.ai.browser.OverlayController
import de.baumann.browser.ai.model.AgentConfig
import de.baumann.browser.ai.model.AgentStep
import de.baumann.browser.ai.model.AgentTask
import de.baumann.browser.ai.model.ChatMessage
import de.baumann.browser.ai.model.DomSnapshot
import de.baumann.browser.ai.model.MessageRole
import de.baumann.browser.ai.model.OverlayInfo
import de.baumann.browser.ai.model.RecoveryState
import de.baumann.browser.ai.model.StructuredTaskState
import de.baumann.browser.ai.model.TaskStatus
import de.baumann.browser.ai.model.VerificationStatus
import de.baumann.browser.ai.research.DocumentExtractionRouter
import de.baumann.browser.ai.research.ResearchOrchestrator
import de.baumann.browser.ai.runtime.TaskCheckpointStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ContextContinuityRegressionTest {

    @Test
    fun promptCompaction_externalizesEvidenceAndAvoidsRepeatingObjective() {
        val goal = "Compare the best Android smartphones under $300 in 2026 across 4 distinct websites and create a report."
        val orch = ResearchOrchestrator(minDistinctSources = 4, clock = { 1_700_000_000_000L })
        orch.startTask(goal)
        val url = "https://www.androidcentral.com/phones/best-budget-android-phones"
        orch.recordSourceVisited(url, "Best budget Android phones 2025", tabIndex = 1)
        orch.recordContentInspected(url, "Best budget Android phones 2025", tabIndex = 1)
        val rawSnippet = "UNIQUE_RAW_PARAGRAPH_BODY_1234567890 " + "POCO X7 has a 5110mAh battery and Dimensity 7300 Ultra. ".repeat(6)
        orch.recordEvidence(url, "POCO X7 specs", "Xiaomi POCO X7", rawSnippet)

        val steps = (1..10).map { i ->
            AgentStep(
                index = i,
                surface = de.baumann.browser.ai.model.ActionSurface.BROWSER,
                actionName = "FIND_IN_DOCUMENT",
                arguments = mapOf("query" to "phone $i"),
                resultSummary = "HUGE_OLD_EXCERPT_$i ".repeat(10),
                verificationStatus = VerificationStatus.VERIFIED,
                verificationDetail = "Found match $i"
            )
        }
        val state = StructuredTaskState(currentObjective = goal, recoveryState = RecoveryState.NORMAL)
        val snap = DomSnapshot(url = url, title = "Best budget phones", visibleText = "A".repeat(4000))

        val normalPrompt = AgentPromptPolicy.buildObservationPrompt(
            goal = goal,
            snapshot = snap,
            recentSteps = steps,
            stepNumber = 11,
            structuredState = state,
            ledger = orch.ledger,
            compactMode = false
        )
        val compactPrompt = AgentPromptPolicy.buildObservationPrompt(
            goal = goal,
            snapshot = snap,
            recentSteps = steps,
            stepNumber = 11,
            structuredState = state,
            ledger = orch.ledger,
            compactMode = true
        )

        // Raw extracted evidence is stored externally and never dumped back into the prompt
        assertFalse(normalPrompt.contains("UNIQUE_RAW_PARAGRAPH_BODY_1234567890"))
        assertTrue(normalPrompt.contains("Evidence Store (external): 1 note(s)"))
        assertTrue(normalPrompt.contains("Xiaomi POCO X7"))
        // Old verbose step excerpts are pruned
        assertFalse(normalPrompt.contains("HUGE_OLD_EXCERPT_1"))
        // Compact mode shrinks prompt dramatically for token-limit retries
        assertTrue(compactPrompt.length < normalPrompt.length)
        // Objective is not repeated inside ledger or StructuredTaskState (only single GOAL: header)
        assertEquals(0, Regex("Objective:").findAll(normalPrompt).count())
        assertEquals(1, Regex("^GOAL:", RegexOption.MULTILINE).findAll(normalPrompt).count())
    }

    @Test
    fun aiProviderClient_setsHigherReasoningBudgetAndGeneralizesThinkingToggle() {
        val client = AiProviderClient()
        val qwenProfile = client.resolveModelProfile("https://integrate.api.nvidia.com/v1", "qwen/qwen3-235b-a22b")
        assertTrue(qwenProfile.isReasoningModel)
        assertTrue(qwenProfile.supportsThinkingToggle)
        assertFalse(qwenProfile.supportsRequiredToolChoiceWithThinking)

        val qwenConfig = AgentConfig(
            baseUrl = "https://integrate.api.nvidia.com/v1",
            model = "qwen/qwen3-235b-a22b",
            apiKey = "test"
        )
        val normalPayload = client.buildRequestPayload(qwenConfig, "sys", "user", disableThinking = false)
        assertEquals(2400, normalPayload.getInt("max_tokens"))

        val retryPayload = client.buildRequestPayload(qwenConfig, "sys", "user", disableThinking = true)
        assertEquals(1200, retryPayload.getInt("max_tokens"))
        assertEquals(false, retryPayload.getJSONObject("chat_template_kwargs").getBoolean("thinking"))
    }

    @Test
    fun queryRouting_blocksTaskInstructionsAndOverlayControllerUsesPageExtraction() {
        val goal = "Compare best Android smartphones under $300 in 2026 across 4 websites and create a comparison report"
        assertTrue(DocumentExtractionRouter.isTaskInstructionQuery(goal, goal))
        assertTrue(DocumentExtractionRouter.isTaskInstructionQuery("Compare smartphones across four websites and verify against official manufacturer product page", goal))
        assertFalse(DocumentExtractionRouter.isTaskInstructionQuery("POCO X7 battery processor", goal))
        assertEquals("price processor ram storage battery display", DocumentExtractionRouter.deriveSafeFallbackQuery(goal))

        val overlay = OverlayInfo(
            id = 1,
            kind = de.baumann.browser.ai.model.OverlayKind.PAYWALL,
            containerSelector = "iframe#paywall",
            viewportCoverage = 0.92f,
            blocksCenter = true,
            textPreview = "Subscribe to Tom's Guide"
        )
        val snap = DomSnapshot(url = "https://www.tomsguide.com/best-cheap-phones", overlayInfos = listOf(overlay))
        val controller = OverlayController()
        val testedAllButExtract = setOf(
            de.baumann.browser.ai.model.EscalationStrategy.ACCESSIBLE_ROLE_LOOKUP,
            de.baumann.browser.ai.model.EscalationStrategy.DOM_OVERLAY_INSPECTION,
            de.baumann.browser.ai.model.EscalationStrategy.UNLABELED_SVG_INSPECTION,
            de.baumann.browser.ai.model.EscalationStrategy.VISUAL_TARGETING,
            de.baumann.browser.ai.model.EscalationStrategy.KEYBOARD_OR_OUTSIDE_CLICK
        )
        val plan = controller.planResolution(snap, testedAllButExtract, requestedGoal = goal)
        assertNotNull(plan.action)
        assertEquals(BrowserOperation.EXTRACT_PAGE_CONTENT, plan.action!!.operation)
        assertTrue(plan.action!!.arguments.isEmpty())
    }

    @Test
    fun blockedSourcesAndFreshnessMismatch_trackedAndPersistedCleanly() {
        val orch = ResearchOrchestrator(minDistinctSources = 4, clock = { 1_700_000_000_000L })
        orch.startTask("Compare best Android smartphones under $300 in 2026 across 4 websites")

        val staleUrl = "https://www.androidcentral.com/best-cheap-android-phones-2025"
        orch.recordSourceVisited(staleUrl, "Best cheap Android phones of 2025", tabIndex = 1)
        orch.recordContentInspected(staleUrl, "Best cheap Android phones of 2025", tabIndex = 1)
        orch.recordEvidence(staleUrl, "POCO X7", "Xiaomi POCO X7", "POCO X7 has 5110mAh battery")

        val blockedUrl = "https://www.tomsguide.com/phones/best-cheap-phones"
        orch.recordSourceVisited(blockedUrl, "Best cheap phones", tabIndex = 2)
        orch.recordSourceBlocked(blockedUrl, "BLOCKED_OVERLAY_IFRAME")

        // Blocked iframe source is excluded from distinct, inspected, and uninspected sets
        assertFalse(orch.ledger.distinctHosts.contains("tomsguide.com"))
        assertFalse(orch.ledger.inspectedHosts.contains("tomsguide.com"))
        assertTrue(orch.ledger.uninspectedSources.none { it.host == "tomsguide.com" })
        assertEquals(1, orch.ledger.blockedSources.size)

        // Extraction gate refuses extracting from blocked source
        val gate = orch.checkExtractionAllowed(blockedUrl, "phone specs")
        assertFalse(gate.allowed)
        assertTrue(gate.reason.contains("blocked", ignoreCase = true))

        // Freshness mismatch flags 2025 article against 2026 goal
        val ac = orch.ledger.visitedSources.first { it.host == "androidcentral.com" }
        assertTrue(ac.freshnessNote.contains("2025"))
        assertTrue(ac.freshnessNote.contains("2026"))

        val prompt = orch.ledger.toPromptSummary()
        assertTrue(prompt.contains("BLOCKED:BLOCKED_OVERLAY_IFRAME"))
        assertTrue(prompt.contains("STALE_YEAR:2025"))

        val report = orch.generateComparisonReport()
        assertTrue(report.contains("Blocked: 1"))
        assertTrue(report.contains("tomsguide.com"))
        assertTrue(report.contains("Freshness Warnings"))

        // Round-trip through TaskCheckpointStore
        val tempFile = File.createTempFile("sky_ctx_v5_", ".json").apply { deleteOnExit() }
        val store = TaskCheckpointStore(tempFile)
        val task = AgentTask(goal = orch.ledger.mainObjective, status = TaskStatus.RUNNING)
        store.save(task, listOf(ChatMessage(role = MessageRole.USER, text = task.goal)), orch.ledger)

        val loaded = store.load().ledger
        assertNotNull(loaded)
        assertEquals(1, loaded!!.blockedSources.size)
        assertEquals("BLOCKED_OVERLAY_IFRAME", loaded.blockedSources.first().blockedReason)
        assertEquals(1, loaded.evidenceRecords.size)
        assertEquals("Xiaomi POCO X7", loaded.evidenceRecords.first().sectionAnchor)
        assertTrue(loaded.visitedSources.first { it.host == "androidcentral.com" }.freshnessNote.contains("2025"))
    }
}

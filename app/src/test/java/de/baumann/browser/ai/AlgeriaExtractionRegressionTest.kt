package de.baumann.browser.ai

import de.baumann.browser.ai.agent.AgentPromptPolicy
import de.baumann.browser.ai.browser.BrowserActionHelpers
import de.baumann.browser.ai.model.ActionSurface
import de.baumann.browser.ai.model.AgentStep
import de.baumann.browser.ai.model.DomSnapshot
import de.baumann.browser.ai.model.ExtractionOutcome
import de.baumann.browser.ai.model.HeadingNode
import de.baumann.browser.ai.model.VerificationStatus
import de.baumann.browser.ai.research.ResearchOrchestrator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression suite for the Wikipedia "Algeria" extraction & looping bug:
 * 1. Leaked MediaWiki TemplateStyles CSS (.mw-parser-output .ambox{...}, @media{...})
 *    must be stripped while preserving real prose.
 * 2. SourceGate must NOT block single-site tasks with "switch to another source"
 *    while preserving strict multi-site enforcement.
 * 3. AgentPromptPolicy must surface LATEST EXTRACTED CONTENT and extraction resultSummary
 *    back to the planner so it answers directly instead of re-extracting blindly.
 */
class AlgeriaExtractionRegressionTest {

    private val algeriaUrl = "https://en.wikipedia.org/wiki/Algeria"
    private val algeriaGoal =
        "Go to Wikipedia, search for \"Algeria\", open the article, scroll to the History section, and report the first sentence under it. Do not use OCR unless the page text is unavailable."

    @Test
    fun sanitizeExtractedText_stripsTemplateStylesAndMediaBlocksPreservingProse() {
        val raw = """
            History
            .mw-parser-output .ambox{border:1px solid var(--border-color-base,#a2a9b1);border-left:10px solid #36c;background-color:var(--background-color-neutral-subtle,#f8f9fa);box-sizing:border-box}
            @media all and (max-width:720px){.mw-parser-output .ambox{margin:0 1em}.mw-parser-output .hatnote{font-style:italic}}
            <style>.mw-parser-output .hidden{display:none}</style>
            The earliest evidence of hominid occupation in Algeria dates back to 2.4 million years ago at Ain Hanech.
            Subsequent cultures developed stone tools across North Africa.
        """.trimIndent()

        val cleaned = BrowserActionHelpers.sanitizeExtractedText(raw)
        assertFalse("Must strip .mw-parser-output CSS block", cleaned.contains(".mw-parser-output"))
        assertFalse("Must strip ambox border declarations", cleaned.contains("border-color-base"))
        assertFalse("Must strip nested @media block", cleaned.contains("@media"))
        assertFalse("Must strip inline <style> tag", cleaned.contains("<style>"))
        assertTrue("Must preserve History heading", cleaned.contains("History"))
        assertTrue(
            "Must preserve first prose sentence",
            cleaned.contains("The earliest evidence of hominid occupation in Algeria dates back to 2.4 million years ago at Ain Hanech.")
        )
        assertTrue(
            "Must preserve second prose sentence",
            cleaned.contains("Subsequent cultures developed stone tools across North Africa.")
        )
    }

    @Test
    fun sanitizeExtractedText_preservesNormalTextAndHandlesBlankInput() {
        assertEquals("", BrowserActionHelpers.sanitizeExtractedText("   \n  "))
        val plain = "Algeria is a country in the Maghreb region of North Africa."
        assertEquals(plain, BrowserActionHelpers.sanitizeExtractedText(plain))
    }

    @Test
    fun sourceGate_singleSiteWikipediaTask_allowsFollowUpQueriesAndAvoidsSwitchSourceWording() {
        val orchestrator = ResearchOrchestrator()
        orchestrator.startTask(algeriaGoal)
        assertFalse("Wikipedia Algeria task must be single-site", orchestrator.ledger.isMultiSiteResearch)

        orchestrator.recordSourceVisited(algeriaUrl, "Algeria - Wikipedia", tabIndex = 0)
        orchestrator.recordContentInspected(algeriaUrl, "Algeria - Wikipedia", tabIndex = 0)

        val firstExcerpt = "History\nThe earliest evidence of hominid occupation in Algeria dates back to 2.4 million years ago."
        assertEquals(
            ExtractionOutcome.NEW_CONTENT,
            orchestrator.recordExtractionAttemptDetailed(algeriaUrl, "History", firstExcerpt)
        )
        // First duplicate content recorded
        assertEquals(
            ExtractionOutcome.DUPLICATE_CONTENT,
            orchestrator.recordExtractionAttemptDetailed(algeriaUrl, "History", firstExcerpt)
        )

        // Single-site distinct keyword query MUST still be allowed (previously blocked with "switch to another source").
        val followUpGate = orchestrator.checkExtractionAllowed(algeriaUrl, "earliest hominid occupation algeria")
        assertTrue("Single-site follow-up find_in_document should be allowed", followUpGate.allowed)

        // Second consecutive identical extraction triggers gentle stop referencing LATEST EXTRACTED CONTENT (never multi-site wording).
        assertEquals(
            ExtractionOutcome.DUPLICATE_CONTENT,
            orchestrator.recordExtractionAttemptDetailed(algeriaUrl, "History", firstExcerpt)
        )
        val repeatGate = orchestrator.checkExtractionAllowed(algeriaUrl, "History")
        assertFalse("Repeated identical content 2x should stop redundant extraction", repeatGate.allowed)
        assertFalse(
            "Single-site gate must NOT tell agent to switch to another source: ${repeatGate.reason} | ${repeatGate.recommendedAction}",
            repeatGate.reason.contains("switch to another source", ignoreCase = true) ||
                repeatGate.recommendedAction.contains("switch to another source", ignoreCase = true)
        )
        assertTrue(
            "Single-site gate should reference LATEST EXTRACTED CONTENT",
            repeatGate.reason.contains("LATEST EXTRACTED CONTENT") ||
                repeatGate.recommendedAction.contains("LATEST EXTRACTED CONTENT")
        )
    }

    @Test
    fun sourceGate_multiSiteResearch_stillEnforcesNearDuplicateBlocking() {
        val orchestrator = ResearchOrchestrator()
        orchestrator.startTask("Compare the best 4 budget smartphones under $500 across multiple review sites with price, RAM, and battery specs.")
        assertTrue("Comparison task should enable multi-site research", orchestrator.ledger.isMultiSiteResearch)

        val siteUrl = "https://example-review.com/budget-phones-2026"
        orchestrator.recordSourceVisited(siteUrl, "Best Budget Phones", tabIndex = 0)
        orchestrator.recordContentInspected(siteUrl, "Best Budget Phones", tabIndex = 0)

        val excerpt = "Pixel 8a costs $499 with 8GB RAM and a 4492 mAh battery."
        orchestrator.recordExtractionAttemptDetailed(siteUrl, "budget phone battery specs", excerpt)
        // Record duplicate query/content to ensure near-duplicate gate activates on multi-site task.
        val gate = orchestrator.checkExtractionAllowed(siteUrl, "budget phone battery specs")
        assertFalse("Multi-site near-duplicate extraction must remain blocked", gate.allowed)
        assertTrue(
            "Multi-site gate should advise using another keyword or switching source",
            gate.reason.contains("switch to another source", ignoreCase = true)
        )
    }

    @Test
    fun promptPolicy_surfacesLatestExtractedContentAndExtractionResultSummary() {
        val snapshot = DomSnapshot(
            url = algeriaUrl,
            title = "Algeria - Wikipedia",
            scrollY = 4404,
            maxScrollY = 12000,
            docHeight = 12800,
            viewportWidth = 1080,
            viewportHeight = 800,
            visibleText = "History",
            headings = listOf("Algeria", "History"),
            headingNodes = listOf(
                HeadingNode(level = 1, text = "Algeria", selector = "#firstHeading", top = 80f, inViewport = false),
                HeadingNode(level = 2, text = "History", selector = "#History", top = 4404f, inViewport = true)
            ),
            readyState = "complete"
        )
        val firstSentence = "The earliest evidence of hominid occupation in Algeria dates back to 2.4 million years ago at Ain Hanech."
        val extractStep = AgentStep(
            index = 4,
            surface = ActionSurface.BROWSER,
            actionName = "EXTRACT_SECTION",
            arguments = mapOf("heading" to "History"),
            resultSummary = "Extracted 620 chars section='History' (0..620): History $firstSentence",
            verificationStatus = VerificationStatus.VERIFIED,
            verificationDetail = "Section extracted cleanly"
        )
        val prompt = AgentPromptPolicy.buildObservationPrompt(
            goal = algeriaGoal,
            snapshot = snapshot,
            recentSteps = listOf(extractStep),
            stepNumber = 5,
            maxSteps = 40,
            lastExtractedContent = "[EXTRACT_SECTION 'History' (0..620/39201)]\nHistory\n$firstSentence"
        )

        assertTrue(
            "Prompt must include LATEST EXTRACTED CONTENT header",
            prompt.contains("LATEST EXTRACTED CONTENT (already read — answer with complete_task if sufficient):")
        )
        assertTrue(
            "Prompt must include actual extracted prose inside observation",
            prompt.contains(firstSentence)
        )
        assertTrue(
            "RECENT ACTIONS must show extraction resultSummary preview rather than only short verificationDetail",
            prompt.contains("Extracted 620 chars section='History'")
        )
    }
}

package de.baumann.browser.ai

import de.baumann.browser.ai.model.DomSnapshot
import de.baumann.browser.ai.runtime.LoginAuthTracker
import de.baumann.browser.ai.runtime.TaskMemoryGuard
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Reproduces the exact Product Hunt false-completion and LoginAuth false-positive
 * bug exposed when starting a new task while an old task's page is still open.
 */
class TaskIsolationRegressionTest {

    private val productHuntGoal =
        "Go to Product Hunt, find today's top product, open its page, and report its name, tagline, upvote count, and the first commenter's name. If a signup popup blocks you, close it once and continue. Do not repeat any action that gives no new information."

    @Test
    fun loginAuthTracker_doesNotTriggerOnSignupPopupDismissInstruction() {
        assertFalse(
            "Mentioning 'signup popup' to close it must NOT activate login/account workflow",
            LoginAuthTracker.isLoginVerificationGoal(productHuntGoal)
        )
        assertTrue(
            "Real login goals must still activate LoginAuthTracker",
            LoginAuthTracker.isLoginVerificationGoal("Log in to my account and verify my email address")
        )
        assertTrue(
            "Real sign-up goals must still activate LoginAuthTracker",
            LoginAuthTracker.isLoginVerificationGoal("Sign up for a new account on example.com")
        )
    }

    @Test
    fun taskMemory_ignoresOldTaskPageAndRequiresTargetSiteDetailPageAndAllFields() {
        val guard = TaskMemoryGuard(defaultMaxSteps = 20)
        val staleGithubUrl = "https://github.com/astral-sh/uv"

        // First task completes on GitHub
        guard.startTask("Go to GitHub Trending and report name, description, stars, and latest release.")
        guard.recordField("name", "astral-sh/uv", staleGithubUrl)
        guard.recordField("stars", "45,210", staleGithubUrl)
        assertTrue(guard.fields().isNotEmpty())

        // Start brand-new Product Hunt task while browser is STILL on stale GitHub page!
        guard.startTask(productHuntGoal, maxSteps = 20, initialUrl = staleGithubUrl)
        assertTrue("Previous task fields must be wiped", guard.fields().isEmpty())
        assertTrue("Previous task facts must be wiped", guard.facts().isEmpty())
        assertEquals(
            setOf("name", "tagline", "upvote_count", "first_commenter"),
            guard.requiredFieldKeys()
        )
        assertTrue(
            "Target site hints must include producthunt",
            "producthunt" in TaskMemoryGuard.parseTargetSiteHints(productHuntGoal)
        )

        // Harvesting the leftover GitHub page must save 0 facts and MUST NOT complete the Product Hunt task!
        val staleSnap = DomSnapshot(
            url = staleGithubUrl,
            title = "astral-sh/uv: Python package manager",
            headings = listOf("astral-sh/uv"),
            visibleText = "astral-sh/uv An extremely fast Python package manager. 45,210 stars.",
            readyState = "complete"
        )
        val staleHarvest = guard.harvestVisiblePageFacts(staleSnap)
        assertEquals("Old task page must be completely ignored", 0, staleHarvest.addedCount)
        assertTrue("Old task page must not populate new task fields", guard.fields().isEmpty())
        assertFalse("Must NEVER complete on old task page before visiting Product Hunt", guard.evaluateCompletion().isComplete)

        // Product Hunt homepage alone must NOT complete (needs detail page + all 4 fields)
        val phHome = DomSnapshot(
            url = "https://www.producthunt.com/",
            title = "Product Hunt — The best new products in tech",
            headings = listOf("Top Products Launching Today", "Acme AI"),
            visibleText = "Acme AI\nTagline: Build apps in minutes\n412 upvotes",
            readyState = "complete"
        )
        guard.harvestVisiblePageFacts(phHome)
        assertFalse("Homepage alone must NOT complete when goal asks to open its page and get first commenter", guard.evaluateCompletion().isComplete)

        // Opening the actual product detail page with all 4 facts DOES complete cleanly!
        val phProduct = DomSnapshot(
            url = "https://www.producthunt.com/products/acme-ai",
            title = "Acme AI - Product Hunt",
            headings = listOf("Acme AI"),
            visibleText = "Acme AI\nTagline: Build apps in minutes\n412 upvotes\nFirst commenter: Sarah Chen\nLove this launch!",
            readyState = "complete"
        )
        guard.harvestVisiblePageFacts(phProduct)
        val completion = guard.evaluateCompletion()
        assertTrue("Should complete once detail page yields all 4 fields", completion.isComplete)
        assertTrue(completion.reportText.contains("Acme AI"))
        assertTrue(completion.reportText.contains("Build apps in minutes"))
        assertTrue(completion.reportText.contains("412"))
        assertTrue(completion.reportText.contains("Sarah Chen"))
    }
}

package de.baumann.browser.ai

import de.baumann.browser.ai.browser.JsonPageParser
import de.baumann.browser.ai.model.DomElement
import de.baumann.browser.ai.model.DomSnapshot
import de.baumann.browser.ai.model.VerificationResult
import de.baumann.browser.ai.runtime.TaskMemoryGuard
import de.baumann.browser.ai.shizuku.ShizukuConnection
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Reproduces the GitHub Trending loop and verifies that code-level enforcement
 * makes loops impossible: URL normalization, once-per-page extraction, JSON/API
 * parsing, router pre-execute blocking, strict progress, and immediate completion.
 */
class GitHubTrendingLoopTest {

    @Test
    fun canonicalUrl_normalizesCaseTrailingSlashTrackingFragmentsAndDefaults() {
        val a = TaskMemoryGuard.canonicalUrl("https://WWW.GITHUB.COM/Trending/?since=daily&utm_source=feed&fbclid=xyz123&page=1#top")
        val b = TaskMemoryGuard.canonicalUrl("https://github.com/trending")
        val c = TaskMemoryGuard.canonicalUrl("https://github.com/trending/?ref=nav&sort=default")
        assertEquals("https://github.com/trending", a)
        assertEquals(a, b)
        assertEquals(a, c)

        // Non-default meaningful query params preserved and sorted canonically.
        val q1 = TaskMemoryGuard.canonicalUrl("https://github.com/trending?spoken_language_code=en&since=weekly&utm_medium=x")
        val q2 = TaskMemoryGuard.canonicalUrl("https://github.com/trending/?since=weekly&spoken_language_code=en")
        assertEquals(q1, q2)
        assertTrue(q1.contains("since=weekly"))
        assertFalse(q1.contains("utm_medium"))
    }

    @Test
    fun jsonPageParser_parsesFullApiBodyAndSearchesKeysDirectly() {
        val apiJson = """
            {
              "url": "https://api.github.com/repos/astral-sh/uv/releases/latest",
              "tag_name": "0.6.10",
              "name": "uv 0.6.10",
              "published_at": "2027-01-01T10:15:00Z",
              "body": "Performance improvements for wheel resolution."
            }
        """.trimIndent()

        assertTrue(JsonPageParser.looksLikeJson(apiJson, "https://api.github.com/repos/astral-sh/uv/releases/latest"))
        val parsed = JsonPageParser.parseBody(apiJson, "https://api.github.com/repos/astral-sh/uv/releases/latest")
        assertTrue(parsed.isJson)
        assertEquals("0.6.10", JsonPageParser.findFirstValue(parsed.entries, setOf("tag_name")))
        assertEquals("uv 0.6.10", JsonPageParser.findFirstValue(parsed.entries, setOf("name")))

        val searchOut = JsonPageParser.searchEntries(apiJson, listOf("tag_name", "published_at"))
        assertTrue(searchOut.contains("[json:tag_name] 0.6.10"))
        assertTrue(searchOut.contains("[json:published_at]"))
    }

    @Test
    fun githubTrendingLoop_collectsAllFourFieldsStopsImmediatelyAndBlocksRevisitsWithoutTouchingBrowser() = runBlocking {
        val guard = TaskMemoryGuard(defaultMaxSteps = 15)
        val goal = "Go to GitHub Trending, find the top trending repository, and report its name, description, stars, and latest release."
        guard.startTask(goal)
        assertEquals(setOf("name", "description", "stars", "latest_release"), guard.requiredFieldKeys())

        var browserCalls = 0
        val router = HybridActionRouter(
            shizuku = ShizukuConnection {},
            browserExecutor = BrowserActionExecutor { action ->
                browserCalls++
                ActionResult.Success("Executed ${action.operation}")
            },
            deviceExecutor = DeviceActionExecutor { ActionResult.Failed("unused") },
            preExecuteGuard = { action -> guard.rejectIfForbidden(action) }
        )

        // Step 1: Load GitHub Trending (with tracking params & default query)
        val trendingSnap = DomSnapshot(
            url = "https://github.com/trending?since=daily&utm_source=mobile#list",
            title = "Trending repositories on GitHub today",
            headings = listOf("Trending", "astral-sh/uv"),
            visibleText = "astral-sh/uv An extremely fast Python package and project manager, written in Rust. 45,210 stars today.",
            elements = listOf(
                DomElement(
                    id = 1,
                    tag = "a",
                    role = "link",
                    label = "astral-sh/uv releases",
                    text = "astral-sh/uv releases",
                    href = "https://api.github.com/repos/astral-sh/uv/releases/latest",
                    inputType = "",
                    selector = "a.releases",
                    disabled = false,
                    isSensitive = false,
                    left = 0f,
                    top = 0f,
                    right = 200f,
                    bottom = 40f,
                    normX = 0.1f,
                    normY = 0.1f
                )
            ),
            readyState = "complete"
        )
        val harvestedTrending = guard.harvestVisiblePageFacts(trendingSnap)
        assertTrue(harvestedTrending.addedCount > 0)
        assertEquals("astral-sh/uv", guard.fields()["name"])
        assertEquals("45,210", guard.fields()["stars"])
        assertNotNull(guard.fields()["description"])
        assertTrue(guard.links().containsKey("https://api.github.com/repos/astral-sh/uv/releases/latest"))
        assertFalse("Latest release still missing — must not finish early", guard.evaluateCompletion().isComplete)

        // Attempting to revisit a URL variant of Trending MUST be rejected WITHOUT touching browser.
        val revisitTrending = AgentAction.Browser(
            BrowserOperation.NAVIGATE,
            mapOf("url" to "https://WWW.GITHUB.COM/trending/?page=1&ref=top")
        )
        val beforeBlockedCalls = browserCalls
        val revisitResult = router.execute(revisitTrending)
        assertTrue("Revisit must return ActionResult.Rejected", revisitResult is ActionResult.Rejected)
        assertEquals("Blocked action must NEVER touch the browser", beforeBlockedCalls, browserCalls)

        // Attempting to re-extract Trending page body MUST be rejected WITHOUT touching browser.
        val reExtractTrending = AgentAction.Browser(BrowserOperation.EXTRACT_PAGE_CONTENT, emptyMap())
        val reExtractRes = router.execute(reExtractTrending)
        assertTrue("Re-extract on already-extracted page must return Rejected", reExtractRes is ActionResult.Rejected)
        assertEquals("Blocked re-extract must NEVER touch the browser", beforeBlockedCalls, browserCalls)

        // Step 2: Open GitHub Releases JSON API page
        val navReleases = AgentAction.Browser(
            BrowserOperation.NAVIGATE,
            mapOf("url" to "https://api.github.com/repos/astral-sh/uv/releases/latest")
        )
        val releasesRes = router.execute(navReleases)
        assertTrue(releasesRes is ActionResult.Success)
        assertEquals(1, browserCalls)

        val releasesJsonSnap = DomSnapshot(
            url = "https://api.github.com/repos/astral-sh/uv/releases/latest",
            title = "",
            visibleText = """
                {
                  "tag_name": "0.6.10",
                  "name": "uv 0.6.10",
                  "published_at": "2027-01-01T08:00:00Z"
                }
            """.trimIndent(),
            readyState = "complete"
        )
        val ver = VerificationResult(passed = true, expected = "loaded", actual = "Loaded JSON API", confidence = 0.95f, stateChanged = true)
        val prog = guard.recordAfterAction(navReleases, releasesRes, trendingSnap, releasesJsonSnap, ver)
        assertTrue("Opening JSON API page that yields latest_release IS progress", prog.madeProgress)

        // Hard completion gate fires immediately with all 4 facts!
        val completion = guard.evaluateCompletion()
        assertTrue("Must stop immediately once all 4 requested facts are collected", completion.isComplete)
        assertTrue(completion.reportText.contains("astral-sh/uv"))
        assertTrue(completion.reportText.contains("45,210"))
        assertTrue(completion.reportText.contains("0.6.10"))

        // Attempting to revisit releases API page with tracking param MUST be rejected WITHOUT touching browser.
        val revisitReleases = router.execute(
            AgentAction.Browser(
                BrowserOperation.NAVIGATE,
                mapOf("url" to "https://api.github.com/repos/astral-sh/uv/releases/latest/?utm_campaign=verify#top")
            )
        )
        assertTrue(revisitReleases is ActionResult.Rejected)
        assertEquals("No extra browser call permitted after completion/extraction", 1, browserCalls)
    }

    @Test
    fun strategyAndStepCaps_doNotCountNavigationOrScrollAloneAsProgress() {
        val guard = TaskMemoryGuard(defaultMaxSteps = 6)
        guard.startTask("Find the hidden release date.")

        val snap = DomSnapshot(
            url = "https://example.com/app",
            title = "App",
            visibleText = "General welcome page without the requested release date.",
            readyState = "complete"
        )
        guard.harvestVisiblePageFacts(snap)

        val okStateChange = VerificationResult(passed = true, expected = "ok", actual = "scrolled", confidence = 0.9f, stateChanged = true)
        val scrollAction = AgentAction.Browser(BrowserOperation.SCROLL, mapOf("direction" to "down"))
        val p1 = guard.recordAfterAction(scrollAction, ActionResult.Success("y 0->500"), snap, snap.copy(scrollY = 500), okStateChange)
        assertFalse("Scrolling alone without new facts must NOT count as progress", p1.madeProgress)
        val p2 = guard.recordAfterAction(scrollAction, ActionResult.Success("y 500->1000"), snap.copy(scrollY = 500), snap.copy(scrollY = 1000), okStateChange)
        assertFalse(p2.madeProgress)
        assertTrue("SCROLL strategy must be banned after 2 no-progress attempts", "SCROLL" in guard.bannedStrategyKeys())
        assertFalse(guard.checkBeforeAction(scrollAction, snap.url).allowed)
    }
}

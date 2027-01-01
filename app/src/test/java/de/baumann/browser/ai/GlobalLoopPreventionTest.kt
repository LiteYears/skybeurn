package de.baumann.browser.ai

import de.baumann.browser.ai.agent.AgentPromptPolicy
import de.baumann.browser.ai.model.DomSnapshot
import de.baumann.browser.ai.model.VerificationResult
import de.baumann.browser.ai.runtime.TaskMemoryGuard
import de.baumann.browser.ai.verification.ResultVerifier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Site-agnostic regression tests for TaskMemoryGuard, ResultVerifier tab-switch
 * honesty, and AgentPromptPolicy observe-extract-save-act ordering.
 */
class GlobalLoopPreventionTest {

    @Test
    fun harvestBeforeActing_savesVisibleFactsAndBlocksReNavigatingCurrentExtractedPage() {
        val guard = TaskMemoryGuard()
        guard.startTask("Find the quarterly revenue and CEO quote on the news article.")

        val snap = DomSnapshot(
            url = "https://news.example.com/q4-earnings#top",
            title = "Acme Corp Q4 Earnings Report",
            visibleText = "Acme Corp reported quarterly revenue of $4.2 billion in Q4. CEO Jane Doe said growth exceeded expectations across every region.",
            readyState = "complete"
        )
        val saved = guard.harvestVisiblePageFacts(snap)
        assertTrue("Should save visible page facts before acting", saved.addedCount > 0)
        assertTrue(guard.facts().any { it.contains("4.2 billion") })

        // Attempting to navigate again to the exact same canonical page should be blocked.
        val navSame = AgentAction.Browser(
            BrowserOperation.NAVIGATE,
            mapOf("url" to "https://news.example.com/q4-earnings#summary")
        )
        val decision = guard.checkBeforeAction(navSame, snap.url)
        assertFalse("Must not navigate away/reload already-extracted page", decision.allowed)
    }

    @Test
    fun permanentBanlist_forbidsElementUrlAndTabAfterTwoNoProgressAttempts() {
        val guard = TaskMemoryGuard()
        guard.startTask("Open the pricing details and check the annual plan cost.")

        val pageA = DomSnapshot(
            url = "https://shop.example.com/product",
            title = "Product Page",
            visibleText = "Standard product overview text with specs and warranty details for customers.",
            readyState = "complete"
        )
        guard.harvestVisiblePageFacts(pageA)

        // 1. Click same element twice with no change -> element & action banned permanently.
        val clickAction = AgentAction.Browser(
            BrowserOperation.CLICK_ELEMENT,
            mapOf("elementId" to "42", "text" to "Specs")
        )
        val failVer = VerificationResult(passed = false, expected = "change", actual = "No DOM change", confidence = 0.9f, stateChanged = false)
        val r1 = guard.recordAfterAction(clickAction, ActionResult.Success("dispatched"), pageA, pageA, failVer)
        assertFalse(r1.madeProgress)
        assertTrue(guard.checkBeforeAction(clickAction, pageA.url).allowed)

        val r2 = guard.recordAfterAction(clickAction, ActionResult.Success("dispatched"), pageA, pageA, failVer)
        assertFalse(r2.madeProgress)
        assertNotNull(r2.newlyBannedItem)
        val clickCheck = guard.checkBeforeAction(clickAction, "https://other.example.com/page")
        assertFalse("Banned element/action must stay forbidden even on a new page", clickCheck.allowed)
        assertTrue(clickCheck.isHardStop)

        // 2. Switching back to an already-seen/extracted tab twice without new info -> tab banned permanently.
        val switchTab0 = AgentAction.Browser(BrowserOperation.SWITCH_TAB, mapOf("index" to "0"))
        val noChangeTabVer = VerificationResult(passed = true, expected = "tab switch", actual = "Switched", confidence = 0.6f, stateChanged = false)
        val t1 = guard.recordAfterAction(switchTab0, ActionResult.Success("Switched to tab 0"), pageA, pageA, noChangeTabVer)
        assertFalse("Re-opening already-seen tab must NOT count as progress", t1.madeProgress)
        val t2 = guard.recordAfterAction(switchTab0, ActionResult.Success("Switched to tab 0"), pageA, pageA, noChangeTabVer)
        assertFalse(t2.madeProgress)
        assertTrue("Tab 0 must be permanently banned after 2 no-progress switches", 0 in guard.bannedTabs())
        assertFalse(guard.checkBeforeAction(switchTab0, pageA.url).allowed)

        // 3. Re-navigating to the same already-seen URL twice without new info -> URL banned permanently.
        val navOld = AgentAction.Browser(BrowserOperation.NAVIGATE, mapOf("url" to "https://news.example.com/story-1"))
        val storySnap = DomSnapshot(
            url = "https://news.example.com/story-1",
            title = "Story 1",
            visibleText = "Story 1 full headline and body text already captured previously in this session.",
            readyState = "complete"
        )
        guard.harvestVisiblePageFacts(storySnap)
        val navVer = VerificationResult(passed = true, expected = "loaded", actual = "Loaded", confidence = 0.8f, stateChanged = true)
        val u1 = guard.recordAfterAction(navOld, ActionResult.Success("Loaded"), pageA, storySnap, navVer)
        assertFalse("Re-opening already-seen story must NOT count as progress", u1.madeProgress)
        val u2 = guard.recordAfterAction(navOld, ActionResult.Success("Loaded"), pageA, storySnap, navVer)
        assertFalse(u2.madeProgress)
        assertFalse(guard.checkBeforeAction(navOld, pageA.url).allowed)
    }

    @Test
    fun budgetWarningHardStop_permanentlyForbidsActionForRestOfTask() {
        val guard = TaskMemoryGuard()
        guard.startTask("Find release notes for version 3.2.")

        val action = AgentAction.Browser(BrowserOperation.EXTRACT_SECTION, mapOf("heading" to "Release notes"))
        guard.hardStopAction(action, "Repeated extraction budget reached (2/2)")

        val check = guard.checkBeforeAction(action, "https://docs.example.com/v3")
        assertFalse("Budget warning must enforce a HARD STOP for that action", check.allowed)
        assertTrue(check.isHardStop)
        assertTrue(check.reason.contains("HARD STOP"))
    }

    @Test
    fun twoFailedStrategies_triggersCleanStuckStopWithCollectedFactsAndBlocker() {
        val guard = TaskMemoryGuard()
        guard.startTask("Find the hidden enterprise pricing tier.")

        val snap = DomSnapshot(
            url = "https://vendor.example.com/pricing",
            title = "Vendor Pricing",
            visibleText = "Starter plan costs $19 per month. Pro plan costs $49 per month. Contact sales for enterprise pricing.",
            readyState = "complete"
        )
        guard.harvestVisiblePageFacts(snap)

        val noChange = VerificationResult(passed = false, expected = "change", actual = "Blocked by wall", confidence = 0.9f, stateChanged = false)
        val clickAction = AgentAction.Browser(BrowserOperation.CLICK_ELEMENT, mapOf("elementId" to "7"))
        val scrollAction = AgentAction.Browser(BrowserOperation.SCROLL, mapOf("direction" to "down"))

        // 2 clicks + 2 scrolls = 2 distinct failed strategies & 4 no-progress actions.
        guard.recordAfterAction(clickAction, ActionResult.Success("clicked"), snap, snap, noChange)
        guard.recordAfterAction(clickAction, ActionResult.Success("clicked"), snap, snap, noChange)
        guard.recordAfterAction(scrollAction, ActionResult.Failed("scroll stuck"), snap, snap, noChange)
        guard.recordAfterAction(scrollAction, ActionResult.Failed("scroll stuck"), snap, snap, noChange)

        val stop = guard.evaluateStuckStop("enterprise pricing hidden behind sales gate")
        assertTrue("Must stop cleanly after 2 different failed strategies", stop.shouldStop)
        assertTrue("Stop report must include collected facts", stop.reportText.contains("Starter plan"))
        assertTrue("Stop report must include blocker", stop.reportText.contains("sales gate"))
    }

    @Test
    fun resultVerifier_switchTabAndListTabsDoNotFakeStateChanged() {
        val verifier = ResultVerifier()
        val snap = DomSnapshot(url = "https://example.com/a", title = "A", visibleText = "Same page", activeTabIndex = 0)
        val sameTabAfter = snap.copy(activeTabIndex = 1) // different tab index, identical page/story

        val switchRes = verifier.verify(
            AgentAction.Browser(BrowserOperation.SWITCH_TAB, mapOf("index" to "1")),
            ActionResult.Success("Switched to tab 1"),
            snap,
            sameTabAfter
        )
        assertFalse("Switching to identical URL/title/text must not claim stateChanged", switchRes.stateChanged)

        val listRes = verifier.verify(
            AgentAction.Browser(BrowserOperation.LIST_TABS, emptyMap()),
            ActionResult.Success("2 tabs open"),
            snap,
            snap
        )
        assertFalse("LIST_TABS must never claim stateChanged", listRes.stateChanged)

        val newTabAfter = DomSnapshot(url = "https://example.com/b", title = "B", visibleText = "Different story", activeTabIndex = 1)
        val changedSwitch = verifier.verify(
            AgentAction.Browser(BrowserOperation.SWITCH_TAB, mapOf("index" to "1")),
            ActionResult.Success("Switched to tab 1"),
            snap,
            newTabAfter
        )
        assertTrue("Switching to a different URL/title/text IS stateChanged", changedSwitch.stateChanged)
    }

    @Test
    fun promptPolicy_enforcesObserveExtractSaveActOrderAndShowsTaskMemory() {
        val sys = AgentPromptPolicy.buildSystemPrompt(deviceAgentEnabled = false, shizukuStatus = "Unavailable")
        assertTrue(sys.contains("OBSERVE -> EXTRACT -> SAVE FACTS -> ACT ONCE -> VERIFY CHANGE -> DECIDE IF DONE"))
        assertTrue(sys.contains("HARD STOP"))

        val guard = TaskMemoryGuard()
        guard.startTask("Find the conference date.")
        val snap = DomSnapshot(
            url = "https://conf.example.com",
            title = "DevConf 2027",
            visibleText = "DevConf 2027 takes place on October 14 in Berlin.",
            readyState = "complete"
        )
        guard.harvestVisiblePageFacts(snap)
        val memBlock = guard.toPromptBlock(outstandingObjectives = emptyList(), allObjectivesCompleted = true)
        assertEquals(true, memBlock.contains("TASK MEMORY"))
        assertTrue(memBlock.contains("October 14"))
        assertTrue(memBlock.contains("STOP AND REPORT IMMEDIATELY"))

        val prompt = AgentPromptPolicy.buildObservationPrompt(
            goal = "Find the conference date.",
            snapshot = snap,
            recentSteps = emptyList(),
            stepNumber = 2,
            taskMemoryBlock = memBlock
        )
        assertTrue(prompt.contains("TASK MEMORY"))
        assertTrue(prompt.contains("October 14"))
    }
}

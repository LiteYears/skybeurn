package de.baumann.browser.ai

import de.baumann.browser.ai.model.DomSnapshot
import de.baumann.browser.ai.verification.ResultVerifier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ResultVerifierTest {

    private val verifier = ResultVerifier()

    @Test
    fun verifyNavigate_hostMatches_returnsPassedHighConfidence() {
        val before = DomSnapshot(url = "https://example.com")
        val after = DomSnapshot(url = "https://www.wikipedia.org/wiki/Main_Page")
        val action = AgentAction.Browser(BrowserOperation.NAVIGATE, mapOf("url" to "https://wikipedia.org"))
        val res = ActionResult.Success("ok", mapOf("targetUrl" to "https://wikipedia.org", "url" to after.url))

        val v = verifier.verify(action, res, before, after)
        assertTrue(v.passed)
        assertTrue(v.confidence >= 0.9f)
    }

    @Test
    fun verifyFillField_sensitiveValueRedacted() {
        val snap = DomSnapshot(url = "https://example.com/login")
        val action = AgentAction.Browser(BrowserOperation.FILL_FIELD, mapOf("elementId" to "2", "text" to "secret"))
        val res = ActionResult.Success("ok", mapOf("valueMatched" to "true", "sensitive" to "true"))

        val v = verifier.verify(action, res, snap, snap)
        assertTrue(v.passed)
        assertTrue(v.actual.contains("redacted"))
        assertFalse(v.actual.contains("secret"))
    }

    @Test
    fun verifyScroll_detectsMovementDown() {
        val before = DomSnapshot(url = "https://example.com", scrollY = 0, maxScrollY = 1200)
        val after = DomSnapshot(url = "https://example.com", scrollY = 500, maxScrollY = 1200)
        val action = AgentAction.Browser(BrowserOperation.SCROLL, mapOf("direction" to "down"))
        val res = ActionResult.Success("ok", mapOf("beforeY" to "0", "afterY" to "500"))

        val v = verifier.verify(action, res, before, after)
        assertTrue(v.passed)
    }

    @Test
    fun verifyChangeApprovedSetting_checksReadBackMatch() {
        val action = AgentAction.Device(
            capability = DeviceCapability.CHANGE_APPROVED_SETTING,
            arguments = mapOf("key" to "screen_brightness", "value" to "180")
        )
        val res = ActionResult.Success("ok", mapOf("key" to "screen_brightness", "requested" to "180", "actual" to "180"))
        val v = verifier.verify(action, res, DomSnapshot(), DomSnapshot())
        assertTrue(v.passed)
        assertEquals(0.98f, v.confidence, 0.01f)
    }

    @Test
    fun verifyFillField_withValidationError_failsWithoutBlindRetry() {
        val snap = DomSnapshot(url = "https://example.com/signup")
        val action = AgentAction.Browser(BrowserOperation.FILL_FIELD, mapOf("elementId" to "2", "text" to "bad-email"))
        val res = ActionResult.Success("ok", mapOf("valueMatched" to "true", "validationError" to "Invalid email format"))
        val v = verifier.verify(action, res, snap, snap)
        assertFalse(v.passed)
        assertFalse(v.retryable)
        assertTrue(v.actual.contains("Invalid email format"))
    }

    @Test
    fun verifyScroll_horizontalNestedContainerMovement() {
        val snap = DomSnapshot(url = "https://example.com")
        val action = AgentAction.Browser(BrowserOperation.SCROLL, mapOf("direction" to "right", "containerId" to "2"))
        val res = ActionResult.Success(
            "ok",
            mapOf("axis" to "x", "beforePos" to "0", "afterPos" to "320", "maxPos" to "900")
        )
        val v = verifier.verify(action, res, snap, snap)
        assertTrue(v.passed)
        assertTrue(v.actual.contains("scrollX 0 -> 320"))
    }
}

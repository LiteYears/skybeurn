package de.baumann.browser.ai

import de.baumann.browser.ai.agent.AiProviderClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.StringReader

class AiProviderParserTest {

    private val client = AiProviderClient()

    @Test
    fun buildChatEndpoint_appendsPathOnlyWhenMissing() {
        assertEquals(
            "https://integrate.api.nvidia.com/v1/chat/completions",
            client.buildChatEndpoint("https://integrate.api.nvidia.com/v1/")
        )
        assertEquals(
            "https://api.openai.com/v1/chat/completions",
            client.buildChatEndpoint("https://api.openai.com/v1/chat/completions")
        )
    }

    @Test
    fun parseNonStreaming_extractsBrowserToolCall() {
        val raw = """
            {
              "choices": [{
                "message": {
                  "content": "Navigating to Wikipedia.",
                  "tool_calls": [{
                    "function": {
                      "name": "navigate",
                      "arguments": "{\"url\":\"https://en.wikipedia.org\"}"
                    }
                  }]
                }
              }]
            }
        """.trimIndent()

        val turn = client.parseNonStreamingResponse(raw)
        assertEquals("Navigating to Wikipedia.", turn.thought)
        assertFalse(turn.isComplete)
        val action = turn.action as AgentAction.Browser
        assertEquals(BrowserOperation.NAVIGATE, action.operation)
        assertEquals("https://en.wikipedia.org", action.arguments["url"])
    }

    @Test
    fun parseSseStream_reassemblesStreamedTextAndToolArguments() {
        val sse = """
            data: {"choices":[{"delta":{"content":"Opening "}}]}
            data: {"choices":[{"delta":{"content":"settings."}}]}
            data: {"choices":[{"delta":{"tool_calls":[{"function":{"name":"change_approved_setting","arguments":"{\"key\":\"screen_"}}]}}]}
            data: {"choices":[{"delta":{"tool_calls":[{"function":{"arguments":"brightness\",\"value\":\"150\"}"}}]}}]}
            data: [DONE]
        """.trimIndent()

        val deltas = StringBuilder()
        val turn = client.parseSseStream(BufferedReader(StringReader(sse))) { deltas.append(it) }

        assertEquals("Opening settings.", deltas.toString())
        val action = turn.action as AgentAction.Device
        assertEquals(DeviceCapability.CHANGE_APPROVED_SETTING, action.capability)
        assertTrue(action.requiresUserConfirmation)
        assertEquals("screen_brightness", action.arguments["key"])
        assertEquals("150", action.arguments["value"])
    }

    @Test
    fun parseNonStreaming_handlesCompleteTaskTool() {
        val raw = """
            {
              "choices": [{
                "message": {
                  "content": "",
                  "tool_calls": [{
                    "function": {
                      "name": "complete_task",
                      "arguments": "{\"summary\":\"Found 3 matching articles.\"}"
                    }
                  }]
                }
              }]
            }
        """.trimIndent()

        val turn = client.parseNonStreamingResponse(raw)
        assertTrue(turn.isComplete)
        assertEquals("Found 3 matching articles.", turn.completionSummary)
    }

    @Test
    fun formatHttpError_safetyScreening503_returnsActionableGuidance() {
        val msg = client.formatHttpError(
            503,
            """{"error":{"message":"content safety screening is temporarily unavailable"}}"""
        )
        assertTrue(msg.contains("HTTP 503"))
        assertTrue(msg.contains("NVIDIA NIM"))
        assertTrue(msg.contains("Visual Grounding"))
    }

    @Test
    fun buildPlannedTurn_plainTextWithoutToolCall_requestsToolNudgeInsteadOfCompleting() {
        val turn = client.buildPlannedTurn(
            contentText = "Let me check the login button next.",
            toolName = "",
            toolArgsJson = ""
        )
        assertFalse(turn.isComplete)
        assertTrue(turn.needsToolNudge)
        assertEquals("", turn.completionSummary)
        assertEquals("Let me check the login button next.", turn.thought)
    }

    @Test
    fun parseSseStream_tracksToolCallsByIndexAndStreamsReasoningContent() {
        val sse = """
            data: {"choices":[{"delta":{"reasoning_content":"Need to click "}}]}
            data: {"choices":[{"delta":{"reasoning_content":"Sign In."}}]}
            data: {"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"name":"click_at","arguments":"{\"x\":0.8,"}}]}}]}
            data: {"choices":[{"delta":{"tool_calls":[{"index":1,"function":{"name":"scroll","arguments":"{\"direction\":\"down\"}"}}]}}]}
            data: {"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":"\"y\":0.1}"}}]}}]}
            data: [DONE]
        """.trimIndent()

        val deltas = StringBuilder()
        val turn = client.parseSseStream(BufferedReader(StringReader(sse))) { deltas.append(it) }

        assertEquals("Need to click Sign In.", deltas.toString())
        assertEquals("Need to click Sign In.", turn.thought)
        assertFalse(turn.isComplete)
        assertFalse(turn.needsToolNudge)
        val action = turn.action as AgentAction.Browser
        assertEquals(BrowserOperation.CLICK_AT, action.operation)
        assertEquals("0.8", action.arguments["x"])
        assertEquals("0.1", action.arguments["y"])
    }

    @Test
    fun isSevereScrollLoopCheck_allowsProgressiveLongPageScrolls_andCatchesStuckScrolls() {
        val progressive = (0 until 8).map { i ->
            val from = i * 600
            val to = from + 600
            de.baumann.browser.ai.model.AgentStep(
                index = i + 1,
                surface = de.baumann.browser.ai.model.ActionSurface.BROWSER,
                actionName = "SCROLL",
                arguments = mapOf("direction" to "down"),
                resultSummary = "Scrolled down (y: $from -> $to)",
                verificationStatus = de.baumann.browser.ai.model.VerificationStatus.VERIFIED,
                verificationDetail = "scrollY $from -> $to (max=6000)"
            )
        }
        assertFalse(de.baumann.browser.ai.runtime.AgentTaskRunner.isSevereScrollLoopCheck(progressive))

        val stuck = (0 until 8).map { i ->
            de.baumann.browser.ai.model.AgentStep(
                index = i + 1,
                surface = de.baumann.browser.ai.model.ActionSurface.BROWSER,
                actionName = "SCROLL",
                arguments = mapOf("direction" to "down"),
                resultSummary = "Scrolled down (y: 1200 -> 1205)",
                verificationStatus = de.baumann.browser.ai.model.VerificationStatus.FAILED,
                verificationDetail = "scrollY 1200 -> 1205 (max=1205)"
            )
        }
        assertTrue(de.baumann.browser.ai.runtime.AgentTaskRunner.isSevereScrollLoopCheck(stuck))

        val oscillating = listOf(0 to 500, 500 to 0, 0 to 500, 500 to 0, 0 to 500, 500 to 0, 0 to 500, 500 to 0)
            .mapIndexed { i, (from, to) ->
                de.baumann.browser.ai.model.AgentStep(
                    index = i + 1,
                    surface = de.baumann.browser.ai.model.ActionSurface.BROWSER,
                    actionName = "SCROLL",
                    arguments = mapOf("direction" to if (i % 2 == 0) "down" else "up"),
                    resultSummary = "Scrolled (y: $from -> $to)",
                    verificationStatus = de.baumann.browser.ai.model.VerificationStatus.VERIFIED,
                    verificationDetail = "scrollY $from -> $to (max=2000)"
                )
            }
        assertTrue(de.baumann.browser.ai.runtime.AgentTaskRunner.isSevereScrollLoopCheck(oscillating))
    }

    @Test
    fun mapToolToAction_supportsSelectOptionAndPressKey() {
        val sel = client.mapToolToAction("select_option", mapOf("elementId" to "5", "value" to "Pro")) as AgentAction.Browser
        assertEquals(BrowserOperation.SELECT_OPTION, sel.operation)
        assertEquals("Pro", sel.arguments["value"])

        val key = client.mapToolToAction("press_key", mapOf("key" to "Escape")) as AgentAction.Browser
        assertEquals(BrowserOperation.PRESS_KEY, key.operation)
        assertEquals("Escape", key.arguments["key"])
    }
}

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
}

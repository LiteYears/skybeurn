package de.baumann.browser.ai.agent

import de.baumann.browser.ai.AgentAction
import de.baumann.browser.ai.BrowserOperation
import de.baumann.browser.ai.DeviceCapability
import de.baumann.browser.ai.model.AgentConfig
import de.baumann.browser.ai.model.AgentStep
import de.baumann.browser.ai.model.DomSnapshot
import de.baumann.browser.ai.model.PlannedTurn
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit

/**
 * Decoupled OpenAI-compatible AI client (NVIDIA NIM default, OpenAI, or any custom endpoint).
 * Supports structured tool calling and SSE streaming with graceful non-streaming fallback.
 */
class AiProviderClient(
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(25, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .writeTimeout(25, TimeUnit.SECONDS)
        .build()
) {
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    suspend fun planNextTurn(
        config: AgentConfig,
        goal: String,
        snapshot: DomSnapshot,
        recentSteps: List<AgentStep>,
        stepNumber: Int,
        shizukuStatus: String,
        screenshotDataUrl: String? = null,
        onStreamDelta: (String) -> Unit = {}
    ): Result<PlannedTurn> = withContext(Dispatchers.IO) {
        runCatching {
            val systemPrompt = AgentPromptPolicy.buildSystemPrompt(config.enableDeviceAgent, shizukuStatus)
            val userText = AgentPromptPolicy.buildObservationPrompt(
                goal = goal,
                snapshot = snapshot,
                recentSteps = recentSteps,
                stepNumber = stepNumber,
                maxSteps = config.maxSteps
            )

            val messages = JSONArray().apply {
                put(JSONObject().put("role", "system").put("content", systemPrompt))
                if (screenshotDataUrl != null && config.enableVisionGrounding) {
                    val parts = JSONArray()
                        .put(JSONObject().put("type", "text").put("text", userText))
                        .put(
                            JSONObject()
                                .put("type", "image_url")
                                .put("image_url", JSONObject().put("url", screenshotDataUrl))
                        )
                    put(JSONObject().put("role", "user").put("content", parts))
                } else {
                    put(JSONObject().put("role", "user").put("content", userText))
                }
            }

            val payload = JSONObject()
                .put("model", config.model)
                .put("messages", messages)
                .put("tools", AgentPromptPolicy.buildToolsSchema(config.enableDeviceAgent, config.enableVisionGrounding))
                .put("tool_choice", "auto")
                .put("temperature", 0.2)
                .put("max_tokens", 700)
                .put("stream", true)

            val endpoint = buildChatEndpoint(config.baseUrl)
            val reqBuilder = Request.Builder()
                .url(endpoint)
                .post(payload.toString().toRequestBody(jsonMediaType))
                .header("Accept", "text/event-stream, application/json")
            if (config.apiKey.isNotBlank()) {
                reqBuilder.header("Authorization", "Bearer ${config.apiKey}")
            }

            httpClient.newCall(reqBuilder.build()).execute().use { response ->
                val contentType = response.header("Content-Type").orEmpty().lowercase()
                if (!response.isSuccessful) {
                    val errBody = response.body?.string()?.take(300).orEmpty()
                    throw IllegalStateException("API HTTP ${response.code}: ${errBody.ifBlank { response.message }}")
                }

                val body = response.body ?: throw IllegalStateException("Empty API response body")
                if (contentType.contains("text/event-stream")) {
                    parseSseStream(BufferedReader(InputStreamReader(body.byteStream(), Charsets.UTF_8)), onStreamDelta)
                } else {
                    val raw = body.string()
                    parseNonStreamingResponse(raw)
                }
            }
        }
    }

    suspend fun testConnection(config: AgentConfig): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val payload = JSONObject()
                .put("model", config.model)
                .put(
                    "messages",
                    JSONArray().put(
                        JSONObject().put("role", "user").put("content", "Reply with OK.")
                    )
                )
                .put("max_tokens", 12)
                .put("temperature", 0.0)
                .put("stream", false)

            val reqBuilder = Request.Builder()
                .url(buildChatEndpoint(config.baseUrl))
                .post(payload.toString().toRequestBody(jsonMediaType))
            if (config.apiKey.isNotBlank()) {
                reqBuilder.header("Authorization", "Bearer ${config.apiKey}")
            }

            httpClient.newCall(reqBuilder.build()).execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    throw IllegalStateException("HTTP ${response.code}: ${body.take(200).ifBlank { response.message }}")
                }
                val parsed = parseNonStreamingResponse(body)
                val reply = parsed.assistantMessage.ifBlank { parsed.completionSummary }.ifBlank { "Connected" }
                "Connected to ${config.model} (${reply.take(40)})"
            }
        }
    }

    internal fun buildChatEndpoint(baseUrl: String): String {
        val clean = baseUrl.trim().trimEnd('/')
        return if (clean.endsWith("/chat/completions")) clean else "$clean/chat/completions"
    }

    internal fun parseSseStream(
        reader: BufferedReader,
        onStreamDelta: (String) -> Unit
    ): PlannedTurn {
        val contentBuf = StringBuilder()
        var toolName = ""
        val toolArgsBuf = StringBuilder()

        reader.forEachLine { line ->
            val trimmed = line.trim()
            if (!trimmed.startsWith("data:")) return@forEachLine
            val data = trimmed.removePrefix("data:").trim()
            if (data.isEmpty() || data == "[DONE]") return@forEachLine

            val chunk = runCatching { JSONObject(data) }.getOrNull() ?: return@forEachLine
            val choice = chunk.optJSONArray("choices")?.optJSONObject(0) ?: return@forEachLine
            val delta = choice.optJSONObject("delta") ?: return@forEachLine

            val textPiece = delta.optString("content", "")
            if (textPiece.isNotEmpty() && textPiece != "null") {
                contentBuf.append(textPiece)
                onStreamDelta(textPiece)
            }

            val tcArr = delta.optJSONArray("tool_calls")
            if (tcArr != null && tcArr.length() > 0) {
                val tc = tcArr.optJSONObject(0)
                val fn = tc?.optJSONObject("function")
                val namePart = fn?.optString("name", "").orEmpty()
                if (namePart.isNotEmpty() && namePart != "null") {
                    toolName = namePart
                }
                val argPart = fn?.optString("arguments", "").orEmpty()
                if (argPart.isNotEmpty() && argPart != "null") {
                    toolArgsBuf.append(argPart)
                }
            }
        }

        return buildPlannedTurn(
            contentText = contentBuf.toString().trim(),
            toolName = toolName.trim(),
            toolArgsJson = toolArgsBuf.toString().trim()
        )
    }

    internal fun parseNonStreamingResponse(rawJson: String): PlannedTurn {
        val root = JSONObject(rawJson)
        val choice = root.optJSONArray("choices")?.optJSONObject(0)
            ?: throw IllegalStateException("No choices returned by AI endpoint")
        val message = choice.optJSONObject("message") ?: JSONObject()
        val contentText = message.optString("content", "").let { if (it == "null") "" else it.trim() }

        val toolCalls = message.optJSONArray("tool_calls")
        val firstCall = if (toolCalls != null && toolCalls.length() > 0) toolCalls.optJSONObject(0) else null
        val fn = firstCall?.optJSONObject("function")
        val toolName = fn?.optString("name", "")?.trim().orEmpty()
        val toolArgsJson = fn?.optString("arguments", "")?.trim().orEmpty()

        return buildPlannedTurn(contentText, toolName, toolArgsJson)
    }

    internal fun buildPlannedTurn(
        contentText: String,
        toolName: String,
        toolArgsJson: String
    ): PlannedTurn {
        if (toolName.isBlank()) {
            return PlannedTurn(
                thought = contentText,
                assistantMessage = contentText,
                isComplete = contentText.isNotBlank(),
                completionSummary = contentText
            )
        }

        val argsObj = runCatching {
            if (toolArgsJson.isBlank()) JSONObject() else JSONObject(toolArgsJson)
        }.getOrDefault(JSONObject())

        val argsMap = linkedMapOf<String, String>()
        argsObj.keys().forEach { key ->
            val v = argsObj.opt(key)
            if (v != null && v != JSONObject.NULL) {
                argsMap[key] = v.toString()
            }
        }

        return when (toolName) {
            "complete_task" -> PlannedTurn(
                thought = contentText,
                isComplete = true,
                completionSummary = argsMap["summary"].orEmpty().ifBlank { contentText.ifBlank { "Task completed." } }
            )
            "ask_user" -> PlannedTurn(
                thought = contentText,
                needsUserInput = true,
                questionToUser = argsMap["question"].orEmpty().ifBlank { contentText.ifBlank { "How would you like to proceed?" } }
            )
            else -> {
                val action = mapToolToAction(toolName, argsMap)
                if (action != null) {
                    PlannedTurn(
                        thought = contentText,
                        assistantMessage = contentText,
                        action = action
                    )
                } else {
                    PlannedTurn(
                        thought = contentText,
                        assistantMessage = "Unsupported tool requested: $toolName",
                        isComplete = true,
                        completionSummary = "Stopped because the model requested unsupported tool '$toolName'."
                    )
                }
            }
        }
    }

    internal fun mapToolToAction(toolName: String, args: Map<String, String>): AgentAction? {
        return when (toolName) {
            "navigate" -> AgentAction.Browser(BrowserOperation.NAVIGATE, args)
            "read_page" -> AgentAction.Browser(BrowserOperation.READ_PAGE, args)
            "click_element" -> AgentAction.Browser(BrowserOperation.CLICK_ELEMENT, args)
            "fill_field" -> AgentAction.Browser(BrowserOperation.FILL_FIELD, args)
            "press_enter" -> AgentAction.Browser(BrowserOperation.PRESS_ENTER, args)
            "scroll" -> AgentAction.Browser(BrowserOperation.SCROLL, args)
            "go_back" -> AgentAction.Browser(BrowserOperation.GO_BACK, args)
            "go_forward" -> AgentAction.Browser(BrowserOperation.GO_FORWARD, args)
            "reload" -> AgentAction.Browser(BrowserOperation.RELOAD, args)
            "new_tab" -> AgentAction.Browser(BrowserOperation.NEW_TAB, args)
            "switch_tab" -> AgentAction.Browser(BrowserOperation.SWITCH_TAB, args)
            "close_tab" -> AgentAction.Browser(BrowserOperation.CLOSE_TAB, args)
            "list_tabs" -> AgentAction.Browser(BrowserOperation.LIST_TABS, args)
            "capture_screenshot" -> AgentAction.Browser(BrowserOperation.CAPTURE_SCREENSHOT, args)
            "wait_for_idle" -> AgentAction.Browser(BrowserOperation.WAIT_FOR_IDLE, args)

            "list_launchable_apps" -> AgentAction.Device(DeviceCapability.LIST_LAUNCHABLE_APPS, args)
            "get_package_details" -> AgentAction.Device(DeviceCapability.GET_PACKAGE_DETAILS, args)
            "open_installed_app" -> AgentAction.Device(DeviceCapability.OPEN_INSTALLED_APP, args)
            "read_device_settings" -> AgentAction.Device(DeviceCapability.READ_DEVICE_SETTINGS, args)
            "get_device_info" -> AgentAction.Device(DeviceCapability.GET_DEVICE_INFO, args)
            "change_approved_setting" -> AgentAction.Device(
                capability = DeviceCapability.CHANGE_APPROVED_SETTING,
                arguments = args,
                requiresShizuku = true,
                requiresUserConfirmation = true
            )
            else -> null
        }
    }
}

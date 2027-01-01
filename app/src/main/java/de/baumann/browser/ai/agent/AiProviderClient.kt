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
import okhttp3.ConnectionPool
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
 * Supports structured tool calling, persistent HTTP pooling, and SSE streaming with graceful fallback.
 */
class AiProviderClient(
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectionPool(ConnectionPool(5, 3, TimeUnit.MINUTES))
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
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
        loopWarning: String? = null,
        planNotes: String = "",
        visitedUrls: List<String> = emptyList(),
        structuredState: de.baumann.browser.ai.model.StructuredTaskState? = null,
        forceToolChoice: Boolean = false,
        onStreamDelta: (String) -> Unit = {}
    ): Result<PlannedTurn> = withContext(Dispatchers.IO) {
        runCatching {
            val systemPrompt = AgentPromptPolicy.buildSystemPrompt(config.enableDeviceAgent, shizukuStatus)
            val userText = AgentPromptPolicy.buildObservationPrompt(
                goal = goal,
                snapshot = snapshot,
                recentSteps = recentSteps,
                stepNumber = stepNumber,
                maxSteps = config.maxSteps,
                loopWarning = loopWarning,
                planNotes = planNotes,
                visitedUrls = visitedUrls,
                structuredState = structuredState
            )

            val endpoint = buildChatEndpoint(config.baseUrl)
            var includeScreenshot = screenshotDataUrl != null && config.enableVisionGrounding
            var useRequiredToolChoice = forceToolChoice
            var attempt = 0
            val maxRetries = 2
            var lastError: Throwable? = null

            while (attempt <= maxRetries) {
                val messages = JSONArray().apply {
                    put(JSONObject().put("role", "system").put("content", systemPrompt))
                    if (includeScreenshot && screenshotDataUrl != null) {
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
                    .put("tool_choice", if (useRequiredToolChoice) "required" else "auto")
                    .put("temperature", 0.15)
                    .put("max_tokens", 850)
                    .put("stream", true)

                val reqBuilder = Request.Builder()
                    .url(endpoint)
                    .post(payload.toString().toRequestBody(jsonMediaType))
                    .header("Accept", "text/event-stream, application/json")
                if (config.apiKey.isNotBlank()) {
                    reqBuilder.header("Authorization", "Bearer ${config.apiKey}")
                }

                val callResult = runCatching {
                    httpClient.newCall(reqBuilder.build()).execute().use { response ->
                        val contentType = response.header("Content-Type").orEmpty().lowercase()
                        if (!response.isSuccessful) {
                            val errBody = response.body?.string()?.take(350).orEmpty()
                            throw HttpApiException(
                                code = response.code,
                                rawMessage = errBody.ifBlank { response.message }
                            )
                        }
                        val body = response.body ?: throw IllegalStateException("Empty API response body")
                        if (contentType.contains("text/event-stream")) {
                            parseSseStream(BufferedReader(InputStreamReader(body.byteStream(), Charsets.UTF_8)), onStreamDelta)
                        } else {
                            parseNonStreamingResponse(body.string())
                        }
                    }
                }

                if (callResult.isSuccess) {
                    return@runCatching callResult.getOrThrow()
                }

                val err = callResult.exceptionOrNull()!!
                lastError = err
                val isTransientHttp = err is HttpApiException && err.code in setOf(429, 502, 503, 504)
                val isTransientNetwork = err is java.io.IOException
                val isSafetyOutage = err is HttpApiException &&
                    err.code == 503 &&
                    err.rawMessage.contains("content safety screening", ignoreCase = true)

                // NVIDIA NIM's content safety screening outage hits image requests most heavily;
                // drop the screenshot once and retry with DOM-only context.
                if (isSafetyOutage && includeScreenshot) {
                    includeScreenshot = false
                    attempt++
                    kotlinx.coroutines.delay(500L)
                    continue
                }

                if ((isTransientHttp || isTransientNetwork) && attempt < maxRetries) {
                    val backoffMs = if (attempt == 0) 650L else 1500L
                    attempt++
                    kotlinx.coroutines.delay(backoffMs)
                    continue
                }

                throw if (err is HttpApiException) {
                    IllegalStateException(formatHttpError(err.code, err.rawMessage))
                } else {
                    err
                }
            }

            throw lastError ?: IllegalStateException("AI request failed after retries")
        }
    }

    internal class HttpApiException(val code: Int, val rawMessage: String) :
        IllegalStateException("API HTTP $code: $rawMessage")

    internal fun formatHttpError(code: Int, rawMessage: String): String {
        return if (code == 503 && rawMessage.contains("content safety screening", ignoreCase = true)) {
            "Upstream API outage (HTTP 503): the provider's content safety screening service is temporarily unavailable. " +
                "This is a known server-side issue on NVIDIA NIM endpoints (especially with screenshots or long contexts). " +
                "Try disabling Visual Grounding, switching models, or using another OpenAI-compatible endpoint (OpenRouter, Groq, OpenAI, or Ollama) in Settings."
        } else {
            "API HTTP $code: $rawMessage"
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
        val reasoningBuf = StringBuilder()
        val toolNames = linkedMapOf<Int, StringBuilder>()
        val toolArgs = linkedMapOf<Int, StringBuilder>()

        reader.forEachLine { line ->
            val trimmed = line.trim()
            if (!trimmed.startsWith("data:")) return@forEachLine
            val data = trimmed.removePrefix("data:").trim()
            if (data.isEmpty() || data == "[DONE]") return@forEachLine

            val chunk = runCatching { JSONObject(data) }.getOrNull() ?: return@forEachLine
            val choice = chunk.optJSONArray("choices")?.optJSONObject(0) ?: return@forEachLine
            val delta = choice.optJSONObject("delta") ?: return@forEachLine

            val reasoningPiece = delta.optString("reasoning_content", "")
            if (reasoningPiece.isNotEmpty() && reasoningPiece != "null") {
                reasoningBuf.append(reasoningPiece)
                onStreamDelta(reasoningPiece)
            }

            val textPiece = delta.optString("content", "")
            if (textPiece.isNotEmpty() && textPiece != "null") {
                contentBuf.append(textPiece)
                onStreamDelta(textPiece)
            }

            val tcArr = delta.optJSONArray("tool_calls")
            if (tcArr != null) {
                for (i in 0 until tcArr.length()) {
                    val tc = tcArr.optJSONObject(i) ?: continue
                    val idx = tc.optInt("index", i)
                    val fn = tc.optJSONObject("function") ?: continue
                    val namePart = fn.optString("name", "")
                    if (namePart.isNotEmpty() && namePart != "null") {
                        toolNames.getOrPut(idx) { StringBuilder() }.append(namePart)
                    }
                    val argPart = fn.optString("arguments", "")
                    if (argPart.isNotEmpty() && argPart != "null") {
                        toolArgs.getOrPut(idx) { StringBuilder() }.append(argPart)
                    }
                }
            }
        }

        val firstIndex = toolNames.entries.firstOrNull { it.value.isNotBlank() }?.key
        val resolvedName = firstIndex?.let { toolNames[it]?.toString()?.trim() }.orEmpty()
        val resolvedArgs = firstIndex?.let { toolArgs[it]?.toString()?.trim() }.orEmpty()
        val combinedContent = contentBuf.toString().trim()
        val resolvedThought = combinedContent.ifBlank { reasoningBuf.toString().trim() }

        return buildPlannedTurn(
            contentText = combinedContent,
            toolName = resolvedName,
            toolArgsJson = resolvedArgs,
            thoughtOverride = resolvedThought
        )
    }

    internal fun parseNonStreamingResponse(rawJson: String): PlannedTurn {
        val root = JSONObject(rawJson)
        val choice = root.optJSONArray("choices")?.optJSONObject(0)
            ?: throw IllegalStateException("No choices returned by AI endpoint")
        val message = choice.optJSONObject("message") ?: JSONObject()
        val contentText = message.optString("content", "").let { if (it == "null") "" else it.trim() }
        val reasoningText = message.optString("reasoning_content", "").let { if (it == "null") "" else it.trim() }

        val toolCalls = message.optJSONArray("tool_calls")
        val firstCall = if (toolCalls != null && toolCalls.length() > 0) toolCalls.optJSONObject(0) else null
        val fn = firstCall?.optJSONObject("function")
        val toolName = fn?.optString("name", "")?.trim().orEmpty()
        val toolArgsJson = fn?.optString("arguments", "")?.trim().orEmpty()

        return buildPlannedTurn(
            contentText = contentText,
            toolName = toolName,
            toolArgsJson = toolArgsJson,
            thoughtOverride = contentText.ifBlank { reasoningText }
        )
    }

    internal fun buildPlannedTurn(
        contentText: String,
        toolName: String,
        toolArgsJson: String,
        thoughtOverride: String = contentText
    ): PlannedTurn {
        if (toolName.isBlank()) {
            // Never assume a task is finished just because the model emitted plain text.
            // Ask the runner to nudge the model to emit an explicit tool call (or complete_task).
            return PlannedTurn(
                thought = thoughtOverride,
                assistantMessage = contentText,
                isComplete = false,
                completionSummary = "",
                needsToolNudge = true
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
                thought = thoughtOverride,
                isComplete = true,
                completionSummary = argsMap["summary"].orEmpty().ifBlank { thoughtOverride.ifBlank { "Task completed." } }
            )
            "ask_user" -> PlannedTurn(
                thought = thoughtOverride,
                needsUserInput = true,
                questionToUser = argsMap["question"].orEmpty().ifBlank { thoughtOverride.ifBlank { "How would you like to proceed?" } }
            )
            else -> {
                val action = mapToolToAction(toolName, argsMap)
                if (action != null) {
                    PlannedTurn(
                        thought = thoughtOverride,
                        assistantMessage = contentText,
                        action = action
                    )
                } else {
                    PlannedTurn(
                        thought = thoughtOverride,
                        assistantMessage = "Unsupported tool requested: $toolName",
                        isComplete = false,
                        needsToolNudge = true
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
            "click_at" -> AgentAction.Browser(BrowserOperation.CLICK_AT, args)
            "fill_field" -> AgentAction.Browser(BrowserOperation.FILL_FIELD, args)
            "select_option" -> AgentAction.Browser(BrowserOperation.SELECT_OPTION, args)
            "press_enter" -> AgentAction.Browser(BrowserOperation.PRESS_ENTER, args)
            "press_key" -> AgentAction.Browser(BrowserOperation.PRESS_KEY, args)
            "scroll" -> AgentAction.Browser(BrowserOperation.SCROLL, args)
            "go_back" -> AgentAction.Browser(BrowserOperation.GO_BACK, args)
            "go_forward" -> AgentAction.Browser(BrowserOperation.GO_FORWARD, args)
            "reload" -> AgentAction.Browser(BrowserOperation.RELOAD, args)
            "new_tab" -> AgentAction.Browser(BrowserOperation.NEW_TAB, args)
            "switch_tab" -> AgentAction.Browser(BrowserOperation.SWITCH_TAB, args)
            "close_tab" -> AgentAction.Browser(BrowserOperation.CLOSE_TAB, args)
            "list_tabs" -> AgentAction.Browser(BrowserOperation.LIST_TABS, args)
            "capture_screenshot" -> AgentAction.Browser(BrowserOperation.CAPTURE_SCREENSHOT, args)
            "ocr_screen" -> AgentAction.Browser(BrowserOperation.OCR_SCREEN, args)
            "dismiss_overlay" -> AgentAction.Browser(BrowserOperation.DISMISS_OVERLAY, args)
            "extract_content" -> AgentAction.Browser(BrowserOperation.EXTRACT_CONTENT, args)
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

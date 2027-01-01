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
        ledger: de.baumann.browser.ai.model.TaskExecutionLedger? = null,
        budgetSummary: String? = null,
        forceToolChoice: Boolean = false,
        compactMode: Boolean = false,
        loginStateSummary: String = "",
        vaultSummary: String = "",
        compactTaskState: String = "",
        lastExtractedContent: String = "",
        taskMemoryBlock: String = "",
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
                structuredState = structuredState,
                ledger = ledger,
                budgetSummary = budgetSummary,
                compactMode = compactMode,
                loginStateSummary = loginStateSummary,
                vaultSummary = vaultSummary,
                compactTaskState = compactTaskState,
                lastExtractedContent = lastExtractedContent,
                taskMemoryBlock = taskMemoryBlock
            )

            val endpoint = buildChatEndpoint(config.baseUrl)
            val profile = resolveModelProfile(config.baseUrl, config.model)
            var includeScreenshot = screenshotDataUrl != null && config.enableVisionGrounding && !compactMode
            var useRequiredToolChoice = forceToolChoice && profile.supportsRequiredToolChoiceWithThinking
            var disableThinkingForTurn = (forceToolChoice || compactMode) &&
                !profile.supportsRequiredToolChoiceWithThinking &&
                profile.supportsThinkingToggle
            var omitToolChoice = false
            val attemptedFingerprints = mutableSetOf<String>()
            var attempt = 0
            val maxRetries = 2
            var lastError: Throwable? = null

            while (attempt <= maxRetries) {
                val payload = buildRequestPayload(
                    config = config,
                    systemPrompt = systemPrompt,
                    userText = userText,
                    screenshotDataUrl = screenshotDataUrl,
                    includeScreenshot = includeScreenshot,
                    useRequiredToolChoice = useRequiredToolChoice,
                    omitToolChoice = omitToolChoice,
                    disableThinking = disableThinkingForTurn
                )

                val validationError = validateRequestPayload(payload, profile)
                if (validationError != null) {
                    throw ApiErrorException(
                        code = 400,
                        kind = ApiErrorKind.INVALID_REQUEST_400,
                        rawMessage = "Preflight validation failed: $validationError"
                    )
                }

                val payloadJson = payload.toString()
                val fingerprint = "${payload.optString("model")}|${payload.opt("tool_choice")}|${payload.optJSONObject("chat_template_kwargs")}|img=$includeScreenshot|len=${payloadJson.length}"
                if (!attemptedFingerprints.add(fingerprint)) {
                    throw lastError ?: ApiErrorException(
                        code = 400,
                        kind = ApiErrorKind.INVALID_REQUEST_400,
                        rawMessage = "Refusing to retry identical request payload."
                    )
                }

                val reqBuilder = Request.Builder()
                    .url(endpoint)
                    .post(payloadJson.toRequestBody(jsonMediaType))
                    .header("Accept", "text/event-stream, application/json")
                if (config.apiKey.isNotBlank()) {
                    reqBuilder.header("Authorization", "Bearer ${config.apiKey}")
                }

                val callResult = runCatching {
                    httpClient.newCall(reqBuilder.build()).execute().use { response ->
                        val contentType = response.header("Content-Type").orEmpty().lowercase()
                        if (!response.isSuccessful) {
                            val errBody = response.body?.string()?.take(350).orEmpty()
                            val rawMsg = errBody.ifBlank { response.message }
                            throw ApiErrorException(
                                code = response.code,
                                kind = classifyHttpError(response.code, rawMsg),
                                rawMessage = rawMsg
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

                if (err is ApiErrorException) {
                    when (err.kind) {
                        ApiErrorKind.TOOL_CHOICE_THINKING_CONFLICT -> {
                            // Never retry an identical HTTP 400; adapt once to a compatible config.
                            val adapted = when {
                                useRequiredToolChoice -> {
                                    useRequiredToolChoice = false
                                    if (profile.supportsThinkingToggle) disableThinkingForTurn = true
                                    true
                                }
                                !disableThinkingForTurn && profile.supportsThinkingToggle -> {
                                    disableThinkingForTurn = true
                                    true
                                }
                                !omitToolChoice -> {
                                    omitToolChoice = true
                                    true
                                }
                                else -> false
                            }
                            if (adapted && attempt < maxRetries) {
                                attempt++
                                continue
                            }
                            throw err
                        }
                        ApiErrorKind.SAFETY_SCREENING_503 -> {
                            if (includeScreenshot && attempt < maxRetries) {
                                includeScreenshot = false
                                attempt++
                                kotlinx.coroutines.delay(500L)
                                continue
                            }
                            if (attempt < maxRetries) {
                                val backoffMs = if (attempt == 0) 650L else 1500L
                                attempt++
                                kotlinx.coroutines.delay(backoffMs)
                                continue
                            }
                            throw err
                        }
                        ApiErrorKind.RATE_LIMIT_OR_SERVER -> {
                            if (attempt < maxRetries) {
                                val backoffMs = if (attempt == 0) 650L else 1500L
                                attempt++
                                kotlinx.coroutines.delay(backoffMs)
                                continue
                            }
                            throw err
                        }
                        ApiErrorKind.INVALID_REQUEST_400,
                        ApiErrorKind.AUTH_ERROR -> {
                            // Deterministic client/request errors must never be retried blindly.
                            throw err
                        }
                        else -> throw err
                    }
                }

                val isTransientNetwork = err is java.io.IOException
                if (isTransientNetwork && attempt < maxRetries) {
                    val backoffMs = if (attempt == 0) 650L else 1500L
                    attempt++
                    kotlinx.coroutines.delay(backoffMs)
                    continue
                }

                throw err
            }

            throw lastError ?: IllegalStateException("AI request failed after retries")
        }
    }

    enum class ApiErrorKind {
        TOOL_CHOICE_THINKING_CONFLICT,
        INVALID_REQUEST_400,
        AUTH_ERROR,
        SAFETY_SCREENING_503,
        RATE_LIMIT_OR_SERVER,
        NETWORK,
        UNKNOWN;

        val isNonRetryable: Boolean
            get() = this == TOOL_CHOICE_THINKING_CONFLICT ||
                this == INVALID_REQUEST_400 ||
                this == AUTH_ERROR
    }

    data class ModelCompatibilityProfile(
        val isNvidiaNim: Boolean,
        val isDeepSeek: Boolean,
        val isReasoningModel: Boolean,
        val supportsRequiredToolChoiceWithThinking: Boolean,
        val supportsThinkingToggle: Boolean
    )

    class ApiErrorException(
        val code: Int,
        val kind: ApiErrorKind,
        val rawMessage: String
    ) : IllegalStateException(formatHttpErrorStatic(code, rawMessage)) {
        val isNonRetryable: Boolean get() = kind.isNonRetryable
    }

    internal fun resolveModelProfile(baseUrl: String, model: String): ModelCompatibilityProfile {
        val urlLow = baseUrl.lowercase()
        val modelLow = model.lowercase()
        val isNim = urlLow.contains("nvidia.com") || urlLow.contains("nim")
        val isDeepSeek = modelLow.contains("deepseek")
        val isReasoning = isDeepSeek ||
            modelLow.contains("qwq") ||
            modelLow.contains("qwen3") ||
            modelLow.contains("reasoning") ||
            modelLow.matches(Regex(".*\\bo[134](?:-|$).*"))
        // DeepSeek / reasoning models on NVIDIA NIM reject tool_choice="required" while thinking mode is active.
        val supportsRequiredWithThinking = !isDeepSeek && !(isNim && isReasoning)
        val supportsThinkingToggle = isNim && (isDeepSeek || isReasoning)
        return ModelCompatibilityProfile(
            isNvidiaNim = isNim,
            isDeepSeek = isDeepSeek,
            isReasoningModel = isReasoning,
            supportsRequiredToolChoiceWithThinking = supportsRequiredWithThinking,
            supportsThinkingToggle = supportsThinkingToggle
        )
    }

    internal fun buildRequestPayload(
        config: AgentConfig,
        systemPrompt: String,
        userText: String,
        screenshotDataUrl: String? = null,
        includeScreenshot: Boolean = false,
        useRequiredToolChoice: Boolean = false,
        omitToolChoice: Boolean = false,
        disableThinking: Boolean = false
    ): JSONObject {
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

        val profile = resolveModelProfile(config.baseUrl, config.model)
        val resolvedMaxTokens = when {
            disableThinking -> 1200
            profile.isReasoningModel -> 2400
            else -> 1400
        }
        val payload = JSONObject()
            .put("model", config.model)
            .put("messages", messages)
            .put("tools", AgentPromptPolicy.buildToolsSchema(config.enableDeviceAgent, config.enableVisionGrounding))
            .put("temperature", 0.15)
            .put("max_tokens", resolvedMaxTokens)
            .put("stream", true)

        if (!omitToolChoice) {
            payload.put("tool_choice", if (useRequiredToolChoice) "required" else "auto")
        }
        if (disableThinking) {
            payload.put("chat_template_kwargs", JSONObject().put("thinking", false))
        }
        return payload
    }

    internal fun validateRequestPayload(
        payload: JSONObject,
        profile: ModelCompatibilityProfile
    ): String? {
        if (payload.optString("model").isBlank()) return "model must not be blank"
        val messages = payload.optJSONArray("messages")
        if (messages == null || messages.length() == 0) return "messages must not be empty"
        val toolChoice = payload.optString("tool_choice", "")
        val tools = payload.optJSONArray("tools")
        if (toolChoice == "required" && (tools == null || tools.length() == 0)) {
            return "tool_choice='required' requires a non-empty tools array"
        }
        val thinkingDisabled = payload.optJSONObject("chat_template_kwargs")
            ?.let { it.has("thinking") && !it.optBoolean("thinking", true) } == true
        if (toolChoice == "required" && !profile.supportsRequiredToolChoiceWithThinking && !thinkingDisabled) {
            return "Thinking mode does not support tool_choice='required' for ${payload.optString("model")}"
        }
        return null
    }

    internal fun classifyHttpError(code: Int, rawMessage: String): ApiErrorKind {
        val lower = rawMessage.lowercase()
        return when {
            code == 400 && (
                (lower.contains("thinking") && lower.contains("tool_choice")) ||
                    lower.contains("thinking mode does not support")
                ) -> ApiErrorKind.TOOL_CHOICE_THINKING_CONFLICT
            code == 400 -> ApiErrorKind.INVALID_REQUEST_400
            code == 401 || code == 403 -> ApiErrorKind.AUTH_ERROR
            code == 503 && lower.contains("content safety screening") -> ApiErrorKind.SAFETY_SCREENING_503
            code in setOf(429, 502, 503, 504) -> ApiErrorKind.RATE_LIMIT_OR_SERVER
            else -> ApiErrorKind.UNKNOWN
        }
    }

    internal fun formatHttpError(code: Int, rawMessage: String): String =
        formatHttpErrorStatic(code, rawMessage)

    companion object {
        internal fun formatHttpErrorStatic(code: Int, rawMessage: String): String {
            return when {
                code == 503 && rawMessage.contains("content safety screening", ignoreCase = true) ->
                    "Upstream API outage (HTTP 503): the provider's content safety screening service is temporarily unavailable. " +
                        "This is a known server-side issue on NVIDIA NIM endpoints (especially with screenshots or long contexts). " +
                        "Try disabling Visual Grounding, switching models, or using another OpenAI-compatible endpoint (OpenRouter, Groq, OpenAI, or Ollama) in Settings."
                code == 401 || code == 403 ->
                    "Provider Authorization Error (HTTP $code): API key or model access rejected ($rawMessage). " +
                        "This is a provider auth/entitlement issue, not a browser failure — check your API key or switch models in Settings."
                code == 400 && rawMessage.contains("thinking", ignoreCase = true) && rawMessage.contains("tool_choice", ignoreCase = true) ->
                    "API HTTP 400 (model compatibility): $rawMessage. Use compatible tool_choice ('auto' or omit) or disable thinking mode for forced tool turns."
                else -> "API HTTP $code: $rawMessage"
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
        val reasoningBuf = StringBuilder()
        val toolNames = linkedMapOf<Int, StringBuilder>()
        val toolArgs = linkedMapOf<Int, StringBuilder>()
        var finishReason = ""

        reader.forEachLine { line ->
            val trimmed = line.trim()
            if (!trimmed.startsWith("data:")) return@forEachLine
            val data = trimmed.removePrefix("data:").trim()
            if (data.isEmpty() || data == "[DONE]") return@forEachLine

            val chunk = runCatching { JSONObject(data) }.getOrNull() ?: return@forEachLine
            val choice = chunk.optJSONArray("choices")?.optJSONObject(0) ?: return@forEachLine
            val fr = choice.optString("finish_reason", "")
            if (fr.isNotEmpty() && fr != "null") {
                finishReason = fr
            }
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

        val firstIndex = toolNames.entries.firstOrNull { it.value.toString().trim().isNotEmpty() }?.key
        val resolvedName = firstIndex?.let { toolNames[it]?.toString()?.trim() }.orEmpty()
        val resolvedArgs = firstIndex?.let { toolArgs[it]?.toString() }.orEmpty().trim()
        val combinedContent = contentBuf.toString().trim()
        val resolvedThought = combinedContent.ifBlank { reasoningBuf.toString().trim() }

        return buildPlannedTurn(
            contentText = combinedContent,
            toolName = resolvedName,
            toolArgsJson = resolvedArgs,
            thoughtOverride = resolvedThought,
            finishReason = finishReason
        )
    }

    internal fun parseNonStreamingResponse(rawJson: String): PlannedTurn {
        val root = JSONObject(rawJson)
        val choice = root.optJSONArray("choices")?.optJSONObject(0)
            ?: throw IllegalStateException("No choices returned by AI endpoint")
        val finishReason = choice.optString("finish_reason", "").let { if (it == "null") "" else it }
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
            thoughtOverride = contentText.ifBlank { reasoningText },
            finishReason = finishReason
        )
    }

    internal fun buildPlannedTurn(
        contentText: String,
        toolName: String,
        toolArgsJson: String,
        thoughtOverride: String = contentText,
        finishReason: String = ""
    ): PlannedTurn {
        if (toolName.isBlank()) {
            val truncated = finishReason.equals("length", ignoreCase = true)
            // Never assume a task is finished just because the model emitted plain text.
            // Mark wasTruncated so StallGuard does not blame token-truncated reasoning turns.
            return PlannedTurn(
                thought = thoughtOverride,
                assistantMessage = contentText,
                isComplete = false,
                completionSummary = "",
                needsToolNudge = true,
                wasTruncated = truncated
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
            "fill_vault_credential" -> AgentAction.Browser(BrowserOperation.FILL_VAULT_CREDENTIAL, args)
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
            "find_in_document" -> AgentAction.Browser(BrowserOperation.FIND_IN_DOCUMENT, args)
            "find_heading" -> AgentAction.Browser(BrowserOperation.FIND_HEADING, args)
            "extract_section" -> AgentAction.Browser(BrowserOperation.EXTRACT_SECTION, args)
            "extract_element" -> AgentAction.Browser(BrowserOperation.EXTRACT_ELEMENT, args)
            "extract_page_content" -> AgentAction.Browser(BrowserOperation.EXTRACT_PAGE_CONTENT, args)
            "restore_scroll" -> AgentAction.Browser(BrowserOperation.RESTORE_SCROLL, args)
            "record_product_spec" -> AgentAction.Browser(BrowserOperation.RECORD_PRODUCT_SPEC, args)
            "get_research_status" -> AgentAction.Browser(BrowserOperation.GET_RESEARCH_STATUS, args)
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

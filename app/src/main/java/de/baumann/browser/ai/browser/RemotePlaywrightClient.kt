package de.baumann.browser.ai.browser

import de.baumann.browser.ai.ActionResult
import de.baumann.browser.ai.AgentAction
import de.baumann.browser.ai.BrowserActionExecutor
import de.baumann.browser.ai.model.DomSnapshot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.net.URI
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Optional secondary REST client for a user-hosted Playwright / CDP browser server.
 * Used strictly as a fallback for external cross-origin frames and difficult websites;
 * Android WebView remains the primary browser engine.
 *
 * Expected server endpoints:
 * - GET  {endpoint}/health  -> { "ok": true, "version": "..." }
 * - POST {endpoint}/execute -> { "ok": true, "summary": "...", "data": { ... } }
 * - POST {endpoint}/observe -> { "ok": true, "url": "...", "title": "...", "scrollY": 0, ... }
 */
class RemotePlaywrightClient(
    private val endpointProvider: () -> String,
    private val apiKeyProvider: () -> String = { "" },
    private val currentUrlProvider: () -> String = { "" },
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .build()
) : BrowserActionExecutor {

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private var sessionId: String = UUID.randomUUID().toString()

    fun resetSession() {
        sessionId = UUID.randomUUID().toString()
    }

    fun isConfigured(): Boolean = validateEndpoint(endpointProvider()) == null

    suspend fun checkHealth(): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val base = normalizedBaseUrl()
            val reqBuilder = Request.Builder()
                .url("$base/health")
                .get()
            applyAuthHeader(reqBuilder)
            httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    throw IllegalStateException("Playwright bridge returned HTTP ${resp.code}")
                }
                val json = runCatching { JSONObject(body) }.getOrNull()
                val version = json?.optString("version").orEmpty().ifBlank { "ready" }
                "Remote Playwright reachable ($version)"
            }
        }
    }

    override suspend fun execute(action: AgentAction.Browser): ActionResult = withContext(Dispatchers.IO) {
        val validationErr = validateEndpoint(endpointProvider())
        if (validationErr != null) {
            return@withContext ActionResult.Failed("Remote Playwright unavailable: $validationErr")
        }

        runCatching {
            val base = normalizedBaseUrl()
            val argsJson = JSONObject()
            action.arguments.forEach { (k, v) ->
                if (k != "surface") argsJson.put(k, v)
            }
            val payload = JSONObject()
                .put("sessionId", sessionId)
                .put("operation", action.operation.name)
                .put("arguments", argsJson)
                .put("currentUrl", currentUrlProvider())

            val reqBuilder = Request.Builder()
                .url("$base/execute")
                .post(payload.toString().toRequestBody(jsonMediaType))
            applyAuthHeader(reqBuilder)

            httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    return@withContext ActionResult.Failed(
                        "Remote Playwright HTTP ${resp.code}: ${raw.take(120)}"
                    )
                }
                val json = JSONObject(raw)
                val ok = json.optBoolean("ok", true)
                val summary = json.optString("summary", "Executed via remote Playwright")
                if (!ok) {
                    val reason = json.optString("error", summary.ifBlank { "Remote execution failed" })
                    return@withContext ActionResult.Failed(reason)
                }
                val dataMap = linkedMapOf<String, String>()
                dataMap["executionSurface"] = ExecutionSurface.REMOTE_PLAYWRIGHT.name
                json.optJSONObject("data")?.let { obj ->
                    val keys = obj.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        dataMap[k] = obj.optString(k, "")
                    }
                }
                ActionResult.Success(summary = summary, data = dataMap)
            }
        }.getOrElse { err ->
            ActionResult.Failed("Remote Playwright error: ${err.message?.take(140) ?: "connection failed"}")
        }
    }

    suspend fun observe(): Result<DomSnapshot> = withContext(Dispatchers.IO) {
        runCatching {
            val base = normalizedBaseUrl()
            val payload = JSONObject()
                .put("sessionId", sessionId)
                .put("currentUrl", currentUrlProvider())

            val reqBuilder = Request.Builder()
                .url("$base/observe")
                .post(payload.toString().toRequestBody(jsonMediaType))
            applyAuthHeader(reqBuilder)

            httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    throw IllegalStateException("Remote Playwright observe HTTP ${resp.code}")
                }
                val json = JSONObject(raw)
                if (!json.optBoolean("ok", true)) {
                    throw IllegalStateException(json.optString("error", "Observe failed"))
                }
                DomSnapshot(
                    url = json.optString("url", currentUrlProvider()),
                    title = json.optString("title", ""),
                    scrollX = json.optInt("scrollX", 0),
                    scrollY = json.optInt("scrollY", 0),
                    maxScrollY = json.optInt("maxScrollY", 0),
                    docHeight = json.optInt("docHeight", 0),
                    viewportWidth = json.optInt("viewportWidth", 1080),
                    viewportHeight = json.optInt("viewportHeight", 800),
                    visibleText = json.optString("visibleText", ""),
                    readyState = json.optString("readyState", "complete")
                )
            }
        }
    }

    private fun normalizedBaseUrl(): String {
        val raw = endpointProvider().trim().trimEnd('/')
        val err = validateEndpoint(raw)
        if (err != null) throw IllegalArgumentException(err)
        return raw
    }

    private fun applyAuthHeader(builder: Request.Builder) {
        val token = apiKeyProvider().trim()
        if (token.isNotEmpty()) {
            builder.header("Authorization", "Bearer $token")
        }
    }

    companion object {
        fun validateEndpoint(raw: String): String? {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return "Remote Playwright endpoint URL is not configured"
            val uri = runCatching { URI(trimmed) }.getOrNull()
                ?: return "Malformed remote Playwright URL"
            val scheme = uri.scheme?.lowercase().orEmpty()
            if (scheme !in setOf("http", "https")) {
                return "Remote Playwright URL must use http or https"
            }
            if (uri.host.isNullOrBlank()) {
                return "Remote Playwright URL must include a valid host"
            }
            return null
        }
    }
}

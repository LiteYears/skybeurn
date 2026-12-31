package de.baumann.browser.ai.model

import de.baumann.browser.ai.AgentAction
import java.util.UUID

/**
 * Core typed models for the SkyBrowser hybrid AI Agent.
 */
enum class TaskStatus {
    IDLE,
    PLANNING,
    RUNNING,
    AWAITING_APPROVAL,
    AWAITING_SHIZUKU,
    PAUSED,
    COMPLETED,
    FAILED,
    CANCELLED;

    val isActive: Boolean
        get() = this == PLANNING || this == RUNNING || this == AWAITING_APPROVAL || this == AWAITING_SHIZUKU
}

enum class ActionSurface {
    BROWSER,
    DEVICE,
    VISION,
    SYSTEM
}

enum class VerificationStatus {
    PENDING,
    VERIFIED,
    UNVERIFIED,
    FAILED,
    SKIPPED
}

enum class MessageRole {
    USER,
    AGENT,
    SYSTEM
}

enum class ProviderPreset(
    val displayName: String,
    val defaultBaseUrl: String,
    val defaultModel: String
) {
    NVIDIA_NIM(
        displayName = "NVIDIA NIM",
        defaultBaseUrl = "https://integrate.api.nvidia.com/v1",
        defaultModel = "meta/llama-3.3-70b-instruct"
    ),
    OPENAI(
        displayName = "OpenAI",
        defaultBaseUrl = "https://api.openai.com/v1",
        defaultModel = "gpt-4o-mini"
    ),
    CUSTOM(
        displayName = "Custom (OpenAI-compatible)",
        defaultBaseUrl = "http://localhost:11434/v1",
        defaultModel = "qwen2.5:14b"
    )
}

data class AgentConfig(
    val preset: ProviderPreset = ProviderPreset.NVIDIA_NIM,
    val baseUrl: String = ProviderPreset.NVIDIA_NIM.defaultBaseUrl,
    val apiKey: String = "",
    val model: String = ProviderPreset.NVIDIA_NIM.defaultModel,
    val maxSteps: Int = 15,
    val maxRetriesPerStep: Int = 2,
    val enableDeviceAgent: Boolean = true,
    val enableBackgroundService: Boolean = true,
    val enableVisionGrounding: Boolean = false,
    val showLiveCursor: Boolean = true,
    val autoPeekBrowser: Boolean = true
) {
    val isConfigured: Boolean
        get() = baseUrl.isNotBlank() && model.isNotBlank() && (apiKey.isNotBlank() || preset == ProviderPreset.CUSTOM)
}

data class ChatMessage(
    val id: String = UUID.randomUUID().toString(),
    val role: MessageRole,
    val text: String,
    val timestamp: Long = System.currentTimeMillis(),
    val stepId: String? = null
)

data class AgentStep(
    val id: String = UUID.randomUUID().toString(),
    val index: Int,
    val surface: ActionSurface,
    val actionName: String,
    val arguments: Map<String, String> = emptyMap(),
    val thought: String = "",
    val resultSummary: String = "",
    val verificationStatus: VerificationStatus = VerificationStatus.PENDING,
    val verificationDetail: String = "",
    val timestamp: Long = System.currentTimeMillis(),
    val durationMs: Long = 0L,
    val retryAttempt: Int = 0
)

data class PendingApproval(
    val stepIndex: Int,
    val action: AgentAction.Device,
    val reason: String,
    val riskSummary: String,
    val timestamp: Long = System.currentTimeMillis()
)

data class AgentTask(
    val id: String = UUID.randomUUID().toString(),
    val goal: String,
    val status: TaskStatus = TaskStatus.IDLE,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
    val maxSteps: Int = 15,
    val maxRetriesPerStep: Int = 2,
    val steps: List<AgentStep> = emptyList(),
    val finalSummary: String? = null,
    val lastError: String? = null,
    val activeUrl: String = "",
    val activeTitle: String = ""
)

data class LogEntry(
    val timestamp: Long = System.currentTimeMillis(),
    val level: String,
    val tag: String,
    val message: String
)

data class DomElement(
    val id: Int,
    val tag: String,
    val role: String,
    val label: String,
    val text: String,
    val href: String,
    val inputType: String,
    val selector: String,
    val disabled: Boolean,
    val isSensitive: Boolean,
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float
) {
    val displayLabel: String
        get() = listOf(label, text, href)
            .firstOrNull { it.isNotBlank() }
            ?.take(80)
            ?: "<$tag>"
}

data class OffscreenLink(
    val label: String,
    val href: String,
    val tag: String = "a"
)

data class DomSnapshot(
    val url: String = "",
    val title: String = "",
    val scrollX: Int = 0,
    val scrollY: Int = 0,
    val maxScrollY: Int = 0,
    val viewportWidth: Int = 0,
    val viewportHeight: Int = 0,
    val visibleText: String = "",
    val elements: List<DomElement> = emptyList(),
    val offscreenLinks: List<OffscreenLink> = emptyList(),
    val capturedAt: Long = System.currentTimeMillis()
) {
    val isBlank: Boolean
        get() = url.isBlank() || url == "about:blank"

    val scrollPercent: Int
        get() = if (maxScrollY <= 0) 100 else ((scrollY.toFloat() / maxScrollY.toFloat()) * 100f).toInt().coerceIn(0, 100)

    fun toPromptSummary(maxTextChars: Int = 2800, maxElements: Int = 70): String {
        val sb = StringBuilder()
        val scrollHint = when {
            maxScrollY <= 20 -> "SINGLE-SCREEN (no vertical scroll)"
            scrollY <= 10 -> "AT TOP (0%)"
            scrollY >= maxScrollY - 10 -> "AT BOTTOM (100%)"
            else -> "$scrollPercent%"
        }
        sb.appendLine("URL: $url")
        sb.appendLine("Title: $title")
        sb.appendLine("Scroll: y=$scrollY / max=$maxScrollY [$scrollHint] (viewport=${viewportWidth}x${viewportHeight})")
        if (elements.isNotEmpty()) {
            sb.appendLine("Visible interactive elements (${minOf(elements.size, maxElements)} of ${elements.size}):")
            elements.take(maxElements).forEach { el ->
                val sensitiveTag = if (el.isSensitive) " [SENSITIVE-REDACTED]" else ""
                val disabledTag = if (el.disabled) " [DISABLED]" else ""
                val typePart = if (el.inputType.isNotBlank()) " type=${el.inputType}" else ""
                val rolePart = if (el.role.isNotBlank()) " role=${el.role}" else ""
                val hrefPart = if (el.href.isNotBlank() && el.tag == "a") " href=${el.href}" else ""
                sb.appendLine("  [${el.id}] <${el.tag}$rolePart$typePart$hrefPart>$disabledTag$sensitiveTag ${el.displayLabel}")
            }
        } else {
            sb.appendLine("Visible interactive elements: none detected in viewport")
        }
        if (offscreenLinks.isNotEmpty()) {
            sb.appendLine("Key offscreen/navigation links (you can scroll OR navigate directly to href):")
            offscreenLinks.take(25).forEach { link ->
                sb.appendLine("  [OFFSCREEN] <${link.tag} href=${link.href}> ${link.label}")
            }
        }
        val cleanText = visibleText.replace(Regex("\\s+"), " ").trim().take(maxTextChars)
        if (cleanText.isNotEmpty()) {
            sb.appendLine("Visible text excerpt:")
            sb.appendLine(cleanText)
        }
        return sb.toString().trim()
    }
}

data class VerificationResult(
    val passed: Boolean,
    val expected: String,
    val actual: String,
    val confidence: Float,
    val retryable: Boolean = false
) {
    val status: VerificationStatus
        get() = when {
            passed && confidence >= 0.6f -> VerificationStatus.VERIFIED
            passed -> VerificationStatus.UNVERIFIED
            else -> VerificationStatus.FAILED
        }
}

data class PlannedTurn(
    val thought: String = "",
    val assistantMessage: String = "",
    val action: AgentAction? = null,
    val isComplete: Boolean = false,
    val completionSummary: String = "",
    val needsUserInput: Boolean = false,
    val questionToUser: String = ""
)

data class TabSummary(
    val index: Int,
    val title: String,
    val url: String,
    val isActive: Boolean
)

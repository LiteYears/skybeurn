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

enum class TypingSpeed(
    val displayName: String,
    val minCharDelayMs: Long,
    val maxCharDelayMs: Long,
    val spacePauseBonusMs: Long,
    val punctuationPauseBonusMs: Long
) {
    INSTANT("Instant (0 ms)", 0L, 0L, 0L, 0L),
    FAST("Fast (12–24 ms)", 12L, 24L, 18L, 35L),
    NATURAL("Natural (28–58 ms)", 28L, 58L, 42L, 95L),
    DELIBERATE("Careful (60–115 ms)", 60L, 115L, 75L, 160L)
}

data class AgentConfig(
    val preset: ProviderPreset = ProviderPreset.NVIDIA_NIM,
    val baseUrl: String = ProviderPreset.NVIDIA_NIM.defaultBaseUrl,
    val apiKey: String = "",
    val model: String = ProviderPreset.NVIDIA_NIM.defaultModel,
    val maxSteps: Int = 0, // 0 = unlimited; runs until goal completes
    val maxRetriesPerStep: Int = 2,
    val enableDeviceAgent: Boolean = true,
    val enableBackgroundService: Boolean = true,
    val enableVisionGrounding: Boolean = false,
    val enableOcrGrounding: Boolean = true,
    val showLiveCursor: Boolean = true,
    val autoPeekBrowser: Boolean = true,
    val typingSpeed: TypingSpeed = TypingSpeed.NATURAL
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
    val maxSteps: Int = 0, // 0 = runs until goal finished
    val maxRetriesPerStep: Int = 2,
    val steps: List<AgentStep> = emptyList(),
    val finalSummary: String? = null,
    val lastError: String? = null,
    val activeUrl: String = "",
    val activeTitle: String = "",
    val planNotes: String = ""
)

data class LogEntry(
    val timestamp: Long = System.currentTimeMillis(),
    val level: String,
    val tag: String,
    val message: String
)

data class ScrollContainer(
    val id: Int,
    val label: String,
    val axis: String, // "y", "x", or "xy"
    val scrollTop: Int,
    val maxScrollTop: Int,
    val scrollLeft: Int,
    val maxScrollLeft: Int,
    val isWindow: Boolean = false,
    val isDialog: Boolean = false,
    val left: Float = 0f,
    val top: Float = 0f,
    val right: Float = 0f,
    val bottom: Float = 0f
) {
    val verticalPercent: Int
        get() = if (maxScrollTop <= 0) 100 else ((scrollTop.toFloat() / maxScrollTop.toFloat()) * 100f).toInt().coerceIn(0, 100)

    val horizontalPercent: Int
        get() = if (maxScrollLeft <= 0) 100 else ((scrollLeft.toFloat() / maxScrollLeft.toFloat()) * 100f).toInt().coerceIn(0, 100)
}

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
    val bottom: Float,
    val normX: Float = 0f,
    val normY: Float = 0f,
    val occluded: Boolean = false,
    val stateFlags: String = "",
    val inShadowOrFrame: Boolean = false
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

data class OcrRegion(
    val text: String,
    val normX: Float,
    val normY: Float,
    val left: Float = 0f,
    val top: Float = 0f,
    val right: Float = 0f,
    val bottom: Float = 0f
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
    val headings: List<String> = emptyList(),
    val overlays: List<String> = emptyList(),
    val hasCanvas: Boolean = false,
    val elements: List<DomElement> = emptyList(),
    val offscreenLinks: List<OffscreenLink> = emptyList(),
    val ocrRegions: List<OcrRegion> = emptyList(),
    val scrollContainers: List<ScrollContainer> = emptyList(),
    val validationErrors: List<String> = emptyList(),
    val capturedAt: Long = System.currentTimeMillis()
) {
    val isBlank: Boolean
        get() = url.isBlank() || url == "about:blank"

    val scrollPercent: Int
        get() = if (maxScrollY <= 0) 100 else ((scrollY.toFloat() / maxScrollY.toFloat()) * 100f).toInt().coerceIn(0, 100)

    fun toPromptSummary(maxTextChars: Int = 2600, maxElements: Int = 90): String {
        val sb = StringBuilder()
        val scrollHint = when {
            maxScrollY <= 20 -> "SINGLE-SCREEN (no window scroll)"
            scrollY <= 10 -> "AT TOP (0%)"
            scrollY >= maxScrollY - 10 -> "AT BOTTOM (100%)"
            else -> "$scrollPercent%"
        }
        sb.appendLine("URL: $url")
        sb.appendLine("Title: $title")
        sb.appendLine("Scroll: y=$scrollY / max=$maxScrollY [$scrollHint] (viewport=${viewportWidth}x${viewportHeight})")
        val nestedScrollers = scrollContainers.filter { !it.isWindow }
        if (nestedScrollers.isNotEmpty()) {
            sb.appendLine("Scrollable containers (use scroll containerId=ID for nested regions):")
            nestedScrollers.take(6).forEach { sc ->
                val dlg = if (sc.isDialog) " [MODAL]" else ""
                val yInfo = if (sc.maxScrollTop > 12) "y=${sc.scrollTop}/${sc.maxScrollTop} (${sc.verticalPercent}%)" else ""
                val xInfo = if (sc.maxScrollLeft > 12) "x=${sc.scrollLeft}/${sc.maxScrollLeft} (${sc.horizontalPercent}%)" else ""
                val pos = listOf(yInfo, xInfo).filter { it.isNotEmpty() }.joinToString(" ")
                sb.appendLine("  [SCROLL-${sc.id}]${dlg} axis=${sc.axis} $pos ${sc.label}")
            }
        }
        if (overlays.isNotEmpty()) {
            sb.appendLine("ACTIVE OVERLAYS / MODALS (dismiss first if blocking):")
            overlays.take(5).forEach { sb.appendLine("  ! $it") }
        }
        if (validationErrors.isNotEmpty()) {
            sb.appendLine("FORM VALIDATION MESSAGES:")
            validationErrors.take(5).forEach { sb.appendLine("  * $it") }
        }
        if (headings.isNotEmpty()) {
            sb.appendLine("Page structure (headings): ${headings.take(10).joinToString(" | ")}")
        }
        if (hasCanvas) {
            sb.appendLine("Note: Page contains <canvas> UI — prefer OCR coordinates (click_at) if target is not in DOM.")
        }
        if (elements.isNotEmpty()) {
            sb.appendLine("Visible interactive elements (${minOf(elements.size, maxElements)} of ${elements.size}):")
            elements.take(maxElements).forEach { el ->
                val sensitiveTag = if (el.isSensitive) " [SENSITIVE-REDACTED]" else ""
                val disabledTag = if (el.disabled) " [DISABLED]" else ""
                val occludedTag = if (el.occluded) " [COVERED]" else ""
                val stateTag = if (el.stateFlags.isNotBlank()) " [${el.stateFlags}]" else ""
                val shadowTag = if (el.inShadowOrFrame) " [DEEP]" else ""
                val typePart = if (el.inputType.isNotBlank()) " type=${el.inputType}" else ""
                val rolePart = if (el.role.isNotBlank()) " role=${el.role}" else ""
                val hrefPart = if (el.href.isNotBlank() && el.tag == "a") " href=${el.href}" else ""
                val posPart = if (el.normX > 0f || el.normY > 0f) {
                    " @(${"%.2f".format(el.normX)},${"%.2f".format(el.normY)})"
                } else ""
                sb.appendLine("  [${el.id}] <${el.tag}$rolePart$typePart$hrefPart>$posPart$stateTag$shadowTag$disabledTag$occludedTag$sensitiveTag ${el.displayLabel}")
            }
        } else {
            sb.appendLine("Visible interactive elements: none detected in viewport")
        }
        if (ocrRegions.isNotEmpty()) {
            sb.appendLine("On-screen OCR text map (use click_at with x,y if DOM misses a target):")
            ocrRegions.take(35).forEach { r ->
                sb.appendLine("  [OCR] @(${"%.2f".format(r.normX)},${"%.2f".format(r.normY)}) \"${r.text.take(65)}\"")
            }
        }
        if (offscreenLinks.isNotEmpty()) {
            sb.appendLine("Key offscreen/navigation links (scroll OR navigate directly to href):")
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
    val questionToUser: String = "",
    val needsToolNudge: Boolean = false,
    val planUpdate: String? = null
)

data class TabSummary(
    val index: Int,
    val title: String,
    val url: String,
    val isActive: Boolean
)

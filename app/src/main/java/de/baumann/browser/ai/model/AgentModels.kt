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
    val typingSpeed: TypingSpeed = TypingSpeed.NATURAL,
    val budgetConfig: ExecutionBudgetConfig = ExecutionBudgetConfig(),
    val remotePlaywrightEnabled: Boolean = false,
    val remotePlaywrightEndpoint: String = "",
    val remotePlaywrightApiKey: String = "",
    val remotePlaywrightAutoEscalate: Boolean = true
) {
    val isConfigured: Boolean
        get() = baseUrl.isNotBlank() && model.isNotBlank() && (apiKey.isNotBlank() || preset == ProviderPreset.CUSTOM)

    val isRemotePlaywrightConfigured: Boolean
        get() = remotePlaywrightEnabled && remotePlaywrightEndpoint.isNotBlank()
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
    val inShadowOrFrame: Boolean = false,
    val frameId: String = ""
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
    val bottom: Float = 0f,
    val confidence: Float = 1f,
    val isActionable: Boolean = false
)

enum class OverlayKind {
    DIALOG,
    NEWSLETTER,
    COOKIE_CONSENT,
    PROMOTIONAL,
    PAYWALL,
    BACKDROP,
    FIXED_BANNER,
    STICKY_HEADER,
    UNKNOWN
}

enum class FailureCause {
    NONE,
    STALE_ELEMENT,
    OVERLAY_BLOCKING,
    OVERLAY_NOT_DISMISSED,
    LOADING_OR_TRANSITION,
    NAVIGATION_CHANGED,
    WRONG_TARGET_OR_COORDS,
    NO_DOM_CHANGE,
    SCROLL_STUCK,
    VALIDATION_ERROR,
    EXECUTION_STALLED,
    POLICY_REJECTED,
    ELEMENT_NOT_FOUND,
    CROSS_ORIGIN_IFRAME,
    TARGET_IS_CONTAINER
}

enum class EscalationStrategy(val rank: Int, val label: String) {
    ACCESSIBLE_ROLE_LOOKUP(1, "Accessible role/name lookup"),
    DOM_OVERLAY_INSPECTION(2, "DOM inspection of overlay"),
    UNLABELED_SVG_INSPECTION(3, "Inspect unlabeled controls and SVGs"),
    VISUAL_TARGETING(4, "Screenshot/OCR visual targeting"),
    KEYBOARD_OR_OUTSIDE_CLICK(5, "Keyboard dismissal / outside interaction"),
    DIRECT_DOM_EXTRACTION(6, "Extract underlying content directly from DOM"),
    ALTERNATIVE_SOURCE(7, "Navigate to an alternative source")
}

enum class RecoveryState {
    NORMAL,
    DIAGNOSING,
    REFRESHING_STATE,
    ESCALATING_STRATEGY,
    BACKOFF,
    BLOCKED
}

enum class InvalidationReason {
    INITIAL,
    NAVIGATION,
    SCROLL,
    CLICK,
    INPUT,
    KEY_PRESS,
    MODAL_TRANSITION,
    TAB_SWITCH,
    LAYOUT_SHIFT,
    STALE_TIMEOUT,
    RECOVERY_REFRESH
}

data class OverlayControl(
    val label: String,
    val tag: String,
    val role: String = "",
    val selector: String = "",
    val elementId: Int = -1,
    val matchKind: String = "semantic", // semantic, attribute, svg_icon, text_fallback
    val confidence: Float = 0.5f,
    val isUnlabeledSvg: Boolean = false,
    val normX: Float = 0f,
    val normY: Float = 0f,
    val inCorner: Boolean = false
)

data class OverlayInfo(
    val id: Int,
    val kind: OverlayKind = OverlayKind.UNKNOWN,
    val containerSelector: String = "",
    val textPreview: String = "",
    val zIndex: Int = 0,
    val position: String = "",
    val viewportCoverage: Float = 0f,
    val blocksCenter: Boolean = false,
    val isBackdrop: Boolean = false,
    val dismissControls: List<OverlayControl> = emptyList(),
    val left: Float = 0f,
    val top: Float = 0f,
    val right: Float = 0f,
    val bottom: Float = 0f
) {
    val bestControl: OverlayControl?
        get() = dismissControls.maxByOrNull { it.confidence }

    val dismissible: Boolean
        get() = dismissControls.isNotEmpty() || (!isBackdrop && kind != OverlayKind.PAYWALL)

    val fingerprint: String
        get() = "${kind.name}|${containerSelector.take(40)}|${textPreview.lowercase().replace(Regex("\\s+"), " ").take(48)}"
}

data class HeadingNode(
    val level: Int,
    val text: String,
    val selector: String = "",
    val top: Float = 0f,
    val inViewport: Boolean = false
) {
    val label: String
        get() = "H$level: $text"
}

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
    val capturedAt: Long = System.currentTimeMillis(),
    val revision: Long = 0L,
    val docWidth: Int = 0,
    val docHeight: Int = 0,
    val maxScrollX: Int = 0,
    val readyState: String = "",
    val activeTabIndex: Int = 0,
    val tabCount: Int = 1,
    val overlayInfos: List<OverlayInfo> = emptyList(),
    val headingNodes: List<HeadingNode> = emptyList(),
    val iframes: List<IframeInfo> = emptyList(),
    val accessibilityTargets: List<ScreenTarget> = emptyList(),
    val calibration: CoordinateCalibration = CoordinateCalibration(),
    val visualSignature: de.baumann.browser.ai.vision.VisualSignature? = null,
    val stale: Boolean = false,
    val invalidationReason: String = ""
) {
    val isBlank: Boolean
        get() = url.isBlank() || url == "about:blank"

    val hasInaccessibleIframe: Boolean
        get() = iframes.any { !it.accessible && it.inaccessibleReason != "empty" }

    val dominantInaccessibleIframe: IframeInfo?
        get() = iframes
            .filter { !it.accessible && it.isDominant }
            .maxByOrNull { it.viewportCoverage }

    val screenTargets: List<ScreenTarget>
        get() = ScreenTargetResolver.buildTargets(this)

    val scrollPercent: Int
        get() = if (maxScrollY <= 0) 100 else ((scrollY.toFloat() / maxScrollY.toFloat()) * 100f).toInt().coerceIn(0, 100)

    val blockingOverlays: List<OverlayInfo>
        get() = overlayInfos.filter {
            it.blocksCenter || it.viewportCoverage >= 0.35f ||
                it.kind in setOf(OverlayKind.DIALOG, OverlayKind.NEWSLETTER, OverlayKind.PAYWALL, OverlayKind.PROMOTIONAL, OverlayKind.COOKIE_CONSENT)
        }

    val overlayFingerprint: String
        get() = if (overlayInfos.isNotEmpty()) {
            overlayInfos.sortedBy { it.fingerprint }.joinToString(";") { it.fingerprint }
        } else {
            overlays.sorted().joinToString(";") { it.take(48) }
        }

    val contentFingerprint: String
        get() {
            val textKey = visibleText.replace(Regex("\\s+"), " ").trim().take(240).hashCode()
            val elemKey = elements.take(30).joinToString(",") { "${it.tag}:${it.label.take(16)}:${it.stateFlags}" }.hashCode()
            return "$url|$scrollY/$maxScrollY|ov=$overlayFingerprint|t=$textKey|e=$elemKey"
        }

    fun toPromptSummary(maxTextChars: Int = 2600, maxElements: Int = 90): String {
        val sb = StringBuilder()
        val scrollHint = when {
            maxScrollY <= 20 -> "SINGLE-SCREEN (no window scroll)"
            scrollY <= 10 -> "AT TOP (0%)"
            scrollY >= maxScrollY - 10 -> "AT BOTTOM (100%)"
            else -> "$scrollPercent%"
        }
        val revPart = if (revision > 0L) " [rev=$revision${if (stale) " STALE" else " FRESH"}]" else ""
        val readyPart = if (readyState.isNotBlank()) " ready=$readyState" else ""
        val tabPart = if (tabCount > 1) " tab=${activeTabIndex + 1}/$tabCount" else ""
        sb.appendLine("URL: $url$revPart$tabPart$readyPart")
        sb.appendLine("Title: $title")
        val docPart = if (docHeight > 0 || docWidth > 0) " doc=${docWidth}x${docHeight}" else ""
        sb.appendLine("Scroll: y=$scrollY / max=$maxScrollY [$scrollHint] (viewport=${viewportWidth}x${viewportHeight}$docPart)")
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
        if (overlayInfos.isNotEmpty()) {
            sb.appendLine("ACTIVE OVERLAYS / MODALS (prefer dismiss_overlay or extract_content instead of guessing coordinates):")
            overlayInfos.take(5).forEach { ov ->
                val cov = (ov.viewportCoverage * 100f).toInt().coerceIn(0, 100)
                val blk = if (ov.blocksCenter) " BLOCKS_CENTER" else ""
                val bd = if (ov.isBackdrop) " BACKDROP" else ""
                val best = ov.bestControl?.let { ctrl ->
                    val svgTag = if (ctrl.isUnlabeledSvg) " [SVG-ICON]" else ""
                    val idTag = if (ctrl.elementId > 0) " id=${ctrl.elementId}" else ""
                    " -> control: '${ctrl.label}'$idTag$svgTag (${ctrl.matchKind})"
                } ?: " -> no direct close control found"
                sb.appendLine("  ! [OV-${ov.id}] ${ov.kind} cov=$cov% z=${ov.zIndex}$blk$bd ${ov.textPreview.take(70)}$best")
            }
        } else if (overlays.isNotEmpty()) {
            sb.appendLine("ACTIVE OVERLAYS / MODALS (dismiss first if blocking):")
            overlays.take(5).forEach { sb.appendLine("  ! $it") }
        }
        if (validationErrors.isNotEmpty()) {
            sb.appendLine("FORM VALIDATION MESSAGES:")
            validationErrors.take(5).forEach { sb.appendLine("  * $it") }
        }
        if (headingNodes.isNotEmpty()) {
            val hList = headingNodes.take(12).joinToString(" | ") { h ->
                val vis = if (h.inViewport) "*" else ""
                "${h.label}$vis"
            }
            sb.appendLine("Page structure (headings, *=in viewport): $hList")
        } else if (headings.isNotEmpty()) {
            sb.appendLine("Page structure (headings): ${headings.take(10).joinToString(" | ")}")
        }
        if (iframes.isNotEmpty()) {
            sb.appendLine("IFRAMES DETECTED (${iframes.size}):")
            iframes.take(6).forEach { f ->
                val accessTag = if (f.accessible) "SAME-ORIGIN" else "CROSS-ORIGIN/${f.inaccessibleReason.uppercase().ifBlank { "ISOLATED" }}"
                val cov = (f.viewportCoverage * 100f).toInt().coerceIn(0, 100)
                val originPart = f.origin.ifBlank { f.src.take(40) }.ifBlank { "unknown-origin" }
                sb.appendLine("  [${f.id}] d=${f.depth} $accessTag cov=$cov% box=(${"%.2f".format(f.box.left)},${"%.2f".format(f.box.top)})..(${"%.2f".format(f.box.right)},${"%.2f".format(f.box.bottom)}) origin=$originPart")
            }
            dominantInaccessibleIframe?.let { dom ->
                sb.appendLine("  ! Dominant cross-origin iframe [${dom.id}] covers ${(dom.viewportCoverage * 100f).toInt()}% — parent JS cannot inspect its controls. Do NOT repeat extract_page_content or re-tap failed coords; rely on OCR/Accessibility and verify visual change after any tap.")
            }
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
                val frameTag = if (el.frameId.isNotBlank()) " [${el.frameId}]" else ""
                val typePart = if (el.inputType.isNotBlank()) " type=${el.inputType}" else ""
                val rolePart = if (el.role.isNotBlank()) " role=${el.role}" else ""
                val hrefPart = if (el.href.isNotBlank() && el.tag == "a") " href=${el.href}" else ""
                val posPart = if (el.normX > 0f || el.normY > 0f) {
                    " @(${"%.2f".format(el.normX)},${"%.2f".format(el.normY)})"
                } else ""
                sb.appendLine("  [${el.id}] <${el.tag}$rolePart$typePart$hrefPart>$posPart$stateTag$shadowTag$frameTag$disabledTag$occludedTag$sensitiveTag ${el.displayLabel}")
            }
        } else {
            sb.appendLine("Visible interactive elements: none detected in viewport")
        }
        if (accessibilityTargets.isNotEmpty()) {
            sb.appendLine("Accessibility-exposed controls (${minOf(accessibilityTargets.size, 18)} of ${accessibilityTargets.size}):")
            accessibilityTargets.take(18).forEach { a ->
                val fTag = a.iframeId?.let { " [$it]" }.orEmpty()
                sb.appendLine("  [A11Y] role=${a.role} @(${"%.2f".format(a.centerX)},${"%.2f".format(a.centerY)})$fTag ${a.label.take(64)}")
            }
        }
        if (ocrRegions.isNotEmpty()) {
            val selectedOcr = de.baumann.browser.ai.vision.OcrPostProcessor.selectForPrompt(
                ocrRegions = ocrRegions,
                domElements = elements,
                maxCount = 30
            )
            if (selectedOcr.isNotEmpty()) {
                sb.appendLine("On-screen OCR text map (use click_at with x,y if DOM misses a target):")
                selectedOcr.forEach { r ->
                    val frame = calibration.resolveDeepestIframeAt(r.normX, r.normY, iframes)
                    val iframeTag = if (frame != null && !frame.accessible) " [X-IFRAME:${frame.id}]" else if (frame != null) " [${frame.id}]" else ""
                    val tag = if (r.isActionable) "[OCR*]" else "[OCR]"
                    val confTag = if (r.confidence in 0f..0.55f) " ~" else ""
                    sb.appendLine("  $tag @(${"%.2f".format(r.normX)},${"%.2f".format(r.normY)})$iframeTag$confTag \"${r.text.take(70)}\"")
                }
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
    val retryable: Boolean = false,
    val failureCause: FailureCause = FailureCause.NONE,
    val stateChanged: Boolean = false,
    val overlayRemoved: Boolean = false,
    val contentExpanded: Boolean = false,
    val targetVisible: Boolean = false
) {
    val status: VerificationStatus
        get() = when {
            passed && confidence >= 0.6f -> VerificationStatus.VERIFIED
            passed -> VerificationStatus.UNVERIFIED
            else -> VerificationStatus.FAILED
        }
}

data class VerifiedActionRecord(
    val objective: String,
    val selectedTarget: String,
    val preStateRevision: Long,
    val preStateSummary: String,
    val executedAction: String,
    val postStateRevision: Long,
    val postStateSummary: String,
    val verification: VerificationResult
)

data class StructuredTaskState(
    val currentObjective: String,
    val completedActions: List<String> = emptyList(),
    val failedActions: List<String> = emptyList(),
    val testedStrategies: List<String> = emptyList(),
    val currentBlockers: List<String> = emptyList(),
    val availableRecoveryStrategies: List<EscalationStrategy> = emptyList(),
    val lastVerifiedState: String = "",
    val traceLines: List<String> = emptyList(),
    val recoveryState: RecoveryState = RecoveryState.NORMAL
) {
    fun toPromptBlock(includeObjective: Boolean = true, compact: Boolean = false): String {
        val sb = StringBuilder()
        sb.appendLine("RECOVERY STATE [${recoveryState.name}]:")
        if (includeObjective && currentObjective.isNotBlank()) {
            sb.appendLine("  Objective: ${currentObjective.take(120)}")
        }
        if (!compact && lastVerifiedState.isNotBlank()) {
            sb.appendLine("  Last verified: $lastVerifiedState")
        }
        if (currentBlockers.isNotEmpty()) {
            sb.appendLine("  Blockers: ${currentBlockers.take(if (compact) 2 else 3).joinToString("; ")}")
        }
        if (testedStrategies.isNotEmpty()) {
            sb.appendLine("  Tested (skip): ${testedStrategies.joinToString(", ")}")
        }
        if (availableRecoveryStrategies.isNotEmpty()) {
            sb.appendLine("  Next recovery: ${availableRecoveryStrategies.take(3).joinToString(" -> ") { "${it.rank}:${it.name}" }}")
        }
        if (!compact && completedActions.isNotEmpty()) {
            sb.appendLine("  Done: ${completedActions.takeLast(3).joinToString(" | ")}")
        }
        if (failedActions.isNotEmpty()) {
            sb.appendLine("  Failed (avoid): ${failedActions.takeLast(if (compact) 2 else 4).joinToString(" | ")}")
        }
        return sb.toString().trim()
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
    val wasTruncated: Boolean = false,
    val planUpdate: String? = null
)

data class TabSummary(
    val index: Int,
    val title: String,
    val url: String,
    val isActive: Boolean
)

package de.baumann.browser.ai.model

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Coordinate space for a detected UI target bounding box or center point.
 */
enum class CoordinateSpace {
    /** Normalized 0..1 relative to the CSS visual viewport (`window.innerWidth`/`innerHeight`). */
    VIEWPORT_NORMALIZED,
    /** Normalized 0..1 relative to the captured WebView screenshot bitmap. */
    SCREENSHOT_NORMALIZED,
    /** Raw Android WebView view pixel coordinates. */
    WEBVIEW_PX,
    /** Normalized 0..1 relative to a specific iframe container's bounds. */
    IFRAME_LOCAL
}

/**
 * Source signal that discovered a [ScreenTarget].
 */
enum class DetectionMethod {
    DOM,
    SHADOW_DOM,
    SAME_ORIGIN_IFRAME,
    OCR,
    ACCESSIBILITY,
    HYBRID
}

/**
 * Outcome recorded for a target after an interaction attempt.
 */
enum class TargetOutcome {
    UNTRIED,
    VERIFIED_CHANGE,
    NO_CHANGE,
    CONTAINER_ONLY,
    BLOCKED_CROSS_ORIGIN,
    OCCLUDED
}

/**
 * Normalized bounding box (typically 0..1 in its declared [CoordinateSpace]).
 */
data class NormalizedBox(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float
) {
    val width: Float get() = (right - left).coerceAtLeast(0f)
    val height: Float get() = (bottom - top).coerceAtLeast(0f)
    val area: Float get() = width * height
    val centerX: Float get() = (left + right) / 2f
    val centerY: Float get() = (top + bottom) / 2f

    fun contains(x: Float, y: Float, margin: Float = 0f): Boolean =
        x >= (left - margin) && x <= (right + margin) &&
            y >= (top - margin) && y <= (bottom + margin)

    fun distanceTo(x: Float, y: Float): Float =
        hypot((centerX - x).toDouble(), (centerY - y).toDouble()).toFloat()

    fun iou(other: NormalizedBox): Float {
        val ix1 = max(left, other.left)
        val iy1 = max(top, other.top)
        val ix2 = min(right, other.right)
        val iy2 = min(bottom, other.bottom)
        val inter = (ix2 - ix1).coerceAtLeast(0f) * (iy2 - iy1).coerceAtLeast(0f)
        if (inter <= 0f) return 0f
        val union = area + other.area - inter
        return if (union <= 0f) 0f else inter / union
    }

    fun clamp01(): NormalizedBox = NormalizedBox(
        left = left.coerceIn(0f, 1f),
        top = top.coerceIn(0f, 1f),
        right = right.coerceIn(0f, 1f),
        bottom = bottom.coerceIn(0f, 1f)
    )
}

/**
 * Structural metadata for an `<iframe>` detected on the page.
 * Cross-origin isolation is strictly respected: `accessible` is false whenever
 * parent-page JavaScript cannot read `contentDocument`.
 */
data class IframeInfo(
    val id: String,
    val parentId: String = "",
    val depth: Int = 0,
    val name: String = "",
    val title: String = "",
    val src: String = "",
    val origin: String = "",
    val accessible: Boolean = false,
    val inaccessibleReason: String = "",
    val box: NormalizedBox = NormalizedBox(0f, 0f, 0f, 0f),
    val viewportCoverage: Float = 0f,
    val isSandboxed: Boolean = false
) {
    val label: String
        get() = listOf(title, name, origin, id).firstOrNull { it.isNotBlank() }?.take(48) ?: id

    val isDominant: Boolean
        get() = viewportCoverage >= 0.40f || (box.width >= 0.65f && box.height >= 0.45f)
}

/**
 * Unified perception record shared across DOM, Shadow DOM, same-origin iframe,
 * Accessibility tree, and OCR detections.
 */
data class ScreenTarget(
    val targetId: String,
    val label: String,
    val tag: String = "",
    val role: String = "",
    val box: NormalizedBox,
    val coordinateSpace: CoordinateSpace = CoordinateSpace.VIEWPORT_NORMALIZED,
    val detectionMethod: DetectionMethod = DetectionMethod.DOM,
    val confidence: Float = 1f,
    val iframeId: String? = null,
    val iframeOrigin: String? = null,
    val iframeAccessible: Boolean = true,
    val isContainer: Boolean = false,
    val isActionable: Boolean = true,
    val elementId: Int? = null,
    val lastOutcome: TargetOutcome = TargetOutcome.UNTRIED,
    val attemptCount: Int = 0
) {
    val centerX: Float get() = box.centerX
    val centerY: Float get() = box.centerY
}

/**
 * Calibration parameters mapping screenshot, CSS visual viewport, and Android WebView pixels.
 */
data class CoordinateCalibration(
    val cssViewportWidth: Float = 1f,
    val cssViewportHeight: Float = 1f,
    val devicePixelRatio: Float = 1f,
    val visualViewportOffsetX: Float = 0f,
    val visualViewportOffsetY: Float = 0f,
    val visualViewportScale: Float = 1f,
    val webViewWidthPx: Int = 0,
    val webViewHeightPx: Int = 0,
    val windowOffsetX: Int = 0,
    val windowOffsetY: Int = 0
) {
    /**
     * Converts normalized viewport coordinates (0..1) to Android WebView pixel coordinates
     * suitable for `MotionEvent` dispatch, clamping safely inside the rendered WebView.
     */
    fun normalizedToWebViewPx(normX: Float, normY: Float): Pair<Float, Float> {
        val w = webViewWidthPx.coerceAtLeast(1).toFloat()
        val h = webViewHeightPx.coerceAtLeast(1).toFloat()
        val scale = if (visualViewportScale > 0.1f) visualViewportScale else 1f
        val adjX = if (cssViewportWidth > 1f && abs(scale - 1f) > 0.02f) {
            ((normX * cssViewportWidth - visualViewportOffsetX) / cssViewportWidth) * scale
        } else {
            normX
        }
        val adjY = if (cssViewportHeight > 1f && abs(scale - 1f) > 0.02f) {
            ((normY * cssViewportHeight - visualViewportOffsetY) / cssViewportHeight) * scale
        } else {
            normY
        }
        val px = (adjX.coerceIn(0.005f, 0.995f) * w)
        val py = (adjY.coerceIn(0.005f, 0.995f) * h)
        return px to py
    }

    /**
     * Converts normalized screenshot coordinates (0..1) into CSS viewport pixels for
     * `document.elementFromPoint(x, y)` hit-testing.
     */
    fun normalizedToCssViewportPx(normX: Float, normY: Float): Pair<Float, Float> {
        val vw = cssViewportWidth.coerceAtLeast(1f)
        val vh = cssViewportHeight.coerceAtLeast(1f)
        val scale = if (visualViewportScale > 0.1f) visualViewportScale else 1f
        val cssX = (normX.coerceIn(0f, 1f) * (vw / scale)) + visualViewportOffsetX
        val cssY = (normY.coerceIn(0f, 1f) * (vh / scale)) + visualViewportOffsetY
        return cssX.coerceIn(0f, vw - 1f) to cssY.coerceIn(0f, vh - 1f)
    }

    /**
     * Maps coordinates inside an iframe's local 0..1 space into top-level viewport 0..1 space.
     */
    fun iframeLocalToViewport(localX: Float, localY: Float, iframe: IframeInfo): Pair<Float, Float> {
        val vx = iframe.box.left + localX.coerceIn(0f, 1f) * iframe.box.width
        val vy = iframe.box.top + localY.coerceIn(0f, 1f) * iframe.box.height
        return vx.coerceIn(0f, 1f) to vy.coerceIn(0f, 1f)
    }

    fun resolveDeepestIframeAt(normX: Float, normY: Float, iframes: List<IframeInfo>): IframeInfo? =
        iframes
            .filter { it.box.contains(normX, normY, margin = 0.004f) }
            .sortedWith(compareByDescending<IframeInfo> { it.depth }.thenBy { it.box.area })
            .firstOrNull()
}

/**
 * Spatial cluster of failed tap coordinates on the current screen state so recovery
 * refuses to retry nearly identical coordinates after an unverified tap or iframe hit.
 */
data class FailedCoordCluster(
    val normX: Float,
    val normY: Float,
    val radius: Float = DEFAULT_RADIUS,
    val reason: String = "",
    val hitTag: String = "",
    val iframeId: String? = null,
    val isCrossOriginIframe: Boolean = false,
    val attempts: Int = 1,
    val lastTimestamp: Long = System.currentTimeMillis()
) {
    fun contains(x: Float, y: Float): Boolean =
        hypot((normX - x).toDouble(), (normY - y).toDouble()).toFloat() <= radius

    companion object {
        const val DEFAULT_RADIUS = 0.055f
    }
}

/**
 * Builds unified [ScreenTarget] records from DOM, OCR, Accessibility, and iframe snapshots.
 */
object ScreenTargetResolver {

    fun buildTargets(snapshot: DomSnapshot): List<ScreenTarget> {
        val vw = snapshot.viewportWidth.coerceAtLeast(1).toFloat()
        val vh = snapshot.viewportHeight.coerceAtLeast(1).toFloat()
        val calibration = snapshot.calibration
        val iframes = snapshot.iframes
        val out = ArrayList<ScreenTarget>()

        // 1. DOM / Shadow DOM / Same-origin iframe elements
        for (el in snapshot.elements) {
            val box = NormalizedBox(
                left = (el.left / vw).coerceIn(0f, 1f),
                top = (el.top / vh).coerceIn(0f, 1f),
                right = (el.right / vw).coerceIn(0f, 1f),
                bottom = (el.bottom / vh).coerceIn(0f, 1f)
            )
            val isIframeTag = el.tag.equals("iframe", ignoreCase = true)
            val containingFrame = if (el.frameId.isNotBlank()) {
                iframes.firstOrNull { it.id == el.frameId }
            } else if (!isIframeTag) {
                calibration.resolveDeepestIframeAt(el.normX, el.normY, iframes)
            } else {
                iframes.firstOrNull { it.box.iou(box) >= 0.6f }
            }
            val method = when {
                el.frameId.isNotBlank() -> DetectionMethod.SAME_ORIGIN_IFRAME
                el.inShadowOrFrame -> DetectionMethod.SHADOW_DOM
                else -> DetectionMethod.DOM
            }
            out.add(
                ScreenTarget(
                    targetId = "dom:${el.id}",
                    label = el.displayLabel,
                    tag = el.tag,
                    role = el.role,
                    box = box,
                    coordinateSpace = CoordinateSpace.VIEWPORT_NORMALIZED,
                    detectionMethod = method,
                    confidence = if (el.occluded) 0.45f else 0.96f,
                    iframeId = containingFrame?.id,
                    iframeOrigin = containingFrame?.origin?.takeIf { it.isNotBlank() },
                    iframeAccessible = containingFrame?.accessible ?: true,
                    isContainer = isIframeTag,
                    isActionable = !el.disabled && !isIframeTag,
                    elementId = el.id,
                    lastOutcome = if (el.occluded) TargetOutcome.OCCLUDED else TargetOutcome.UNTRIED
                )
            )
        }

        // 2. Accessibility-tree targets (when available for WebView/cross-origin content)
        for (a11y in snapshot.accessibilityTargets) {
            val frame = calibration.resolveDeepestIframeAt(a11y.centerX, a11y.centerY, iframes)
            val duplicateDom = out.any {
                it.detectionMethod != DetectionMethod.OCR &&
                    !it.isContainer &&
                    it.box.iou(a11y.box) >= 0.65f &&
                    it.label.equals(a11y.label, ignoreCase = true)
            }
            if (!duplicateDom) {
                out.add(
                    a11y.copy(
                        iframeId = a11y.iframeId ?: frame?.id,
                        iframeOrigin = a11y.iframeOrigin ?: frame?.origin?.takeIf { it.isNotBlank() },
                        iframeAccessible = frame?.accessible ?: a11y.iframeAccessible
                    )
                )
            }
        }

        // 3. OCR targets (tagged with containing iframe & fused if overlapping DOM)
        for ((idx, region) in snapshot.ocrRegions.withIndex()) {
            val box = if (region.right > region.left && region.bottom > region.top) {
                NormalizedBox(region.left, region.top, region.right, region.bottom).clamp01()
            } else {
                val halfW = 0.04f
                val halfH = 0.02f
                NormalizedBox(region.normX - halfW, region.normY - halfH, region.normX + halfW, region.normY + halfH).clamp01()
            }
            val frame = calibration.resolveDeepestIframeAt(region.normX, region.normY, iframes)
            val overlappingDom = out.indexOfFirst {
                it.detectionMethod != DetectionMethod.OCR &&
                    !it.isContainer &&
                    (it.box.contains(region.normX, region.normY, 0.015f) || it.box.iou(box) >= 0.40f)
            }
            if (overlappingDom >= 0) {
                // Fuse into hybrid confidence signal without duplicating the target
                val existing = out[overlappingDom]
                out[overlappingDom] = existing.copy(
                    detectionMethod = DetectionMethod.HYBRID,
                    confidence = max(existing.confidence, region.confidence.coerceIn(0.3f, 0.99f))
                )
            } else {
                val cleanSlug = region.text.lowercase().replace(Regex("[^a-z0-9]+"), "").take(16)
                out.add(
                    ScreenTarget(
                        targetId = "ocr:$idx:$cleanSlug",
                        label = region.text.take(70),
                        tag = "ocr",
                        role = if (region.isActionable) "button" else "text",
                        box = box,
                        coordinateSpace = CoordinateSpace.SCREENSHOT_NORMALIZED,
                        detectionMethod = DetectionMethod.OCR,
                        confidence = region.confidence.coerceIn(0.1f, 1.0f),
                        iframeId = frame?.id,
                        iframeOrigin = frame?.origin?.takeIf { it.isNotBlank() },
                        iframeAccessible = frame?.accessible ?: true,
                        isContainer = false,
                        isActionable = region.isActionable
                    )
                )
            }
        }
        return out
    }
}

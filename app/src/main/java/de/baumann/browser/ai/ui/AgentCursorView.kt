package de.baumann.browser.ai.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.view.animation.PathInterpolator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import kotlin.math.hypot
import kotlin.random.Random

/**
 * Non-blocking overlay view rendering a smooth, human-like animated AI cursor
 * directly over the active WebView.
 *
 * Features:
 * - Curved cubic Bézier pointer trajectories with gentle natural arc variance.
 * - Fading motion trail dots along the traveled curve.
 * - Target element focus halo box + expanding click ripple ring.
 * - Compact floating action label pill beside the cursor.
 * - Press-scale animation and automatic idle fade-out.
 */
class AgentCursorView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private var cursorX = -100f
    private var cursorY = -100f
    private var cursorAlpha = 0f
    private var cursorScale = 1f
    private var labelText = ""

    private var rippleProgress = 0f
    private var rippleX = 0f
    private var rippleY = 0f
    private var rippleVisible = false

    private var highlightRect: RectF? = null
    private var highlightAlpha = 0f

    private val trailPoints = ArrayDeque<PointF>()
    private var activeMoveAnimator: ValueAnimator? = null
    private var activeRippleAnimator: ValueAnimator? = null
    private var activeFadeAnimator: ValueAnimator? = null
    private var pendingHideRunnable: Runnable? = null

    private val dp = resources.displayMetrics.density

    private val arrowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#0A0A0A")
        setShadowLayer(10f * dp, 0f, 3f * dp, Color.parseColor("#990070F3"))
    }
    private val arrowStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.6f * dp
        strokeJoin = Paint.Join.MITER
        strokeMiter = 6f
        color = Color.WHITE
    }
    private val hotspotRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * dp
        color = Color.WHITE
    }
    private val hotspotDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#0070F3")
    }
    private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#2A0070F3")
    }
    private val trailPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#EDEDED")
    }
    private val rippleStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.5f * dp
        color = Color.parseColor("#0070F3")
    }
    private val rippleFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#240070F3")
    }
    private val focusRectPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.8f * dp
        color = Color.parseColor("#0070F3")
    }
    private val focusFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#140070F3")
    }
    private val pillBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#F20A0A0A")
        setShadowLayer(8f * dp, 0f, 2f * dp, Color.parseColor("#88000000"))
    }
    private val pillBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.1f * dp
        color = Color.parseColor("#333333")
    }
    private val pillTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 11.5f * dp
        isFakeBoldText = true
    }

    private val arrowPath = Path()
    private val humanEase = PathInterpolator(0.22f, 1.0f, 0.36f, 1.0f)

    init {
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (cursorAlpha <= 0.01f && !rippleVisible && highlightAlpha <= 0.01f) return

        // 1. Target element highlight box
        highlightRect?.let { r ->
            if (highlightAlpha > 0.01f) {
                focusFillPaint.alpha = (highlightAlpha * 28).toInt().coerceIn(0, 255)
                focusRectPaint.alpha = (highlightAlpha * 230).toInt().coerceIn(0, 255)
                canvas.drawRoundRect(r, 8f * dp, 8f * dp, focusFillPaint)
                canvas.drawRoundRect(r, 8f * dp, 8f * dp, focusRectPaint)
                // Draw crisp center crosshair reticle on exact target center
                val rx = r.centerX()
                val ry = r.centerY()
                val arm = 4.5f * dp
                canvas.drawLine(rx - arm, ry, rx + arm, ry, focusRectPaint)
                canvas.drawLine(rx, ry - arm, rx, ry + arm, focusRectPaint)
            }
        }

        // 2. Motion trail dots
        val trailSize = trailPoints.size
        if (trailSize > 0 && cursorAlpha > 0.01f) {
            trailPoints.forEachIndexed { idx, pt ->
                val frac = (idx + 1).toFloat() / trailSize.toFloat()
                trailPaint.alpha = (frac * frac * cursorAlpha * 140).toInt().coerceIn(0, 255)
                canvas.drawCircle(pt.x, pt.y, (2.2f + frac * 3.0f) * dp, trailPaint)
            }
        }

        // 3. Dual-ring expanding click ripple centered exactly at the click target
        if (rippleVisible) {
            val inv = 1f - rippleProgress
            val outerRadius = (8f + rippleProgress * 36f) * dp
            val innerRadius = (3f + rippleProgress * 16f) * dp
            rippleFillPaint.alpha = (inv * 72).toInt().coerceIn(0, 255)
            rippleStrokePaint.alpha = (inv * 245).toInt().coerceIn(0, 255)
            canvas.drawCircle(rippleX, rippleY, outerRadius, rippleFillPaint)
            canvas.drawCircle(rippleX, rippleY, outerRadius, rippleStrokePaint)
            val prevColor = rippleStrokePaint.color
            val prevWidth = rippleStrokePaint.strokeWidth
            rippleStrokePaint.color = Color.WHITE
            rippleStrokePaint.strokeWidth = 1.6f * dp
            rippleStrokePaint.alpha = (inv * 230).toInt().coerceIn(0, 255)
            canvas.drawCircle(rippleX, rippleY, innerRadius, rippleStrokePaint)
            rippleStrokePaint.color = prevColor
            rippleStrokePaint.strokeWidth = prevWidth
        }

        // 4. Cursor halo + glowing pointer arrow + exact hotspot reticle
        if (cursorAlpha > 0.01f) {
            haloPaint.alpha = (cursorAlpha * 82).toInt().coerceIn(0, 255)
            canvas.drawCircle(cursorX, cursorY, 14f * dp * cursorScale, haloPaint)

            canvas.save()
            canvas.translate(cursorX, cursorY)
            canvas.scale(cursorScale, cursorScale)

            arrowPath.reset()
            arrowPath.moveTo(0f, 0f)
            arrowPath.lineTo(0f, 22.5f * dp)
            arrowPath.lineTo(5.8f * dp, 17.0f * dp)
            arrowPath.lineTo(9.8f * dp, 24.8f * dp)
            arrowPath.lineTo(13.2f * dp, 23.0f * dp)
            arrowPath.lineTo(9.2f * dp, 15.2f * dp)
            arrowPath.lineTo(16.6f * dp, 14.8f * dp)
            arrowPath.close()

            arrowPaint.alpha = (cursorAlpha * 255).toInt().coerceIn(0, 255)
            arrowStrokePaint.alpha = (cursorAlpha * 255).toInt().coerceIn(0, 255)
            canvas.drawPath(arrowPath, arrowPaint)
            canvas.drawPath(arrowPath, arrowStrokePaint)
            canvas.restore()

            // Exact unscaled click hotspot pip anchored directly at (cursorX, cursorY)
            hotspotRingPaint.alpha = (cursorAlpha * 240).toInt().coerceIn(0, 255)
            hotspotDotPaint.alpha = (cursorAlpha * 255).toInt().coerceIn(0, 255)
            canvas.drawCircle(cursorX, cursorY, 2.2f * dp, hotspotDotPaint)
            canvas.drawCircle(cursorX, cursorY, 3.0f * dp, hotspotRingPaint)

            // 5. Compact floating action label pill
            if (labelText.isNotBlank()) {
                val safeLabel = labelText.take(28)
                val tw = pillTextPaint.measureText(safeLabel)
                val padX = 10f * dp
                val pillW = tw + padX * 2f
                val pillH = 24f * dp
                var px = cursorX + 18f * dp
                var py = cursorY + 20f * dp
                if (px + pillW > width - 8f * dp) {
                    px = (cursorX - pillW - 10f * dp).coerceAtLeast(8f * dp)
                }
                if (py + pillH > height - 8f * dp) {
                    py = (cursorY - pillH - 12f * dp).coerceAtLeast(8f * dp)
                }
                val pillRect = RectF(px, py, px + pillW, py + pillH)
                pillBgPaint.alpha = (cursorAlpha * 235).toInt().coerceIn(0, 255)
                pillBorderPaint.alpha = (cursorAlpha * 210).toInt().coerceIn(0, 255)
                pillTextPaint.alpha = (cursorAlpha * 255).toInt().coerceIn(0, 255)
                canvas.drawRoundRect(pillRect, 12f * dp, 12f * dp, pillBgPaint)
                canvas.drawRoundRect(pillRect, 12f * dp, 12f * dp, pillBorderPaint)
                canvas.drawText(safeLabel, px + padX, py + pillH * 0.67f, pillTextPaint)
            }
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w > 0 && h > 0 && cursorX >= 0f && cursorY >= 0f) {
            cursorX = cursorX.coerceIn(0f, w.toFloat())
            cursorY = cursorY.coerceIn(0f, h.toFloat())
        }
    }

    /**
     * Smoothly moves the cursor along a human-like curved Bézier trajectory to (targetX, targetY).
     */
    suspend fun moveTo(
        targetX: Float,
        targetY: Float,
        label: String = "",
        targetBounds: RectF? = null,
        durationOverrideMs: Long? = null
    ) = withContext(Dispatchers.Main.immediate) {
        if (width <= 0 || height <= 0) return@withContext
        pendingHideRunnable?.let { removeCallbacks(it) }
        pendingHideRunnable = null
        activeFadeAnimator?.cancel()
        activeMoveAnimator?.cancel()

        // Clamp strictly to viewport bounds so edge buttons stay visually pixel-accurate.
        val clampedX = targetX.coerceIn(0f, width.toFloat())
        val clampedY = targetY.coerceIn(0f, height.toFloat())

        if (cursorAlpha < 0.05f || cursorX < 0f || cursorY < 0f) {
            cursorX = width * 0.5f
            cursorY = height * 0.72f
        }
        cursorAlpha = 1f
        labelText = label
        highlightRect = targetBounds?.let {
            RectF(
                it.left.coerceIn(0f, width.toFloat()),
                it.top.coerceIn(0f, height.toFloat()),
                it.right.coerceIn(0f, width.toFloat()),
                it.bottom.coerceIn(0f, height.toFloat())
            )
        }
        highlightAlpha = if (highlightRect != null) 0.45f else 0f

        val startX = cursorX
        val startY = cursorY
        val dist = hypot(clampedX - startX, clampedY - startY)
        val duration = durationOverrideMs ?: (300L + (dist * 0.50f).toLong()).coerceIn(300L, 720L)

        // Subtle perpendicular hand-curve control points that settle straight onto target
        val dx = clampedX - startX
        val dy = clampedY - startY
        val normLen = hypot(dx, dy).coerceAtLeast(1f)
        val perpX = -dy / normLen
        val perpY = dx / normLen
        val arcSign = if (Random.nextBoolean()) 1f else -1f
        val arcMag = if (dist < 24f * dp) 0f else (dist * 0.14f).coerceIn(12f * dp, 56f * dp) * arcSign

        val c1x = startX + dx * 0.28f + perpX * arcMag
        val c1y = startY + dy * 0.28f + perpY * arcMag
        val c2x = startX + dx * 0.72f + perpX * (arcMag * 0.35f)
        val c2y = startY + dy * 0.72f + perpY * (arcMag * 0.35f)

        trailPoints.clear()

        suspendCancellableCoroutine { cont ->
            val anim = ValueAnimator.ofFloat(0f, 1f).apply {
                this.duration = duration
                interpolator = humanEase
                addUpdateListener { va ->
                    val t = va.animatedValue as Float
                    val inv = 1f - t
                    val bx = inv * inv * inv * startX +
                        3 * inv * inv * t * c1x +
                        3 * inv * t * t * c2x +
                        t * t * t * clampedX
                    val by = inv * inv * inv * startY +
                        3 * inv * inv * t * c1y +
                        3 * inv * t * t * c2y +
                        t * t * t * clampedY
                    cursorX = bx
                    cursorY = by
                    trailPoints.addLast(PointF(bx, by))
                    while (trailPoints.size > 14) trailPoints.removeFirst()
                    if (highlightRect != null) {
                        highlightAlpha = 0.45f + 0.55f * t
                    }
                    invalidate()
                }
            }
            anim.addListener(object : android.animation.AnimatorListenerAdapter() {
                private var cancelled = false
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    if (!cancelled) {
                        cursorX = clampedX
                        cursorY = clampedY
                    }
                    trailPoints.clear()
                    invalidate()
                    if (cont.isActive) cont.resume(Unit)
                }
                override fun onAnimationCancel(animation: android.animation.Animator) {
                    cancelled = true
                    if (cont.isActive) cont.resume(Unit)
                }
            })
            cont.invokeOnCancellation { anim.cancel() }
            activeMoveAnimator = anim
            anim.start()
        }
    }

    /**
     * Plays a visible click press-bounce and expanding cyan ripple ring at the exact target tip.
     */
    suspend fun playClickRipple(
        anchorX: Float? = null,
        anchorY: Float? = null
    ) = withContext(Dispatchers.Main.immediate) {
        activeRippleAnimator?.cancel()
        if (anchorX != null && anchorY != null && width > 0 && height > 0) {
            cursorX = anchorX.coerceIn(0f, width.toFloat())
            cursorY = anchorY.coerceIn(0f, height.toFloat())
        }
        rippleX = cursorX
        rippleY = cursorY
        rippleVisible = true
        rippleProgress = 0f

        suspendCancellableCoroutine { cont ->
            val anim = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 360L
                interpolator = DecelerateInterpolator()
                addUpdateListener { va ->
                    val p = va.animatedValue as Float
                    rippleProgress = p
                    cursorScale = when {
                        p < 0.25f -> 1f - (p / 0.25f) * 0.20f
                        p < 0.55f -> 0.80f + ((p - 0.25f) / 0.30f) * 0.24f
                        else -> 1.04f - ((p - 0.55f) / 0.45f) * 0.04f
                    }
                    invalidate()
                }
            }
            anim.addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    rippleVisible = false
                    cursorScale = 1f
                    highlightAlpha = 0f
                    highlightRect = null
                    invalidate()
                    if (cont.isActive) cont.resume(Unit)
                }
                override fun onAnimationCancel(animation: android.animation.Animator) {
                    rippleVisible = false
                    cursorScale = 1f
                    if (cont.isActive) cont.resume(Unit)
                }
            })
            cont.invokeOnCancellation { anim.cancel() }
            activeRippleAnimator = anim
            anim.start()
        }
    }

    /**
     * Shows a sweeping human scroll gesture along the center-right of the viewport.
     */
    suspend fun playScrollGesture(direction: String) = withContext(Dispatchers.Main.immediate) {
        if (width <= 0 || height <= 0) return@withContext
        val x = width * 0.62f
        val (startY, endY, label) = when (direction.lowercase()) {
            "up", "top" -> Triple(height * 0.30f, height * 0.72f, "Scrolling up")
            "bottom" -> Triple(height * 0.78f, height * 0.18f, "Scrolling to bottom")
            else -> Triple(height * 0.72f, height * 0.28f, "Scrolling down")
        }
        moveTo(x, startY, label = label, durationOverrideMs = 240L)
        moveTo(x, endY, label = label, durationOverrideMs = 420L)
    }

    fun updateLabel(label: String) {
        post {
            pendingHideRunnable?.let { removeCallbacks(it) }
            pendingHideRunnable = null
            activeFadeAnimator?.cancel()
            if (width > 0 && height > 0 && (cursorX < 0f || cursorY < 0f)) {
                cursorX = width * 0.5f
                cursorY = height * 0.55f
            }
            if (cursorAlpha < 0.85f && width > 0 && height > 0) {
                cursorAlpha = 1f
            }
            labelText = label
            invalidate()
        }
    }

    fun hideSmoothly(delayMs: Long = 900L) {
        pendingHideRunnable?.let { removeCallbacks(it) }
        val r = Runnable {
            pendingHideRunnable = null
            activeFadeAnimator?.cancel()
            activeFadeAnimator = ValueAnimator.ofFloat(cursorAlpha, 0f).apply {
                duration = 320L
                addUpdateListener { va ->
                    cursorAlpha = va.animatedValue as Float
                    highlightAlpha = cursorAlpha * 0.5f
                    invalidate()
                }
                start()
            }
        }
        pendingHideRunnable = r
        postDelayed(r, delayMs)
    }

    fun hideImmediately() {
        post {
            pendingHideRunnable?.let { removeCallbacks(it) }
            pendingHideRunnable = null
            activeMoveAnimator?.cancel()
            activeRippleAnimator?.cancel()
            activeFadeAnimator?.cancel()
            cursorAlpha = 0f
            highlightAlpha = 0f
            rippleVisible = false
            trailPoints.clear()
            labelText = ""
            invalidate()
        }
    }
}

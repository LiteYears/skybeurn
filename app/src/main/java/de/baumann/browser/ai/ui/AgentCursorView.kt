package de.baumann.browser.ai.ui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.RectF
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.view.animation.PathInterpolator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.random.Random

/**
 * Non-blocking overlay view rendering a refined, low-latency AI cursor and a
 * smart floating companion bubble directly over the active WebView.
 *
 * Improvements:
 * - Compact, high-precision pointer geometry with exact hotspot pip at (0,0).
 * - Fast velocity-scaled cubic Bézier movement with subtle fading trail.
 * - Natural press-dip click bounce, dual expanding touch ripple, and clean corner-tick highlight.
 * - Glassmorphic companion bubble with semantic status dot, animated typing dots,
 *   4-quadrant obstacle-avoidance (never covers edges or the target element),
 *   and smooth spring-damped gliding across screen sizes.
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
    private var isTyping = false

    // Independent spring-smoothed bubble coordinates
    private var bubbleX = -100f
    private var bubbleY = -100f
    private var bubbleInitialized = false
    private var bubbleAlpha = 0f
    private var bubbleWidthAnimated = 0f
    private var lastFrameMs = 0L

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
    private val sp = resources.displayMetrics.scaledDensity

    private val accentBlue = Color.parseColor("#0A84FF")
    private val accentEmerald = Color.parseColor("#29BC9B")
    private val accentViolet = Color.parseColor("#8B5CF6")
    private val accentAmber = Color.parseColor("#F5A623")
    private val accentRed = Color.parseColor("#FF4D4D")

    private val arrowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#0C0E12")
        setShadowLayer(6f * dp, 0f, 2f * dp, Color.parseColor("#80000000"))
    }
    private val arrowStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.25f * dp
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
        color = Color.WHITE
    }
    private val hotspotRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.1f * dp
        color = Color.WHITE
    }
    private val hotspotDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = accentBlue
    }
    private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#1F0A84FF")
    }
    private val trailPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#D8E6FF")
    }
    private val rippleStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.8f * dp
        color = accentBlue
    }
    private val rippleFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#1E0A84FF")
    }
    private val focusRectPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.35f * dp
        color = accentBlue
    }
    private val focusCornerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.2f * dp
        strokeCap = Paint.Cap.ROUND
        color = Color.WHITE
    }
    private val focusFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#100A84FF")
    }
    private val bubbleBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#E6101318")
        setShadowLayer(10f * dp, 0f, 3f * dp, Color.parseColor("#75000000"))
    }
    private val bubbleBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 0.9f * dp
        color = Color.parseColor("#384355")
    }
    private val bubbleDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = accentBlue
    }
    private val bubbleTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#F5F7FA")
        textSize = 10.2f * sp.coerceIn(dp * 0.9f, dp * 1.25f)
        isFakeBoldText = false
    }

    private val arrowPath = Path()
    private val pillRect = RectF()
    private val briskEase = PathInterpolator(0.20f, 0.95f, 0.30f, 1.0f)

    init {
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    private fun resolveSemanticColor(): Int {
        val lower = labelText.lowercase()
        return when {
            isTyping || lower.contains("typing") || lower.contains("select") -> accentEmerald
            lower.contains("scroll") -> accentViolet
            lower.contains("error") || lower.contains("fail") -> accentRed
            lower.contains("pause") || lower.contains("wait") || lower.contains("retry") || lower.contains("approval") -> accentAmber
            else -> accentBlue
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val hasContent = cursorAlpha > 0.01f || rippleVisible || highlightAlpha > 0.01f
        if (!hasContent) return

        val nowMs = SystemClock.uptimeMillis()
        val dtSec = if (lastFrameMs == 0L) 0.016f else ((nowMs - lastFrameMs).coerceIn(1L, 64L)) / 1000f
        lastFrameMs = nowMs

        val phaseColor = resolveSemanticColor()
        var needsNextFrame = false

        // 1. Target element highlight outline with crisp corner ticks
        highlightRect?.let { r ->
            if (highlightAlpha > 0.01f) {
                focusFillPaint.color = withAlpha(phaseColor, (highlightAlpha * 22).toInt())
                focusRectPaint.color = withAlpha(phaseColor, (highlightAlpha * 175).toInt())
                focusCornerPaint.color = withAlpha(Color.WHITE, (highlightAlpha * 220).toInt())
                val rad = 7f * dp
                canvas.drawRoundRect(r, rad, rad, focusFillPaint)
                canvas.drawRoundRect(r, rad, rad, focusRectPaint)
                val corner = (minOf(r.width(), r.height()) * 0.22f).coerceIn(5f * dp, 12f * dp)
                // Top-left & bottom-right micro ticks
                canvas.drawLine(r.left, r.top + corner, r.left, r.top, focusCornerPaint)
                canvas.drawLine(r.left, r.top, r.left + corner, r.top, focusCornerPaint)
                canvas.drawLine(r.right - corner, r.bottom, r.right, r.bottom, focusCornerPaint)
                canvas.drawLine(r.right, r.bottom - corner, r.right, r.bottom, focusCornerPaint)
            }
        }

        // 2. Refined fading motion trail dots
        val trailSize = trailPoints.size
        if (trailSize > 0 && cursorAlpha > 0.01f) {
            trailPoints.forEachIndexed { idx, pt ->
                val frac = (idx + 1).toFloat() / trailSize.toFloat()
                trailPaint.color = withAlpha(phaseColor, (frac * frac * cursorAlpha * 110).toInt())
                canvas.drawCircle(pt.x, pt.y, (1.2f + frac * 1.9f) * dp, trailPaint)
            }
        }

        // 3. Dual-ring expanding click ripple centered precisely on the hotspot
        if (rippleVisible) {
            val inv = 1f - rippleProgress
            val outerRadius = (5f + rippleProgress * 28f) * dp
            val innerRadius = (2f + rippleProgress * 11f) * dp
            rippleFillPaint.color = withAlpha(phaseColor, (inv * 56).toInt())
            rippleStrokePaint.color = withAlpha(phaseColor, (inv * 235).toInt())
            rippleStrokePaint.strokeWidth = 1.8f * dp
            canvas.drawCircle(rippleX, rippleY, outerRadius, rippleFillPaint)
            canvas.drawCircle(rippleX, rippleY, outerRadius, rippleStrokePaint)
            rippleStrokePaint.color = withAlpha(Color.WHITE, (inv * 215).toInt())
            rippleStrokePaint.strokeWidth = 1.15f * dp
            canvas.drawCircle(rippleX, rippleY, innerRadius, rippleStrokePaint)
        }

        // 4. Compact, sharp pointer arrow anchored at exact hotspot (0, 0)
        if (cursorAlpha > 0.01f) {
            haloPaint.color = withAlpha(phaseColor, (cursorAlpha * 52).toInt())
            canvas.drawCircle(cursorX, cursorY, 9.5f * dp * cursorScale, haloPaint)

            canvas.save()
            canvas.translate(cursorX, cursorY)
            canvas.scale(cursorScale, cursorScale)

            arrowPath.reset()
            arrowPath.moveTo(0f, 0f)
            arrowPath.lineTo(0f, 15.8f * dp)
            arrowPath.lineTo(4.0f * dp, 11.9f * dp)
            arrowPath.lineTo(6.9f * dp, 17.2f * dp)
            arrowPath.lineTo(9.1f * dp, 16.0f * dp)
            arrowPath.lineTo(6.3f * dp, 10.7f * dp)
            arrowPath.lineTo(11.6f * dp, 10.3f * dp)
            arrowPath.close()

            arrowPaint.alpha = (cursorAlpha * 255).toInt().coerceIn(0, 255)
            arrowStrokePaint.alpha = (cursorAlpha * 255).toInt().coerceIn(0, 255)
            canvas.drawPath(arrowPath, arrowPaint)
            canvas.drawPath(arrowPath, arrowStrokePaint)
            canvas.restore()

            // Exact unscaled hotspot dot at (cursorX, cursorY)
            hotspotDotPaint.color = withAlpha(phaseColor, (cursorAlpha * 255).toInt())
            hotspotRingPaint.alpha = (cursorAlpha * 235).toInt().coerceIn(0, 255)
            canvas.drawCircle(cursorX, cursorY, 1.55f * dp, hotspotDotPaint)
            canvas.drawCircle(cursorX, cursorY, 2.3f * dp, hotspotRingPaint)

            // 5. Smart obstacle-avoiding floating Cursor Companion Bubble
            if (labelText.isNotBlank() && width > 0 && height > 0) {
                val safeLabel = labelText.take(24)
                val typingDotsWidth = if (isTyping) 18f * dp else 0f
                val padLeft = 8f * dp
                val padRight = 9f * dp
                val dotGap = 6f * dp
                val dotRadius = 2.6f * dp
                val textW = bubbleTextPaint.measureText(safeLabel)
                val targetW = (padLeft + dotRadius * 2f + dotGap + textW + typingDotsWidth + padRight)
                    .coerceAtMost((width - 20f * dp).coerceAtLeast(60f * dp))
                val pillH = 22f * dp

                // Smoothly morph bubble width
                if (bubbleWidthAnimated <= 1f) {
                    bubbleWidthAnimated = targetW
                } else {
                    val wAlpha = (1f - Math.exp((-14.0 * dtSec).toDouble())).toFloat()
                    bubbleWidthAnimated += (targetW - bubbleWidthAnimated) * wAlpha
                    if (kotlin.math.abs(targetW - bubbleWidthAnimated) > 0.6f) needsNextFrame = true
                }

                // Compute best non-obstructing quadrant
                val (goalBx, goalBy) = computeBestBubblePosition(bubbleWidthAnimated, pillH)
                if (!bubbleInitialized) {
                    bubbleX = goalBx
                    bubbleY = goalBy
                    bubbleInitialized = true
                } else {
                    val followAlpha = (1f - Math.exp((-12.0 * dtSec).toDouble())).toFloat()
                    bubbleX += (goalBx - bubbleX) * followAlpha
                    bubbleY += (goalBy - bubbleY) * followAlpha
                    if (hypot(goalBx - bubbleX, goalBy - bubbleY) > 0.8f) needsNextFrame = true
                }

                val targetBubbleAlpha = cursorAlpha
                bubbleAlpha += (targetBubbleAlpha - bubbleAlpha) * (1f - Math.exp((-16.0 * dtSec).toDouble())).toFloat()
                if (kotlin.math.abs(targetBubbleAlpha - bubbleAlpha) > 0.02f) needsNextFrame = true

                pillRect.set(bubbleX, bubbleY, bubbleX + bubbleWidthAnimated, bubbleY + pillH)
                bubbleBgPaint.alpha = (bubbleAlpha * 234).toInt().coerceIn(0, 255)
                bubbleBorderPaint.color = withAlpha(
                    blendColors(Color.parseColor("#3B4454"), phaseColor, 0.35f),
                    (bubbleAlpha * 215).toInt()
                )
                canvas.drawRoundRect(pillRect, pillH / 2f, pillH / 2f, bubbleBgPaint)
                canvas.drawRoundRect(pillRect, pillH / 2f, pillH / 2f, bubbleBorderPaint)

                // Live semantic status dot with gentle breathing pulse during active states
                val pulse = if (isTyping || labelText.contains("…")) {
                    0.72f + 0.28f * sin(nowMs * 0.008).toFloat()
                } else 1f
                val dcx = bubbleX + padLeft + dotRadius
                val dcy = bubbleY + pillH / 2f
                bubbleDotPaint.color = withAlpha(phaseColor, (bubbleAlpha * 255 * pulse).toInt())
                canvas.drawCircle(dcx, dcy, dotRadius, bubbleDotPaint)

                // Label text clipped neatly inside pill
                val textX = dcx + dotRadius + dotGap
                val fm = bubbleTextPaint.fontMetrics
                val baseline = bubbleY + (pillH - fm.bottom - fm.top) / 2f
                bubbleTextPaint.alpha = (bubbleAlpha * 250).toInt().coerceIn(0, 255)
                canvas.save()
                canvas.clipRect(textX, bubbleY, bubbleX + bubbleWidthAnimated - padRight, bubbleY + pillH)
                canvas.drawText(safeLabel, textX, baseline, bubbleTextPaint)

                // Animated 3-dot typing indicator when typing into a field
                if (isTyping) {
                    val startDotX = textX + textW + 6f * dp
                    for (i in 0 until 3) {
                        val phase = (nowMs * 0.009 - i * 0.75)
                        val lift = (sin(phase).coerceAtLeast(0.0) * 2.4f * dp).toFloat()
                        bubbleDotPaint.color = withAlpha(phaseColor, (bubbleAlpha * (140 + 115 * sin(phase).coerceAtLeast(0.0))).toInt())
                        canvas.drawCircle(startDotX + i * 5f * dp, dcy + 1f * dp - lift, 1.5f * dp, bubbleDotPaint)
                    }
                    needsNextFrame = true
                }
                canvas.restore()

                if (labelText.contains("…")) {
                    needsNextFrame = true
                }
            }
        }

        if (needsNextFrame) {
            postInvalidateOnAnimation()
        }
    }

    /**
     * Scores 4 candidate positions around the cursor (BR, TR, BL, TL) and picks the one
     * that stays inside safe viewport margins and avoids overlapping the active target rect.
     */
    private fun computeBestBubblePosition(pillW: Float, pillH: Float): Pair<Float, Float> {
        val marginX = 10f * dp
        val marginTop = 12f * dp
        val marginBottom = 14f * dp
        val gapX = 13f * dp
        val gapY = 14f * dp

        val candidates = listOf(
            // Bottom-right (preferred natural reading flow)
            Triple(cursorX + gapX, cursorY + gapY, 0f),
            // Top-right (great for lower-half targets / above keyboard)
            Triple(cursorX + gapX, cursorY - pillH - 10f * dp, 2f),
            // Bottom-left
            Triple(cursorX - pillW - 8f * dp, cursorY + gapY, 3f),
            // Top-left
            Triple(cursorX - pillW - 8f * dp, cursorY - pillH - 10f * dp, 4f)
        )

        val maxW = (width - marginX).coerceAtLeast(marginX + 1f)
        val maxH = (height - marginBottom).coerceAtLeast(marginTop + 1f)

        var bestScore = Float.MAX_VALUE
        var bestX = (cursorX + gapX).coerceIn(marginX, (maxW - pillW).coerceAtLeast(marginX))
        var bestY = (cursorY + gapY).coerceIn(marginTop, (maxH - pillH).coerceAtLeast(marginTop))

        for ((rawX, rawY, preferencePenalty) in candidates) {
            var score = preferencePenalty
            val clippedX = rawX.coerceIn(marginX, (maxW - pillW).coerceAtLeast(marginX))
            val clippedY = rawY.coerceIn(marginTop, (maxH - pillH).coerceAtLeast(marginTop))
            // Penalize clamping displacement (keeps bubble off the cursor body)
            score += hypot(clippedX - rawX, clippedY - rawY) * 0.25f

            val candRect = RectF(clippedX, clippedY, clippedX + pillW, clippedY + pillH)
            // Heavily penalize overlapping the highlighted target element
            highlightRect?.let { target ->
                if (RectF.intersects(candRect, target)) {
                    val ox = (minOf(candRect.right, target.right) - maxOf(candRect.left, target.left)).coerceAtLeast(0f)
                    val oy = (minOf(candRect.bottom, target.bottom) - maxOf(candRect.top, target.top)).coerceAtLeast(0f)
                    score += (ox * oy) / (dp * dp) + 400f
                }
            }
            // Keep clear of the cursor arrow tip itself
            val cursorBox = RectF(cursorX - 2f * dp, cursorY - 2f * dp, cursorX + 13f * dp, cursorY + 18f * dp)
            if (RectF.intersects(candRect, cursorBox)) {
                score += 600f
            }

            if (score < bestScore) {
                bestScore = score
                bestX = clippedX
                bestY = clippedY
            }
        }
        return bestX to bestY
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w > 0 && h > 0 && cursorX >= 0f && cursorY >= 0f) {
            cursorX = cursorX.coerceIn(0f, w.toFloat())
            cursorY = cursorY.coerceIn(0f, h.toFloat())
            bubbleInitialized = false
        }
    }

    /**
     * Smoothly moves the cursor along a fast, natural cubic Bézier trajectory to (targetX, targetY).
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

        val clampedX = targetX.coerceIn(0f, width.toFloat())
        val clampedY = targetY.coerceIn(0f, height.toFloat())

        if (cursorAlpha < 0.05f || cursorX < 0f || cursorY < 0f) {
            cursorX = width * 0.5f
            cursorY = height * 0.68f
            bubbleInitialized = false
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
        highlightAlpha = if (highlightRect != null) 0.40f else 0f

        val startX = cursorX
        val startY = cursorY
        val dist = hypot(clampedX - startX, clampedY - startY)
        val duration = durationOverrideMs ?: (140L + (dist * 0.28f).toLong()).coerceIn(140L, 380L)

        val dx = clampedX - startX
        val dy = clampedY - startY
        val normLen = hypot(dx, dy).coerceAtLeast(1f)
        val perpX = -dy / normLen
        val perpY = dx / normLen
        val arcSign = if (Random.nextBoolean()) 1f else -1f
        val arcMag = if (dist < 28f * dp) 0f else (dist * 0.10f).coerceIn(8f * dp, 38f * dp) * arcSign

        val c1x = startX + dx * 0.30f + perpX * arcMag
        val c1y = startY + dy * 0.30f + perpY * arcMag
        val c2x = startX + dx * 0.72f + perpX * (arcMag * 0.28f)
        val c2y = startY + dy * 0.72f + perpY * (arcMag * 0.28f)

        trailPoints.clear()

        suspendCancellableCoroutine { cont ->
            val anim = ValueAnimator.ofFloat(0f, 1f).apply {
                this.duration = duration
                interpolator = briskEase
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
                    while (trailPoints.size > 11) trailPoints.removeFirst()
                    if (highlightRect != null) {
                        highlightAlpha = 0.40f + 0.60f * t
                    }
                    invalidate()
                }
            }
            anim.addListener(object : AnimatorListenerAdapter() {
                private var cancelled = false
                override fun onAnimationEnd(animation: Animator) {
                    if (!cancelled) {
                        cursorX = clampedX
                        cursorY = clampedY
                    }
                    trailPoints.clear()
                    invalidate()
                    if (cont.isActive) cont.resume(Unit)
                }
                override fun onAnimationCancel(animation: Animator) {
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
     * Fires the click press-dip and expanding ripple animation asynchronously so the
     * underlying DOM/touch event executes immediately at the visual tap peak.
     */
    fun triggerClickRipple(anchorX: Float? = null, anchorY: Float? = null) {
        post {
            activeRippleAnimator?.cancel()
            if (anchorX != null && anchorY != null && width > 0 && height > 0) {
                cursorX = anchorX.coerceIn(0f, width.toFloat())
                cursorY = anchorY.coerceIn(0f, height.toFloat())
            }
            rippleX = cursorX
            rippleY = cursorY
            rippleVisible = true
            rippleProgress = 0f

            val anim = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 280L
                interpolator = DecelerateInterpolator(1.35f)
                addUpdateListener { va ->
                    val p = va.animatedValue as Float
                    rippleProgress = p
                    cursorScale = when {
                        p < 0.22f -> 1f - (p / 0.22f) * 0.22f
                        p < 0.50f -> 0.78f + ((p - 0.22f) / 0.28f) * 0.26f
                        else -> 1.04f - ((p - 0.50f) / 0.50f) * 0.04f
                    }
                    invalidate()
                }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        rippleVisible = false
                        cursorScale = 1f
                        highlightAlpha = 0f
                        highlightRect = null
                        invalidate()
                    }
                    override fun onAnimationCancel(animation: Animator) {
                        rippleVisible = false
                        cursorScale = 1f
                    }
                })
            }
            activeRippleAnimator = anim
            anim.start()
        }
    }

    /**
     * Blocking variant waiting for the ripple animation to finish.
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
                duration = 280L
                interpolator = DecelerateInterpolator(1.35f)
                addUpdateListener { va ->
                    val p = va.animatedValue as Float
                    rippleProgress = p
                    cursorScale = when {
                        p < 0.22f -> 1f - (p / 0.22f) * 0.22f
                        p < 0.50f -> 0.78f + ((p - 0.22f) / 0.28f) * 0.26f
                        else -> 1.04f - ((p - 0.50f) / 0.50f) * 0.04f
                    }
                    invalidate()
                }
            }
            anim.addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    rippleVisible = false
                    cursorScale = 1f
                    highlightAlpha = 0f
                    highlightRect = null
                    invalidate()
                    if (cont.isActive) cont.resume(Unit)
                }
                override fun onAnimationCancel(animation: Animator) {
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
     * Smooth compact scroll gesture along the directional axis.
     */
    suspend fun playScrollGesture(direction: String) = withContext(Dispatchers.Main.immediate) {
        if (width <= 0 || height <= 0) return@withContext
        val (sx, sy, ex, ey, label) = when (direction.lowercase()) {
            "up", "top" -> ScrollCue(width * 0.62f, height * 0.34f, width * 0.62f, height * 0.64f, "Scrolling up")
            "bottom" -> ScrollCue(width * 0.62f, height * 0.72f, width * 0.62f, height * 0.22f, "To bottom")
            "left" -> ScrollCue(width * 0.32f, height * 0.50f, width * 0.70f, height * 0.50f, "Scrolling left")
            "right" -> ScrollCue(width * 0.70f, height * 0.50f, width * 0.32f, height * 0.50f, "Scrolling right")
            else -> ScrollCue(width * 0.62f, height * 0.66f, width * 0.62f, height * 0.36f, "Scrolling down")
        }
        moveTo(sx, sy, label = label, durationOverrideMs = 120L)
        moveTo(ex, ey, label = label, durationOverrideMs = 220L)
    }

    private data class ScrollCue(val sx: Float, val sy: Float, val ex: Float, val ey: Float, val label: String)

    fun setTypingState(active: Boolean, label: String = "") {
        post {
            isTyping = active
            if (active && label.isNotBlank()) {
                labelText = label
            }
            if (cursorAlpha < 0.85f && width > 0 && height > 0) {
                cursorAlpha = 1f
            }
            invalidate()
        }
    }

    fun updateLabel(label: String) {
        post {
            pendingHideRunnable?.let { removeCallbacks(it) }
            pendingHideRunnable = null
            activeFadeAnimator?.cancel()
            if (width > 0 && height > 0 && (cursorX < 0f || cursorY < 0f)) {
                cursorX = width * 0.5f
                cursorY = height * 0.55f
                bubbleInitialized = false
            }
            if (cursorAlpha < 0.85f && width > 0 && height > 0) {
                cursorAlpha = 1f
            }
            labelText = label
            invalidate()
        }
    }

    fun hideSmoothly(delayMs: Long = 750L) {
        pendingHideRunnable?.let { removeCallbacks(it) }
        val r = Runnable {
            pendingHideRunnable = null
            activeFadeAnimator?.cancel()
            activeFadeAnimator = ValueAnimator.ofFloat(cursorAlpha, 0f).apply {
                duration = 260L
                addUpdateListener { va ->
                    cursorAlpha = va.animatedValue as Float
                    bubbleAlpha = cursorAlpha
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
            bubbleAlpha = 0f
            highlightAlpha = 0f
            rippleVisible = false
            isTyping = false
            bubbleInitialized = false
            trailPoints.clear()
            labelText = ""
            invalidate()
        }
    }

    private fun withAlpha(color: Int, alpha: Int): Int {
        val a = alpha.coerceIn(0, 255)
        return (color and 0x00FFFFFF) or (a shl 24)
    }

    private fun blendColors(c1: Int, c2: Int, ratio: Float): Int {
        val r = ratio.coerceIn(0f, 1f)
        val inv = 1f - r
        val red = (Color.red(c1) * inv + Color.red(c2) * r).toInt()
        val green = (Color.green(c1) * inv + Color.green(c2) * r).toInt()
        val blue = (Color.blue(c1) * inv + Color.blue(c2) * r).toInt()
        return Color.rgb(red, green, blue)
    }
}

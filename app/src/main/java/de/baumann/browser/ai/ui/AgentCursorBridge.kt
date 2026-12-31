package de.baumann.browser.ai.ui

import android.graphics.RectF

/**
 * Adapts [AgentCursorView] to [CursorController] using normalized viewport ratios
 * so cursor coordinates remain pixel-accurate regardless of WebView DPI or zoom.
 */
class AgentCursorBridge(private val cursorView: AgentCursorView) : CursorController {

    override suspend fun moveToNormalized(
        normX: Float,
        normY: Float,
        label: String,
        bounds: RectF?
    ) {
        val w = cursorView.width.toFloat()
        val h = cursorView.height.toFloat()
        if (w <= 0f || h <= 0f) return
        cursorView.moveTo(
            targetX = (normX * w).coerceIn(0f, w),
            targetY = (normY * h).coerceIn(0f, h),
            label = label,
            targetBounds = bounds
        )
    }

    override suspend fun clickAtNormalized(
        normX: Float,
        normY: Float,
        label: String,
        bounds: RectF?
    ) {
        moveToNormalized(normX, normY, label, bounds)
        cursorView.playClickRipple()
    }

    override suspend fun playScroll(direction: String) {
        cursorView.playScrollGesture(direction)
    }

    override fun setStatusLabel(label: String) {
        cursorView.updateLabel(label)
    }

    override fun hide(immediately: Boolean) {
        if (immediately) cursorView.hideImmediately()
        else cursorView.hideSmoothly()
    }
}

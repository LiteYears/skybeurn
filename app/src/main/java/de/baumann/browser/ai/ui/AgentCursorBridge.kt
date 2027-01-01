package de.baumann.browser.ai.ui

import android.graphics.RectF
import android.view.View

/**
 * Adapts [AgentCursorView] to [CursorController] by mapping normalized WebView
 * viewport ratios through the real screen-space delta between the active WebView
 * and [AgentCursorView], keeping the visual pointer tip and ripple pixel-aligned
 * regardless of padding, margins, toolbar state, insets, or DPI.
 */
class AgentCursorBridge(
    private val cursorView: AgentCursorView,
    private val webViewProvider: () -> View? = { null }
) : CursorController {

    private fun resolveGeometry(
        normX: Float,
        normY: Float,
        bounds: RectF?
    ): Triple<Float, Float, RectF?>? {
        val cw = cursorView.width.toFloat()
        val ch = cursorView.height.toFloat()
        if (cw <= 0f || ch <= 0f) return null

        val nx = normX.coerceIn(0f, 1f)
        val ny = normY.coerceIn(0f, 1f)
        val wv = webViewProvider()

        return if (
            wv != null &&
            wv.width > 0 &&
            wv.height > 0 &&
            wv.isAttachedToWindow &&
            cursorView.isAttachedToWindow
        ) {
            val wvLoc = IntArray(2)
            val cvLoc = IntArray(2)
            wv.getLocationOnScreen(wvLoc)
            cursorView.getLocationOnScreen(cvLoc)
            val offsetX = (wvLoc[0] - cvLoc[0]).toFloat()
            val offsetY = (wvLoc[1] - cvLoc[1]).toFloat()
            val targetX = (offsetX + nx * wv.width.toFloat()).coerceIn(0f, cw)
            val targetY = (offsetY + ny * wv.height.toFloat()).coerceIn(0f, ch)
            val mappedBounds = bounds?.let {
                RectF(
                    it.left + offsetX,
                    it.top + offsetY,
                    it.right + offsetX,
                    it.bottom + offsetY
                )
            }
            Triple(targetX, targetY, mappedBounds)
        } else {
            Triple(nx * cw, ny * ch, bounds)
        }
    }

    override suspend fun moveToNormalized(
        normX: Float,
        normY: Float,
        label: String,
        bounds: RectF?
    ) {
        val (tx, ty, mappedBounds) = resolveGeometry(normX, normY, bounds) ?: return
        cursorView.moveTo(
            targetX = tx,
            targetY = ty,
            label = label,
            targetBounds = mappedBounds
        )
    }

    override suspend fun clickAtNormalized(
        normX: Float,
        normY: Float,
        label: String,
        bounds: RectF?
    ) {
        val (tx, ty, mappedBounds) = resolveGeometry(normX, normY, bounds) ?: return
        cursorView.moveTo(
            targetX = tx,
            targetY = ty,
            label = label,
            targetBounds = mappedBounds
        )
        cursorView.playClickRipple(anchorX = tx, anchorY = ty)
    }

    override suspend fun tapAtNormalized(
        normX: Float,
        normY: Float,
        label: String,
        bounds: RectF?
    ) {
        val (tx, ty, mappedBounds) = resolveGeometry(normX, normY, bounds) ?: return
        cursorView.moveTo(
            targetX = tx,
            targetY = ty,
            label = label,
            targetBounds = mappedBounds
        )
        cursorView.triggerClickRipple(anchorX = tx, anchorY = ty)
    }

    override suspend fun playScroll(direction: String) {
        cursorView.playScrollGesture(direction)
    }

    override fun setStatusLabel(label: String) {
        cursorView.updateLabel(label)
    }

    override fun setTypingIndicator(active: Boolean, label: String) {
        cursorView.setTypingState(active, label)
    }

    override fun hide(immediately: Boolean) {
        if (immediately) cursorView.hideImmediately()
        else cursorView.hideSmoothly()
    }
}

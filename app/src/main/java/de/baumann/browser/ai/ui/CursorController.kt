package de.baumann.browser.ai.ui

import android.graphics.RectF

/**
 * Decoupled interface letting BrowserAutomationEngine drive the live on-screen
 * human-like AI cursor without holding a direct Activity reference.
 */
interface CursorController {
    suspend fun moveToNormalized(
        normX: Float,
        normY: Float,
        label: String = "",
        bounds: RectF? = null
    )
    suspend fun clickAtNormalized(
        normX: Float,
        normY: Float,
        label: String = "",
        bounds: RectF? = null
    )
    /** Moves cursor smoothly and begins the click animation immediately without blocking for the full ripple tail. */
    suspend fun tapAtNormalized(
        normX: Float,
        normY: Float,
        label: String = "",
        bounds: RectF? = null
    ) {
        clickAtNormalized(normX, normY, label, bounds)
    }
    suspend fun playScroll(direction: String)
    fun setStatusLabel(label: String)
    fun setTypingIndicator(active: Boolean, label: String = "Typing…") {
        if (active) setStatusLabel(label)
    }
    fun hide(immediately: Boolean = false)
}

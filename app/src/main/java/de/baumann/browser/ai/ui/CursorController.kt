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
    suspend fun playScroll(direction: String)
    fun setStatusLabel(label: String)
    fun hide(immediately: Boolean = false)
}

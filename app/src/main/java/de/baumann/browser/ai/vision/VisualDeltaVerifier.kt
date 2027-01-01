package de.baumann.browser.ai.vision

import kotlin.math.abs
import kotlin.math.hypot

/**
 * Compact downsampled visual fingerprint (`gridSize x gridSize` RGB luminance/color grid)
 * enabling fast, cheap visual state-change verification — even inside cross-origin
 * iframes or `<canvas>` UIs where parent-page DOM does not mutate.
 */
data class VisualSignature(
    val gridSize: Int,
    val cells: IntArray
) {
    val hashKey: Long
        get() {
            var h = 1125899906842597L
            for (c in cells) {
                h = 31L * h + (c ushr 12).toLong()
            }
            return h
        }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is VisualSignature) return false
        return gridSize == other.gridSize && cells.contentEquals(other.cells)
    }

    override fun hashCode(): Int = 31 * gridSize + cells.contentHashCode()
}

data class VisualDeltaResult(
    val globalDelta: Float,
    val localDelta: Float,
    val changedCellCount: Int,
    val localCellCount: Int,
    val significant: Boolean,
    val localSignificant: Boolean
) {
    fun summary(): String {
        val gPct = (globalDelta * 100f).toInt().coerceIn(0, 100)
        val lPct = (localDelta * 100f).toInt().coerceIn(0, 100)
        return "local=$lPct% global=$gPct%"
    }
}

object VisualDeltaVerifier {
    const val DEFAULT_GRID = 24
    const val DEFAULT_COLOR_THRESHOLD = 28 // sum of |dR|+|dG|+|dB| per cell
    const val LOCAL_SIGNIFICANT_THRESHOLD = 0.08f
    const val GLOBAL_SIGNIFICANT_THRESHOLD = 0.045f

    /**
     * Compares two [VisualSignature] snapshots overall and within [localRadius] around
     * normalized coordinates ([targetX], [targetY]).
     */
    fun compare(
        before: VisualSignature?,
        after: VisualSignature?,
        targetX: Float? = null,
        targetY: Float? = null,
        localRadius: Float = 0.10f,
        colorThreshold: Int = DEFAULT_COLOR_THRESHOLD
    ): VisualDeltaResult? {
        if (before == null || after == null) return null
        if (before.gridSize != after.gridSize || before.cells.size != after.cells.size) return null
        val n = before.gridSize
        if (n <= 0) return null

        var changed = 0
        var localTotal = 0
        var localChanged = 0

        for (y in 0 until n) {
            val ny = (y + 0.5f) / n.toFloat()
            for (x in 0 until n) {
                val nx = (x + 0.5f) / n.toFloat()
                val idx = y * n + x
                val diff = colorDistance(before.cells[idx], after.cells[idx])
                val isDiff = diff >= colorThreshold
                if (isDiff) changed++

                if (targetX != null && targetY != null) {
                    val dist = hypot((nx - targetX).toDouble(), (ny - targetY).toDouble()).toFloat()
                    if (dist <= localRadius) {
                        localTotal++
                        if (isDiff) localChanged++
                    }
                }
            }
        }

        val total = (n * n).coerceAtLeast(1)
        val globalDelta = changed.toFloat() / total.toFloat()
        val localDelta = if (localTotal > 0) localChanged.toFloat() / localTotal.toFloat() else 0f
        val localSig = localTotal > 0 && localDelta >= LOCAL_SIGNIFICANT_THRESHOLD
        val globalSig = globalDelta >= GLOBAL_SIGNIFICANT_THRESHOLD

        return VisualDeltaResult(
            globalDelta = globalDelta,
            localDelta = localDelta,
            changedCellCount = changed,
            localCellCount = localTotal,
            significant = localSig || globalSig,
            localSignificant = localSig
        )
    }

    private fun colorDistance(c1: Int, c2: Int): Int {
        val r1 = (c1 ushr 16) and 0xFF
        val g1 = (c1 ushr 8) and 0xFF
        val b1 = c1 and 0xFF
        val r2 = (c2 ushr 16) and 0xFF
        val g2 = (c2 ushr 8) and 0xFF
        val b2 = c2 and 0xFF
        return abs(r1 - r2) + abs(g1 - g2) + abs(b1 - b2)
    }
}

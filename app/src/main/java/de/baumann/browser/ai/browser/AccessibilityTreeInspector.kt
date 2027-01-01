package de.baumann.browser.ai.browser

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import android.webkit.WebView
import de.baumann.browser.ai.model.CoordinateSpace
import de.baumann.browser.ai.model.DetectionMethod
import de.baumann.browser.ai.model.NormalizedBox
import de.baumann.browser.ai.model.ScreenTarget
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Safely inspects Android's public [AccessibilityNodeInfo] tree exposed by WebView
 * (including Chromium renderer accessibility nodes when available for embedded frames).
 * Strictly respects OS/browser isolation and never bypasses security boundaries.
 */
object AccessibilityTreeInspector {

    private const val MAX_DEPTH = 14
    private const val MAX_NODES = 75

    suspend fun inspect(webView: WebView?): List<ScreenTarget> {
        if (webView == null) return emptyList()
        return withContext(Dispatchers.Main.immediate) {
            runCatching {
                val vw = webView.width
                val vh = webView.height
                if (vw <= 0 || vh <= 0) return@runCatching emptyList()

                val loc = IntArray(2)
                webView.getLocationOnScreen(loc)
                val originX = loc[0]
                val originY = loc[1]

                val provider = webView.accessibilityNodeProvider ?: return@runCatching emptyList()
                val root = provider.createAccessibilityNodeInfo(android.view.View.NO_ID)
                    ?: webView.createAccessibilityNodeInfo()
                    ?: return@runCatching emptyList()

                val results = ArrayList<ScreenTarget>()
                val visited = HashSet<String>()
                try {
                    walk(
                        node = root,
                        depth = 0,
                        originX = originX,
                        originY = originY,
                        viewW = vw.toFloat(),
                        viewH = vh.toFloat(),
                        out = results,
                        visited = visited
                    )
                } finally {
                    @Suppress("DEPRECATION")
                    runCatching { root.recycle() }
                }
                results
            }.getOrDefault(emptyList())
        }
    }

    private fun walk(
        node: AccessibilityNodeInfo,
        depth: Int,
        originX: Int,
        originY: Int,
        viewW: Float,
        viewH: Float,
        out: MutableList<ScreenTarget>,
        visited: MutableSet<String>
    ) {
        if (depth > MAX_DEPTH || out.size >= MAX_NODES) return

        val text = node.text?.toString()?.replace(Regex("\\s+"), " ")?.trim().orEmpty()
        val desc = node.contentDescription?.toString()?.replace(Regex("\\s+"), " ")?.trim().orEmpty()
        val label = desc.ifBlank { text }.take(80)
        val cls = node.className?.toString().orEmpty().substringAfterLast('.').lowercase()

        val bounds = Rect()
        node.getBoundsInScreen(bounds)
        val left = (bounds.left - originX) / viewW
        val top = (bounds.top - originY) / viewH
        val right = (bounds.right - originX) / viewW
        val bottom = (bounds.bottom - originY) / viewH
        val visible = node.isVisibleToUser &&
            right > 0f && bottom > 0f && left < 1f && top < 1f &&
            (right - left) >= 0.015f && (bottom - top) >= 0.015f

        val isInteractive = node.isClickable || node.isCheckable || node.isEditable ||
            cls.contains("button") || cls.contains("radio") || cls.contains("checkbox") ||
            cls.contains("edittext") || cls.contains("link")

        if (visible && (isInteractive || label.isNotBlank()) && !node.isPassword) {
            val box = NormalizedBox(left, top, right, bottom).clamp01()
            val role = when {
                cls.contains("radio") -> "radio"
                cls.contains("checkbox") || node.isCheckable -> "checkbox"
                cls.contains("button") -> "button"
                cls.contains("edittext") -> "textbox"
                else -> cls.ifBlank { "node" }
            }
            val stateHint = buildList {
                if (node.isChecked) add("CHECKED")
                if (node.isSelected) add("SELECTED")
                if (node.isFocused) add("FOCUSED")
                if (!node.isEnabled) add("DISABLED")
            }.joinToString(",")
            val display = if (stateHint.isNotBlank()) "$label [$stateHint]" else label
            val dedupKey = "$role|${display.lowercase().take(24)}|${(box.centerX * 20).toInt()},${(box.centerY * 20).toInt()}"
            if (isInteractive && display.isNotBlank() && visited.add(dedupKey)) {
                out.add(
                    ScreenTarget(
                        targetId = "a11y:${out.size + 1}",
                        label = display,
                        tag = role,
                        role = role,
                        box = box,
                        coordinateSpace = CoordinateSpace.SCREENSHOT_NORMALIZED,
                        detectionMethod = DetectionMethod.ACCESSIBILITY,
                        confidence = 0.88f,
                        isContainer = false,
                        isActionable = node.isEnabled
                    )
                )
            }
        }

        val childCount = node.childCount
        for (i in 0 until childCount) {
            if (out.size >= MAX_NODES) break
            val child = node.getChild(i) ?: continue
            try {
                walk(child, depth + 1, originX, originY, viewW, viewH, out, visited)
            } finally {
                @Suppress("DEPRECATION")
                runCatching { child.recycle() }
            }
        }
    }
}

package de.baumann.browser.ai.browser

import de.baumann.browser.ai.model.DomSnapshot
import de.baumann.browser.ai.model.FailureCause
import de.baumann.browser.ai.runtime.PageActionCache

/**
 * Enforces a strict DOM-and-Accessibility-first policy so on-device OCR runs
 * exclusively as a fallback when semantic inspection genuinely cannot ground the page.
 */
object OcrFallbackPolicy {

    data class OcrDecision(
        val shouldRunOcr: Boolean,
        val reason: String
    )

    data class DomFirstHit(
        val source: String, // "CACHE", "DOM_HEADING", "DOM_ELEMENT", "A11Y"
        val summary: String
    )

    /**
     * Determines whether automatic OCR should run during a state refresh.
     * Normal DOM-rich pages — even if they embed a small ad/analytics iframe
     * or a decorative canvas — NEVER trigger automatic OCR.
     */
    fun shouldAutoRunOcr(
        snapshot: DomSnapshot,
        lastFailureCause: FailureCause = FailureCause.NONE,
        loginActive: Boolean = false
    ): OcrDecision {
        if (snapshot.isBlank) {
            return OcrDecision(false, "blank_page")
        }

        val hasDomHeadings = snapshot.headingNodes.isNotEmpty()
        val hasDomElements = snapshot.elements.size
        val textLen = snapshot.visibleText.trim().length
        val hasA11y = snapshot.accessibilityTargets.isNotEmpty()

        // 1. Dominant cross-origin iframe with no usable accessibility targets.
        val dominantXFrame = snapshot.dominantInaccessibleIframe
        if (dominantXFrame != null && !hasA11y) {
            return OcrDecision(true, "dominant_inaccessible_iframe:${dominantXFrame.id}")
        }

        // 2. Truly barren DOM (e.g. WebGL app, image-only page, empty shell).
        if (hasDomElements <= 2 && textLen < 80 && !hasDomHeadings && !hasA11y) {
            return OcrDecision(true, "dom_barren")
        }

        // 3. Canvas-dominated UI (tiny DOM surface despite canvas presence).
        if (snapshot.hasCanvas && hasDomElements <= 3 && textLen < 120 && !hasA11y) {
            return OcrDecision(true, "canvas_dominated")
        }

        // 4. Semantic targeting explicitly failed on a sparse login/modal surface with no a11y tree.
        if (loginActive && hasDomElements <= 3 && !hasA11y) {
            return OcrDecision(true, "sparse_login_surface")
        }

        // 5. Fallback after an explicit native DOM/frame targeting failure with no a11y targets.
        if (lastFailureCause in setOf(
                FailureCause.CROSS_ORIGIN_IFRAME,
                FailureCause.TARGET_IS_CONTAINER
            ) && !hasA11y
        ) {
            return OcrDecision(true, "fallback_after_${lastFailureCause.name.lowercase()}")
        }

        return OcrDecision(false, "dom_sufficient")
    }

    /**
     * Checks whether a visual signature bitmap capture is worthwhile during refresh.
     * Avoids expensive WebView bitmap capture on normal DOM-rich pages when OCR is not active.
     */
    fun shouldCaptureVisualSignature(
        snapshot: DomSnapshot,
        hasCachedOcr: Boolean,
        lastFailureCause: FailureCause = FailureCause.NONE,
        loginActive: Boolean = false
    ): Boolean {
        if (hasCachedOcr) return true
        return shouldAutoRunOcr(snapshot, lastFailureCause, loginActive).shouldRunOcr
    }

    /**
     * Attempts to satisfy an explicit `ocr_screen(query=...)` request via DOM geometry,
     * cached targets, or accessibility nodes BEFORE running ML Kit OCR.
     * Returns null when OCR truly is needed (no semantic match or inaccessible dominant frame).
     */
    fun tryResolveQueryWithoutOcr(
        query: String?,
        snapshot: DomSnapshot,
        cache: PageActionCache
    ): DomFirstHit? {
        // Always permit OCR fallback when a dominant cross-origin iframe owns the viewport.
        if (snapshot.dominantInaccessibleIframe != null) return null

        val cleanQuery = query?.trim().orEmpty()
        val domIsRich = snapshot.elements.size >= 5 || snapshot.headingNodes.isNotEmpty()

        // Blank OCR call on a healthy DOM-rich page is unnecessary.
        if (cleanQuery.isEmpty()) {
            if (domIsRich && !snapshot.hasCanvas) {
                return DomFirstHit(
                    source = "DOM",
                    summary = "Page already has ${snapshot.elements.size} DOM elements and ${snapshot.headingNodes.size} headings — OCR is fallback-only. Use `elementId`, `find_heading`, or `find_in_document` instead."
                )
            }
            return null
        }

        // 1. Check cached verified DOM/heading targets first.
        cache.findTarget(cleanQuery)?.let { cached ->
            return DomFirstHit(
                source = "CACHE",
                summary = "Resolved '$cleanQuery' from cached ${cached.verifiedBy} geometry (no OCR needed): ${cached.toCompactSummary()}."
            )
        }

        // 2. Check live DOM heading nodes.
        snapshot.headingNodes.firstOrNull { it.text.contains(cleanQuery, ignoreCase = true) }?.let { h ->
            val vis = if (h.inViewport) "VISIBLE" else "OFFSCREEN"
            return DomFirstHit(
                source = "DOM_HEADING",
                summary = "Resolved '$cleanQuery' via DOM heading H${h.level} '${h.text}' [$vis, top=${h.top.toInt()}] (no OCR needed). Use `scroll(heading='${h.text}')` or `extract_section`."
            )
        }

        // 3. Check live interactive DOM elements.
        snapshot.elements.firstOrNull { el ->
            el.text.contains(cleanQuery, ignoreCase = true) ||
                el.label.contains(cleanQuery, ignoreCase = true)
        }?.let { el ->
            val label = el.text.ifBlank { el.label }.take(48)
            return DomFirstHit(
                source = "DOM_ELEMENT",
                summary = "Resolved '$cleanQuery' via DOM element [${el.id}] <${el.tag}> '$label' (no OCR needed). Use `click_element(elementId=${el.id})`."
            )
        }

        // 4. Check Android AccessibilityNodeInfo targets.
        snapshot.accessibilityTargets.firstOrNull { t ->
            t.label.contains(cleanQuery, ignoreCase = true)
        }?.let { t ->
            val cx = (t.box.left + t.box.right) / 2f
            val cy = (t.box.top + t.box.bottom) / 2f
            return DomFirstHit(
                source = "A11Y",
                summary = "Resolved '$cleanQuery' via AccessibilityNodeInfo '${t.label.take(48)}' at @(${"%.2f".format(cx)},${"%.2f".format(cy)}) (no OCR needed)."
            )
        }

        return null
    }
}

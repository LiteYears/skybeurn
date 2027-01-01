package de.baumann.browser.ai.runtime

import de.baumann.browser.ai.BrowserOperation
import de.baumann.browser.ai.model.DomSnapshot
import de.baumann.browser.ai.model.OcrRegion
import kotlin.math.abs

/**
 * Per-page-state action deduplication and target-geometry cache.
 *
 * Prevents repeated DOM heading searches, duplicate content extractions, and
 * redundant OCR scans when neither the document URL nor its layout has changed.
 * Scroll position updates dynamically refresh viewport-relative target visibility
 * without throwing away already-discovered element references or extractions.
 */
class PageActionCache {

    data class CachedTarget(
        val key: String,
        val tag: String,
        val level: Int = 0,
        val text: String,
        val selector: String = "",
        val docTop: Float = 0f,
        val left: Float = 0f,
        val top: Float = 0f,
        val right: Float = 0f,
        val bottom: Float = 0f,
        val inViewport: Boolean = false,
        val occluded: Boolean = false,
        val verifiedAtScrollY: Int = 0,
        val verifiedBy: String = "DOM", // DOM, OCR, A11Y
        val updatedAtMs: Long = System.currentTimeMillis()
    ) {
        fun withUpdatedViewport(scrollY: Int, viewportHeight: Int): CachedTarget {
            if (viewportHeight <= 0 || docTop <= 0f) return this
            val estTop = docTop - scrollY
            val estHeight = (bottom - top).takeIf { it > 4f } ?: 32f
            val estBottom = estTop + estHeight
            val visible = estBottom > 0f && estTop < viewportHeight
            return copy(top = estTop, bottom = estBottom, inViewport = visible, verifiedAtScrollY = scrollY)
        }

        fun toCompactSummary(): String {
            val tagPart = if (level > 0) "H$level" else tag.uppercase()
            val visPart = when {
                inViewport && occluded -> "IN_VP_OCCLUDED"
                inViewport -> "VISIBLE"
                else -> "OFFSCREEN"
            }
            return "$tagPart '$text' [$visPart, docTop=${docTop.toInt()}, vpTop=${top.toInt()}, by=$verifiedBy]"
        }
    }

    data class CachedExtraction(
        val cacheKey: String,
        val operation: BrowserOperation,
        val query: String,
        val contentHash: Int,
        val charCount: Int,
        val sectionHeading: String = "",
        val selector: String = "",
        val summary: String = "",
        val excerptPreview: String = "",
        val docHeightAtCapture: Int = 0
    )

    data class CachedOcr(
        val stateKey: String,
        val regions: List<OcrRegion>,
        val summary: String,
        val capturedAtMs: Long = System.currentTimeMillis()
    )

    data class CacheHit(
        val operation: BrowserOperation,
        val reason: String,
        val guidance: String,
        val cachedSummary: String
    )

    private var cachedBaseUrl: String = ""
    private var baselineDocHeight: Int = 0
    private var baselineElementCount: Int = 0
    private var lastOverlayFingerprint: String = ""
    private var layoutVersion: Int = 0

    private val targets = linkedMapOf<String, CachedTarget>()
    private val extractions = linkedMapOf<String, CachedExtraction>()
    private val seenContentHashes = mutableSetOf<Int>()
    private var cachedOcr: CachedOcr? = null
    private var lastReadPageStateKey: String = ""
    private var lastReadPageSummary: String = ""
    private var lastScreenshotStateKey: String = ""
    private var lastScreenshotSummary: String = ""

    var cacheHitsCount: Int = 0
        private set

    fun clear() {
        cachedBaseUrl = ""
        baselineDocHeight = 0
        baselineElementCount = 0
        lastOverlayFingerprint = ""
        layoutVersion = 0
        targets.clear()
        extractions.clear()
        seenContentHashes.clear()
        cachedOcr = null
        lastReadPageStateKey = ""
        lastReadPageSummary = ""
        lastScreenshotStateKey = ""
        lastScreenshotSummary = ""
        cacheHitsCount = 0
    }

    /**
     * Synchronizes the cache with a fresh [DomSnapshot].
     * - Full reset occurs ONLY when navigating to a different base URL (ignoring #fragments).
     * - Layout shift invalidates extractions/OCR only when document height, overlay state,
     *   or element counts change meaningfully.
     * - Heading and element discoveries are automatically cached and updated with live viewport bounds.
     */
    fun onSnapshotObserved(snapshot: DomSnapshot) {
        val baseUrl = stripFragment(snapshot.url)
        if (baseUrl.isBlank() || baseUrl == "about:blank") return

        if (cachedBaseUrl.isNotEmpty() && cachedBaseUrl != baseUrl) {
            clear()
        }

        val isFirstForUrl = cachedBaseUrl.isEmpty()
        if (!isFirstForUrl) {
            val docHeightShifted = baselineDocHeight > 0 && abs(snapshot.docHeight - baselineDocHeight) >= 80
            val overlayShifted = snapshot.overlayFingerprint != lastOverlayFingerprint
            val majorElementShift = baselineElementCount > 0 &&
                abs(snapshot.elements.size - baselineElementCount) >= maxOf(10, baselineElementCount / 2)
            if (docHeightShifted || overlayShifted || majorElementShift) {
                layoutVersion++
                // Invalidate volatile viewport caches, keep content hashes to prevent re-reading identical sections.
                cachedOcr = null
                lastReadPageStateKey = ""
                lastScreenshotStateKey = ""
                if (docHeightShifted || majorElementShift) {
                    extractions.clear()
                }
            }
        }

        cachedBaseUrl = baseUrl
        if (snapshot.docHeight > 0) baselineDocHeight = snapshot.docHeight
        if (snapshot.elements.isNotEmpty()) baselineElementCount = snapshot.elements.size
        lastOverlayFingerprint = snapshot.overlayFingerprint

        // Ingest heading geometry from the live DOM snapshot (DOM geometry is primary source of truth).
        snapshot.headingNodes.forEach { hn ->
            val key = normalizeTargetKey(hn.text)
            if (key.isEmpty()) return@forEach
            val vpTop = hn.top - snapshot.scrollY
            val vpBottom = vpTop + 34f
            val visible = hn.inViewport &&
                (snapshot.viewportHeight <= 0 || (vpBottom > 0f && vpTop < snapshot.viewportHeight))
            val prev = targets[key]
            val target = CachedTarget(
                key = key,
                tag = "h${hn.level}",
                level = hn.level,
                text = hn.text,
                selector = hn.selector.ifBlank { prev?.selector.orEmpty() },
                docTop = if (hn.top > 0f) hn.top else (prev?.docTop ?: 0f),
                left = prev?.left ?: 0f,
                top = vpTop,
                right = prev?.right ?: snapshot.viewportWidth.toFloat(),
                bottom = vpBottom,
                inViewport = visible,
                occluded = false,
                verifiedAtScrollY = snapshot.scrollY,
                verifiedBy = "DOM"
            )
            targets[key] = target
            if (hn.level == 1) {
                targets["__h1__"] = target
            }
        }

        // Update previously cached targets whose heading wasn't in the top-24 headingNodes cap.
        val currentHeadingKeys = snapshot.headingNodes.map { normalizeTargetKey(it.text) }.toSet()
        for ((k, t) in targets.toList()) {
            if (k == "__h1__" || k in currentHeadingKeys) continue
            if (t.docTop > 0f && snapshot.viewportHeight > 0) {
                targets[k] = t.withUpdatedViewport(snapshot.scrollY, snapshot.viewportHeight)
            }
        }

        // Also cache fresh OCR regions observed during snapshot sync.
        if (snapshot.ocrRegions.isNotEmpty()) {
            val ocrKey = ocrStateKey(snapshot)
            if (cachedOcr?.stateKey != ocrKey) {
                cachedOcr = CachedOcr(
                    stateKey = ocrKey,
                    regions = snapshot.ocrRegions,
                    summary = "Cached OCR (${snapshot.ocrRegions.size} regions) for current viewport"
                )
            }
        }
    }

    /**
     * Stores an explicitly discovered heading or target bounding box (e.g., from `find_heading` or `scroll`).
     */
    fun recordTarget(
        text: String,
        tag: String = "h2",
        level: Int = 0,
        selector: String = "",
        docTop: Float = 0f,
        left: Float = 0f,
        top: Float = 0f,
        right: Float = 0f,
        bottom: Float = 0f,
        inViewport: Boolean = false,
        occluded: Boolean = false,
        scrollY: Int = 0,
        verifiedBy: String = "DOM"
    ) {
        val key = normalizeTargetKey(text)
        if (key.isEmpty()) return
        val resolvedDocTop = when {
            docTop > 0f -> docTop
            top != 0f || scrollY > 0 -> top + scrollY
            else -> targets[key]?.docTop ?: 0f
        }
        val inferredLevel = if (level > 0) level else tag.removePrefix("h").toIntOrNull()?.takeIf { it in 1..6 } ?: 0
        val target = CachedTarget(
            key = key,
            tag = tag.lowercase(),
            level = inferredLevel,
            text = text.trim(),
            selector = selector.ifBlank { targets[key]?.selector.orEmpty() },
            docTop = resolvedDocTop,
            left = left,
            top = top,
            right = right,
            bottom = bottom,
            inViewport = inViewport,
            occluded = occluded,
            verifiedAtScrollY = scrollY,
            verifiedBy = verifiedBy
        )
        targets[key] = target
        if (inferredLevel == 1) {
            targets["__h1__"] = target
        }
        while (targets.size > 60) {
            val first = targets.keys.firstOrNull() ?: break
            targets.remove(first)
        }
    }

    fun findTarget(query: String): CachedTarget? {
        val trimmed = query.trim().lowercase()
        if (trimmed.isEmpty()) return null
        if (trimmed == "h1" || trimmed == "title" || trimmed == "page title" || trimmed == "main heading") {
            return targets["__h1__"] ?: targets.values.firstOrNull { it.level == 1 }
        }
        val key = normalizeTargetKey(trimmed)
        targets[key]?.let { return it }
        return targets.values.firstOrNull { t ->
            t.key != "__h1__" && (t.key.contains(key) || key.contains(t.key))
        }
    }

    fun verifiedTargetsSummary(limit: Int = 6): List<CachedTarget> =
        targets.entries
            .filter { it.key != "__h1__" }
            .map { it.value }
            .sortedByDescending { it.updatedAtMs }
            .take(limit)

    fun h1Target(): CachedTarget? = targets["__h1__"] ?: targets.values.firstOrNull { it.level == 1 }

    fun recordExtraction(
        url: String,
        operation: BrowserOperation,
        arguments: Map<String, String>,
        excerpt: String,
        summary: String,
        sectionHeading: String = "",
        selector: String = "",
        docHeight: Int = 0
    ): Boolean {
        val key = extractionCacheKey(url, operation, arguments)
        val normalizedHash = normalizeExcerptHash(excerpt)
        val isDuplicate = normalizedHash != 0 && !seenContentHashes.add(normalizedHash)
        extractions[key] = CachedExtraction(
            cacheKey = key,
            operation = operation,
            query = (arguments["query"] ?: arguments["heading"] ?: arguments["selector"]).orEmpty(),
            contentHash = normalizedHash,
            charCount = excerpt.length,
            sectionHeading = sectionHeading,
            selector = selector,
            summary = summary,
            excerptPreview = excerpt.take(180),
            docHeightAtCapture = docHeight
        )
        while (extractions.size > 40) {
            val first = extractions.keys.firstOrNull() ?: break
            extractions.remove(first)
        }
        return isDuplicate
    }

    fun recordOcr(snapshot: DomSnapshot, regions: List<OcrRegion>, summary: String) {
        cachedOcr = CachedOcr(
            stateKey = ocrStateKey(snapshot),
            regions = regions,
            summary = summary
        )
    }

    fun getCachedOcr(snapshot: DomSnapshot): CachedOcr? {
        val entry = cachedOcr ?: return null
        return if (entry.stateKey == ocrStateKey(snapshot)) entry else null
    }

    fun recordReadPage(snapshot: DomSnapshot, summary: String) {
        lastReadPageStateKey = viewportStateKey(snapshot)
        lastReadPageSummary = summary
    }

    fun recordScreenshot(snapshot: DomSnapshot, summary: String) {
        lastScreenshotStateKey = viewportStateKey(snapshot)
        lastScreenshotSummary = summary
    }

    /**
     * Checks whether a read-only discovery/extraction/OCR operation can be satisfied
     * directly from cache without issuing another redundant browser operation.
     */
    fun checkDuplicateReadAction(
        operation: BrowserOperation,
        arguments: Map<String, String>,
        snapshot: DomSnapshot
    ): CacheHit? {
        val vpKey = viewportStateKey(snapshot)
        return when (operation) {
            BrowserOperation.OCR_SCREEN -> {
                val ocr = getCachedOcr(snapshot) ?: return null
                val query = arguments["query"]?.trim().orEmpty()
                val matchDetail = if (query.isNotBlank()) {
                    val matches = ocr.regions.filter { it.text.contains(query, ignoreCase = true) }
                    if (matches.isNotEmpty()) {
                        val top = matches.first()
                        "Cached OCR already contains '$query' at @(${"%.2f".format(top.normX)},${"%.2f".format(top.normY)}) (${matches.size} match(es))."
                    } else {
                        "Cached OCR (${ocr.regions.size} regions) for this exact viewport found NO match for '$query'."
                    }
                } else {
                    "Cached OCR (${ocr.regions.size} regions) already verified this exact viewport (scrollY=${snapshot.scrollY})."
                }
                cacheHitsCount++
                CacheHit(
                    operation = operation,
                    reason = "UNCHANGED_VIEWPORT_OCR",
                    guidance = "CACHE HIT: Do NOT repeat `ocr_screen` on unchanged viewport (scrollY=${snapshot.scrollY}). $matchDetail Proceed with DOM geometry or the next objective.",
                    cachedSummary = matchDetail
                )
            }
            BrowserOperation.FIND_HEADING -> {
                val query = (arguments["heading"] ?: arguments["query"]).orEmpty()
                val cached = findTarget(query) ?: return null
                cacheHitsCount++
                val summary = cached.toCompactSummary()
                val nextHint = if (cached.inViewport && !cached.occluded) {
                    "Target is ALREADY VISIBLE in viewport — do NOT scroll to it or search again."
                } else {
                    "Target is known at docTop=${cached.docTop.toInt()} (OFFSCREEN) — call `scroll(direction='${if (cached.top < 0f) "up" else "down"}', heading='${cached.text}')` directly."
                }
                CacheHit(
                    operation = operation,
                    reason = "CACHED_HEADING_TARGET",
                    guidance = "CACHE HIT: Heading already discovered via ${cached.verifiedBy}: $summary. $nextHint",
                    cachedSummary = summary
                )
            }
            BrowserOperation.READ_PAGE -> {
                if (lastReadPageStateKey != vpKey) return null
                cacheHitsCount++
                CacheHit(
                    operation = operation,
                    reason = "UNCHANGED_VIEWPORT_READ",
                    guidance = "CACHE HIT: Page DOM at scrollY=${snapshot.scrollY} is already fresh in your observation prompt (${snapshot.elements.size} elements, ${snapshot.headingNodes.size} headings). Do NOT repeat `read_page`.",
                    cachedSummary = lastReadPageSummary
                )
            }
            BrowserOperation.CAPTURE_SCREENSHOT -> {
                if (lastScreenshotStateKey != vpKey) return null
                cacheHitsCount++
                CacheHit(
                    operation = operation,
                    reason = "UNCHANGED_VIEWPORT_SCREENSHOT",
                    guidance = "CACHE HIT: Screenshot already captured for unchanged viewport (scrollY=${snapshot.scrollY}). Proceed to next step.",
                    cachedSummary = lastScreenshotSummary
                )
            }
            BrowserOperation.EXTRACT_CONTENT,
            BrowserOperation.EXTRACT_SECTION,
            BrowserOperation.EXTRACT_PAGE_CONTENT,
            BrowserOperation.EXTRACT_ELEMENT,
            BrowserOperation.FIND_IN_DOCUMENT -> {
                val key = extractionCacheKey(snapshot.url, operation, arguments)
                val cached = extractions[key] ?: return null
                cacheHitsCount++
                val preview = cached.excerptPreview.replace(Regex("\\s+"), " ").trim().take(120)
                CacheHit(
                    operation = operation,
                    reason = "CACHED_IDENTICAL_EXTRACTION",
                    guidance = "CACHE HIT: Identical ${operation.name} already extracted on this unchanged page (${cached.charCount} chars). Reuse cached result instead of re-extracting: \"$preview\"",
                    cachedSummary = cached.summary
                )
            }
            else -> null
        }
    }

    fun viewportStateKey(snapshot: DomSnapshot): String =
        "${stripFragment(snapshot.url)}|${snapshot.scrollX / 40}|${snapshot.scrollY / 40}|${snapshot.docHeight}|${snapshot.overlayFingerprint.hashCode()}|lv=$layoutVersion"

    fun ocrStateKey(snapshot: DomSnapshot): String =
        "${stripFragment(snapshot.url)}|${snapshot.scrollX / 80}|${snapshot.scrollY / 80}|${snapshot.viewportWidth}x${snapshot.viewportHeight}|${snapshot.overlayFingerprint.hashCode()}"

    fun extractionCacheKey(url: String, operation: BrowserOperation, arguments: Map<String, String>): String {
        val canonicalArgs = arguments.entries
            .filter { it.key in setOf("query", "heading", "section", "selector", "elementId", "offset", "scope") }
            .sortedBy { it.key }
            .joinToString(",") { "${it.key}=${it.value.trim().lowercase().take(64)}" }
        return "${stripFragment(url)}|${operation.name}|$canonicalArgs"
    }

    companion object {
        fun stripFragment(url: String): String {
            val trimmed = url.trim()
            val hashIdx = trimmed.indexOf('#')
            return if (hashIdx >= 0) trimmed.substring(0, hashIdx) else trimmed
        }

        fun normalizeTargetKey(raw: String): String =
            raw.trim().lowercase().replace(Regex("[^a-z0-9]+"), " ").trim()

        fun normalizeExcerptHash(excerpt: String): Int {
            val clean = excerpt.replace(Regex("\\s+"), " ").trim().lowercase().take(600)
            return if (clean.isEmpty()) 0 else clean.hashCode()
        }
    }
}

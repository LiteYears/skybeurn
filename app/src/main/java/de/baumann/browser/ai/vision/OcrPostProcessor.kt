package de.baumann.browser.ai.vision

import de.baumann.browser.ai.model.DomElement
import de.baumann.browser.ai.model.OcrRegion
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Raw OCR line emitted by a recognizer before filtering, deduplication, and layout sorting.
 * Pure Kotlin model so OCR post-processing is fully unit-testable on the JVM.
 */
data class RawOcrLine(
    val text: String,
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
    /** Recognizer confidence in [0f, 1f], or negative when unavailable. */
    val confidence: Float = -1f
)

/**
 * Post-processing pipeline that improves OCR precision and usability:
 * - Normalizes whitespace and trims stray border/bullet artifacts.
 * - Preserves single-character actionable/dismiss tokens (X, ×, ✕, ✖, ?, OK).
 * - Filters low-confidence garbage while retaining actionable/numeric UI text.
 * - Deduplicates overlapping or repeated lines across multi-pass scans.
 * - Sorts regions in adaptive reading order (row clustering, left-to-right).
 * - Supports targeted query matching and DOM-overlap deduplication for prompts.
 */
object OcrPostProcessor {

    private val SINGLE_CHAR_ACTION_CHARS = setOf(
        'x', 'X', '×', '✕', '✖', '✗', '✘',
        '✓', '✔', '+', '-', '<', '>', '‹', '›',
        '≡', '⋮', '⋯', '?', '!', '«', '»'
    )

    private val ACTIONABLE_WORD_REGEX = Regex(
        """^(?:close|dismiss|no\s+thanks|maybe\s+later|not\s+now|skip|reject(?:\s+all)?|decline|continue(?:\s+without|\s+reading|\s+to\s+site)?|got\s+it|ok(?:ay)?|accept(?:\s+all)?|agree|allow|deny|cancel|done|next|back|save|submit|apply|search|buy|menu|more|sign\s+in|log\s+in|×|✕|✖|x)$""",
        RegexOption.IGNORE_CASE
    )

    private val NUMERIC_OR_SPEC_REGEX = Regex(
        """(?:[$€£¥₹]\s*\d|\d+(?:[.,]\d+)?\s*(?:mah|gb|tb|mb|ghz|mhz|hz|nits|inch|in|"|%|w|usd|eur|gbp)\b|^\d+(?:[.,]\d+)?$)""",
        RegexOption.IGNORE_CASE
    )

    private val STRAY_EDGE_NOISE_REGEX = Regex("""^[|¦_~`]+|[|¦_~`]+$""")

    fun normalizeText(raw: String): String {
        val collapsed = raw.replace(Regex("\\s+"), " ").trim()
        if (collapsed.isEmpty()) return ""
        val trimmed = collapsed.replace(STRAY_EDGE_NOISE_REGEX, "").trim()
        return trimmed.ifEmpty { collapsed }
    }

    fun isSingleCharAction(text: String): Boolean {
        val t = text.trim()
        return t.length == 1 && (t[0] in SINGLE_CHAR_ACTION_CHARS || t[0].isDigit())
    }

    fun isActionableText(text: String): Boolean {
        val t = text.trim()
        if (t.isEmpty()) return false
        return isSingleCharAction(t) ||
            ACTIONABLE_WORD_REGEX.containsMatchIn(t) ||
            NUMERIC_OR_SPEC_REGEX.containsMatchIn(t)
    }

    fun shouldKeepLine(
        raw: RawOcrLine,
        normalized: String,
        minConfidence: Float = 0.35f
    ): Boolean {
        if (normalized.isEmpty()) return false
        val actionable = isActionableText(normalized)
        if (normalized.length < 2 && !isSingleCharAction(normalized)) return false
        // Drop pure punctuation noise like ".." or "---"
        if (!actionable && normalized.all { !it.isLetterOrDigit() }) return false
        // Respect recognizer confidence when available (negative = unknown).
        if (raw.confidence >= 0f) {
            val floor = if (actionable) min(minConfidence, 0.22f) else minConfidence
            if (raw.confidence < floor) return false
        }
        val boxW = raw.right - raw.left
        val boxH = raw.bottom - raw.top
        if (boxW <= 0f || boxH <= 0f) return false
        return true
    }

    fun process(
        rawLines: List<RawOcrLine>,
        maxRegions: Int = 45,
        minConfidence: Float = 0.35f
    ): List<OcrRegion> {
        val candidates = ArrayList<OcrRegion>(rawLines.size)
        for (line in rawLines) {
            val normalized = normalizeText(line.text)
            if (!shouldKeepLine(line, normalized, minConfidence)) continue
            val left = line.left.coerceIn(0f, 1f)
            val top = line.top.coerceIn(0f, 1f)
            val right = line.right.coerceIn(left, 1f)
            val bottom = line.bottom.coerceIn(top, 1f)
            val cx = ((left + right) / 2f).coerceIn(0f, 1f)
            val cy = ((top + bottom) / 2f).coerceIn(0f, 1f)
            candidates.add(
                OcrRegion(
                    text = normalized.take(100),
                    normX = cx,
                    normY = cy,
                    left = left,
                    top = top,
                    right = right,
                    bottom = bottom,
                    confidence = if (line.confidence >= 0f) line.confidence.coerceIn(0f, 1f) else 1f,
                    isActionable = isActionableText(normalized)
                )
            )
        }
        val deduped = deduplicate(candidates)
        val prioritized = if (deduped.size > maxRegions) {
            // Preserve all actionable/dismiss/numeric items first when capping density.
            val actionable = deduped.filter { it.isActionable }
            val regular = deduped.filterNot { it.isActionable }
                .sortedByDescending { it.confidence }
            (actionable.take(maxRegions) + regular.take((maxRegions - actionable.size).coerceAtLeast(0)))
        } else {
            deduped
        }
        return sortReadingOrder(prioritized)
    }

    fun mergePasses(
        primary: List<OcrRegion>,
        secondary: List<OcrRegion>,
        maxRegions: Int = 60
    ): List<OcrRegion> {
        if (secondary.isEmpty()) return sortReadingOrder(primary).take(maxRegions)
        if (primary.isEmpty()) return sortReadingOrder(secondary).take(maxRegions)
        val merged = deduplicate(primary + secondary)
        val capped = if (merged.size > maxRegions) {
            val actionable = merged.filter { it.isActionable }
            val regular = merged.filterNot { it.isActionable }.sortedByDescending { it.confidence }
            actionable.take(maxRegions) + regular.take((maxRegions - actionable.size).coerceAtLeast(0))
        } else {
            merged
        }
        return sortReadingOrder(capped)
    }

    fun deduplicate(regions: List<OcrRegion>): List<OcrRegion> {
        if (regions.size <= 1) return regions
        // Prefer higher-confidence, slightly longer text when two detections collide.
        val sortedByQuality = regions.sortedWith(
            compareByDescending<OcrRegion> { it.isActionable }
                .thenByDescending { it.confidence }
                .thenByDescending { it.text.length }
        )
        val kept = ArrayList<OcrRegion>(regions.size)
        for (candidate in sortedByQuality) {
            val dup = kept.any { existing -> isDuplicate(existing, candidate) }
            if (!dup) {
                kept.add(candidate)
            }
        }
        return kept
    }

    internal fun isDuplicate(a: OcrRegion, b: OcrRegion): Boolean {
        val textA = a.text.lowercase()
        val textB = b.text.lowercase()
        val centerClose = abs(a.normX - b.normX) <= 0.045f && abs(a.normY - b.normY) <= 0.035f
        val overlap = iou(a, b)
        if (textA == textB && (centerClose || overlap >= 0.30f)) return true
        if (overlap >= 0.55f && (textA.contains(textB) || textB.contains(textA))) return true
        return false
    }

    internal fun iou(a: OcrRegion, b: OcrRegion): Float {
        val ix1 = max(a.left, b.left)
        val iy1 = max(a.top, b.top)
        val ix2 = min(a.right, b.right)
        val iy2 = min(a.bottom, b.bottom)
        if (ix2 <= ix1 || iy2 <= iy1) return 0f
        val inter = (ix2 - ix1) * (iy2 - iy1)
        val areaA = max(0f, a.right - a.left) * max(0f, a.bottom - a.top)
        val areaB = max(0f, b.right - b.left) * max(0f, b.bottom - b.top)
        val union = areaA + areaB - inter
        return if (union <= 0f) 0f else inter / union
    }

    /**
     * Groups detections into horizontal rows using vertical overlap/proximity
     * instead of rigid 5% Y buckets, then sorts each row left-to-right.
     */
    fun sortReadingOrder(regions: List<OcrRegion>): List<OcrRegion> {
        if (regions.size <= 1) return regions
        val byY = regions.sortedBy { it.normY }
        val rows = ArrayList<MutableList<OcrRegion>>()
        for (region in byY) {
            val h = max(0.015f, region.bottom - region.top)
            val targetRow = rows.firstOrNull { row ->
                val anchor = row.first()
                val anchorH = max(0.015f, anchor.bottom - anchor.top)
                val rowThreshold = max(h, anchorH) * 0.65f
                val avgY = row.map { it.normY }.average().toFloat()
                abs(region.normY - avgY) <= rowThreshold
            }
            if (targetRow != null) {
                targetRow.add(region)
            } else {
                rows.add(mutableListOf(region))
            }
        }
        return rows
            .sortedBy { row -> row.map { it.normY }.average() }
            .flatMap { row -> row.sortedBy { it.normX } }
    }

    /**
     * Ranks OCR regions matching [query] using exact, phrase, and token overlap scoring.
     */
    fun filterByQuery(regions: List<OcrRegion>, query: String): List<OcrRegion> {
        val clean = query.trim().lowercase()
        if (clean.isEmpty()) return regions
        val tokens = clean.split(Regex("""[^\p{L}\p{N}$€£%]+""")).filter { it.isNotEmpty() }
        return regions.mapNotNull { r ->
            val lower = r.text.lowercase()
            val score = when {
                lower == clean -> 100
                lower.contains(clean) -> 80
                tokens.isNotEmpty() && tokens.all { lower.contains(it) } -> 60
                tokens.isNotEmpty() -> {
                    val hits = tokens.count { lower.contains(it) }
                    if (hits > 0) hits * 15 else 0
                }
                else -> 0
            }
            if (score > 0) (score + (if (r.isActionable) 5 else 0)) to r else null
        }.sortedWith(
            compareByDescending<Pair<Int, OcrRegion>> { it.first }
                .thenByDescending { it.second.confidence }
                .thenBy { it.second.normY }
        ).map { it.second }
    }

    /**
     * Filters OCR lines that duplicate an already-listed interactive DOM element at the
     * same position, keeping actionable dismiss symbols and unique canvas/image text.
     */
    fun selectForPrompt(
        ocrRegions: List<OcrRegion>,
        domElements: List<DomElement>,
        maxCount: Int = 30
    ): List<OcrRegion> {
        if (ocrRegions.isEmpty()) return emptyList()
        val filtered = ocrRegions.filter { region ->
            // Always keep short dismiss symbols and numeric/price values.
            if (region.isActionable) return@filter true
            val ocrNorm = region.text.lowercase().replace(Regex("\\s+"), " ").trim()
            val duplicatedByDom = domElements.any { el ->
                val elLabel = el.displayLabel.lowercase().replace(Regex("\\s+"), " ").trim()
                elLabel.isNotEmpty() &&
                    abs(el.normX - region.normX) <= 0.08f &&
                    abs(el.normY - region.normY) <= 0.05f &&
                    (elLabel == ocrNorm || (ocrNorm.length >= 4 && elLabel.contains(ocrNorm)))
            }
            !duplicatedByDom
        }
        if (filtered.size <= maxCount) return filtered
        // Retain actionable items + spread remaining slots across the full viewport height.
        val actionable = filtered.filter { it.isActionable }.take(maxCount / 2)
        val remainingBudget = (maxCount - actionable.size).coerceAtLeast(0)
        val others = filtered.filterNot { it in actionable }
        if (remainingBudget == 0 || others.isEmpty()) return sortReadingOrder(actionable)
        val step = others.size.toFloat() / remainingBudget.toFloat()
        val sampled = (0 until remainingBudget).map { idx ->
            others[(idx * step).toInt().coerceAtMost(others.lastIndex)]
        }.distinct()
        return sortReadingOrder(actionable + sampled)
    }
}

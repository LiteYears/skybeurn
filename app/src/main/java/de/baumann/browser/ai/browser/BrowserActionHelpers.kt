package de.baumann.browser.ai.browser

import de.baumann.browser.ai.model.ScrollVerificationStatus
import de.baumann.browser.ai.model.WaitTerminationReason

/**
 * Pure, JVM-testable helpers for reliable FILL_FIELD typing, granular scroll
 * verification classification, and condition-based idle waiting.
 */
object BrowserActionHelpers {

    data class FillVerification(
        val matched: Boolean,
        val truncated: Boolean,
        val expectedLength: Int,
        val actualLength: Int,
        val shouldAllowSubmit: Boolean
    )

    data class IdleWaitSample(
        val progress: Int,
        val readyState: String,
        val url: String,
        val textLength: Int,
        val elementCount: Int,
        val resourceCount: Int
    )

    data class IdleWaitEvaluation(
        val shouldStop: Boolean,
        val reason: WaitTerminationReason? = null,
        val productive: Boolean = false
    )

    /**
     * Splits a string into Unicode code point strings (preserving surrogate pairs,
     * currency symbols, punctuation, and non-ASCII characters intact).
     */
    fun splitUnicodeCodePoints(text: String): List<String> {
        if (text.isEmpty()) return emptyList()
        val out = ArrayList<String>(text.length)
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            val charCount = Character.charCount(cp)
            out.add(text.substring(i, i + charCount))
            i += charCount
        }
        return out
    }

    /**
     * Splits text into safe typing chunks respecting Unicode code points.
     */
    fun chunkForTyping(text: String, maxCodePointsPerStep: Int = 110): List<String> {
        val codePoints = splitUnicodeCodePoints(text)
        if (codePoints.isEmpty()) return emptyList()
        if (codePoints.size <= maxCodePointsPerStep) return codePoints
        val chunkSize = (codePoints.size / 45).coerceAtLeast(3)
        return codePoints.chunked(chunkSize) { it.joinToString("") }
    }

    /**
     * Verifies final input value against intended text and prevents premature/truncated submission.
     */
    fun verifyFillResult(
        expected: String,
        actual: String,
        clearFirst: Boolean
    ): FillVerification {
        val matched = if (clearFirst) actual == expected else actual.contains(expected)
        val truncated = actual.length < expected.length && expected.startsWith(actual) && actual.isNotEmpty()
        return FillVerification(
            matched = matched,
            truncated = truncated,
            expectedLength = expected.length,
            actualLength = actual.length,
            shouldAllowSubmit = matched
        )
    }

    /**
     * Classifies scroll verification outcome with strict separation between:
     * - SCROLL_EXECUTION_FAILED
     * - TARGET_NOT_FOUND
     * - TARGET_OUTSIDE_VIEWPORT
     * - TARGET_OCCLUDED
     * - TARGET_VISIBLE
     */
    fun classifyScrollStatus(
        executionOk: Boolean,
        targetRequested: Boolean,
        targetExists: Boolean,
        inViewport: Boolean,
        occluded: Boolean
    ): ScrollVerificationStatus {
        if (!executionOk) return ScrollVerificationStatus.SCROLL_EXECUTION_FAILED
        if (!targetRequested) return ScrollVerificationStatus.TARGET_VISIBLE
        if (!targetExists) return ScrollVerificationStatus.TARGET_NOT_FOUND
        if (!inViewport) return ScrollVerificationStatus.TARGET_OUTSIDE_VIEWPORT
        if (occluded) return ScrollVerificationStatus.TARGET_OCCLUDED
        return ScrollVerificationStatus.TARGET_VISIBLE
    }

    /**
     * Returns true when a scroll command produced no meaningful viewport movement
     * even though the scroll position was not already at the target boundary.
     */
    fun isScrollStuck(
        direction: String,
        beforePos: Int,
        afterPos: Int,
        maxPos: Int,
        alreadyVisible: Boolean = false,
        contentExpanded: Boolean = false
    ): Boolean {
        if (alreadyVisible || contentExpanded) return false
        val delta = kotlin.math.abs(afterPos - beforePos)
        if (delta >= 4) return false
        return when (direction.lowercase()) {
            "down", "bottom", "right" -> maxPos > 0 && beforePos < maxPos - 4
            "up", "top", "left" -> beforePos > 4
            else -> true
        }
    }

    /**
     * Evaluates consecutive DOM/navigation/network samples to decide whether
     * condition-based idle waiting should terminate immediately.
     */
    fun evaluateIdleWait(
        initial: IdleWaitSample,
        previous: IdleWaitSample,
        current: IdleWaitSample,
        elapsedMs: Long,
        maxTimeoutMs: Long,
        stablePolls: Int,
        requiredStablePolls: Int = 2
    ): IdleWaitEvaluation {
        if (current.url.isNotBlank() && initial.url.isNotBlank() && current.url != initial.url) {
            return IdleWaitEvaluation(
                shouldStop = true,
                reason = WaitTerminationReason.NAVIGATION_CHANGED,
                productive = true
            )
        }

        val domChangedSinceInit =
            current.textLength != initial.textLength ||
                current.elementCount != initial.elementCount ||
                current.resourceCount != initial.resourceCount

        val isComplete = current.progress >= 100 &&
            (current.readyState == "complete" || current.readyState == "interactive")

        val isStable = current.textLength == previous.textLength &&
            current.elementCount == previous.elementCount &&
            current.resourceCount == previous.resourceCount

        if (isComplete && isStable && stablePolls >= requiredStablePolls) {
            val reason = if (domChangedSinceInit) {
                WaitTerminationReason.DOM_STABLE
            } else {
                WaitTerminationReason.LOAD_COMPLETE
            }
            return IdleWaitEvaluation(
                shouldStop = true,
                reason = reason,
                productive = domChangedSinceInit
            )
        }

        if (elapsedMs >= maxTimeoutMs) {
            val reason = if (current.progress < 100 || current.resourceCount > previous.resourceCount) {
                WaitTerminationReason.NETWORK_STALLED
            } else {
                WaitTerminationReason.TIMEOUT
            }
            return IdleWaitEvaluation(
                shouldStop = true,
                reason = reason,
                productive = domChangedSinceInit
            )
        }

        return IdleWaitEvaluation(shouldStop = false)
    }

    private val STYLE_TAG_REGEX = Regex("""(?is)<style\b[^>]*>.*?</style>|<script\b[^>]*>.*?</script>""")
    private val CSS_RULE_HEAD_REGEX = Regex("""(?:@[a-zA-Z-]+[^\{]*|[.#][a-zA-Z0-9_-]+(?:[\s>+~,:().#\[\]="\'-]*[a-zA-Z0-9_-]*)*|[a-zA-Z][a-zA-Z0-9_-]*(?:\.[a-zA-Z0-9_-]+)+)\s*$""")

    /**
     * Strips leaked CSS rule blocks (e.g. MediaWiki TemplateStyles `.mw-parser-output .ambox{...}`
     * and nested `@media ... { ... }` blocks) from extracted DOM text while preserving real prose
     * and paragraph newlines.
     */
    fun sanitizeExtractedText(raw: String): String {
        if (raw.isBlank()) return ""
        val withoutTags = STYLE_TAG_REGEX.replace(raw, " ")
        val out = StringBuilder(withoutTags.length)
        var i = 0
        val n = withoutTags.length
        while (i < n) {
            val ch = withoutTags[i]
            if (ch == '{') {
                // Find matching closing brace (supports nested @media / @supports blocks)
                var depth = 1
                var j = i + 1
                while (j < n && depth > 0) {
                    when (withoutTags[j]) {
                        '{' -> depth++
                        '}' -> depth--
                    }
                    j++
                }
                val inside = withoutTags.substring(i + 1, (j - 1).coerceAtLeast(i + 1))
                val lookbackStart = (out.length - 140).coerceAtLeast(0)
                val prefix = out.substring(lookbackStart)
                val looksLikeCssBody = inside.contains(':') && (inside.contains(';') || inside.contains("var(") || inside.contains('{') || inside.contains('}'))
                val headMatch = CSS_RULE_HEAD_REGEX.find(prefix)
                if (looksLikeCssBody && headMatch != null && depth == 0) {
                    val removeFrom = lookbackStart + headMatch.range.first
                    out.delete(removeFrom, out.length)
                    out.append(' ')
                    i = j
                    continue
                }
            }
            out.append(ch)
            i++
        }
        return out.toString()
            .lineSequence()
            .map { it.replace(Regex("[ \\t\\x0B\\f\\r]+"), " ").trim() }
            .filter { it.isNotEmpty() }
            .joinToString("\n")
    }
}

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
}

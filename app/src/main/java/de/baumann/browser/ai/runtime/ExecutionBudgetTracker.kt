package de.baumann.browser.ai.runtime

import de.baumann.browser.ai.AgentAction
import de.baumann.browser.ai.BrowserOperation
import de.baumann.browser.ai.model.BudgetCounters
import de.baumann.browser.ai.model.ExecutionBudgetConfig
import de.baumann.browser.ai.model.VerificationResult

/**
 * Enforces configurable per-task execution budgets so the agent switches strategy
 * or reports a blocker instead of wasting browser operations on unproductive loops.
 */
class ExecutionBudgetTracker(
    var config: ExecutionBudgetConfig = ExecutionBudgetConfig()
) {
    enum class BudgetLimitType {
        REPEATED_IDENTICAL_ACTION,
        REPEATED_EXTRACTION,
        CONSECUTIVE_FAILED_NAVIGATIONS,
        UNPRODUCTIVE_WAITING,
        TOTAL_BROWSER_OPERATIONS,
        VERIFICATION_RESERVE
    }

    data class BudgetCheckResult(
        val allowed: Boolean,
        val violatedLimit: BudgetLimitType? = null,
        val message: String = "",
        val shouldPauseTask: Boolean = false
    )

    private var totalBrowserOps = 0
    private var consecutiveFailedNavs = 0
    private var unproductiveWaits = 0
    private var repeatedExtractions = 0
    private var lastExtractionKey = ""
    private val identicalActionCounts = linkedMapOf<String, Int>()
    private val activeViolations = mutableListOf<String>()

    fun reset() {
        totalBrowserOps = 0
        consecutiveFailedNavs = 0
        unproductiveWaits = 0
        repeatedExtractions = 0
        lastExtractionKey = ""
        identicalActionCounts.clear()
        activeViolations.clear()
    }

    fun restore(counters: BudgetCounters?) {
        if (counters == null) return
        totalBrowserOps = counters.totalBrowserOperations
        consecutiveFailedNavs = counters.consecutiveFailedNavigations
        unproductiveWaits = counters.unproductiveWaits
        repeatedExtractions = counters.repeatedExtractionCount
        identicalActionCounts.clear()
        identicalActionCounts.putAll(counters.identicalActionCounts)
        activeViolations.clear()
        activeViolations.addAll(counters.activeViolations)
    }

    fun snapshot(): BudgetCounters = BudgetCounters(
        totalBrowserOperations = totalBrowserOps,
        consecutiveFailedNavigations = consecutiveFailedNavs,
        unproductiveWaits = unproductiveWaits,
        repeatedExtractionCount = repeatedExtractions,
        identicalActionCounts = identicalActionCounts.toMap(),
        activeViolations = activeViolations.distinct()
    )

    /**
     * Checks whether [action] is within configured execution budgets before dispatching.
     */
    fun checkBeforeAction(action: AgentAction): BudgetCheckResult {
        if (action !is AgentAction.Browser) return BudgetCheckResult(allowed = true)

        if (config.maxTotalBrowserOperations > 0 && totalBrowserOps >= config.maxTotalBrowserOperations) {
            val msg = "Total browser operation budget reached ($totalBrowserOps/${config.maxTotalBrowserOperations}). Summarize progress or report blockers."
            recordViolation(msg)
            return BudgetCheckResult(
                allowed = false,
                violatedLimit = BudgetLimitType.TOTAL_BROWSER_OPERATIONS,
                message = msg,
                shouldPauseTask = true
            )
        }

        if (config.maxTotalBrowserOperations > 0 &&
            config.reservedVerificationOperations > 0 &&
            isExploratoryReadOp(action.operation)
        ) {
            val remaining = config.maxTotalBrowserOperations - totalBrowserOps
            if (remaining <= config.reservedVerificationOperations) {
                val msg = "Verification reserve active ($remaining/${config.maxTotalBrowserOperations} ops left, reserved=${config.reservedVerificationOperations}). Skip exploratory `${action.operation.name.lowercase()}` and complete final verification or call `complete_task`."
                recordViolation(msg)
                return BudgetCheckResult(
                    allowed = false,
                    violatedLimit = BudgetLimitType.VERIFICATION_RESERVE,
                    message = msg,
                    shouldPauseTask = false
                )
            }
        }

        val sig = RecoveryEngine.signatureOf(action).key
        val priorIdentical = identicalActionCounts[sig] ?: 0
        if (config.maxRepeatedIdenticalActions > 0 && priorIdentical >= config.maxRepeatedIdenticalActions) {
            val msg = "Repeated identical action budget reached for `$sig` ($priorIdentical/${config.maxRepeatedIdenticalActions}). Choose a genuinely different strategy."
            recordViolation(msg)
            return BudgetCheckResult(
                allowed = false,
                violatedLimit = BudgetLimitType.REPEATED_IDENTICAL_ACTION,
                message = msg,
                shouldPauseTask = false
            )
        }

        if (action.operation == BrowserOperation.WAIT_FOR_IDLE &&
            config.maxUnproductiveWaits > 0 &&
            unproductiveWaits >= config.maxUnproductiveWaits
        ) {
            val msg = "Unproductive waiting budget reached ($unproductiveWaits/${config.maxUnproductiveWaits}). Stop calling `wait_for_idle` and extract content, navigate, or switch strategy."
            recordViolation(msg)
            return BudgetCheckResult(
                allowed = false,
                violatedLimit = BudgetLimitType.UNPRODUCTIVE_WAITING,
                message = msg,
                shouldPauseTask = false
            )
        }

        if (isExtractionOp(action.operation) &&
            config.maxRepeatedExtractions > 0 &&
            repeatedExtractions >= config.maxRepeatedExtractions
        ) {
            val msg = "Repeated extraction budget reached ($repeatedExtractions/${config.maxRepeatedExtractions}) on the same query/page. Use `find_in_document` with a specific missing field or switch to another source tab."
            recordViolation(msg)
            return BudgetCheckResult(
                allowed = false,
                violatedLimit = BudgetLimitType.REPEATED_EXTRACTION,
                message = msg,
                shouldPauseTask = false
            )
        }

        if (isNavigationOp(action.operation) &&
            config.maxConsecutiveFailedNavigations > 0 &&
            consecutiveFailedNavs >= config.maxConsecutiveFailedNavigations
        ) {
            val msg = "Consecutive failed navigation budget reached ($consecutiveFailedNavs/${config.maxConsecutiveFailedNavigations}). Switch source or report a navigation blocker."
            recordViolation(msg)
            return BudgetCheckResult(
                allowed = false,
                violatedLimit = BudgetLimitType.CONSECUTIVE_FAILED_NAVIGATIONS,
                message = msg,
                shouldPauseTask = true
            )
        }

        return BudgetCheckResult(allowed = true)
    }

    /**
     * Records completed action outcome into budget counters.
     */
    fun recordAfterAction(
        action: AgentAction,
        verification: VerificationResult,
        currentUrl: String,
        waitWasProductive: Boolean = true
    ) {
        if (action !is AgentAction.Browser) return

        totalBrowserOps++
        val sig = RecoveryEngine.signatureOf(action).key
        identicalActionCounts[sig] = (identicalActionCounts[sig] ?: 0) + 1
        while (identicalActionCounts.size > 80) {
            val firstKey = identicalActionCounts.keys.firstOrNull() ?: break
            identicalActionCounts.remove(firstKey)
        }

        when {
            isNavigationOp(action.operation) -> {
                if (verification.passed) {
                    consecutiveFailedNavs = 0
                } else {
                    consecutiveFailedNavs++
                }
                if (verification.passed) {
                    unproductiveWaits = 0
                    lastExtractionKey = ""
                    repeatedExtractions = 0
                }
            }
            action.operation == BrowserOperation.WAIT_FOR_IDLE -> {
                if (waitWasProductive && verification.stateChanged) {
                    unproductiveWaits = 0
                } else {
                    unproductiveWaits++
                }
            }
            isExtractionOp(action.operation) -> {
                val queryPart = listOf(
                    action.arguments["query"],
                    action.arguments["heading"],
                    action.arguments["selector"],
                    action.arguments["offset"]
                ).joinToString("|")
                val key = "$currentUrl|${action.operation.name}|$queryPart"
                if (key == lastExtractionKey) {
                    repeatedExtractions++
                } else {
                    lastExtractionKey = key
                    repeatedExtractions = 1
                }
            }
            else -> {
                if (verification.passed && verification.stateChanged) {
                    unproductiveWaits = 0
                }
            }
        }
    }

    fun formatSummary(): String = buildString {
        val totalPart = if (config.maxTotalBrowserOperations > 0) {
            val remaining = (config.maxTotalBrowserOperations - totalBrowserOps).coerceAtLeast(0)
            "$totalBrowserOps/${config.maxTotalBrowserOperations} (left=$remaining, reserve=${config.reservedVerificationOperations})"
        } else {
            "$totalBrowserOps/unlimited"
        }
        append("ops=$totalPart")
        append(" | failedNav=$consecutiveFailedNavs/${config.maxConsecutiveFailedNavigations}")
        append(" | unproductiveWaits=$unproductiveWaits/${config.maxUnproductiveWaits}")
        append(" | repeatedExtractions=$repeatedExtractions/${config.maxRepeatedExtractions}")
        if (activeViolations.isNotEmpty()) {
            append(" | ALERTS=${activeViolations.size}")
        }
    }

    private fun recordViolation(message: String) {
        if (message !in activeViolations) {
            activeViolations.add(message)
            while (activeViolations.size > 6) activeViolations.removeAt(0)
        }
    }

    private fun isNavigationOp(op: BrowserOperation): Boolean = op in setOf(
        BrowserOperation.NAVIGATE,
        BrowserOperation.GO_BACK,
        BrowserOperation.GO_FORWARD,
        BrowserOperation.RELOAD,
        BrowserOperation.NEW_TAB
    )

    private fun isExtractionOp(op: BrowserOperation): Boolean = op in setOf(
        BrowserOperation.EXTRACT_CONTENT,
        BrowserOperation.EXTRACT_SECTION,
        BrowserOperation.EXTRACT_PAGE_CONTENT,
        BrowserOperation.EXTRACT_ELEMENT,
        BrowserOperation.FIND_IN_DOCUMENT,
        BrowserOperation.FIND_HEADING
    )

    private fun isExploratoryReadOp(op: BrowserOperation): Boolean = op in setOf(
        BrowserOperation.OCR_SCREEN,
        BrowserOperation.READ_PAGE,
        BrowserOperation.CAPTURE_SCREENSHOT,
        BrowserOperation.FIND_HEADING,
        BrowserOperation.LIST_TABS
    )
}

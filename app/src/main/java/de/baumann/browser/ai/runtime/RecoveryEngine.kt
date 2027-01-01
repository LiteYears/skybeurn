package de.baumann.browser.ai.runtime

import de.baumann.browser.ai.ActionResult
import de.baumann.browser.ai.AgentAction
import de.baumann.browser.ai.BrowserOperation
import de.baumann.browser.ai.browser.BrowserStateSynchronizer
import de.baumann.browser.ai.browser.OverlayController
import de.baumann.browser.ai.model.DomSnapshot
import de.baumann.browser.ai.model.EscalationStrategy
import de.baumann.browser.ai.model.FailedCoordCluster
import de.baumann.browser.ai.model.FailureCause
import de.baumann.browser.ai.model.RecoveryState
import de.baumann.browser.ai.model.StructuredTaskState
import de.baumann.browser.ai.model.VerificationResult
import de.baumann.browser.ai.model.VerifiedActionRecord

/**
 * Intelligent recovery state machine, action deduplicator, loop detector,
 * strategy-escalation tracker, and execution-progress stall monitor.
 */
class RecoveryEngine(
    private val overlayController: OverlayController = OverlayController(),
    private val maxRepeatedFailuresPerState: Int = 2,
    private val maxConsecutiveNoToolResponses: Int = 4
) {
    data class ActionSignature(
        val actionName: String,
        val canonicalArgs: String
    ) {
        val key: String get() = "$actionName($canonicalArgs)"
    }

    data class RecoveryDecision(
        val nextState: RecoveryState,
        val failureCause: FailureCause,
        val recommendedStrategy: EscalationStrategy? = null,
        val shouldRefreshState: Boolean = false,
        val shouldRetrySameAction: Boolean = false,
        val shouldDeduplicate: Boolean = false,
        val shouldPauseAsBlocked: Boolean = false,
        val autoRecoveryAction: AgentAction.Browser? = null,
        val guidance: String = "",
        val traceLines: List<String> = emptyList()
    )

    data class StallRecoveryDecision(
        val stalled: Boolean,
        val shouldPauseAsBlocked: Boolean = false,
        val forceToolChoice: Boolean = false,
        val autoAction: AgentAction.Browser? = null,
        val guidance: String = "",
        val traceLine: String = "",
        val blockerMessage: String = ""
    )

    var state: RecoveryState = RecoveryState.NORMAL
        private set

    /**
     * When true, recovery decisions must NEVER suggest navigating away, opening
     * new tabs, or jumping to fragment URLs. Preserves original task constraints.
     */
    var navigationProhibited: Boolean = false

    private var lastStateKey: String = ""
    private val failedActionsOnState = mutableSetOf<String>()
    private val executedNoChangeActionsOnState = mutableMapOf<String, String>()
    private val testedStrategiesByOverlay = mutableMapOf<String, MutableSet<EscalationStrategy>>()
    private val testedStrategiesOnPage = mutableSetOf<EscalationStrategy>()
    private val completedSummaries = mutableListOf<String>()
    private val failedSummaries = mutableListOf<String>()
    private val traceHistory = mutableListOf<String>()
    private val verifiedRecords = mutableListOf<VerifiedActionRecord>()

    private var consecutiveNoToolCount = 0
    private var lastNoToolThought = ""
    private var consecutiveApiErrorCount = 0
    private var consecutiveMalformedToolCount = 0
    private var lastExtractFingerprint = ""
    private var repeatedExtractCount = 0
    private val seenExtractionHashesByHost = mutableMapOf<String, MutableSet<Int>>()
    private var consecutiveEscapeCount = 0
    private var consecutiveClickAtCount = 0
    private var consecutiveScrollFailCount = 0
    private val failedScrollTargetsOnState = mutableSetOf<String>()
    private val failedCoordClusters = mutableListOf<FailedCoordCluster>()

    fun reset() {
        state = RecoveryState.NORMAL
        navigationProhibited = false
        lastStateKey = ""
        failedActionsOnState.clear()
        executedNoChangeActionsOnState.clear()
        failedScrollTargetsOnState.clear()
        failedCoordClusters.clear()
        testedStrategiesByOverlay.clear()
        testedStrategiesOnPage.clear()
        completedSummaries.clear()
        failedSummaries.clear()
        traceHistory.clear()
        verifiedRecords.clear()
        consecutiveNoToolCount = 0
        lastNoToolThought = ""
        consecutiveApiErrorCount = 0
        consecutiveMalformedToolCount = 0
        lastExtractFingerprint = ""
        repeatedExtractCount = 0
        seenExtractionHashesByHost.clear()
        consecutiveEscapeCount = 0
        consecutiveClickAtCount = 0
        consecutiveScrollFailCount = 0
    }

    fun addTrace(line: String) {
        if (line.isBlank()) return
        traceHistory.add(line)
        while (traceHistory.size > 40) traceHistory.removeAt(0)
    }

    fun recentTraces(limit: Int = 12): List<String> = traceHistory.takeLast(limit)

    fun recentRecords(limit: Int = 10): List<VerifiedActionRecord> = verifiedRecords.takeLast(limit)

    /**
     * Updates state tracking when a fresh snapshot arrives. If the browser state
     * materially changed (URL, overlay removed, scroll shift), clears stale
     * per-state deduplication sets so strategies can be re-evaluated honestly.
     */
    fun onStateObserved(snapshot: DomSnapshot) {
        val nextKey = buildStateKey(snapshot)
        if (lastStateKey.isNotEmpty() && lastStateKey != nextKey) {
            failedActionsOnState.clear()
            executedNoChangeActionsOnState.clear()
            failedScrollTargetsOnState.clear()
            failedCoordClusters.clear()
            if (lastStateKey.substringBefore("|") != snapshot.url) {
                lastExtractFingerprint = ""
                repeatedExtractCount = 0
            }
            // Remove overlay strategy history for overlays that actually disappeared.
            val activeFingerprints = snapshot.overlayInfos.map { it.fingerprint }.toSet()
            val gone = testedStrategiesByOverlay.keys - activeFingerprints
            if (gone.isNotEmpty()) {
                gone.forEach { testedStrategiesByOverlay.remove(it) }
                addTrace("[VERIFY] Overlay removed.")
            }
            if (state == RecoveryState.ESCALATING_STRATEGY || state == RecoveryState.DIAGNOSING) {
                state = RecoveryState.NORMAL
            }
            consecutiveEscapeCount = 0
            consecutiveClickAtCount = 0
            consecutiveScrollFailCount = 0
            addTrace("[STATE] Browser snapshot refreshed (rev=${snapshot.revision}).")
        } else if (lastStateKey.isEmpty()) {
            addTrace("[STATE] Browser snapshot initialized (rev=${snapshot.revision}).")
        }
        lastStateKey = nextKey
    }

    data class DuplicateActionBlock(
        val signatureKey: String,
        val reason: String,
        val wasFailure: Boolean
    )

    /**
     * Blocks repeating ANY action when the page state fingerprint has not materially changed —
     * whether the prior attempt failed OR succeeded with zero state change.
     */
    fun checkDuplicateActionOnUnchangedState(
        action: AgentAction,
        snapshot: DomSnapshot
    ): DuplicateActionBlock? {
        val key = buildStateKey(snapshot)
        if (key != lastStateKey) return null
        val sig = signatureOf(action)
        if (sig.key in failedActionsOnState) {
            return DuplicateActionBlock(
                signatureKey = sig.key,
                reason = "`${sig.actionName}` already failed on this exact unchanged page state.",
                wasFailure = true
            )
        }
        val priorNoChange = executedNoChangeActionsOnState[sig.key]
        if (priorNoChange != null) {
            return DuplicateActionBlock(
                signatureKey = sig.key,
                reason = "`${sig.actionName}` already ran on this exact unchanged page state ($priorNoChange) with zero DOM/viewport change.",
                wasFailure = false
            )
        }
        val coords = extractClickAtCoords(action)
        if (coords != null && failedCoordClusters.any { it.contains(coords.first, coords.second) }) {
            return DuplicateActionBlock(
                signatureKey = sig.key,
                reason = "Coordinates @(${"%.2f".format(coords.first)},${"%.2f".format(coords.second)}) already failed on this unchanged page state.",
                wasFailure = true
            )
        }
        return null
    }

    /**
     * Returns true if [action] already failed on the exact current browser state
     * with no material state change since the failure.
     */
    fun isDuplicateFailedAction(action: AgentAction, snapshot: DomSnapshot): Boolean =
        checkDuplicateActionOnUnchangedState(action, snapshot) != null

    fun crossOriginFailureCount(): Int =
        failedCoordClusters.count { it.isCrossOriginIframe }

    fun failedClusters(): List<FailedCoordCluster> = failedCoordClusters.toList()

    fun testedStrategiesFor(snapshot: DomSnapshot): Set<EscalationStrategy> {
        val primary = overlayController.primaryBlockingOverlay(snapshot)
        return if (primary != null) {
            testedStrategiesByOverlay[primary.fingerprint].orEmpty().toSet()
        } else {
            testedStrategiesOnPage.toSet()
        }
    }

    fun recordStrategyAttempt(snapshot: DomSnapshot, strategy: EscalationStrategy) {
        val primary = overlayController.primaryBlockingOverlay(snapshot)
        if (primary != null) {
            testedStrategiesByOverlay.getOrPut(primary.fingerprint) { mutableSetOf() }.add(strategy)
        } else {
            testedStrategiesOnPage.add(strategy)
        }
    }

    /**
     * Records a completed observe -> act -> verify cycle and returns a deterministic
     * recovery decision when verification fails or no progress occurs.
     */
    fun evaluateAndRecord(
        action: AgentAction,
        objective: String,
        result: ActionResult,
        before: DomSnapshot,
        after: DomSnapshot,
        verification: VerificationResult
    ): RecoveryDecision {
        val sig = signatureOf(action)
        val targetDesc = describeTarget(action)
        val preSummary = "rev=${before.revision} url=${before.url} y=${before.scrollY}/${before.maxScrollY} ov=${before.overlayInfos.size}"
        val postSummary = "rev=${after.revision} url=${after.url} y=${after.scrollY}/${after.maxScrollY} ov=${after.overlayInfos.size}"
        val stateChanged = verification.stateChanged || BrowserStateSynchronizer.hasMateriallyChanged(before, after)

        verifiedRecords.add(
            VerifiedActionRecord(
                objective = objective.take(120),
                selectedTarget = targetDesc,
                preStateRevision = before.revision,
                preStateSummary = preSummary,
                executedAction = sig.key,
                postStateRevision = after.revision,
                postStateSummary = postSummary,
                verification = verification
            )
        )
        while (verifiedRecords.size > 30) verifiedRecords.removeAt(0)

        // Track repetitive patterns
        if (action is AgentAction.Browser) {
            when {
                action.operation == BrowserOperation.PRESS_KEY &&
                    action.arguments["key"].equals("Escape", ignoreCase = true) -> consecutiveEscapeCount++
                else -> consecutiveEscapeCount = 0
            }
            if (action.operation == BrowserOperation.CLICK_AT) {
                consecutiveClickAtCount++
            } else {
                consecutiveClickAtCount = 0
            }
            if (action.operation == BrowserOperation.SCROLL && !verification.passed) {
                consecutiveScrollFailCount++
            } else if (action.operation == BrowserOperation.SCROLL && verification.passed) {
                consecutiveScrollFailCount = 0
            }

            if (action.operation == BrowserOperation.DISMISS_OVERLAY) {
                val strat = mapStrategyArg(action.arguments["strategy"])
                recordStrategyAttempt(before, strat)
            }
            if (action.operation == BrowserOperation.SCROLL && !verification.passed) {
                val targetKey = (action.arguments["heading"] ?: action.arguments["targetText"])?.trim()?.lowercase().orEmpty()
                if (targetKey.isNotEmpty()) {
                    failedScrollTargetsOnState.add(targetKey)
                }
            }
            if (isExtractionOperation(action.operation) && result is ActionResult.Success && verification.passed) {
                val excerpt = result.data["excerpt"].orEmpty()
                val startOff = result.data["startOffset"].orEmpty()
                val endOff = result.data["endOffset"].orEmpty()
                val host = de.baumann.browser.ai.research.ResearchOrchestrator.extractHost(after.url)
                val normalizedHash = excerpt.replace(Regex("\\s+"), " ").trim().lowercase().take(500).hashCode()
                val fp = "${after.url}|${action.operation.name}|$startOff-$endOff|${excerpt.hashCode()}"
                val seenForHost = seenExtractionHashesByHost.getOrPut(host) { mutableSetOf() }
                val alreadySeenOnHost = excerpt.isNotBlank() && !seenForHost.add(normalizedHash)
                if (excerpt.isNotBlank() && (fp == lastExtractFingerprint || alreadySeenOnHost)) {
                    repeatedExtractCount++
                    failedActionsOnState.add(sig.key)
                    val dupTrace = "[VERIFY] ${action.operation.name} returned duplicate content on '$host' (${excerpt.length} chars, repeat #${repeatedExtractCount + 1})."
                    addTrace(dupTrace)
                    val dupGuidance = if (navigationProhibited) {
                        "STOP re-extracting '$host' — identical content already read (${excerpt.length} chars, repeat #${repeatedExtractCount + 1}). " +
                            "Reuse the cached result and proceed directly to the next objective without navigating."
                    } else {
                        "STOP re-extracting '$host' — identical content already read (${excerpt.length} chars, repeat #${repeatedExtractCount + 1}). " +
                            "Switch to an uninspected tab or open a NEW untouched domain from UNVISITED CANDIDATE URLs via `new_tab`."
                    }
                    return RecoveryDecision(
                        nextState = RecoveryState.ESCALATING_STRATEGY,
                        failureCause = FailureCause.NO_DOM_CHANGE,
                        recommendedStrategy = if (navigationProhibited) EscalationStrategy.DOM_OVERLAY_INSPECTION else EscalationStrategy.ALTERNATIVE_SOURCE,
                        shouldRefreshState = false,
                        shouldRetrySameAction = false,
                        shouldDeduplicate = true,
                        guidance = dupGuidance,
                        traceLines = listOf(dupTrace)
                    )
                } else {
                    lastExtractFingerprint = fp
                    repeatedExtractCount = 0
                }
            }
        }

        if (verification.passed) {
            state = RecoveryState.NORMAL
            consecutiveNoToolCount = 0
            completedSummaries.add("${sig.actionName}: ${verification.actual.take(90)}")
            while (completedSummaries.size > 15) completedSummaries.removeAt(0)
            if (verification.overlayRemoved) {
                addTrace("[VERIFY] Overlay removed.")
            } else if (verification.targetVisible) {
                addTrace("[VERIFY] Section content accessible.")
            } else {
                addTrace("[VERIFY] ${sig.actionName} verified (${verification.actual.take(80)}).")
            }
            if (stateChanged) {
                onStateObserved(after)
            } else if (action is AgentAction.Browser) {
                // Record even passing zero-change actions so they are never repeated on unchanged state.
                executedNoChangeActionsOnState[sig.key] = verification.actual.ifBlank { "no change" }.take(64)
            }
            return RecoveryDecision(
                nextState = RecoveryState.NORMAL,
                failureCause = FailureCause.NONE,
                shouldRefreshState = stateChanged,
                traceLines = emptyList()
            )
        }

        // Failure path: diagnose cause and avoid blind retry loops.
        state = RecoveryState.DIAGNOSING
        val cause = classifyFailureCause(action, result, before, after, verification, stateChanged)
        failedActionsOnState.add(sig.key)
        if (!stateChanged) {
            executedNoChangeActionsOnState[sig.key] = cause.name
        }
        failedSummaries.add("${sig.actionName}[${cause.name}]: ${verification.actual.take(80)}")
        while (failedSummaries.size > 15) failedSummaries.removeAt(0)

        // Track escalation strategy used by the failed action
        inferStrategyUsed(action, before)?.let { recordStrategyAttempt(before, it) }

        val traces = mutableListOf<String>()
        traces += "[VERIFY] ${sig.actionName} FAILED (${cause.name}): ${verification.actual.take(90)}"

        // Record spatial failure clusters so near-identical failed tap coordinates are blocked.
        val failedCoords = extractClickAtCoords(action)
        if (failedCoords != null && cause in setOf(
                FailureCause.CROSS_ORIGIN_IFRAME,
                FailureCause.TARGET_IS_CONTAINER,
                FailureCause.WRONG_TARGET_OR_COORDS,
                FailureCause.NO_DOM_CHANGE
            )
        ) {
            val data = if (result is ActionResult.Success) result.data else emptyMap()
            val hitTag = data["tag"].orEmpty()
            val isCrossOrigin = cause == FailureCause.CROSS_ORIGIN_IFRAME ||
                (data["isIframeContainer"] == "true" && data["iframeAccessible"] == "false")
            val frameAtTap = after.calibration.resolveDeepestIframeAt(failedCoords.first, failedCoords.second, after.iframes)
                ?: before.calibration.resolveDeepestIframeAt(failedCoords.first, failedCoords.second, before.iframes)
            recordFailedCoord(
                x = failedCoords.first,
                y = failedCoords.second,
                reason = verification.actual.take(90),
                hitTag = hitTag.ifBlank { if (isCrossOrigin) "iframe" else "" },
                iframeId = frameAtTap?.id,
                isCrossOrigin = isCrossOrigin || (frameAtTap != null && !frameAtTap.accessible)
            )
            traces += "[RECOVERY] Invalidated failed coord cluster @(${"%.2f".format(failedCoords.first)},${"%.2f".format(failedCoords.second)}) r=${"%.2f".format(FailedCoordCluster.DEFAULT_RADIUS)} (${if (isCrossOrigin) "cross-origin iframe" else cause.name})."
        }

        // Never retry an identical failed click/Escape/iframe tap when state didn't change
        val shouldRetrySame = verification.retryable &&
            stateChanged &&
            cause !in setOf(
                FailureCause.OVERLAY_BLOCKING,
                FailureCause.OVERLAY_NOT_DISMISSED,
                FailureCause.VALIDATION_ERROR,
                FailureCause.POLICY_REJECTED,
                FailureCause.NO_DOM_CHANGE,
                FailureCause.CROSS_ORIGIN_IFRAME,
                FailureCause.TARGET_IS_CONTAINER,
                FailureCause.WRONG_TARGET_OR_COORDS
            )

        // Escalate strategy decisively
        state = RecoveryState.ESCALATING_STRATEGY
        val primaryOverlay = overlayController.primaryBlockingOverlay(after)

        if (primaryOverlay != null && cause in setOf(
                FailureCause.OVERLAY_BLOCKING,
                FailureCause.OVERLAY_NOT_DISMISSED,
                FailureCause.NO_DOM_CHANGE,
                FailureCause.WRONG_TARGET_OR_COORDS
            )
        ) {
            val tested = testedStrategiesFor(after)
            val plan = overlayController.planResolution(
                snapshot = after,
                testedStrategies = tested,
                targetOverlayId = primaryOverlay.id,
                requestedGoal = objective
            )
            traces += plan.traceLines
            val guidance = buildString {
                append("Overlay blocker (${primaryOverlay.kind}, ${cause.name}). ")
                append("Escalating to strategy #${plan.strategy.rank} (${plan.strategy.label}): ${plan.explanation}")
                if (tested.isNotEmpty()) {
                    append(" Do NOT retry already-tested strategies: ${tested.joinToString { it.name }}.")
                }
            }
            val blocked = plan.strategy == EscalationStrategy.ALTERNATIVE_SOURCE && plan.action == null
            if (blocked) state = RecoveryState.BLOCKED
            return RecoveryDecision(
                nextState = state,
                failureCause = cause,
                recommendedStrategy = plan.strategy,
                shouldRefreshState = true,
                shouldRetrySameAction = false,
                shouldDeduplicate = true,
                shouldPauseAsBlocked = blocked,
                autoRecoveryAction = plan.action,
                guidance = guidance,
                traceLines = traces
            )
        }

        // Short-circuit EMPTY_PAGE extraction loops when a cross-origin iframe owns the page.
        if (action is AgentAction.Browser &&
            action.operation == BrowserOperation.EXTRACT_PAGE_CONTENT &&
            (before.hasInaccessibleIframe || after.hasInaccessibleIframe) &&
            result is ActionResult.Failed &&
            (result.reason.contains("EMPTY_PAGE", ignoreCase = true) || result.reason.contains("cross-origin", ignoreCase = true))
        ) {
            recordStrategyAttempt(after, EscalationStrategy.DIRECT_DOM_EXTRACTION)
            val frameLabel = after.dominantInaccessibleIframe?.label ?: "cross-origin iframe"
            return RecoveryDecision(
                nextState = RecoveryState.ESCALATING_STRATEGY,
                failureCause = FailureCause.CROSS_ORIGIN_IFRAME,
                recommendedStrategy = if (after.accessibilityTargets.isNotEmpty()) EscalationStrategy.ACCESSIBLE_ROLE_LOOKUP else EscalationStrategy.VISUAL_TARGETING,
                shouldRefreshState = false,
                shouldRetrySameAction = false,
                shouldDeduplicate = true,
                guidance = "`extract_page_content` cannot read inside isolated $frameLabel (EMPTY_PAGE). Do NOT call `extract_page_content` again on this page — use existing OCR/Accessibility signals or pause via `ask_user` if direct interaction is blocked.",
                traceLines = traces
            )
        }

        // Handle cross-origin iframe and container hits decisively before generic coordinate fallback.
        if (cause == FailureCause.CROSS_ORIGIN_IFRAME) {
            val crossOriginClusters = failedCoordClusters.count { it.isCrossOriginIframe }
            val hasA11y = after.accessibilityTargets.isNotEmpty()
            val shouldPause = crossOriginClusters >= 3 && !hasA11y && !stateChanged
            val frameInfo = failedCoords?.let {
                after.calibration.resolveDeepestIframeAt(it.first, it.second, after.iframes)
            } ?: after.dominantInaccessibleIframe
            val frameLabel = frameInfo?.let { "${it.label} (${it.origin.ifBlank { "cross-origin" }})" } ?: "cross-origin iframe"
            val guidance = when {
                shouldPause ->
                    "BLOCKED by isolated $frameLabel: $crossOriginClusters distinct tap regions failed with zero DOM, OCR, or visual state change. Stop retrying coordinates and pause via `ask_user`."
                hasA11y ->
                    "Touch landed inside isolated $frameLabel without verified state change. Do NOT retry failed coordinates — switch to an `[A11Y]` accessibility control or keyboard navigation (`press_key` Tab/Enter/Space)."
                else ->
                    "Touch landed inside isolated $frameLabel without verified state change. Do NOT retry nearby coordinates or call `extract_page_content` (DOM is isolated). Try keyboard navigation (`press_key` Tab/Enter/Space), scroll to reveal a reachable control, or pause via `ask_user`."
            }
            if (shouldPause) state = RecoveryState.BLOCKED
            return RecoveryDecision(
                nextState = state,
                failureCause = cause,
                recommendedStrategy = if (hasA11y) EscalationStrategy.ACCESSIBLE_ROLE_LOOKUP else EscalationStrategy.KEYBOARD_OR_OUTSIDE_CLICK,
                shouldRefreshState = true,
                shouldRetrySameAction = false,
                shouldDeduplicate = true,
                shouldPauseAsBlocked = shouldPause,
                guidance = guidance,
                traceLines = traces
            )
        }

        if (cause == FailureCause.TARGET_IS_CONTAINER) {
            return RecoveryDecision(
                nextState = RecoveryState.ESCALATING_STRATEGY,
                failureCause = cause,
                recommendedStrategy = EscalationStrategy.ACCESSIBLE_ROLE_LOOKUP,
                shouldRefreshState = true,
                shouldRetrySameAction = false,
                shouldDeduplicate = true,
                guidance = "Tap hit an `<iframe>` container instead of an interactive control inside it. Do NOT repeat those coordinates — pick a concrete DOM/same-origin/`[A11Y]` control or call `ocr_screen` to locate the specific control label.",
                traceLines = traces
            )
        }

        // Handle repeated Escape or coordinate-guessing loops without overlay info
        if (consecutiveEscapeCount >= 2 || consecutiveClickAtCount >= 2) {
            val blockedByIframe = after.hasInaccessibleIframe || before.hasInaccessibleIframe
            val guidance = when {
                consecutiveEscapeCount >= 2 ->
                    "Repeated Escape did not change the page (${consecutiveEscapeCount}x). STOP pressing Escape — switch to `dismiss_overlay`, `extract_content`, or navigate to an alternative source."
                blockedByIframe ->
                    "Repeated coordinate clicks (`click_at`) failed (${consecutiveClickAtCount}x) on a page containing an isolated cross-origin iframe. Do NOT repeat failed coordinates or call `extract_page_content` — switch to `[A11Y]` controls, keyboard Tab/Enter, or ask the user via `ask_user`."
                else ->
                    "Repeated coordinate clicks (`click_at`) failed (${consecutiveClickAtCount}x). STOP guessing coordinates — inspect the overlay container with `dismiss_overlay`, use `ocr_screen`, or use `extract_content`."
            }
            val autoAction = if (!blockedByIframe && consecutiveClickAtCount >= 2) {
                AgentAction.Browser(BrowserOperation.EXTRACT_PAGE_CONTENT, emptyMap())
            } else {
                null
            }
            return RecoveryDecision(
                nextState = RecoveryState.ESCALATING_STRATEGY,
                failureCause = cause,
                recommendedStrategy = if (blockedByIframe) EscalationStrategy.KEYBOARD_OR_OUTSIDE_CLICK else EscalationStrategy.DIRECT_DOM_EXTRACTION,
                shouldRefreshState = true,
                shouldDeduplicate = true,
                autoRecoveryAction = autoAction,
                guidance = guidance,
                traceLines = traces
            )
        }

        // Handle scroll outcomes cleanly using granular ScrollVerificationStatus BEFORE generic ELEMENT_NOT_FOUND fallback.
        if (action is AgentAction.Browser && action.operation == BrowserOperation.SCROLL) {
            val scrollStatus = when (result) {
                is ActionResult.Success -> result.data["scrollStatus"].orEmpty()
                else -> ""
            }
            val headingOrTarget = action.arguments["heading"] ?: action.arguments["targetText"]

            if (scrollStatus == de.baumann.browser.ai.model.ScrollVerificationStatus.TARGET_NOT_FOUND.name && !headingOrTarget.isNullOrBlank()) {
                val findAction = AgentAction.Browser(
                    BrowserOperation.FIND_IN_DOCUMENT,
                    mapOf("query" to headingOrTarget.take(120))
                )
                return RecoveryDecision(
                    nextState = RecoveryState.ESCALATING_STRATEGY,
                    failureCause = FailureCause.ELEMENT_NOT_FOUND,
                    recommendedStrategy = EscalationStrategy.DIRECT_DOM_EXTRACTION,
                    shouldRefreshState = false,
                    shouldRetrySameAction = false,
                    shouldDeduplicate = true,
                    autoRecoveryAction = findAction,
                    guidance = "Target '$headingOrTarget' was not found in DOM (not an overlay issue). Pivoting to `find_in_document` keyword search.",
                    traceLines = traces
                )
            }

            if (scrollStatus == de.baumann.browser.ai.model.ScrollVerificationStatus.TARGET_OUTSIDE_VIEWPORT.name) {
                return RecoveryDecision(
                    nextState = RecoveryState.ESCALATING_STRATEGY,
                    failureCause = FailureCause.SCROLL_STUCK,
                    recommendedStrategy = EscalationStrategy.DOM_OVERLAY_INSPECTION,
                    shouldRefreshState = true,
                    shouldRetrySameAction = false,
                    shouldDeduplicate = true,
                    guidance = "Target exists in DOM but remains outside viewport. Do NOT repeat the same scroll strategy — switch immediately to `strategy='container'` or `strategy='incremental'` (or verify via cached DOM geometry).",
                    traceLines = traces
                )
            }

            if (scrollStatus == de.baumann.browser.ai.model.ScrollVerificationStatus.TARGET_OCCLUDED.name ||
                cause == FailureCause.OVERLAY_BLOCKING
            ) {
                if (!headingOrTarget.isNullOrBlank()) {
                    val extractAction = AgentAction.Browser(
                        BrowserOperation.EXTRACT_CONTENT,
                        mapOf("query" to headingOrTarget.take(120), "scope" to "section")
                    )
                    val alreadyTriedExtract = signatureOf(extractAction).key in failedActionsOnState
                    if (!alreadyTriedExtract) {
                        return RecoveryDecision(
                            nextState = RecoveryState.ESCALATING_STRATEGY,
                            failureCause = cause,
                            recommendedStrategy = EscalationStrategy.DIRECT_DOM_EXTRACTION,
                            shouldRefreshState = true,
                            shouldRetrySameAction = false,
                            shouldDeduplicate = true,
                            autoRecoveryAction = extractAction,
                            guidance = "Target '$headingOrTarget' is actually occluded by an overlay. Switching directly to routed DOM extraction instead of repeating scroll.",
                            traceLines = traces
                        )
                    }
                }
            }
        }

        // Handle stale element -> force refresh
        if (cause == FailureCause.STALE_ELEMENT || cause == FailureCause.ELEMENT_NOT_FOUND) {
            state = RecoveryState.REFRESHING_STATE
            return RecoveryDecision(
                nextState = state,
                failureCause = cause,
                recommendedStrategy = EscalationStrategy.DOM_OVERLAY_INSPECTION,
                shouldRefreshState = true,
                shouldRetrySameAction = false,
                shouldDeduplicate = true,
                guidance = "Element was stale or missing after layout shift. Fresh DOM snapshot captured; target by updated elementId, text, or heading.",
                traceLines = traces
            )
        }

        // Handle GO_BACK blocked because of scroll state -> direct to restore_scroll
        if (action is AgentAction.Browser && action.operation == BrowserOperation.GO_BACK &&
            result is ActionResult.Failed &&
            result.reason.contains("restore_scroll", ignoreCase = true)
        ) {
            return RecoveryDecision(
                nextState = RecoveryState.ESCALATING_STRATEGY,
                failureCause = FailureCause.POLICY_REJECTED,
                recommendedStrategy = EscalationStrategy.DOM_OVERLAY_INSPECTION,
                shouldRefreshState = false,
                shouldRetrySameAction = false,
                shouldDeduplicate = true,
                autoRecoveryAction = AgentAction.Browser(BrowserOperation.RESTORE_SCROLL, emptyMap()),
                guidance = "GO_BACK is not allowed to recover from scrolling. Restoring scroll position via `restore_scroll`.",
                traceLines = traces
            )
        }

        // Handle stuck scroll immediately on first zero-delta failure -> switch strategy right away
        if (cause == FailureCause.SCROLL_STUCK) {
            val navGuard = if (navigationProhibited) " Do NOT navigate to a URL fragment or another page." else ""
            val msg = if (consecutiveScrollFailCount >= 2) {
                "Scroll made no progress (${consecutiveScrollFailCount}x). Switch scroll strategy (`container`/`incremental`), inspect nested [SCROLL-ID] containers, or use `find_in_document` / `extract_element`.$navGuard"
            } else {
                "Scroll produced no viewport change (failed action). Do NOT repeat the same scroll — switch immediately to a different scroll strategy (`container` or `incremental`).$navGuard"
            }
            return RecoveryDecision(
                nextState = RecoveryState.ESCALATING_STRATEGY,
                failureCause = cause,
                recommendedStrategy = if (consecutiveScrollFailCount >= 2) EscalationStrategy.DIRECT_DOM_EXTRACTION else EscalationStrategy.DOM_OVERLAY_INSPECTION,
                shouldRefreshState = true,
                shouldRetrySameAction = false,
                shouldDeduplicate = true,
                guidance = msg,
                traceLines = traces
            )
        }

        val genericGuidance = when (cause) {
            FailureCause.VALIDATION_ERROR -> "Fix the validation error reported by the form before retrying."
            FailureCause.LOADING_OR_TRANSITION -> "Page may still be settling; wait briefly or refresh state."
            FailureCause.POLICY_REJECTED -> "Action rejected by local validator; adjust arguments."
            FailureCause.NO_DOM_CHANGE -> "Action produced no verified DOM change. Do NOT repeat it — switch strategy."
            else -> "Switch strategy rather than repeating ${sig.actionName} on unchanged state."
        }

        if (failedActionsOnState.size >= maxRepeatedFailuresPerState * 3 && !stateChanged) {
            state = RecoveryState.BLOCKED
            return RecoveryDecision(
                nextState = RecoveryState.BLOCKED,
                failureCause = cause,
                shouldRefreshState = true,
                shouldDeduplicate = true,
                shouldPauseAsBlocked = true,
                guidance = "Multiple distinct strategies failed with zero state change. Genuine blocker detected.",
                traceLines = traces
            )
        }

        return RecoveryDecision(
            nextState = state,
            failureCause = cause,
            shouldRefreshState = !stateChanged,
            shouldRetrySameAction = shouldRetrySame,
            shouldDeduplicate = !shouldRetrySame,
            guidance = genericGuidance,
            traceLines = traces
        )
    }

    /**
     * Execution-progress monitor for tool-free reasoning-only responses.
     * Detects consecutive reasoning-only responses and repeated thoughts,
     * triggering deterministic recovery (overlay dismissal / forced tool choice)
     * or pausing cleanly with a genuine blocker report.
     */
    fun onNoToolResponse(
        thought: String,
        snapshot: DomSnapshot,
        goal: String
    ): StallRecoveryDecision {
        consecutiveNoToolCount++
        val normalizedThought = thought.replace(Regex("\\s+"), " ").trim().lowercase().take(120)
        val repeatedThought = normalizedThought.isNotEmpty() && normalizedThought == lastNoToolThought
        lastNoToolThought = normalizedThought

        val line = "[TOOL_FREE_TURN] Tool-free planner response #$consecutiveNoToolCount${if (repeatedThought) " (repeated reasoning)" else ""}."
        addTrace(line)

        // First stall: if a blocking overlay is present, deterministically run OverlayController!
        if (consecutiveNoToolCount == 1) {
            val primary = overlayController.primaryBlockingOverlay(snapshot)
            if (primary != null) {
                val plan = overlayController.planResolution(
                    snapshot = snapshot,
                    testedStrategies = testedStrategiesFor(snapshot),
                    targetOverlayId = primary.id,
                    requestedGoal = goal
                )
                if (plan.action != null) {
                    recordStrategyAttempt(snapshot, plan.strategy)
                    plan.traceLines.forEach { addTrace(it) }
                    return StallRecoveryDecision(
                        stalled = true,
                        autoAction = plan.action,
                        guidance = "Execution stalled on blocking ${primary.kind}; auto-running ${plan.strategy.label}.",
                        traceLine = line
                    )
                }
            }
            return StallRecoveryDecision(
                stalled = true,
                forceToolChoice = true,
                guidance = "CRITICAL: You emitted reasoning without calling a tool. " +
                    "You MUST invoke a concrete browser tool now (e.g., `dismiss_overlay`, `scroll(heading=...)`, `extract_content`, `click_element`), " +
                    "or call `complete_task` if done, or `ask_user` if truly blocked.",
                traceLine = line
            )
        }

        // Second stall (or repeated identical reasoning): pause if exhausted, else one forced tool call
        if (consecutiveNoToolCount <= maxConsecutiveNoToolResponses && !repeatedThought) {
            return StallRecoveryDecision(
                stalled = true,
                forceToolChoice = true,
                guidance = "EXECUTION STALLED (#$consecutiveNoToolCount): Repeated reasoning without tool invocation. " +
                    "Invoke ONE tool immediately or report the blocker via `ask_user`.",
                traceLine = line
            )
        }

        state = RecoveryState.BLOCKED
        val primary = overlayController.primaryBlockingOverlay(snapshot)
        val blocker = if (primary != null) {
            "Execution stalled after repeated reasoning without tool calls while blocked by ${primary.kind} overlay (${primary.textPreview.take(60)})."
        } else {
            "Execution stalled: model emitted $consecutiveNoToolCount consecutive reasoning-only responses without invoking a tool."
        }
        return StallRecoveryDecision(
            stalled = true,
            shouldPauseAsBlocked = true,
            blockerMessage = blocker,
            traceLine = "[BLOCKED] $blocker"
        )
    }

    fun onApiError(statusCode: Int?, reason: String) {
        consecutiveApiErrorCount++
        val codePart = statusCode?.let { "HTTP $it " } ?: ""
        addTrace("[API_ERROR] ${codePart}planner failure #$consecutiveApiErrorCount: ${reason.take(80)}")
    }

    /**
     * Records a malformed/unsupported tool call without counting it as a tool-free reasoning turn.
     */
    fun onMalformedToolCall(detail: String) {
        consecutiveMalformedToolCount++
        addTrace("[MALFORMED_TOOL] #$consecutiveMalformedToolCount: ${detail.take(80)}")
    }

    /**
     * Called whenever a real browser operation (including deterministic recovery) executes,
     * ensuring StallGuard reflects actual task execution rather than isolated response fragments.
     */
    fun onBrowserOperationActive() {
        if (consecutiveNoToolCount > 0 || lastNoToolThought.isNotEmpty()) {
            addTrace("[BROWSER_OP_ACTIVE] Resetting StallGuard counter (was $consecutiveNoToolCount).")
        }
        consecutiveNoToolCount = 0
        lastNoToolThought = ""
    }

    fun getConsecutiveNoToolCount(): Int = consecutiveNoToolCount

    fun getConsecutiveMalformedToolCount(): Int = consecutiveMalformedToolCount

    fun isBlockedScrollTarget(action: AgentAction, snapshot: DomSnapshot): Boolean {
        if (action !is AgentAction.Browser || action.operation != BrowserOperation.SCROLL) return false
        val key = buildStateKey(snapshot)
        if (key != lastStateKey) return false
        val targetKey = (action.arguments["heading"] ?: action.arguments["targetText"])?.trim()?.lowercase().orEmpty()
        return targetKey.isNotEmpty() && targetKey in failedScrollTargetsOnState
    }

    fun onToolInvoked() {
        consecutiveNoToolCount = 0
        lastNoToolThought = ""
        consecutiveApiErrorCount = 0
        consecutiveMalformedToolCount = 0
    }

    private fun isExtractionOperation(op: BrowserOperation): Boolean = op in setOf(
        BrowserOperation.EXTRACT_CONTENT,
        BrowserOperation.EXTRACT_SECTION,
        BrowserOperation.EXTRACT_PAGE_CONTENT,
        BrowserOperation.EXTRACT_ELEMENT,
        BrowserOperation.FIND_IN_DOCUMENT,
        BrowserOperation.FIND_HEADING
    )

    /**
     * Builds the compact structured task state injected into the planner prompt so the
     * model stops reconsidering already-tested strategies.
     */
    fun buildStructuredTaskState(goal: String, snapshot: DomSnapshot): StructuredTaskState {
        val primary = overlayController.primaryBlockingOverlay(snapshot)
        val tested = testedStrategiesFor(snapshot)
        val hasOcrDismiss = snapshot.ocrRegions.any { OverlayController.DISMISS_REGEX.containsMatchIn(it.text.trim()) }
        val blockers = buildList {
            snapshot.overlayInfos.take(3).forEach { ov ->
                val ctl = ov.bestControl?.let { "best='${it.label}'(${it.matchKind})" } ?: "no-close-control"
                add("${ov.kind} [OV-${ov.id}] cov=${(ov.viewportCoverage * 100).toInt()}% $ctl")
            }
            if (snapshot.overlayInfos.isEmpty() && snapshot.overlays.isNotEmpty()) {
                snapshot.overlays.take(2).forEach { add(it.take(60)) }
            }
            snapshot.validationErrors.take(2).forEach { add("Validation: ${it.take(60)}") }
            snapshot.dominantInaccessibleIframe?.let { iframe ->
                add("Cross-origin iframe [${iframe.id}] '${iframe.label}' cov=${(iframe.viewportCoverage * 100).toInt()}% (DOM isolated)")
            }
            failedCoordClusters.takeLast(4).forEach { c ->
                val tag = if (c.isCrossOriginIframe) "cross-origin iframe" else c.hitTag.ifBlank { "no-change" }
                add("AVOID COORDS @(${"%.2f".format(c.normX)},${"%.2f".format(c.normY)}) r=${"%.2f".format(c.radius)} [$tag, x${c.attempts}]")
            }
        }
        val available = overlayController.availableStrategies(primary, tested, hasOcrDismiss)
        return StructuredTaskState(
            currentObjective = goal,
            completedActions = completedSummaries.toList(),
            failedActions = failedSummaries.toList(),
            testedStrategies = tested.map { "${it.rank}:${it.name}" },
            currentBlockers = blockers,
            availableRecoveryStrategies = available,
            lastVerifiedState = "rev=${snapshot.revision} url=${snapshot.url} scroll=${snapshot.scrollY}/${snapshot.maxScrollY} ov=${snapshot.overlayInfos.size}",
            traceLines = traceHistory.takeLast(8),
            recoveryState = state
        )
    }

    private fun classifyFailureCause(
        action: AgentAction,
        result: ActionResult,
        before: DomSnapshot,
        after: DomSnapshot,
        verification: VerificationResult,
        stateChanged: Boolean
    ): FailureCause {
        if (verification.failureCause != FailureCause.NONE) return verification.failureCause
        if (result is ActionResult.Rejected) return FailureCause.POLICY_REJECTED
        if (result is ActionResult.Failed) {
            val r = result.reason.lowercase()
            return when {
                r.contains("disappeared") || r.contains("stale") || r.contains("detached") -> FailureCause.STALE_ELEMENT
                r.contains("cross-origin iframe") -> FailureCause.CROSS_ORIGIN_IFRAME
                r.contains("iframe container") -> FailureCause.TARGET_IS_CONTAINER
                r.contains("not found") -> FailureCause.ELEMENT_NOT_FOUND
                r.contains("covered") || r.contains("overlay") || r.contains("intercept") -> FailureCause.OVERLAY_BLOCKING
                r.contains("scroll") -> FailureCause.SCROLL_STUCK
                else -> FailureCause.NO_DOM_CHANGE
            }
        }
        if (before.url != after.url && action is AgentAction.Browser && action.operation != BrowserOperation.NAVIGATE) {
            return FailureCause.NAVIGATION_CHANGED
        }
        if (after.readyState == "loading") return FailureCause.LOADING_OR_TRANSITION
        if (action is AgentAction.Browser) {
            if (action.operation == BrowserOperation.SCROLL && !verification.passed) return FailureCause.SCROLL_STUCK
            if (action.operation == BrowserOperation.FILL_FIELD && after.validationErrors.isNotEmpty()) return FailureCause.VALIDATION_ERROR
            if (action.operation == BrowserOperation.PRESS_KEY && action.arguments["key"].equals("Escape", ignoreCase = true) && after.blockingOverlays.isNotEmpty()) {
                return FailureCause.OVERLAY_NOT_DISMISSED
            }
            if ((action.operation == BrowserOperation.CLICK_ELEMENT || action.operation == BrowserOperation.CLICK_AT) && !stateChanged) {
                return if (after.blockingOverlays.isNotEmpty()) FailureCause.OVERLAY_BLOCKING else FailureCause.WRONG_TARGET_OR_COORDS
            }
        }
        return if (!stateChanged) FailureCause.NO_DOM_CHANGE else FailureCause.WRONG_TARGET_OR_COORDS
    }

    private fun recordFailedCoord(
        x: Float,
        y: Float,
        reason: String,
        hitTag: String,
        iframeId: String?,
        isCrossOrigin: Boolean
    ) {
        val idx = failedCoordClusters.indexOfFirst { it.contains(x, y) }
        if (idx >= 0) {
            val prev = failedCoordClusters[idx]
            failedCoordClusters[idx] = prev.copy(
                attempts = prev.attempts + 1,
                reason = reason.ifBlank { prev.reason },
                hitTag = hitTag.ifBlank { prev.hitTag },
                iframeId = iframeId ?: prev.iframeId,
                isCrossOriginIframe = prev.isCrossOriginIframe || isCrossOrigin,
                lastTimestamp = System.currentTimeMillis()
            )
        } else {
            failedCoordClusters.add(
                FailedCoordCluster(
                    normX = x.coerceIn(0f, 1f),
                    normY = y.coerceIn(0f, 1f),
                    radius = FailedCoordCluster.DEFAULT_RADIUS,
                    reason = reason,
                    hitTag = hitTag,
                    iframeId = iframeId,
                    isCrossOriginIframe = isCrossOrigin
                )
            )
            while (failedCoordClusters.size > 16) {
                failedCoordClusters.removeAt(0)
            }
        }
    }

    private fun extractClickAtCoords(action: AgentAction): Pair<Float, Float>? {
        if (action !is AgentAction.Browser || action.operation != BrowserOperation.CLICK_AT) return null
        val x = action.arguments["x"]?.toFloatOrNull() ?: return null
        val y = action.arguments["y"]?.toFloatOrNull() ?: return null
        return x.coerceIn(0f, 1f) to y.coerceIn(0f, 1f)
    }

    private fun inferStrategyUsed(action: AgentAction, before: DomSnapshot): EscalationStrategy? {
        if (action !is AgentAction.Browser) return null
        return when (action.operation) {
            BrowserOperation.DISMISS_OVERLAY -> mapStrategyArg(action.arguments["strategy"])
            BrowserOperation.PRESS_KEY ->
                if (action.arguments["key"].equals("Escape", ignoreCase = true)) EscalationStrategy.KEYBOARD_OR_OUTSIDE_CLICK else null
            BrowserOperation.CLICK_AT -> EscalationStrategy.VISUAL_TARGETING
            BrowserOperation.CLICK_ELEMENT ->
                if (before.blockingOverlays.isNotEmpty()) EscalationStrategy.ACCESSIBLE_ROLE_LOOKUP else null
            BrowserOperation.EXTRACT_CONTENT,
            BrowserOperation.EXTRACT_SECTION,
            BrowserOperation.EXTRACT_PAGE_CONTENT,
            BrowserOperation.EXTRACT_ELEMENT,
            BrowserOperation.FIND_IN_DOCUMENT,
            BrowserOperation.FIND_HEADING -> EscalationStrategy.DIRECT_DOM_EXTRACTION
            else -> null
        }
    }

    private fun mapStrategyArg(raw: String?): EscalationStrategy = when (raw?.lowercase()) {
        "semantic", "accessible" -> EscalationStrategy.ACCESSIBLE_ROLE_LOOKUP
        "dom" -> EscalationStrategy.DOM_OVERLAY_INSPECTION
        "svg" -> EscalationStrategy.UNLABELED_SVG_INSPECTION
        "visual", "ocr" -> EscalationStrategy.VISUAL_TARGETING
        "escape", "outside" -> EscalationStrategy.KEYBOARD_OR_OUTSIDE_CLICK
        else -> EscalationStrategy.ACCESSIBLE_ROLE_LOOKUP
    }

    private fun buildStateKey(snapshot: DomSnapshot): String {
        val baseUrl = PageActionCache.stripFragment(snapshot.url)
        val textHash = snapshot.visibleText.replace(Regex("\\s+"), " ").trim().take(600).hashCode()
        val flagsHash = snapshot.elements.take(60).joinToString(",") { "${it.id}:${it.stateFlags}" }.hashCode()
        return "$baseUrl|${snapshot.scrollX / 24}|${snapshot.scrollY / 24}|h=${snapshot.docHeight / 40}|ov=${snapshot.overlayFingerprint.hashCode()}|e=${snapshot.elements.size}|hd=${snapshot.headingNodes.size}|t=$textHash|f=$flagsHash"
    }

    private fun describeTarget(action: AgentAction): String = when (action) {
        is AgentAction.Browser -> {
            listOfNotNull(
                action.arguments["elementId"]?.let { "id=$it" },
                action.arguments["overlayId"]?.let { "overlay=$it" },
                action.arguments["containerId"]?.let { "container=$it" },
                action.arguments["heading"]?.let { "heading='$it'" },
                action.arguments["targetText"]?.let { "text='$it'" },
                action.arguments["label"]?.let { "label='$it'" },
                action.arguments["selector"]?.let { "sel='$it'" },
                action.arguments["url"]?.let { "url='$it'" },
                action.arguments["key"]?.let { "key='$it'" },
                if (action.operation == BrowserOperation.CLICK_AT) "(${action.arguments["x"]},${action.arguments["y"]})" else null
            ).joinToString(" ").ifBlank { action.operation.name.lowercase() }
        }
        is AgentAction.Device -> action.capability.name
    }

    companion object {
        fun signatureOf(action: AgentAction): ActionSignature = when (action) {
            is AgentAction.Browser -> {
                val sorted = action.arguments.entries
                    .sortedBy { it.key }
                    .joinToString(",") { "${it.key}=${it.value.trim().lowercase().take(48)}" }
                ActionSignature(action.operation.name, sorted)
            }
            is AgentAction.Device -> {
                val sorted = action.arguments.entries
                    .sortedBy { it.key }
                    .joinToString(",") { "${it.key}=${it.value.trim().lowercase().take(48)}" }
                ActionSignature(action.capability.name, sorted)
            }
        }
    }
}

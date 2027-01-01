package de.baumann.browser.ai.runtime

import de.baumann.browser.ai.AgentAction
import de.baumann.browser.ai.BrowserOperation
import de.baumann.browser.ai.model.DomSnapshot
import kotlin.math.abs

/**
 * Task-level action planner, constraint guard, and scroll-strategy escalator.
 *
 * Keeps a compact, evidence-backed view of verified targets, URL, scroll position,
 * completed milestones, outstanding objectives, exhausted scroll strategies, and
 * remaining operation budget so the agent finishes simple tasks cleanly in ~8-15 ops.
 */
class TaskActionPlanner {

    enum class ScrollStrategy(val argValue: String, val label: String) {
        PRECISE_ELEMENT("element", "Precise DOM scrollTo element"),
        ANCESTOR_CONTAINER("container", "Nearest scrollable container / scrollingElement"),
        CONTROLLED_INCREMENTAL("incremental", "Controlled incremental scroll toward target"),
        SCROLL_TO_TOP("top", "Multi-method scroll to top (y=0)")
    }

    data class TaskConstraints(
        val noNavigationAfterLoad: Boolean = false,
        val noFragmentNavigation: Boolean = false,
        val scrollOnly: Boolean = false,
        val noReload: Boolean = false,
        val noNewTab: Boolean = false
    ) {
        val hasAny: Boolean
            get() = noNavigationAfterLoad || noFragmentNavigation || scrollOnly || noReload || noNewTab

        fun summary(): String = buildList {
            if (noNavigationAfterLoad) add("NO_NAVIGATION")
            if (noFragmentNavigation) add("NO_FRAGMENT_URL")
            if (scrollOnly) add("SCROLL_ONLY")
            if (noReload) add("NO_RELOAD")
            if (noNewTab) add("NO_NEW_TAB")
        }.joinToString(", ")
    }

    data class ConstraintDecision(
        val allowed: Boolean,
        val reason: String = "",
        val suggestedAction: String = ""
    )

    data class TaskObjective(
        val id: String,
        val label: String,
        val kind: ObjectiveKind,
        val targetText: String = "",
        val completed: Boolean = false,
        val evidence: String = ""
    )

    enum class ObjectiveKind {
        OPEN_PAGE,
        LOCATE_TARGET,
        VERIFY_TARGET_VISIBLE,
        SCROLL_TO_TOP,
        VERIFY_H1_VISIBLE
    }

    data class CompactTaskState(
        val currentUrl: String,
        val scrollY: Int,
        val maxScrollY: Int,
        val scrollPercent: Int,
        val constraintsSummary: String,
        val verifiedTargets: List<String>,
        val completedSteps: List<String>,
        val outstandingObjectives: List<String>,
        val failedScrollStrategies: List<String>,
        val budgetSummary: String,
        val reserveWarning: String = ""
    ) {
        fun toPromptBlock(): String {
            val sb = StringBuilder()
            sb.appendLine("TASK PLAN STATE:")
            val urlLabel = currentUrl.ifBlank { "blank" }.take(80)
            val scrollState = when {
                maxScrollY <= 20 -> "y=$scrollY (single-screen)"
                scrollY <= 12 -> "y=$scrollY/$maxScrollY (AT_TOP)"
                scrollY >= maxScrollY - 12 -> "y=$scrollY/$maxScrollY (AT_BOTTOM)"
                else -> "y=$scrollY/$maxScrollY ($scrollPercent%)"
            }
            sb.appendLine("  Page: $urlLabel | Scroll: $scrollState")
            if (constraintsSummary.isNotBlank()) {
                sb.appendLine("  CONSTRAINTS (STRICT): $constraintsSummary")
            }
            if (budgetSummary.isNotBlank()) {
                sb.appendLine("  Budget: $budgetSummary")
            }
            if (reserveWarning.isNotBlank()) {
                sb.appendLine("  ! $reserveWarning")
            }
            if (verifiedTargets.isNotEmpty()) {
                sb.appendLine("  Verified Targets: ${verifiedTargets.joinToString(" | ")}")
            }
            if (completedSteps.isNotEmpty()) {
                sb.appendLine("  Completed: ${completedSteps.joinToString(" -> ")}")
            }
            if (outstandingObjectives.isNotEmpty()) {
                sb.appendLine("  NEXT OBJECTIVES: ${outstandingObjectives.joinToString(" -> ")}")
            }
            if (failedScrollStrategies.isNotEmpty()) {
                sb.appendLine("  Exhausted Scroll Strategies (skip): ${failedScrollStrategies.joinToString(", ")}")
            }
            return sb.toString().trim()
        }
    }

    var constraints: TaskConstraints = TaskConstraints()
        private set

    private var rawGoal: String = ""
    private var initialPageUrl: String = ""
    private var initialPageLoaded: Boolean = false
    private val objectives = mutableListOf<TaskObjective>()
    private val completedMilestones = linkedSetOf<String>()
    private val failedScrollStrategiesByTarget = mutableMapOf<String, MutableSet<ScrollStrategy>>()
    private var lastScrollTargetKey: String = ""

    fun startTask(goal: String) {
        rawGoal = goal.trim()
        constraints = parseConstraints(rawGoal)
        initialPageUrl = ""
        initialPageLoaded = false
        objectives.clear()
        completedMilestones.clear()
        failedScrollStrategiesByTarget.clear()
        lastScrollTargetKey = ""
        objectives.addAll(parseSequentialObjectives(rawGoal))
    }

    fun reset() {
        rawGoal = ""
        constraints = TaskConstraints()
        initialPageUrl = ""
        initialPageLoaded = false
        objectives.clear()
        completedMilestones.clear()
        failedScrollStrategiesByTarget.clear()
        lastScrollTargetKey = ""
    }

    /**
     * Records live DOM/geometry state and automatically advances completed milestones
     * whenever objective evidence (e.g., History visible, scrollY=0, H1 visible) holds.
     */
    fun onSnapshotObserved(snapshot: DomSnapshot, cache: PageActionCache) {
        val baseUrl = PageActionCache.stripFragment(snapshot.url)
        if (baseUrl.isNotBlank() && baseUrl != "about:blank") {
            if (!initialPageLoaded) {
                initialPageLoaded = true
                initialPageUrl = baseUrl
                completedMilestones.add("opened:${extractShortHost(baseUrl)}")
                markObjectiveDone(ObjectiveKind.OPEN_PAGE, "Loaded ${extractShortHost(baseUrl)}")
            }
        }

        // Advance objectives based strictly on actual DOM geometry (primary source of truth).
        for (idx in objectives.indices) {
            val obj = objectives[idx]
            if (obj.completed) continue
            when (obj.kind) {
                ObjectiveKind.OPEN_PAGE -> {
                    if (initialPageLoaded) {
                        objectives[idx] = obj.copy(completed = true, evidence = "URL=${extractShortHost(baseUrl)}")
                    }
                }
                ObjectiveKind.LOCATE_TARGET -> {
                    val found = cache.findTarget(obj.targetText)
                    if (found != null) {
                        objectives[idx] = obj.copy(completed = true, evidence = "${found.tag.uppercase()} docTop=${found.docTop.toInt()}")
                        completedMilestones.add("found:${obj.targetText}")
                    }
                }
                ObjectiveKind.VERIFY_TARGET_VISIBLE -> {
                    val found = cache.findTarget(obj.targetText)
                    if (found != null && found.inViewport && !found.occluded) {
                        objectives[idx] = obj.copy(completed = true, evidence = "DOM visible at y=${snapshot.scrollY} (vpTop=${found.top.toInt()})")
                        completedMilestones.add("visible:${obj.targetText}")
                    }
                }
                ObjectiveKind.SCROLL_TO_TOP -> {
                    val targetVisibleAlready = objectives
                        .filter { it.kind == ObjectiveKind.VERIFY_TARGET_VISIBLE }
                        .all { it.completed }
                    if (targetVisibleAlready && snapshot.scrollY <= 20 && initialPageLoaded) {
                        objectives[idx] = obj.copy(completed = true, evidence = "scrollY=${snapshot.scrollY}")
                        completedMilestones.add("at_top")
                    }
                }
                ObjectiveKind.VERIFY_H1_VISIBLE -> {
                    val h1 = cache.h1Target()
                    val reachedTop = objectives
                        .filter { it.kind == ObjectiveKind.SCROLL_TO_TOP }
                        .all { it.completed }
                    if (reachedTop && h1 != null && h1.inViewport && !h1.occluded) {
                        objectives[idx] = obj.copy(completed = true, evidence = "H1 '${h1.text.take(36)}' visible at y=${snapshot.scrollY}")
                        completedMilestones.add("visible:H1")
                    }
                }
            }
        }
    }

    /**
     * Enforces original task constraints (e.g., no navigation, no URL fragments, scroll-only)
     * during both normal planning and recovery.
     */
    fun checkConstraints(action: AgentAction, currentUrl: String): ConstraintDecision {
        if (action !is AgentAction.Browser) return ConstraintDecision(allowed = true)

        val currentBase = PageActionCache.stripFragment(currentUrl)
        val hasLoadedPage = initialPageLoaded || (currentBase.isNotBlank() && currentBase != "about:blank")

        if (action.operation == BrowserOperation.NAVIGATE || action.operation == BrowserOperation.NEW_TAB) {
            val rawUrl = action.arguments["url"].orEmpty().trim()
            val targetBase = PageActionCache.stripFragment(rawUrl)
            val isSamePageFragment = rawUrl.contains('#') &&
                currentBase.isNotBlank() &&
                targetBase.equals(currentBase, ignoreCase = true)

            if (isSamePageFragment) {
                val fragment = rawUrl.substringAfter('#').replace('_', ' ').trim()
                return ConstraintDecision(
                    allowed = false,
                    reason = "Fragment URL navigation (#$fragment) on the current page is forbidden when scrolling can reach the section.",
                    suggestedAction = "Use `scroll(direction='down', heading='$fragment')` instead of `navigate`."
                )
            }
            if (constraints.noNavigationAfterLoad && hasLoadedPage && action.operation == BrowserOperation.NAVIGATE) {
                return ConstraintDecision(
                    allowed = false,
                    reason = "Task prohibits navigation after loading the initial page ($currentBase).",
                    suggestedAction = "Stay on this page and use `scroll(...)` (or `scroll(direction='top')`) instead of `navigate`."
                )
            }
            if ((constraints.noNewTab || constraints.noNavigationAfterLoad) && hasLoadedPage && action.operation == BrowserOperation.NEW_TAB) {
                return ConstraintDecision(
                    allowed = false,
                    reason = "Task prohibits opening new tabs / additional navigation after loading the page.",
                    suggestedAction = "Stay on the current tab and use `scroll(...)`."
                )
            }
        }

        if (action.operation == BrowserOperation.RELOAD && constraints.noReload && hasLoadedPage) {
            return ConstraintDecision(
                allowed = false,
                reason = "Task prohibits reloading the page.",
                suggestedAction = "Inspect current DOM state or scroll instead of reloading."
            )
        }

        if ((action.operation == BrowserOperation.GO_BACK || action.operation == BrowserOperation.GO_FORWARD) &&
            constraints.noNavigationAfterLoad && hasLoadedPage
        ) {
            return ConstraintDecision(
                allowed = false,
                reason = "Task prohibits history navigation after loading the page.",
                suggestedAction = "Use `scroll(direction='top')` or `restore_scroll` instead."
            )
        }

        return ConstraintDecision(allowed = true)
    }

    /**
     * Checks if a requested target scroll is redundant because the target is already
     * verified visible and unoccluded in the viewport via DOM geometry.
     */
    fun checkRedundantScroll(
        action: AgentAction.Browser,
        snapshot: DomSnapshot,
        cache: PageActionCache
    ): ConstraintDecision {
        if (action.operation != BrowserOperation.SCROLL) return ConstraintDecision(allowed = true)
        val dir = action.arguments["direction"]?.lowercase().orEmpty()
        val target = (action.arguments["heading"] ?: action.arguments["targetText"])?.trim().orEmpty()

        if (target.isNotBlank()) {
            val cached = cache.findTarget(target)
            if (cached != null && cached.inViewport && !cached.occluded) {
                return ConstraintDecision(
                    allowed = false,
                    reason = "Target '${cached.text}' is ALREADY visible in viewport (vpTop=${cached.top.toInt()}, scrollY=${snapshot.scrollY}) — skipping redundant scroll.",
                    suggestedAction = nextActionGuidance(snapshot, cache)
                )
            }
        } else if (dir == "top" && snapshot.scrollY <= 12) {
            return ConstraintDecision(
                allowed = false,
                reason = "Already at top of page (scrollY=${snapshot.scrollY}) — skipping redundant scroll(direction='top').",
                suggestedAction = nextActionGuidance(snapshot, cache)
            )
        } else if (dir == "bottom" && snapshot.maxScrollY > 20 && snapshot.scrollY >= snapshot.maxScrollY - 12) {
            return ConstraintDecision(
                allowed = false,
                reason = "Already at bottom of page (scrollY=${snapshot.scrollY}/${snapshot.maxScrollY}) — skipping redundant scroll(direction='bottom').",
                suggestedAction = nextActionGuidance(snapshot, cache)
            )
        }
        return ConstraintDecision(allowed = true)
    }

    /**
     * Records a failed scroll strategy (zero scrollY delta or target remained outside viewport)
     * so recovery immediately switches to a genuinely different scroll strategy.
     */
    fun recordFailedScrollStrategy(targetKey: String, strategyArg: String?, direction: String) {
        val normKey = normalizeScrollTargetKey(targetKey, direction)
        val strat = resolveStrategy(strategyArg, direction)
        failedScrollStrategiesByTarget.getOrPut(normKey) { linkedSetOf() }.add(strat)
        lastScrollTargetKey = normKey
    }

    fun clearScrollStrategiesFor(targetKey: String, direction: String) {
        failedScrollStrategiesByTarget.remove(normalizeScrollTargetKey(targetKey, direction))
    }

    /**
     * Picks the next untried scroll strategy for a target or direction.
     * Returns null when all distinct strategies have been exhausted with zero progress.
     */
    fun nextScrollStrategy(targetKey: String, direction: String): ScrollStrategy? {
        val normKey = normalizeScrollTargetKey(targetKey, direction)
        val tried = failedScrollStrategiesByTarget[normKey].orEmpty()
        val ladder = if (direction.equals("top", ignoreCase = true) && targetKey.isBlank()) {
            listOf(ScrollStrategy.SCROLL_TO_TOP, ScrollStrategy.ANCESTOR_CONTAINER, ScrollStrategy.CONTROLLED_INCREMENTAL)
        } else if (targetKey.isNotBlank()) {
            listOf(ScrollStrategy.PRECISE_ELEMENT, ScrollStrategy.ANCESTOR_CONTAINER, ScrollStrategy.CONTROLLED_INCREMENTAL)
        } else {
            listOf(ScrollStrategy.ANCESTOR_CONTAINER, ScrollStrategy.CONTROLLED_INCREMENTAL)
        }
        return ladder.firstOrNull { it !in tried }
    }

    fun buildScrollRecoveryAction(
        failedAction: AgentAction.Browser,
        cache: PageActionCache,
        snapshot: DomSnapshot
    ): AgentAction.Browser? {
        val target = (failedAction.arguments["heading"] ?: failedAction.arguments["targetText"]).orEmpty().trim()
        val dir = failedAction.arguments["direction"]?.lowercase().orEmpty().ifBlank { "down" }
        val nextStrat = nextScrollStrategy(target, dir) ?: return null

        val cached = target.takeIf { it.isNotBlank() }?.let { cache.findTarget(it) }
        val computedDir = when {
            dir == "top" && target.isBlank() -> "top"
            cached != null && snapshot.viewportHeight > 0 ->
                if (cached.docTop < snapshot.scrollY) "up" else "down"
            else -> dir
        }

        val nextArgs = failedAction.arguments.toMutableMap()
        nextArgs["direction"] = computedDir
        nextArgs["strategy"] = nextStrat.argValue
        if (nextStrat == ScrollStrategy.CONTROLLED_INCREMENTAL) {
            nextArgs["amount"] = "medium"
            // If targeting a known element via incremental scroll, step toward it cleanly.
            if (cached != null) {
                val dist = abs(cached.docTop - snapshot.scrollY)
                nextArgs["amount"] = when {
                    dist < snapshot.viewportHeight * 0.6f -> "small"
                    dist > snapshot.viewportHeight * 1.5f -> "large"
                    else -> "medium"
                }
            }
        }
        return AgentAction.Browser(BrowserOperation.SCROLL, nextArgs)
    }

    fun allObjectivesCompleted(): Boolean =
        objectives.isNotEmpty() && objectives.all { it.completed }

    fun outstandingObjectiveLabels(): List<String> =
        objectives.filter { !it.completed }.map { obj ->
            if (obj.targetText.isNotBlank()) "${obj.label}(${obj.targetText})" else obj.label
        }

    fun nextActionGuidance(snapshot: DomSnapshot, cache: PageActionCache): String {
        val pending = objectives.firstOrNull { !it.completed }
            ?: return if (objectives.isNotEmpty()) {
                "All planned objectives are DOM-verified! Call `complete_task` now."
            } else {
                "Proceed to the next uncompleted objective."
            }
        return when (pending.kind) {
            ObjectiveKind.OPEN_PAGE -> "Open the requested URL."
            ObjectiveKind.LOCATE_TARGET -> {
                val cached = cache.findTarget(pending.targetText)
                if (cached != null) {
                    "Target '${cached.text}' already located at docTop=${cached.docTop.toInt()}."
                } else {
                    "Call `find_heading(heading='${pending.targetText}')` or `scroll(direction='down', heading='${pending.targetText}')`."
                }
            }
            ObjectiveKind.VERIFY_TARGET_VISIBLE -> {
                val cached = cache.findTarget(pending.targetText)
                if (cached != null && cached.inViewport) {
                    "Target '${cached.text}' is already verified visible via DOM!"
                } else {
                    val dir = if (cached != null && cached.docTop < snapshot.scrollY) "up" else "down"
                    "Call `scroll(direction='$dir', heading='${pending.targetText}')`."
                }
            }
            ObjectiveKind.SCROLL_TO_TOP -> "Call `scroll(direction='top')` (do NOT navigate)."
            ObjectiveKind.VERIFY_H1_VISIBLE -> {
                val h1 = cache.h1Target()
                if (h1 != null && h1.inViewport) {
                    "H1 '${h1.text}' is verified visible via DOM! Call `complete_task`."
                } else {
                    "Scroll to top (`scroll(direction='top')`) and verify H1 is visible."
                }
            }
        }
    }

    fun buildCompactState(
        snapshot: DomSnapshot,
        cache: PageActionCache,
        budgetUsed: Int,
        budgetLimit: Int,
        reservedVerificationOps: Int
    ): CompactTaskState {
        val targetsList = buildList {
            cache.h1Target()?.let { h1 ->
                val vis = if (h1.inViewport && !h1.occluded) "VISIBLE" else "OFFSCREEN"
                add("H1 '${h1.text.take(28)}' [$vis]")
            }
            cache.verifiedTargetsSummary(limit = 4)
                .filter { it.level != 1 }
                .forEach { t -> add(t.toCompactSummary().take(68)) }
        }
        val remaining = if (budgetLimit > 0) (budgetLimit - budgetUsed).coerceAtLeast(0) else Int.MAX_VALUE
        val budgetStr = if (budgetLimit > 0) {
            "$budgetUsed/$budgetLimit (remaining=$remaining, reservedVerify=$reservedVerificationOps)"
        } else {
            "$budgetUsed/unlimited"
        }
        val reserveWarn = if (budgetLimit > 0 && remaining <= reservedVerificationOps) {
            "BUDGET RESERVE ACTIVE ($remaining ops left): skip exploratory OCR/read_page; only finish essential move/verification and call `complete_task`."
        } else ""
        val failedStrats = failedScrollStrategiesByTarget.entries.map { (k, set) ->
            "$k:[${set.joinToString("/") { it.argValue }}]"
        }
        return CompactTaskState(
            currentUrl = snapshot.url,
            scrollY = snapshot.scrollY,
            maxScrollY = snapshot.maxScrollY,
            scrollPercent = snapshot.scrollPercent,
            constraintsSummary = constraints.summary(),
            verifiedTargets = targetsList,
            completedSteps = completedMilestones.toList(),
            outstandingObjectives = objectives.filter { !it.completed }.map { obj ->
                if (obj.targetText.isNotBlank()) "${obj.label}(${obj.targetText})" else obj.label
            },
            failedScrollStrategies = failedStrats,
            budgetSummary = budgetStr,
            reserveWarning = reserveWarn
        )
    }

    private fun markObjectiveDone(kind: ObjectiveKind, evidence: String) {
        val idx = objectives.indexOfFirst { it.kind == kind && !it.completed }
        if (idx >= 0) {
            objectives[idx] = objectives[idx].copy(completed = true, evidence = evidence)
        }
    }

    private fun normalizeScrollTargetKey(targetKey: String, direction: String): String {
        val clean = targetKey.trim().lowercase()
        return if (clean.isNotEmpty()) "target:$clean" else "dir:${direction.trim().lowercase()}"
    }

    private fun resolveStrategy(arg: String?, direction: String): ScrollStrategy = when (arg?.lowercase()) {
        "container" -> ScrollStrategy.ANCESTOR_CONTAINER
        "incremental" -> ScrollStrategy.CONTROLLED_INCREMENTAL
        "top" -> ScrollStrategy.SCROLL_TO_TOP
        "element" -> ScrollStrategy.PRECISE_ELEMENT
        else -> if (direction.equals("top", ignoreCase = true)) {
            ScrollStrategy.SCROLL_TO_TOP
        } else {
            ScrollStrategy.PRECISE_ELEMENT
        }
    }

    private fun extractShortHost(url: String): String =
        runCatching { java.net.URI(url).host?.removePrefix("www.").orEmpty() }
            .getOrDefault(url.take(24))
            .ifBlank { url.take(24) }

    companion object {
        private val NO_NAV_REGEX = Regex(
            """\b(do\s+not\s+navigate|don['’]t\s+navigate|without\s+navigat(?:ing|ion)|no\s+navigation|stay\s+on\s+(?:the\s+)?(?:same\s+|this\s+)?page|do\s+not\s+leave\s+the\s+page|don['’]t\s+leave\s+the\s+page)\b""",
            RegexOption.IGNORE_CASE
        )
        private val NO_FRAGMENT_REGEX = Regex(
            """\b(no\s+(?:url\s+)?fragment|without\s+(?:url\s+)?fragment|do\s+not\s+use\s+(?:url\s+)?#|don['’]t\s+use\s+(?:url\s+)?#|no\s+hash\s+navigation|without\s+hash\s+link)\b""",
            RegexOption.IGNORE_CASE
        )
        private val SCROLL_ONLY_REGEX = Regex(
            """\b(scroll(?:ing)?\s+only|only\s+(?:use\s+)?scroll|by\s+scrolling\s+only)\b""",
            RegexOption.IGNORE_CASE
        )
        private val NO_RELOAD_REGEX = Regex(
            """\b(do\s+not\s+reload|don['’]t\s+reload|no\s+reload|do\s+not\s+refresh|don['’]t\s+refresh)\b""",
            RegexOption.IGNORE_CASE
        )
        private val NO_NEW_TAB_REGEX = Regex(
            """\b(do\s+not\s+open\s+a?\s*new\s+tab|don['’]t\s+open\s+a?\s*new\s+tab|no\s+new\s+tab|same\s+tab\s+only)\b""",
            RegexOption.IGNORE_CASE
        )

        private val SCROLL_TO_TARGET_REGEX = Regex(
            """(?:find|scroll|jump|go)\s+(?:and\s+scroll\s+)?(?:to|down\s+to)\s+(?:the\s+)?["'“”]?([A-Za-z0-9][A-Za-z0-9 &\-]{1,40}?)["'“”]?(?:\s+(?:heading|section|part)|[.,;\n]|$)""",
            RegexOption.IGNORE_CASE
        )
        private val SCROLL_TOP_REGEX = Regex(
            """\b(scroll\s+(?:back\s+)?to\s+(?:the\s+)?top|return\s+to\s+(?:the\s+)?top|back\s+to\s+(?:the\s+)?top)\b""",
            RegexOption.IGNORE_CASE
        )
        private val VERIFY_H1_REGEX = Regex(
            """\b(verify|confirm|check)\s+(?:that\s+)?(?:the\s+)?(?:h1|main\s+heading|article\s+title|page\s+title)\b""",
            RegexOption.IGNORE_CASE
        )

        fun parseConstraints(goal: String): TaskConstraints {
            val noNav = NO_NAV_REGEX.containsMatchIn(goal) || SCROLL_ONLY_REGEX.containsMatchIn(goal)
            val noFrag = noNav || NO_FRAGMENT_REGEX.containsMatchIn(goal)
            return TaskConstraints(
                noNavigationAfterLoad = noNav,
                noFragmentNavigation = noFrag,
                scrollOnly = SCROLL_ONLY_REGEX.containsMatchIn(goal),
                noReload = NO_RELOAD_REGEX.containsMatchIn(goal),
                noNewTab = NO_NEW_TAB_REGEX.containsMatchIn(goal) || noNav
            )
        }

        fun parseSequentialObjectives(goal: String): List<TaskObjective> {
            val lower = goal.lowercase()
            val hasOpen = lower.contains("open ") || lower.contains("http://") || lower.contains("https://") || lower.contains("wikipedia")
            val wantsTop = SCROLL_TOP_REGEX.containsMatchIn(goal)
            val wantsH1 = VERIFY_H1_REGEX.containsMatchIn(goal)

            val targetMatch = SCROLL_TO_TARGET_REGEX.findAll(goal)
                .map { it.groupValues[1].trim() }
                .firstOrNull { cand ->
                    val lc = cand.lowercase()
                    lc != "top" && lc != "the top" && lc != "bottom" && lc != "the bottom" && lc != "article" && lc != "the article" && lc != "page" && lc != "the page"
                }

            if (targetMatch == null && !wantsTop && !wantsH1) return emptyList()

            return buildList {
                if (hasOpen) add(TaskObjective("open", "open_page", ObjectiveKind.OPEN_PAGE))
                if (targetMatch != null) {
                    add(TaskObjective("locate_$targetMatch", "locate", ObjectiveKind.LOCATE_TARGET, targetMatch))
                    add(TaskObjective("verify_$targetMatch", "verify_visible", ObjectiveKind.VERIFY_TARGET_VISIBLE, targetMatch))
                }
                if (wantsTop) {
                    add(TaskObjective("top", "scroll_to_top", ObjectiveKind.SCROLL_TO_TOP))
                }
                if (wantsH1) {
                    add(TaskObjective("h1", "verify_h1_visible", ObjectiveKind.VERIFY_H1_VISIBLE))
                }
            }
        }
    }
}

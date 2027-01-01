package de.baumann.browser.ai.runtime

import de.baumann.browser.ai.ActionResult
import de.baumann.browser.ai.AgentAction
import de.baumann.browser.ai.BrowserOperation
import de.baumann.browser.ai.browser.BrowserActionHelpers
import de.baumann.browser.ai.browser.JsonPageParser
import de.baumann.browser.ai.model.DomSnapshot
import de.baumann.browser.ai.model.VerificationResult
import java.net.URI
import java.net.URLDecoder

/**
 * Deterministic, site-agnostic task memory, URL normalizer, JSON/HTML once-per-page
 * fact harvester, code-level action banlist, completion gate, and step/strategy capper.
 *
 * Designed so loops are impossible in code — not merely discouraged in prompts:
 * - Banned actions, elements, URLs, tabs, and strategies are rejected before browser dispatch.
 * - URLs are normalized (lowercase host+path, no trailing slash, no fragment, no tracking
 *   or default query params, sorted query keys) before every comparison.
 * - Each canonical page is extracted ONCE on first load (title, text/JSON, links, numbers,
 *   and structured task-relevant fields) and is never revisited for already-saved facts.
 * - After every step, [evaluateCompletion] checks if all requested facts are collected and
 *   stops immediately with a structured report.
 */
class TaskMemoryGuard(
    private val defaultMaxSteps: Int = 24
) {

    data class VisitedPage(
        val canonicalUrl: String,
        val title: String,
        val contentFingerprint: Int,
        val visitCount: Int = 1,
        val extracted: Boolean = false
    )

    data class ActionRecord(
        val actionSummary: String,
        val madeProgress: Boolean,
        val detail: String
    )

    data class GuardDecision(
        val allowed: Boolean,
        val isHardStop: Boolean = false,
        val reason: String = "",
        val suggestedStrategy: String = ""
    )

    data class ProgressResult(
        val madeProgress: Boolean,
        val reason: String,
        val newlyBannedItem: String? = null,
        val newFactsAdded: Int = 0
    )

    data class CompletionDecision(
        val isComplete: Boolean,
        val missingFields: List<String> = emptyList(),
        val reportText: String = ""
    )

    data class StuckDecision(
        val shouldStop: Boolean,
        val reason: String = "",
        val reportText: String = ""
    )

    data class FactSaveResult(
        val addedCount: Int,
        val totalFacts: Int,
        val extractedFieldsNow: Set<String> = emptySet()
    )

    private var goal: String = ""
    private var maxStepsCap: Int = defaultMaxSteps
    private var goalKeywords: Set<String> = emptySet()
    private val targetSiteHints = linkedSetOf<String>()
    private var staleStartUrl: String = ""
    private var requiresNavigation: Boolean = false
    private var requiresDetailPage: Boolean = false
    private var targetSiteVisited: Boolean = false
    private var detailPageVisited: Boolean = false
    private val requiredFields = linkedSetOf<String>()
    private val collectedFields = linkedMapOf<String, String>() // fieldKey -> value
    private val fieldSources = linkedMapOf<String, String>() // fieldKey -> source URL
    private val savedLinks = linkedMapOf<String, String>() // canonicalUrl -> label

    private val factsCollected = linkedMapOf<String, String>() // normKey -> displayFact
    private val visitedPages = linkedMapOf<String, VisitedPage>() // canonicalUrl -> VisitedPage
    private val extractedOncePages = linkedSetOf<String>() // canonical URLs already harvested once
    private val seenContentFingerprints = mutableSetOf<Int>()
    private val actionsDone = mutableListOf<ActionRecord>()

    // Permanent task-lifetime counters & banlists (never cleared on scroll/minor DOM jitter).
    private val noProgressActionCounts = mutableMapOf<String, Int>()
    private val noProgressElementCounts = mutableMapOf<String, Int>()
    private val noProgressUrlCounts = mutableMapOf<String, Int>()
    private val noProgressTabCounts = mutableMapOf<Int, Int>()
    private val noProgressByStrategy = mutableMapOf<String, Int>()

    private val bannedActions = linkedSetOf<String>()
    private val bannedElements = linkedSetOf<String>()
    private val bannedUrls = linkedSetOf<String>()
    private val bannedTabSwitches = linkedSetOf<Int>()
    private val bannedStrategies = linkedSetOf<String>()
    private val hardStoppedActions = linkedMapOf<String, String>()

    private var totalStepsExecuted = 0
    private var consecutiveNoProgressCount = 0
    @Volatile
    private var activeCurrentUrl: String = ""

    fun startTask(rawGoal: String, maxSteps: Int = defaultMaxSteps, initialUrl: String = "") {
        goal = rawGoal.trim()
        maxStepsCap = if (maxSteps > 0) maxSteps else defaultMaxSteps
        goalKeywords = extractGoalKeywords(goal)
        targetSiteHints.clear()
        targetSiteHints.addAll(parseTargetSiteHints(goal))
        staleStartUrl = canonicalUrl(initialUrl)
        requiresNavigation = REQUIRES_NAV_REGEX.containsMatchIn(goal)
        requiresDetailPage = REQUIRES_DETAIL_PAGE_REGEX.containsMatchIn(goal)
        targetSiteVisited = false
        detailPageVisited = false
        requiredFields.clear()
        requiredFields.addAll(parseRequiredFields(goal))
        collectedFields.clear()
        fieldSources.clear()
        savedLinks.clear()
        factsCollected.clear()
        visitedPages.clear()
        extractedOncePages.clear()
        seenContentFingerprints.clear()
        actionsDone.clear()
        noProgressActionCounts.clear()
        noProgressElementCounts.clear()
        noProgressUrlCounts.clear()
        noProgressTabCounts.clear()
        noProgressByStrategy.clear()
        bannedActions.clear()
        bannedElements.clear()
        bannedUrls.clear()
        bannedTabSwitches.clear()
        bannedStrategies.clear()
        hardStoppedActions.clear()
        totalStepsExecuted = 0
        consecutiveNoProgressCount = 0
        activeCurrentUrl = ""
    }

    fun reset() = startTask("")

    fun facts(): List<String> = factsCollected.values.toList()
    fun fields(): Map<String, String> = collectedFields.toMap()
    fun requiredFieldKeys(): Set<String> = requiredFields.toSet()
    fun links(): Map<String, String> = savedLinks.toMap()
    fun visitedUrls(): Set<String> = visitedPages.keys.toSet()
    fun extractedPages(): Set<String> = extractedOncePages.toSet()
    fun bannedActionKeys(): Set<String> = bannedActions.toSet()
    fun bannedElementKeys(): Set<String> = bannedElements.toSet()
    fun bannedUrlKeys(): Set<String> = bannedUrls.toSet()
    fun bannedTabs(): Set<Int> = bannedTabSwitches.toSet()
    fun bannedStrategyKeys(): Set<String> = bannedStrategies.toSet()
    fun hardStoppedKeys(): Set<String> = hardStoppedActions.keys.toSet()
    fun failedStrategies(): Set<String> = noProgressByStrategy.filter { it.value >= 1 }.keys
    fun stepCount(): Int = totalStepsExecuted

    /**
     * Direct code-level pre-execution guard suitable for wiring into [de.baumann.browser.ai.HybridActionRouter.preExecuteGuard].
     * Returns [ActionResult.Rejected] without touching the browser when an action is forbidden.
     */
    fun rejectIfForbidden(action: AgentAction, currentUrl: String = activeCurrentUrl): ActionResult.Rejected? {
        val decision = checkBeforeAction(action, currentUrl)
        return if (!decision.allowed) {
            ActionResult.Rejected("${decision.reason}${if (decision.suggestedStrategy.isNotBlank()) " NEXT: ${decision.suggestedStrategy}" else ""}")
        } else null
    }

    /**
     * Extracts facts ONCE per canonical page on first load:
     * title, visible text (or full parsed JSON body for API pages), links, numbers/metrics,
     * and structured task-relevant fields.
     */
    fun harvestVisiblePageFacts(snapshot: DomSnapshot): FactSaveResult {
        val cUrl = canonicalUrl(snapshot.url)
        if (cUrl.isNotBlank()) activeCurrentUrl = cUrl
        if (cUrl.isBlank() || cUrl == "about:blank") return FactSaveResult(0, factsCollected.size)

        // Never confuse a leftover/old page from a previous task with the new task's target site.
        val matchesTarget = targetSiteHints.isEmpty() || matchesAnyTargetHint(cUrl, snapshot.title)
        if (targetSiteHints.isNotEmpty() && !matchesTarget) {
            return FactSaveResult(0, factsCollected.size, collectedFields.keys.toSet())
        }
        if (requiresNavigation && totalStepsExecuted == 0 && staleStartUrl.isNotBlank() && cUrl == staleStartUrl && targetSiteHints.isEmpty()) {
            return FactSaveResult(0, factsCollected.size, collectedFields.keys.toSet())
        }
        if (matchesTarget) {
            targetSiteVisited = true
            if (isDetailPath(cUrl)) detailPageVisited = true
        }

        // Strict once-per-page extraction guarantee.
        if (cUrl in extractedOncePages) {
            visitedPages[cUrl]?.let { prev ->
                visitedPages[cUrl] = prev.copy(title = snapshot.title.ifBlank { prev.title }.take(80))
            }
            return FactSaveResult(0, factsCollected.size, collectedFields.keys.toSet())
        }

        val rawBody = snapshot.visibleText.trim()
        val isJson = JsonPageParser.looksLikeJson(rawBody, snapshot.url)
        val cleanText = if (isJson) rawBody else BrowserActionHelpers.sanitizeExtractedText(rawBody)
        val hostTag = shortHost(snapshot.url).ifBlank { "page" }
        var added = 0

        // Only lock the page as extracted-once once real content is actually present.
        val hasRealContent = cleanText.length >= 25 || snapshot.title.length >= 6 || snapshot.elements.isNotEmpty()
        if (!hasRealContent) {
            return FactSaveResult(0, factsCollected.size, collectedFields.keys.toSet())
        }

        val contentFp = computeContentFingerprint(cUrl, cleanText)
        extractedOncePages.add(cUrl)
        visitedPages[cUrl] = VisitedPage(
            canonicalUrl = cUrl,
            title = snapshot.title.take(80),
            contentFingerprint = contentFp,
            visitCount = (visitedPages[cUrl]?.visitCount ?: 0) + 1,
            extracted = true
        )
        if (contentFp != 0 && cleanText.length >= 25) {
            seenContentFingerprints.add(contentFp)
        }

        // 1. Title
        if (snapshot.title.isNotBlank() && snapshot.title.length >= 4) {
            if (saveFact("[$hostTag title] ${snapshot.title.take(120)}")) added++
        }

        // 2. JSON / API response pages: parse full body and map keys directly.
        if (isJson) {
            val parsed = JsonPageParser.parseBody(rawBody, snapshot.url)
            if (parsed.isJson) {
                added += extractStructuredFieldsFromJson(parsed.entries, cUrl, hostTag)
                for (entry in parsed.entries.take(10)) {
                    if (saveFact("[$hostTag json:${entry.path}] ${entry.value.take(160)}")) added++
                }
            }
        } else {
            // 3. HTML text: extract task-relevant structured fields only when not prematurely on a feed homepage
            //    for a task that explicitly asks to open the item's detail page.
            if (!requiresDetailPage || isDetailPath(cUrl)) {
                added += extractStructuredFieldsFromText(cUrl, snapshot.title, cleanText, snapshot.headings, hostTag)
            }
            val lines = splitCandidateFacts(cleanText)
            val keywordMatches = lines.mapNotNull { line ->
                val score = scoreRelevance(line, goalKeywords)
                if (score > 0) line to score else null
            }.sortedByDescending { it.second }.map { it.first }
            val numericOrMetric = lines.filter { it !in keywordMatches && METRIC_REGEX.containsMatchIn(it) }.take(3)
            val topProse = lines.filter { it !in keywordMatches && it !in numericOrMetric && it.length in 30..220 }.take(2)
            for (line in (keywordMatches.take(5) + numericOrMetric + topProse).distinct().take(7)) {
                if (saveFact("[$hostTag] $line")) added++
            }
        }

        // 4. Relevant links (from visible elements + offscreen links)
        val candidateLinks = buildList {
            snapshot.elements.forEach { el ->
                if (el.href.isNotBlank()) add(el.href to (el.text.ifBlank { el.label }))
            }
            snapshot.offscreenLinks.forEach { ln ->
                if (ln.href.isNotBlank()) add(ln.href to ln.label)
            }
        }
        var savedLinkCount = 0
        for ((rawHref, label) in candidateLinks) {
            if (savedLinkCount >= 10) break
            val normHref = canonicalUrl(rawHref)
            if (normHref.isBlank() || normHref == cUrl || normHref in savedLinks) continue
            val cleanLbl = label.replace(Regex("\\s+"), " ").trim().take(60)
            val relevance = scoreRelevance("$cleanLbl $normHref", goalKeywords + RELEASE_LINK_HINTS)
            if (relevance > 0 || savedLinkCount < 4) {
                savedLinks[normHref] = cleanLbl.ifBlank { shortHost(normHref) }
                savedLinkCount++
            }
        }

        return FactSaveResult(addedCount = added, totalFacts = factsCollected.size, extractedFieldsNow = collectedFields.keys.toSet())
    }

    private fun matchesAnyTargetHint(canonicalUrl: String, title: String): Boolean {
        if (targetSiteHints.isEmpty()) return true
        val host = runCatching { URI(canonicalUrl).host?.lowercase().orEmpty() }.getOrDefault(canonicalUrl.lowercase())
        val titleLc = title.lowercase()
        return targetSiteHints.any { hint ->
            host.contains(hint) || titleLc.contains(hint)
        }
    }

    /**
     * Records sanitized extracted text (HTML or JSON) returned by an extraction/search tool.
     */
    fun recordExtractedFacts(url: String, label: String, rawExcerpt: String): FactSaveResult {
        val trimmed = rawExcerpt.trim()
        if (trimmed.isBlank()) return FactSaveResult(0, factsCollected.size, collectedFields.keys.toSet())
        val cUrl = canonicalUrl(url)
        val hostTag = shortHost(url).ifBlank { label.take(18).ifBlank { "page" } }
        val tag = if (label.isNotBlank() && label != "page") "$hostTag:$label" else hostTag
        var added = 0

        if (JsonPageParser.looksLikeJson(trimmed, url)) {
            val parsed = JsonPageParser.parseBody(trimmed, url)
            if (parsed.isJson) {
                added += extractStructuredFieldsFromJson(parsed.entries, cUrl, hostTag)
                for (entry in parsed.entries.take(8)) {
                    if (saveFact("[$tag ${entry.path}] ${entry.value.take(160)}")) added++
                }
                return FactSaveResult(added, factsCollected.size, collectedFields.keys.toSet())
            }
        }

        val clean = BrowserActionHelpers.sanitizeExtractedText(trimmed)
        if (clean.isBlank()) return FactSaveResult(0, factsCollected.size, collectedFields.keys.toSet())

        if (cUrl.isNotBlank()) {
            val fp = computeContentFingerprint(cUrl, clean)
            seenContentFingerprints.add(fp)
            extractedOncePages.add(cUrl)
            val prev = visitedPages[cUrl]
            visitedPages[cUrl] = (prev ?: VisitedPage(cUrl, label.take(80), fp, 1, true))
                .copy(extracted = true, contentFingerprint = fp)
        }

        added += extractStructuredFieldsFromText(cUrl, label, clean, emptyList(), hostTag)
        val candidates = splitCandidateFacts(clean)
        val prioritized = if (goalKeywords.isNotEmpty()) {
            candidates.sortedByDescending { scoreRelevance(it, goalKeywords) }
        } else candidates
        for (fact in prioritized.take(6)) {
            if (saveFact("[$tag] $fact")) added++
        }
        return FactSaveResult(added, factsCollected.size, collectedFields.keys.toSet())
    }

    /**
     * Records a structured field explicitly (e.g. from tool call or parser).
     */
    fun recordField(field: String, value: String, sourceUrl: String): Boolean {
        val normField = normalizeFieldKey(field)
        val cleanVal = value.replace(Regex("\\s+"), " ").trim().take(200)
        if (normField.isBlank() || cleanVal.isBlank()) return false
        val isNew = normField !in collectedFields
        if (isNew) {
            collectedFields[normField] = cleanVal
            fieldSources[normField] = canonicalUrl(sourceUrl)
            saveFact("[$normField] $cleanVal (${shortHost(sourceUrl).ifBlank { "page" }})")
        }
        return isNew
    }

    /**
     * Marks an action signature as permanently hard-stopped because a repeated-action
     * budget warning fired.
     */
    fun hardStopAction(action: AgentAction, reason: String) {
        if (action !is AgentAction.Browser) return
        val sig = RecoveryEngine.signatureOf(action).key
        hardStoppedActions[sig] = reason
        bannedActions.add(sig)
        elementKey(action)?.let { bannedElements.add(it) }
        if (action.operation == BrowserOperation.NAVIGATE || action.operation == BrowserOperation.NEW_TAB) {
            val url = canonicalUrl(action.arguments["url"].orEmpty())
            if (url.isNotBlank()) bannedUrls.add(url)
        }
        if (action.operation == BrowserOperation.SWITCH_TAB) {
            action.arguments["index"]?.toIntOrNull()?.let { bannedTabSwitches.add(it) }
        }
        val strat = strategyOf(action)
        noProgressByStrategy[strat] = (noProgressByStrategy[strat] ?: 0) + 1
        bannedStrategies.add(strat)
        consecutiveNoProgressCount++
        recordActionLog(action, madeProgress = false, detail = "HARD_STOP_BUDGET")
    }

    /**
     * Enforces all permanent bans, normalized URL revisit blocks, once-per-page
     * extraction blocks, and strategy caps BEFORE executing any action.
     */
    fun checkBeforeAction(action: AgentAction, currentUrl: String): GuardDecision {
        if (action !is AgentAction.Browser) return GuardDecision(allowed = true)
        val sig = RecoveryEngine.signatureOf(action).key
        val currentCanonical = canonicalUrl(currentUrl)

        if (maxStepsCap > 0 && totalStepsExecuted >= maxStepsCap) {
            return GuardDecision(
                allowed = false,
                isHardStop = true,
                reason = "FORBIDDEN: Total step cap reached ($totalStepsExecuted/$maxStepsCap).",
                suggestedStrategy = "Finish immediately with collected facts."
            )
        }

        hardStoppedActions[sig]?.let { why ->
            return GuardDecision(
                allowed = false,
                isHardStop = true,
                reason = "FORBIDDEN (HARD STOP): `$sig` halted by budget warning ($why).",
                suggestedStrategy = pickAlternativeStrategy(action)
            )
        }

        if (sig in bannedActions) {
            return GuardDecision(
                allowed = false,
                isHardStop = true,
                reason = "FORBIDDEN: `$sig` produced no new information twice and is banned for the rest of this task.",
                suggestedStrategy = pickAlternativeStrategy(action)
            )
        }

        val elKey = elementKey(action)
        if (elKey != null && elKey in bannedElements) {
            return GuardDecision(
                allowed = false,
                isHardStop = true,
                reason = "FORBIDDEN ELEMENT: '$elKey' failed twice without progress and is banned for the rest of this task.",
                suggestedStrategy = pickAlternativeStrategy(action)
            )
        }

        if (action.operation == BrowserOperation.NAVIGATE || action.operation == BrowserOperation.NEW_TAB) {
            val targetUrl = canonicalUrl(action.arguments["url"].orEmpty())
            if (targetUrl.isNotBlank() && targetUrl in bannedUrls) {
                return GuardDecision(
                    allowed = false,
                    isHardStop = true,
                    reason = "FORBIDDEN URL: '$targetUrl' is banned after repeated no-progress attempts.",
                    suggestedStrategy = pickAlternativeStrategy(action)
                )
            }
            if (targetUrl.isNotBlank() && targetUrl in extractedOncePages) {
                return GuardDecision(
                    allowed = false,
                    isHardStop = true,
                    reason = "FORBIDDEN REVISIT: '$targetUrl' was already extracted once into Task Memory. Never revisit a page for facts already saved.",
                    suggestedStrategy = "Read saved facts/links in TASK MEMORY, visit an unseen URL, or finish with collected facts."
                )
            }
        }

        if (action.operation == BrowserOperation.SWITCH_TAB) {
            val targetTab = action.arguments["index"]?.toIntOrNull()
            if (targetTab != null && targetTab in bannedTabSwitches) {
                return GuardDecision(
                    allowed = false,
                    isHardStop = true,
                    reason = "FORBIDDEN TAB SWITCH: tab #$targetTab revealed no new information twice.",
                    suggestedStrategy = pickAlternativeStrategy(action)
                )
            }
        }

        if (action.operation in setOf(BrowserOperation.EXTRACT_PAGE_CONTENT, BrowserOperation.READ_PAGE)) {
            val offset = action.arguments["offset"]?.toIntOrNull() ?: 0
            if (offset == 0 && currentCanonical.isNotBlank() && currentCanonical in extractedOncePages) {
                return GuardDecision(
                    allowed = false,
                    isHardStop = true,
                    reason = "FORBIDDEN RE-EXTRACT: '$currentCanonical' was already extracted once on first load.",
                    suggestedStrategy = "Use saved facts in TASK MEMORY, search a specific missing key with `find_in_document`, or finish."
                )
            }
        }

        val strat = strategyOf(action)
        if (strat in bannedStrategies && strat != "EXTRACT") {
            return GuardDecision(
                allowed = false,
                isHardStop = true,
                reason = "FORBIDDEN STRATEGY: '$strat' already hit 2 no-progress attempts in this task.",
                suggestedStrategy = pickAlternativeStrategy(action)
            )
        }

        return GuardDecision(allowed = true)
    }

    /**
     * Completion gate checked after EVERY step and after initial harvest:
     * if Task Memory already contains every requested fact, stop immediately and report.
     */
    fun evaluateCompletion(): CompletionDecision {
        if (requiredFields.isEmpty()) {
            return CompletionDecision(isComplete = false)
        }
        if (targetSiteHints.isNotEmpty() && !targetSiteVisited) {
            return CompletionDecision(isComplete = false, missingFields = requiredFields.toList())
        }
        if (requiresDetailPage && !detailPageVisited) {
            return CompletionDecision(isComplete = false, missingFields = requiredFields.filter { it !in collectedFields }.ifEmpty { listOf("detail_page") })
        }
        if (requiresNavigation && totalStepsExecuted == 0 && !matchesAnyTargetHint(activeCurrentUrl, "")) {
            return CompletionDecision(isComplete = false, missingFields = requiredFields.toList())
        }
        val missing = requiredFields.filter { it !in collectedFields }
        if (missing.isNotEmpty()) {
            return CompletionDecision(isComplete = false, missingFields = missing)
        }
        return CompletionDecision(
            isComplete = true,
            missingFields = emptyList(),
            reportText = buildStructuredCompletionReport()
        )
    }

    /**
     * Updates Task Memory after execution. Progress counts ONLY when new facts are
     * collected OR meaningful page state changed (never navigation/tab switching/scrolling/
     * reopening known pages by themselves).
     */
    fun recordAfterAction(
        action: AgentAction,
        result: ActionResult,
        before: DomSnapshot,
        after: DomSnapshot,
        verification: VerificationResult,
        extractedText: String = "",
        isMultiSiteResearch: Boolean = false
    ): ProgressResult {
        if (action !is AgentAction.Browser) {
            return ProgressResult(madeProgress = verification.passed, reason = verification.actual)
        }

        totalStepsExecuted++
        val sig = RecoveryEngine.signatureOf(action).key
        val beforeUrl = canonicalUrl(before.url)
        val afterUrl = canonicalUrl(after.url)
        if (afterUrl.isNotBlank()) activeCurrentUrl = afterUrl

        var newFactsCount = 0
        if (extractedText.isNotBlank() && result is ActionResult.Success) {
            val label = result.data["targetHeading"]?.takeIf { it.isNotBlank() }
                ?: result.data["sectionHeading"]?.takeIf { it.isNotBlank() }
                ?: action.arguments["heading"]?.takeIf { it.isNotBlank() }
                ?: action.arguments["query"]?.takeIf { it.isNotBlank() }
                ?: "page"
            newFactsCount += recordExtractedFacts(after.url.ifBlank { before.url }, label, extractedText).addedCount
        }
        // Automatically harvest newly landed unseen page once right after navigation/click.
        if (afterUrl.isNotBlank() && afterUrl != beforeUrl && afterUrl !in extractedOncePages) {
            newFactsCount += harvestVisiblePageFacts(after).addedCount
        }

        val isNavOrTabOrScroll = action.operation in setOf(
            BrowserOperation.NAVIGATE,
            BrowserOperation.NEW_TAB,
            BrowserOperation.SWITCH_TAB,
            BrowserOperation.GO_BACK,
            BrowserOperation.GO_FORWARD,
            BrowserOperation.RELOAD,
            BrowserOperation.SCROLL,
            BrowserOperation.RESTORE_SCROLL,
            BrowserOperation.LIST_TABS
        )

        val meaningfulNonNavChange = verification.passed && verification.stateChanged &&
            action.operation in setOf(
                BrowserOperation.FILL_FIELD,
                BrowserOperation.FILL_VAULT_CREDENTIAL,
                BrowserOperation.SELECT_OPTION,
                BrowserOperation.DISMISS_OVERLAY,
                BrowserOperation.CLICK_ELEMENT,
                BrowserOperation.CLICK_AT,
                BrowserOperation.PRESS_ENTER,
                BrowserOperation.PRESS_KEY
            )

        // Navigation, tab switching, scrolling, and reopening known pages are NOT progress
        // unless they genuinely collected new facts!
        val madeProgress: Boolean
        val reason: String
        when {
            result !is ActionResult.Success -> {
                madeProgress = false
                reason = if (result is ActionResult.Rejected) result.reason else "Action failed: ${verification.actual.take(90)}"
            }
            newFactsCount > 0 -> {
                madeProgress = true
                reason = "Collected $newFactsCount new fact(s)"
            }
            meaningfulNonNavChange -> {
                madeProgress = true
                reason = "Page state meaningfully changed (${verification.actual.take(70)})"
            }
            isNavOrTabOrScroll -> {
                madeProgress = false
                reason = "${action.operation.name} produced no new facts (navigation/tab switch/scroll alone is not progress)"
            }
            else -> {
                madeProgress = false
                reason = "No new facts or meaningful page-state change"
            }
        }

        var newlyBanned: String? = null
        val strat = strategyOf(action)
        if (madeProgress) {
            consecutiveNoProgressCount = 0
        } else {
            consecutiveNoProgressCount++
            val aCount = (noProgressActionCounts[sig] ?: 0) + 1
            noProgressActionCounts[sig] = aCount
            if (aCount >= 2 && bannedActions.add(sig)) {
                newlyBanned = sig
            }

            val elKey = elementKey(action)
            if (elKey != null) {
                val eCount = (noProgressElementCounts[elKey] ?: 0) + 1
                noProgressElementCounts[elKey] = eCount
                if (eCount >= 2 && bannedElements.add(elKey)) {
                    newlyBanned = newlyBanned ?: elKey
                }
            }

            if (action.operation == BrowserOperation.NAVIGATE || action.operation == BrowserOperation.NEW_TAB) {
                val targetUrl = canonicalUrl(action.arguments["url"].orEmpty())
                if (targetUrl.isNotBlank()) {
                    val uCount = (noProgressUrlCounts[targetUrl] ?: 0) + 1
                    noProgressUrlCounts[targetUrl] = uCount
                    if (uCount >= 2 && bannedUrls.add(targetUrl)) {
                        newlyBanned = newlyBanned ?: targetUrl
                    }
                }
            }

            if (action.operation == BrowserOperation.SWITCH_TAB) {
                val idx = action.arguments["index"]?.toIntOrNull()
                if (idx != null) {
                    val tCount = (noProgressTabCounts[idx] ?: 0) + 1
                    noProgressTabCounts[idx] = tCount
                    if (tCount >= 2 && bannedTabSwitches.add(idx)) {
                        newlyBanned = newlyBanned ?: "tab:$idx"
                    }
                }
            }

            if (action.operation != BrowserOperation.LIST_TABS) {
                val sCount = (noProgressByStrategy[strat] ?: 0) + 1
                noProgressByStrategy[strat] = sCount
                if (!isMultiSiteResearch && sCount >= 2 && bannedStrategies.add(strat)) {
                    newlyBanned = newlyBanned ?: "strategy:$strat"
                }
            }
        }

        recordActionLog(action, madeProgress, reason)
        return ProgressResult(madeProgress, reason, newlyBanned, newFactsCount)
    }

    /**
     * Stops cleanly when total step cap is hit OR when 2+ different strategies fail /
     * stall without collecting new facts.
     */
    fun evaluateStuckStop(lastBlocker: String): StuckDecision {
        val hitCap = maxStepsCap > 0 && totalStepsExecuted >= maxStepsCap
        val twoStrategiesFailed = bannedStrategies.size >= 2 ||
            (noProgressByStrategy.count { it.value >= 1 } >= 2 && consecutiveNoProgressCount >= 4)
        if (!hitCap && !twoStrategiesFailed) return StuckDecision(shouldStop = false)

        val reason = if (hitCap) {
            "Step cap reached ($totalStepsExecuted/$maxStepsCap)"
        } else {
            val strats = (bannedStrategies + noProgressByStrategy.filter { it.value >= 1 }.keys).distinct().joinToString(", ")
            "Stopped after 2+ no-progress strategies ($strats)"
        }
        val factsSummary = if (collectedFields.isNotEmpty()) {
            collectedFields.entries.joinToString("; ") { "${it.key}=${it.value}" }
        } else if (factsCollected.isNotEmpty()) {
            factsCollected.values.take(6).joinToString(" | ")
        } else {
            "No facts were collected."
        }
        val report = "$reason. Blocker: ${lastBlocker.ifBlank { "no new facts or meaningful page change" }}. Collected: $factsSummary"
        return StuckDecision(shouldStop = true, reason = reason, reportText = report)
    }

    fun toPromptBlock(
        outstandingObjectives: List<String>,
        allObjectivesCompleted: Boolean = false
    ): String {
        val sb = StringBuilder()
        sb.appendLine("TASK MEMORY (steps=$totalStepsExecuted/$maxStepsCap | observe -> extract once -> save facts -> act once -> verify -> stop if done):")
        if (requiredFields.isNotEmpty()) {
            val got = requiredFields.filter { it in collectedFields }
            val missing = requiredFields.filter { it !in collectedFields }
            sb.appendLine("  Requested Fields: got=[${got.joinToString(", ")}] | missing=[${missing.joinToString(", ")}]")
        }
        if (collectedFields.isNotEmpty()) {
            sb.appendLine("  Saved Fields:")
            collectedFields.forEach { (k, v) -> sb.appendLine("    - $k: $v") }
        }
        if (factsCollected.isNotEmpty()) {
            sb.appendLine("  Facts Collected (${factsCollected.size}):")
            factsCollected.values.toList().takeLast(6).forEach { fact ->
                sb.appendLine("    - ${fact.take(160)}")
            }
        }
        if (savedLinks.isNotEmpty()) {
            val linkText = savedLinks.entries.take(5).joinToString(" | ") { "${it.value} -> ${it.key}" }
            sb.appendLine("  Saved Links: $linkText")
        }
        if (extractedOncePages.isNotEmpty()) {
            sb.appendLine("  Already Extracted Pages (do NOT revisit/re-extract): ${extractedOncePages.toList().takeLast(6).joinToString(", ") { shortHost(it) }}")
        }
        if (actionsDone.isNotEmpty()) {
            val recent = actionsDone.takeLast(5).joinToString(" | ") { "${it.actionSummary}[${if (it.madeProgress) "NEW" else "NO_PROG"}]" }
            sb.appendLine("  Actions Done: $recent")
        }
        val forbidden = buildList {
            if (bannedStrategies.isNotEmpty()) addAll(bannedStrategies.map { "strategy:$it" })
            if (bannedActions.isNotEmpty()) addAll(bannedActions.take(4))
            if (bannedElements.isNotEmpty()) addAll(bannedElements.take(3))
            if (bannedUrls.isNotEmpty()) addAll(bannedUrls.take(3).map { shortHost(it) })
            if (bannedTabSwitches.isNotEmpty()) addAll(bannedTabSwitches.take(3).map { "tab#$it" })
        }.distinct()
        if (forbidden.isNotEmpty()) {
            sb.appendLine("  FORBIDDEN IN CODE (blocked before browser): ${forbidden.joinToString(", ")}")
        }
        val remains = when {
            allObjectivesCompleted || evaluateCompletion().isComplete ->
                listOf("ALL REQUESTED FACTS COLLECTED — STOP AND REPORT IMMEDIATELY!")
            requiredFields.isNotEmpty() ->
                listOf("Collect only missing: ${requiredFields.filter { it !in collectedFields }.joinToString(", ")}")
            outstandingObjectives.isNotEmpty() -> outstandingObjectives
            else -> listOf("Collect missing facts or call `complete_task`.")
        }
        sb.appendLine("  What Remains: ${remains.joinToString(" -> ")}")
        return sb.toString().trim()
    }

    fun buildCollectedFactsReport(prefix: String): String {
        val sb = StringBuilder(prefix)
        if (collectedFields.isNotEmpty()) {
            sb.append("\nCollected fields:\n")
            collectedFields.forEach { (k, v) -> sb.append("- $k: $v\n") }
        } else if (factsCollected.isNotEmpty()) {
            sb.append("\nCollected facts:\n")
            factsCollected.values.take(10).forEach { sb.append("- ").append(it).append('\n') }
        }
        return sb.toString().trim()
    }

    private fun buildStructuredCompletionReport(): String {
        val sb = StringBuilder("Completed — all requested facts collected:\n")
        for (f in requiredFields) {
            val v = collectedFields[f].orEmpty()
            val src = fieldSources[f]?.takeIf { it.isNotBlank() }?.let { " ($it)" }.orEmpty()
            sb.append("- ").append(f.replace('_', ' ')).append(": ").append(v).append(src).append('\n')
        }
        return sb.toString().trim()
    }

    private fun extractStructuredFieldsFromJson(
        entries: List<JsonPageParser.JsonEntry>,
        cUrl: String,
        hostTag: String
    ): Int {
        var added = 0
        if ("latest_release" in requiredFields || cUrl.contains("/releases")) {
            val tag = JsonPageParser.findFirstValue(entries, setOf("tag_name", "version", "release"))
            val name = JsonPageParser.findFirstValue(entries, setOf("name", "title"))
            val date = JsonPageParser.findFirstValue(entries, setOf("published_at", "created_at"))
            if (!tag.isNullOrBlank()) {
                val relText = buildString {
                    append(tag)
                    if (!name.isNullOrBlank() && name != tag) append(" ($name)")
                    if (!date.isNullOrBlank()) append(" — ${date.take(10)}")
                }
                if (recordField("latest_release", relText, cUrl)) added++
            }
        }
        val repoName = JsonPageParser.findFirstValue(entries, setOf("full_name", "name", "title"))
        if (!repoName.isNullOrBlank() && ("name" in requiredFields) && "name" !in collectedFields && !cUrl.contains("/releases")) {
            if (recordField("name", repoName, cUrl)) added++
        }
        val desc = JsonPageParser.findFirstValue(entries, setOf("description", "summary"))
        if (!desc.isNullOrBlank() && ("description" in requiredFields) && "description" !in collectedFields) {
            if (recordField("description", desc, cUrl)) added++
        }
        val stars = JsonPageParser.findFirstValue(entries, setOf("stargazers_count", "stars"))
        if (!stars.isNullOrBlank() && ("stars" in requiredFields) && "stars" !in collectedFields) {
            if (recordField("stars", stars, cUrl)) added++
        }
        val price = JsonPageParser.findFirstValue(entries, setOf("price", "cost", "amount"))
        if (!price.isNullOrBlank() && ("price" in requiredFields) && "price" !in collectedFields) {
            if (recordField("price", price, cUrl)) added++
        }
        val date = JsonPageParser.findFirstValue(entries, setOf("published_at", "date", "release_date"))
        if (!date.isNullOrBlank() && ("date" in requiredFields) && "date" !in collectedFields) {
            if (recordField("date", date.take(10), cUrl)) added++
        }
        return added
    }

    private fun extractStructuredFieldsFromText(
        cUrl: String,
        title: String,
        cleanText: String,
        headings: List<String>,
        hostTag: String
    ): Int {
        var added = 0
        // GitHub Trending / repository extraction heuristics (safe, high-signal patterns)
        val repoMatch = REPO_SLUG_REGEX.find(cleanText) ?: REPO_SLUG_REGEX.find(title)
        if ("name" in requiredFields && "name" !in collectedFields) {
            val cand = repoMatch?.value?.replace(Regex("\\s+"), "")
                ?: headings.firstOrNull { it.length in 3..60 && !it.equals("Trending", true) }
            if (!cand.isNullOrBlank()) {
                if (recordField("name", cand, cUrl)) added++
            }
        }
        if ("stars" in requiredFields && "stars" !in collectedFields) {
            val m = STARS_REGEX.find(cleanText)
            if (m != null) {
                val starVal = m.groupValues[1].ifBlank { m.groupValues[2] }.trim()
                if (starVal.isNotBlank() && recordField("stars", starVal, cUrl)) added++
            }
        }
        if ("description" in requiredFields && "description" !in collectedFields) {
            val labeled = DESCRIPTION_LABEL_REGEX.find(cleanText)?.groupValues?.get(1)?.trim()
            val afterRepo = repoMatch?.let { rm ->
                val tail = cleanText.substring(rm.range.last + 1).trimStart(' ', ':', '-', '—', '|')
                tail.split(Regex("""(?:\n|\b(?:stars?|forks?|language|today|built by)\b|\.\s)""", RegexOption.IGNORE_CASE))
                    .firstOrNull()?.trim()?.takeIf { it.length in 15..200 }
            }
            val desc = labeled ?: afterRepo
            if (!desc.isNullOrBlank() && recordField("description", desc, cUrl)) added++
        }
        if ("latest_release" in requiredFields && "latest_release" !in collectedFields) {
            val m = RELEASE_TEXT_REGEX.find(cleanText)
            if (m != null) {
                if (recordField("latest_release", m.groupValues[1].trim(), cUrl)) added++
            }
        }
        if ("price" in requiredFields && "price" !in collectedFields) {
            val m = PRICE_REGEX.find(cleanText)
            if (m != null) {
                if (recordField("price", m.value.trim(), cUrl)) added++
            }
        }
        if ("tagline" in requiredFields && "tagline" !in collectedFields) {
            TAGLINE_REGEX.find(cleanText)?.groupValues?.get(1)?.trim()?.let {
                if (recordField("tagline", it, cUrl)) added++
            }
        }
        if ("upvote_count" in requiredFields && "upvote_count" !in collectedFields) {
            UP_VOTES_REGEX.find(cleanText)?.let { m ->
                val valStr = m.groupValues[1].ifBlank { m.groupValues[2] }.trim()
                if (valStr.isNotBlank() && recordField("upvote_count", valStr, cUrl)) added++
            }
        }
        if ("first_commenter" in requiredFields && "first_commenter" !in collectedFields) {
            FIRST_COMMENTER_REGEX.find(cleanText)?.groupValues?.get(1)?.trim()?.let {
                if (recordField("first_commenter", it, cUrl)) added++
            }
        }
        if ("version" in requiredFields && "version" !in collectedFields) {
            val m = VERSION_REGEX.find(cleanText)
            if (m != null) {
                if (recordField("version", m.value.trim(), cUrl)) added++
            }
        }
        return added
    }

    private fun saveFact(rawFact: String): Boolean {
        val clean = rawFact.replace(Regex("\\s+"), " ").trim().take(240)
        if (clean.length < 14) return false
        val key = clean.lowercase().replace(Regex("[^a-z0-9]+"), " ").trim().take(120)
        if (key.isEmpty() || key in factsCollected) return false
        factsCollected[key] = clean
        while (factsCollected.size > 32) {
            val first = factsCollected.keys.firstOrNull() ?: break
            factsCollected.remove(first)
        }
        return true
    }

    private fun recordActionLog(action: AgentAction.Browser, madeProgress: Boolean, detail: String) {
        val label = when (action.operation) {
            BrowserOperation.NAVIGATE, BrowserOperation.NEW_TAB ->
                "${action.operation.name}(${shortHost(action.arguments["url"].orEmpty())})"
            BrowserOperation.SWITCH_TAB -> "SWITCH_TAB(${action.arguments["index"].orEmpty()})"
            BrowserOperation.CLICK_ELEMENT -> "CLICK_EL(${action.arguments["elementId"] ?: action.arguments["text"]?.take(16) ?: "sel"})"
            BrowserOperation.EXTRACT_SECTION -> "EXTRACT_SEC(${action.arguments["heading"]?.take(16).orEmpty()})"
            BrowserOperation.FIND_IN_DOCUMENT -> "FIND(${action.arguments["query"]?.take(16).orEmpty()})"
            else -> action.operation.name
        }
        actionsDone.add(ActionRecord(label, madeProgress, detail.take(90)))
        while (actionsDone.size > 24) actionsDone.removeAt(0)
    }

    private fun pickAlternativeStrategy(action: AgentAction.Browser): String {
        val tried = bannedStrategies
        val options = listOfNotNull(
            "extract/search text (`find_in_document`)" .takeIf { "EXTRACT" !in tried || action.operation !in setOf(BrowserOperation.FIND_IN_DOCUMENT, BrowserOperation.EXTRACT_PAGE_CONTENT) },
            "open an unvisited direct URL/API JSON link".takeIf { "DIRECT_URL" !in tried },
            "go back once (`go_back`)".takeIf { "HISTORY_NAV" !in tried },
            "finish now with collected facts (`complete_task`)"
        )
        return options.joinToString(", or ")
    }

    private fun elementKey(action: AgentAction.Browser): String? {
        if (action.operation !in setOf(
                BrowserOperation.CLICK_ELEMENT, BrowserOperation.CLICK_AT,
                BrowserOperation.FILL_FIELD, BrowserOperation.SELECT_OPTION, BrowserOperation.EXTRACT_ELEMENT
            )
        ) return null
        val id = action.arguments["elementId"]?.trim()
        val sel = action.arguments["selector"]?.trim()?.lowercase()
        val txt = (action.arguments["text"] ?: action.arguments["label"])?.trim()?.lowercase()
        return when {
            !id.isNullOrBlank() -> "el:$id"
            !sel.isNullOrBlank() -> "sel:${sel.take(50)}"
            !txt.isNullOrBlank() -> "txt:${txt.take(40)}"
            action.operation == BrowserOperation.CLICK_AT -> {
                val x = action.arguments["x"]?.toFloatOrNull() ?: return null
                val y = action.arguments["y"]?.toFloatOrNull() ?: return null
                "xy:${(x * 20).toInt()},${(y * 20).toInt()}"
            }
            else -> null
        }
    }

    private fun strategyOf(action: AgentAction.Browser): String = when (action.operation) {
        BrowserOperation.NAVIGATE, BrowserOperation.NEW_TAB -> "DIRECT_URL"
        BrowserOperation.SWITCH_TAB, BrowserOperation.CLOSE_TAB -> "TAB_SWITCH"
        BrowserOperation.GO_BACK, BrowserOperation.GO_FORWARD, BrowserOperation.RELOAD -> "HISTORY_NAV"
        BrowserOperation.CLICK_ELEMENT, BrowserOperation.CLICK_AT -> "CLICK"
        BrowserOperation.SCROLL, BrowserOperation.RESTORE_SCROLL -> "SCROLL"
        BrowserOperation.EXTRACT_CONTENT, BrowserOperation.EXTRACT_SECTION,
        BrowserOperation.EXTRACT_PAGE_CONTENT, BrowserOperation.EXTRACT_ELEMENT,
        BrowserOperation.FIND_IN_DOCUMENT, BrowserOperation.FIND_HEADING,
        BrowserOperation.READ_PAGE -> "EXTRACT"
        BrowserOperation.OCR_SCREEN -> "OCR"
        BrowserOperation.FILL_FIELD, BrowserOperation.FILL_VAULT_CREDENTIAL,
        BrowserOperation.SELECT_OPTION, BrowserOperation.PRESS_ENTER, BrowserOperation.PRESS_KEY -> "INPUT"
        BrowserOperation.DISMISS_OVERLAY -> "OVERLAY"
        BrowserOperation.WAIT_FOR_IDLE -> "WAIT"
        else -> "OTHER"
    }

    companion object {
        private val STOP_WORDS = setOf(
            "the", "and", "for", "with", "that", "this", "from", "into", "then", "than",
            "when", "what", "where", "which", "your", "have", "will", "open", "find",
            "page", "site", "scroll", "section", "article", "report", "tell", "give",
            "first", "second", "last", "under", "about", "using", "only", "make", "sure",
            "verify", "check", "dont", "not", "use", "ocr", "unless", "text", "unavailable",
            "search", "look", "need", "already", "visible", "current", "browser", "go"
        )
        private val RELEASE_LINK_HINTS = setOf("release", "releases", "latest", "api", "github", "repo", "tag")
        private val TRACKING_PARAMS = setOf(
            "fbclid", "gclid", "yclid", "mc_cid", "mc_eid", "ref", "ref_src", "ref_url",
            "source", "si", "igshid", "spm", "trk", "_ga", "_gl", "feature", "campaign"
        )
        private val DEFAULT_QUERY_VALUES = mapOf(
            "page" to "1",
            "p" to "1",
            "offset" to "0",
            "since" to "daily",
            "sort" to "default",
            "tab" to "readme-ov-file",
            "format" to "html"
        )

        private val REPO_SLUG_REGEX = Regex("""\b([A-Za-z0-9_.-]+)\s*/\s*([A-Za-z0-9_.-]+)\b""")
        private val STARS_REGEX = Regex("""(?:stars?\s*[:\-]?\s*([0-9][0-9,.]*[kKmM]?)|([0-9][0-9,.]*[kKmM]?)\s*stars?)""", RegexOption.IGNORE_CASE)
        private val DESCRIPTION_LABEL_REGEX = Regex("""description\s*[:\-]\s*([^\n.]{12,180})""", RegexOption.IGNORE_CASE)
        private val RELEASE_TEXT_REGEX = Regex("""(?:latest\s+release|released|tag[_\s]?name)\s*[:\-]?\s*(v?[0-9]+(?:\.[0-9]+){1,3}(?:[-+][A-Za-z0-9.]+)?)""", RegexOption.IGNORE_CASE)
        private val VERSION_REGEX = Regex("""\bv[0-9]+(?:\.[0-9]+){1,3}(?:[-+][A-Za-z0-9.]+)?\b""")
        private val PRICE_REGEX = Regex("""(?:[$€£]\s*[0-9][0-9,.]*|[0-9][0-9,.]*\s*(?:USD|EUR|GBP))""")
        private val METRIC_REGEX = Regex("""(?:\$|€|£|\d)""")
        private val REQUIRES_NAV_REGEX = Regex(
            """\b(go\s+to|visit|navigate\s+to|search\s+(?:for\s+)?|open\s+(?:its|the)\s+(?:page|article|repo|product|post))\b""",
            RegexOption.IGNORE_CASE
        )
        private val REQUIRES_DETAIL_PAGE_REGEX = Regex(
            """\b(open\s+its\s+page|open\s+the\s+product\s+page|open\s+the\s+article|open\s+the\s+post|open\s+the\s+repository)\b""",
            RegexOption.IGNORE_CASE
        )
        private val EXPLICIT_DOMAIN_REGEX = Regex("""\b([a-z0-9-]+\.(?:com|org|net|io|dev|ai|co|app|gov|edu))\b""", RegexOption.IGNORE_CASE)
        private val KNOWN_SITE_HINTS = listOf(
            "product hunt" to "producthunt",
            "github" to "github",
            "wikipedia" to "wikipedia",
            "hacker news" to "ycombinator",
            "reddit" to "reddit",
            "youtube" to "youtube",
            "amazon" to "amazon",
            "stack overflow" to "stackoverflow"
        )

        private val UP_VOTES_REGEX = Regex("""(?:upvote(?:s|\s+count)?\s*[:\-]?\s*([0-9][0-9,.]*[kKmM]?)|([0-9][0-9,.]*[kKmM]?)\s*upvotes?)""", RegexOption.IGNORE_CASE)
        private val TAGLINE_REGEX = Regex("""tagline\s*[:\-]\s*([^\n.]{8,160})""", RegexOption.IGNORE_CASE)
        private val FIRST_COMMENTER_REGEX = Regex("""(?:first\s+comment(?:er)?\s*(?:name)?|commented\s+by)\s*[:\-]\s*([A-Za-z][A-Za-z0-9_.\- ]{1,40})""", RegexOption.IGNORE_CASE)

        fun parseTargetSiteHints(goal: String): Set<String> {
            val lc = goal.lowercase()
            val out = linkedSetOf<String>()
            KNOWN_SITE_HINTS.forEach { (phrase, token) ->
                if (lc.contains(phrase)) out.add(token)
            }
            EXPLICIT_DOMAIN_REGEX.findAll(lc).forEach { m ->
                val dom = m.groupValues[1].removePrefix("www.").substringBefore('.')
                if (dom.length >= 3) out.add(dom)
            }
            return out
        }

        private fun isDetailPath(canonicalUrl: String): Boolean {
            val path = runCatching { URI(canonicalUrl).rawPath.orEmpty().trim('/') }.getOrDefault("")
            if (path.isBlank()) return false
            val segments = path.split('/').filter { it.isNotBlank() }
            if (segments.isEmpty()) return false
            val first = segments[0].lowercase()
            if (first in setOf("trending", "search", "explore", "topics", "home", "index", "main_page")) {
                return segments.size >= 2
            }
            return segments.size >= 2 || (segments.size == 1 && segments[0].length >= 4 && first != "wiki")
        }

        /**
         * Normalizes any URL so tracking params, fragments, trailing slashes, casing differences,
         * and default query values resolve to the exact same canonical page identity.
         */
        fun canonicalUrl(rawUrl: String): String {
            val trimmed = rawUrl.trim()
            if (trimmed.isBlank()) return ""
            val noFrag = trimmed.substringBefore('#').trim()
            return runCatching {
                val uri = URI(noFrag)
                val scheme = uri.scheme?.lowercase().orEmpty()
                val host = uri.host?.lowercase()?.removePrefix("www.").orEmpty()
                val path = uri.rawPath.orEmpty().lowercase().trimEnd('/').ifBlank { "/" }
                val cleanParams = uri.rawQuery.orEmpty()
                    .split('&')
                    .mapNotNull { part ->
                        if (part.isBlank()) return@mapNotNull null
                        val eq = part.indexOf('=')
                        val rawK = if (eq >= 0) part.substring(0, eq) else part
                        val rawV = if (eq >= 0) part.substring(eq + 1) else ""
                        val k = runCatching { URLDecoder.decode(rawK, "UTF-8") }.getOrDefault(rawK).lowercase().trim()
                        val v = runCatching { URLDecoder.decode(rawV, "UTF-8") }.getOrDefault(rawV).lowercase().trim()
                        if (k.isBlank() || k.startsWith("utm_") || k in TRACKING_PARAMS) return@mapNotNull null
                        if (DEFAULT_QUERY_VALUES[k] == v) return@mapNotNull null
                        k to v
                    }
                    .sortedBy { it.first }
                val queryStr = if (cleanParams.isNotEmpty()) {
                    "?" + cleanParams.joinToString("&") { (k, v) -> if (v.isEmpty()) k else "$k=$v" }
                } else ""
                if (scheme.isNotBlank() && host.isNotBlank()) {
                    val pathPart = if (path == "/") "" else path
                    "$scheme://$host$pathPart$queryStr"
                } else {
                    noFrag.trimEnd('/').lowercase()
                }
            }.getOrDefault(noFrag.trimEnd('/').lowercase())
        }

        fun parseRequiredFields(goal: String): Set<String> {
            val lc = goal.lowercase()
            val out = linkedSetOf<String>()
            if (Regex("""\b(name|repo(?:sitory)?\s+name|title)\b""").containsMatchIn(lc)) out.add("name")
            if (Regex("""\btagline\b""").containsMatchIn(lc)) out.add("tagline")
            if (Regex("""\bupvotes?(?:\s+count)?\b""").containsMatchIn(lc)) out.add("upvote_count")
            if (Regex("""\bfirst\s+comment(?:er)?(?:\s*'s)?\s+name\b|\bfirst\s+commenter\b""").containsMatchIn(lc)) out.add("first_commenter")
            if (Regex("""\bdescription\b""").containsMatchIn(lc)) out.add("description")
            if (Regex("""\bstars?\b""").containsMatchIn(lc)) out.add("stars")
            if (Regex("""\blatest\s+release\b""").containsMatchIn(lc)) out.add("latest_release")
            if (Regex("""\bprice\b""").containsMatchIn(lc)) out.add("price")
            if (Regex("""\bversion\b""").containsMatchIn(lc) && "latest_release" !in out) out.add("version")
            return out
        }

        private fun normalizeFieldKey(raw: String): String = when (raw.trim().lowercase().replace('-', '_').replace(' ', '_')) {
            "latest_release", "release", "tag_name", "latest_version" -> "latest_release"
            "repo_name", "repository_name", "full_name", "name" -> "name"
            "stargazers_count", "star_count", "stars" -> "stars"
            "description", "desc" -> "description"
            else -> raw.trim().lowercase().replace('-', '_').replace(' ', '_')
        }

        private fun shortHost(url: String): String {
            if (url.isBlank()) return ""
            return runCatching {
                val uri = URI(url.substringBefore('#'))
                val host = uri.host?.lowercase()?.removePrefix("www.").orEmpty()
                val pathTail = uri.rawPath.orEmpty().trim('/').substringAfterLast('/').take(18)
                when {
                    host.isNotBlank() && pathTail.isNotBlank() -> "$host/$pathTail"
                    host.isNotBlank() -> host
                    else -> url.take(24)
                }
            }.getOrDefault(url.take(24))
        }

        private fun extractGoalKeywords(goal: String): Set<String> =
            goal.lowercase()
                .replace(Regex("[^a-z0-9\\s]"), " ")
                .split(Regex("\\s+"))
                .filter { it.length >= 3 && it !in STOP_WORDS }
                .take(14)
                .toSet()

        private fun splitCandidateFacts(cleanText: String): List<String> =
            cleanText.split(Regex("(?<=[.!?])\\s+|\\n+"))
                .map { it.trim() }
                .filter { it.length in 20..260 }
                .distinct()

        private fun scoreRelevance(line: String, keywords: Set<String>): Int {
            if (keywords.isEmpty()) return 0
            val lower = line.lowercase()
            return keywords.count { lower.contains(it) }
        }

        private fun computeContentFingerprint(url: String, text: String): Int {
            val normalized = text.lowercase().replace(Regex("\\s+"), " ").trim().take(400)
            if (normalized.isEmpty()) return 0
            return "$url|$normalized".hashCode()
        }
    }
}

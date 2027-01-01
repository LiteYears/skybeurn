package de.baumann.browser.ai.research

import de.baumann.browser.ai.model.EvidenceRecord
import de.baumann.browser.ai.model.ExtractedFact
import de.baumann.browser.ai.model.ExtractionOutcome
import de.baumann.browser.ai.model.FailedOperationRecord
import de.baumann.browser.ai.model.ProductRecord
import de.baumann.browser.ai.model.ProductSpecField
import de.baumann.browser.ai.model.ResearchConstraints
import de.baumann.browser.ai.model.ResearchPhase
import de.baumann.browser.ai.model.TaskCompletionAudit
import de.baumann.browser.ai.model.TaskExecutionLedger
import de.baumann.browser.ai.model.VerificationStatus
import de.baumann.browser.ai.model.VisitedSource
import java.net.URI
import java.util.UUID

/**
 * Manages the persistent [TaskExecutionLedger], structured product research collection,
 * and explicit multi-website research phases (A through G).
 */
class ResearchOrchestrator(
    private val minDistinctSources: Int = 4,
    private val clock: () -> Long = { System.currentTimeMillis() }
) {
    private val searchEngineHosts = setOf(
        "google.com", "duckduckgo.com", "bing.com", "yahoo.com",
        "startpage.com", "search.brave.com", "brave.com", "ecosia.org",
        "qwant.com", "baidu.com", "metager.org"
    )

    private val officialManufacturerHosts = setOf(
        "store.google.com", "google.com", "samsung.com", "motorola.com",
        "oneplus.com", "mi.com", "xiaomi.com", "nothing.tech", "apple.com",
        "sony.com", "asus.com", "nokia.com", "hmd.com", "realme.com",
        "oppo.com", "vivo.com", "honor.com", "tcl.com"
    )

    data class ExtractionGateDecision(
        val allowed: Boolean,
        val reason: String = "",
        val recommendedAction: String = ""
    )

    private val extractionHashesByHost = mutableMapOf<String, MutableSet<Int>>()
    private val extractionQueriesByHost = mutableMapOf<String, MutableList<Set<String>>>()
    private val duplicateExtractionsByHost = mutableMapOf<String, Int>()
    private val consecutiveDuplicateContentByHost = mutableMapOf<String, Int>()

    var ledger: TaskExecutionLedger = TaskExecutionLedger()
        private set

    fun restore(persisted: TaskExecutionLedger?) {
        if (persisted != null && persisted.mainObjective.isNotBlank()) {
            val resolvedConstraints = if (!persisted.constraints.hasAny) {
                parseConstraints(persisted.mainObjective)
            } else {
                persisted.constraints
            }
            ledger = persisted.copy(constraints = resolvedConstraints)
            refreshNextDirective()
        }
    }

    fun startTask(goal: String) {
        extractionHashesByHost.clear()
        extractionQueriesByHost.clear()
        duplicateExtractionsByHost.clear()
        consecutiveDuplicateContentByHost.clear()
        val multiSite = isMultiSiteResearchGoal(goal)
        val constraints = parseConstraints(goal)
        val subtasks = if (multiSite) {
            ResearchPhase.entries.map { "${it.name}: ${it.label}" }
        } else {
            listOf("Complete objective: ${goal.take(120)}")
        }
        ledger = TaskExecutionLedger(
            mainObjective = goal,
            isMultiSiteResearch = multiSite,
            subtasks = subtasks,
            constraints = constraints,
            researchPhase = ResearchPhase.PHASE_A_SEARCH,
            updatedAt = clock()
        )
        refreshNextDirective()
    }

    fun clear() {
        extractionHashesByHost.clear()
        extractionQueriesByHost.clear()
        duplicateExtractionsByHost.clear()
        consecutiveDuplicateContentByHost.clear()
        ledger = TaskExecutionLedger(updatedAt = clock())
    }

    fun recordSourceVisited(
        url: String,
        title: String = "",
        tabIndex: Int = -1
    ) {
        if (url.isBlank() || url == "about:blank" || url.startsWith("chrome-error://")) return
        val host = extractHost(url)
        if (host.isBlank()) return

        val nextTabMap = ledger.tabSourceMap.toMutableMap()
        if (tabIndex >= 0) nextTabMap[tabIndex] = url

        // Do not count search engine result pages as opened research sources for Phase B.
        if (isSearchEngineUrl(url, host)) {
            ledger = ledger.copy(tabSourceMap = nextTabMap, updatedAt = clock())
            return
        }

        val existingIdx = ledger.visitedSources.indexOfFirst { it.url == url || (it.host == host && it.tabIndex == tabIndex && tabIndex >= 0) }
        val freshnessNote = detectSourceWarnings(ledger.mainObjective, ledger.constraints, url, title)
        val updatedSources = ledger.visitedSources.toMutableList()
        if (existingIdx >= 0) {
            val prev = updatedSources[existingIdx]
            updatedSources[existingIdx] = prev.copy(
                url = url,
                title = title.ifBlank { prev.title },
                tabIndex = if (tabIndex >= 0) tabIndex else prev.tabIndex,
                isOfficialManufacturer = prev.isOfficialManufacturer || isOfficialHost(host),
                freshnessNote = freshnessNote.ifBlank { prev.freshnessNote }
            )
        } else {
            updatedSources.add(
                VisitedSource(
                    url = url,
                    host = host,
                    title = title,
                    tabIndex = tabIndex,
                    contentInspected = false,
                    extractionCount = 0,
                    isOfficialManufacturer = isOfficialHost(host),
                    freshnessNote = freshnessNote
                )
            )
        }

        val nextCandidates = ledger.candidateUrls.filterNot { extractHost(it) == host || isDeadUrl(it) }
        ledger = ledger.copy(
            visitedSources = updatedSources,
            tabSourceMap = nextTabMap,
            candidateUrls = nextCandidates,
            updatedAt = clock()
        )
        recomputePhase()
        refreshNextDirective()
    }

    fun recordDeadUrl(url: String, reason: String) {
        val key = normalizeUrlKey(url)
        if (key.isBlank()) return
        val nextDead = ledger.deadUrls.toMutableMap()
        nextDead[key] = reason.take(80).ifBlank { "LOAD_ERROR" }
        val nextCandidates = ledger.candidateUrls.filterNot { normalizeUrlKey(it) == key }
        val nextSources = ledger.visitedSources.filterNot { normalizeUrlKey(it.url) == key && !it.contentInspected }
        ledger = ledger.copy(
            deadUrls = nextDead,
            candidateUrls = nextCandidates,
            visitedSources = nextSources,
            updatedAt = clock()
        )
        refreshNextDirective()
    }

    fun isDeadUrl(url: String): Boolean {
        val key = normalizeUrlKey(url)
        return key.isNotBlank() && key in ledger.deadUrls
    }

    /**
     * Marks a source as blocked (e.g. full-screen iframe paywall/consent wall) so it
     * never counts as inspected and is skipped in favor of untouched candidate domains.
     */
    fun recordSourceBlocked(url: String, reason: String) {
        val host = extractHost(url)
        val key = normalizeUrlKey(url)
        if (host.isBlank() || isSearchEngineUrl(url, host)) return
        val cleanReason = reason.take(60).ifBlank { "BLOCKED_OVERLAY" }
        val updatedSources = ledger.visitedSources.toMutableList()
        val idx = updatedSources.indexOfFirst { normalizeUrlKey(it.url) == key || it.host == host }
        if (idx >= 0) {
            val prev = updatedSources[idx]
            updatedSources[idx] = prev.copy(
                blockedReason = cleanReason,
                contentInspected = false
            )
        } else {
            updatedSources.add(
                VisitedSource(
                    url = url,
                    host = host,
                    contentInspected = false,
                    blockedReason = cleanReason,
                    isOfficialManufacturer = isOfficialHost(host)
                )
            )
        }
        val nextCandidates = ledger.candidateUrls.filterNot { extractHost(it) == host }
        ledger = ledger.copy(
            visitedSources = updatedSources,
            candidateUrls = nextCandidates,
            updatedAt = clock()
        )
        recomputePhase()
        refreshNextDirective()
    }

    /**
     * Stores extracted evidence outside the planner prompt context (metadata-only summary is shown in ledger).
     */
    fun recordEvidence(
        url: String,
        query: String = "",
        sectionAnchor: String = "",
        snippet: String
    ) {
        val host = extractHost(url)
        val cleanSnippet = snippet.replace(Regex("\\s+"), " ").trim().take(400)
        if (host.isBlank() || cleanSnippet.isBlank() || isSearchEngineUrl(url, host)) return
        val current = ledger.evidenceRecords.toMutableList()
        val duplicate = current.any { it.host == host && it.snippet.take(120).equals(cleanSnippet.take(120), ignoreCase = true) }
        if (duplicate) return
        current.add(
            EvidenceRecord(
                id = UUID.randomUUID().toString().take(8),
                sourceUrl = url.trim(),
                host = host,
                query = query.trim().take(80),
                sectionAnchor = sectionAnchor.trim().take(80),
                snippet = cleanSnippet,
                recordedAt = clock()
            )
        )
        while (current.size > 24) current.removeAt(0)
        ledger = ledger.copy(evidenceRecords = current, updatedAt = clock())
    }

    fun harvestCandidateUrls(rawUrls: List<String>) {
        if (rawUrls.isEmpty()) return
        val visitedHosts = ledger.distinctHosts
        val existingHosts = ledger.candidateUrls.map { extractHost(it) }.toMutableSet()
        val updated = ledger.candidateUrls.toMutableList()
        for (raw in rawUrls) {
            val clean = raw.trim()
            if (!clean.startsWith("http://") && !clean.startsWith("https://")) continue
            if (isDeadUrl(clean)) continue
            val host = extractHost(clean)
            if (host.isBlank() || isSearchEngineUrl(clean, host)) continue
            if (host in visitedHosts || host in existingHosts) continue
            // Skip common non-article utility/social links
            if (host in setOf("youtube.com", "youtu.be", "reddit.com", "facebook.com", "x.com", "twitter.com", "instagram.com", "tiktok.com", "pinterest.com", "linkedin.com")) continue
            existingHosts.add(host)
            updated.add(clean)
            if (updated.size >= 16) break
        }
        if (updated != ledger.candidateUrls) {
            ledger = ledger.copy(candidateUrls = updated, updatedAt = clock())
            refreshNextDirective()
        }
    }

    /**
     * Prevents getting trapped on blocked sources, repeated identical content,
     * or repeated near-duplicate queries — while still allowing distinct section
     * or missing-field extractions that return new information from an inspected source.
     */
    fun checkExtractionAllowed(url: String, query: String): ExtractionGateDecision {
        val host = extractHost(url)
        if (host.isBlank() || isSearchEngineUrl(url, host)) {
            return ExtractionGateDecision(allowed = true)
        }
        val queryTokens = normalizedQueryTokens(query)
        val priorQueries = extractionQueriesByHost[host].orEmpty()
        val isNearDuplicateQuery = queryTokens.isNotEmpty() && priorQueries.any { prev ->
            jaccardSimilarity(queryTokens, prev) >= NEAR_DUPLICATE_QUERY_THRESHOLD
        }
        val dupCount = duplicateExtractionsByHost[host] ?: 0
        val consecutiveDupContent = consecutiveDuplicateContentByHost[host] ?: 0
        val src = ledger.visitedSources.firstOrNull { it.host == host }
        if (src != null && src.isBlocked) {
            return ExtractionGateDecision(
                allowed = false,
                reason = "Source '$host' is blocked (${src.blockedReason}). Skip it and inspect another working domain.",
                recommendedAction = nextRequiredSourceAction()
            )
        }
        val needsMoreHosts = ledger.isMultiSiteResearch && ledger.inspectedHosts.size < minDistinctSources

        if (consecutiveDupContent >= 2) {
            val guidance = if (ledger.isMultiSiteResearch) {
                nextRequiredSourceAction()
            } else {
                "Stop re-extracting the same text — use the LATEST EXTRACTED CONTENT already returned in your prompt, try a different heading/offset, or call `complete_task`."
            }
            return ExtractionGateDecision(
                allowed = false,
                reason = if (ledger.isMultiSiteResearch) {
                    "Source '$host' returned identical duplicate content ${consecutiveDupContent}x in a row. Stop re-extracting here and move to another section or domain."
                } else {
                    "Identical content already extracted ${consecutiveDupContent}x on '$host'. Read the LATEST EXTRACTED CONTENT above instead of repeating."
                },
                recommendedAction = guidance
            )
        }
        if (ledger.isMultiSiteResearch && isNearDuplicateQuery && (dupCount >= 1 || (needsMoreHosts && src != null && src.contentInspected && !src.isOfficialManufacturer))) {
            return ExtractionGateDecision(
                allowed = false,
                reason = "Near-duplicate extraction query on '$host'. Use a different missing-field keyword or switch to another source.",
                recommendedAction = nextRequiredSourceAction()
            )
        }
        if (needsMoreHosts && src != null && src.contentInspected && !src.isOfficialManufacturer && src.extractionCount >= 8) {
            val hint = nextRequiredSourceAction()
            return ExtractionGateDecision(
                allowed = false,
                reason = "Source '$host' reached max safe extraction cap (${src.extractionCount}x) while distinct coverage is incomplete. Move to another domain to meet the $minDistinctSources-source requirement.",
                recommendedAction = hint
            )
        }
        return ExtractionGateDecision(allowed = true)
    }

    /**
     * Records an extraction attempt's content fingerprint and query tokens per host.
     * Distinguishes NEW_CONTENT, DUPLICATE_QUERY (same query, fresh content),
     * and DUPLICATE_CONTENT (identical extracted text).
     */
    fun recordExtractionAttemptDetailed(url: String, query: String, excerpt: String): ExtractionOutcome {
        val host = extractHost(url)
        if (host.isBlank()) return ExtractionOutcome.NEW_CONTENT
        val normalizedExcerpt = excerpt.replace(Regex("\\s+"), " ").trim().lowercase().take(500)
        val contentHash = normalizedExcerpt.hashCode()
        val seenHashes = extractionHashesByHost.getOrPut(host) { mutableSetOf() }
        val hashDup = normalizedExcerpt.isNotEmpty() && !seenHashes.add(contentHash)

        val queryTokens = normalizedQueryTokens(query)
        val seenQueries = extractionQueriesByHost.getOrPut(host) { mutableListOf() }
        val queryDup = queryTokens.isNotEmpty() && seenQueries.any {
            jaccardSimilarity(queryTokens, it) >= NEAR_DUPLICATE_QUERY_THRESHOLD
        }
        if (queryTokens.isNotEmpty() && !queryDup) {
            seenQueries.add(queryTokens)
            while (seenQueries.size > 24) seenQueries.removeAt(0)
        }

        return when {
            hashDup -> {
                consecutiveDuplicateContentByHost[host] = (consecutiveDuplicateContentByHost[host] ?: 0) + 1
                duplicateExtractionsByHost[host] = (duplicateExtractionsByHost[host] ?: 0) + 1
                ExtractionOutcome.DUPLICATE_CONTENT
            }
            queryDup -> {
                consecutiveDuplicateContentByHost[host] = 0
                duplicateExtractionsByHost[host] = (duplicateExtractionsByHost[host] ?: 0) + 1
                ExtractionOutcome.DUPLICATE_QUERY
            }
            else -> {
                consecutiveDuplicateContentByHost[host] = 0
                ExtractionOutcome.NEW_CONTENT
            }
        }
    }

    /**
     * Legacy boolean wrapper returning true if the extraction was a duplicate content or duplicate query.
     */
    fun recordExtractionAttempt(url: String, query: String, excerpt: String): Boolean =
        recordExtractionAttemptDetailed(url, query, excerpt) != ExtractionOutcome.NEW_CONTENT

    /**
     * Marks a website as inspected ONLY after its actual content has been accessed/extracted.
     */
    fun recordContentInspected(url: String, title: String = "", tabIndex: Int = -1) {
        if (url.isBlank() || url == "about:blank") return
        val host = extractHost(url)
        if (host.isBlank() || isSearchEngineUrl(url, host)) return

        val updatedSources = ledger.visitedSources.toMutableList()
        val existingIdx = updatedSources.indexOfFirst { it.url == url || it.host == host }
        if (existingIdx >= 0) {
            val prev = updatedSources[existingIdx]
            updatedSources[existingIdx] = prev.copy(
                url = url,
                title = title.ifBlank { prev.title },
                tabIndex = if (tabIndex >= 0) tabIndex else prev.tabIndex,
                contentInspected = true,
                extractionCount = prev.extractionCount + 1,
                lastInspectedAt = clock(),
                isOfficialManufacturer = prev.isOfficialManufacturer || isOfficialHost(host)
            )
        } else {
            updatedSources.add(
                VisitedSource(
                    url = url,
                    host = host,
                    title = title,
                    tabIndex = tabIndex,
                    contentInspected = true,
                    extractionCount = 1,
                    lastInspectedAt = clock(),
                    isOfficialManufacturer = isOfficialHost(host)
                )
            )
        }
        ledger = ledger.copy(visitedSources = updatedSources, updatedAt = clock())
        recomputePhase()
        refreshNextDirective()
    }

    fun recordTabRemoved(tabIndex: Int) {
        val nextTabMap = ledger.tabSourceMap.toMutableMap().apply { remove(tabIndex) }
        val updatedSources = ledger.visitedSources.map {
            if (it.tabIndex == tabIndex) it.copy(tabIndex = -1) else it
        }
        ledger = ledger.copy(visitedSources = updatedSources, tabSourceMap = nextTabMap, updatedAt = clock())
        refreshNextDirective()
    }

    /**
     * Records a structured specification field for a product.
     * NEVER marks unknown, blank, placeholder, or evidence-less values as VERIFIED.
     */
    fun recordProductSpec(
        productName: String,
        fieldName: String,
        value: String,
        sourceUrl: String,
        evidenceText: String,
        requestedVerified: Boolean = false
    ): ProductSpecField {
        val cleanProduct = productName.trim()
        val normalizedField = ProductRecord.normalizeFieldName(fieldName)
        val cleanVal = value.trim()
        val cleanUrl = sourceUrl.trim()
        val cleanEvidence = evidenceText.trim()

        val host = extractHost(cleanUrl)
        val isSearchSrc = cleanUrl.isNotBlank() && isSearchEngineUrl(cleanUrl, host)
        val isDeadSrc = cleanUrl.isNotBlank() && isDeadUrl(cleanUrl)
        val isOfficialSrc = isOfficialHost(host)
        val hostInspected = ledger.visitedSources.any { it.host == host && it.contentInspected }
        val corroborated = evidenceCorroboratesValue(cleanVal, cleanEvidence)

        val status = when {
            cleanVal.isBlank() || ProductSpecField.isPlaceholderValue(cleanVal) || isDeadSrc -> VerificationStatus.PENDING
            isSearchSrc -> VerificationStatus.UNVERIFIED
            requestedVerified && cleanUrl.isNotBlank() && corroborated && (isOfficialSrc || hostInspected) -> VerificationStatus.VERIFIED
            else -> VerificationStatus.UNVERIFIED
        }

        val spec = ProductSpecField(
            value = cleanVal,
            sourceUrl = cleanUrl,
            evidenceText = cleanEvidence,
            verificationStatus = status
        )

        if (cleanProduct.isBlank() || normalizedField !in ProductRecord.REQUIRED_SPEC_FIELDS) {
            return spec
        }

        val records = ledger.productRecords.toMutableList()
        val idx = records.indexOfFirst { it.name.equals(cleanProduct, ignoreCase = true) }
        val existing = if (idx >= 0) records[idx] else ProductRecord(name = cleanProduct)
        val nextOfficial = if (isOfficialHost(extractHost(cleanUrl))) cleanUrl else existing.officialSourceUrl
        val merged = existing.withField(normalizedField, spec).copy(officialSourceUrl = nextOfficial)
        val updated = validateProductConstraints(merged, ledger.constraints)
        if (idx >= 0) records[idx] = updated else records.add(updated)

        val facts = ledger.extractedFacts.toMutableList()
        if (spec.isKnown) {
            facts.removeAll { it.key.equals("$cleanProduct.$normalizedField", ignoreCase = true) }
            facts.add(
                ExtractedFact(
                    id = UUID.randomUUID().toString(),
                    key = "$cleanProduct.$normalizedField",
                    value = cleanVal,
                    sourceUrl = cleanUrl,
                    evidenceText = cleanEvidence,
                    verificationStatus = status,
                    recordedAt = clock()
                )
            )
        }

        val missing = recomputeMissingInfo(records)
        ledger = ledger.copy(
            productRecords = records,
            extractedFacts = facts,
            missingInfo = missing,
            updatedAt = clock()
        )
        recomputePhase()
        refreshNextDirective()
        return spec
    }

    fun recordFact(
        key: String,
        value: String,
        sourceUrl: String,
        evidenceText: String = "",
        verified: Boolean = false
    ) {
        val cleanKey = key.trim()
        val cleanVal = value.trim()
        if (cleanKey.isBlank() || cleanVal.isBlank()) return
        val effectiveStatus = when {
            ProductSpecField.isPlaceholderValue(cleanVal) -> VerificationStatus.PENDING
            verified && sourceUrl.isNotBlank() && evidenceText.isNotBlank() -> VerificationStatus.VERIFIED
            else -> VerificationStatus.UNVERIFIED
        }
        val facts = ledger.extractedFacts.toMutableList()
        facts.removeAll { it.key.equals(cleanKey, ignoreCase = true) }
        facts.add(
            ExtractedFact(
                id = UUID.randomUUID().toString(),
                key = cleanKey,
                value = cleanVal,
                sourceUrl = sourceUrl.trim(),
                evidenceText = evidenceText.trim(),
                verificationStatus = effectiveStatus,
                recordedAt = clock()
            )
        )
        ledger = ledger.copy(extractedFacts = facts, updatedAt = clock())
    }

    fun recordFailedOperation(actionSignature: String, actionName: String, reason: String) {
        val list = ledger.failedOperations.toMutableList()
        val idx = list.indexOfFirst { it.actionSignature == actionSignature }
        if (idx >= 0) {
            val prev = list[idx]
            list[idx] = prev.copy(
                reason = reason.take(180),
                recoveryAttempts = prev.recoveryAttempts + 1,
                lastFailedAt = clock(),
                resolved = false
            )
        } else {
            list.add(
                FailedOperationRecord(
                    actionSignature = actionSignature,
                    actionName = actionName,
                    reason = reason.take(180),
                    recoveryAttempts = 1,
                    lastFailedAt = clock(),
                    resolved = false
                )
            )
        }
        while (list.size > 40) list.removeAt(0)
        ledger = ledger.copy(failedOperations = list, updatedAt = clock())
    }

    fun markOperationResolved(actionSignature: String) {
        val updated = ledger.failedOperations.map {
            if (it.actionSignature == actionSignature) it.copy(resolved = true) else it
        }
        ledger = ledger.copy(failedOperations = updated, updatedAt = clock())
    }

    fun markSubtaskCompleted(subtask: String) {
        val clean = subtask.trim()
        if (clean.isBlank()) return
        if (clean !in ledger.completedSubtasks) {
            ledger = ledger.copy(
                completedSubtasks = ledger.completedSubtasks + clean,
                updatedAt = clock()
            )
        }
    }

    fun updateBudgetCounters(counters: de.baumann.browser.ai.model.BudgetCounters) {
        ledger = ledger.copy(budgetCounters = counters, updatedAt = clock())
    }

    fun markReportCompleted() {
        val completed = (ledger.completedPhases + ResearchPhase.PHASE_G_REPORT).distinct().sortedBy { it.order }
        ledger = ledger.copy(
            researchPhase = ResearchPhase.PHASE_G_REPORT,
            completedPhases = completed,
            updatedAt = clock()
        )
    }

    /**
     * Generates targeted missing-field search queries instead of requesting full-article re-extractions.
     * Excludes products rejected by purchasing constraints.
     */
    fun buildMissingFieldQueries(): List<String> = buildList {
        for (record in ledger.qualifyingProducts) {
            for (field in record.missingFields()) {
                add("${record.name} $field official specs")
            }
        }
    }

    /**
     * Computes factual task completion readiness strictly from verified ledger state,
     * never from reaching the end of a planner workflow.
     */
    fun auditCompletionReadiness(): TaskCompletionAudit {
        val qualifying = ledger.qualifyingProducts
        val rejected = ledger.rejectedProducts
        val inspectedCount = ledger.inspectedHosts.size
        val constraints = ledger.constraints
        val hasOfficialSource = ledger.visitedSources.any { it.isOfficialManufacturer && it.contentInspected } ||
            qualifying.any { it.officialSourceUrl.isNotBlank() }

        val verifiedUnderBudgetCount = if (constraints.maxPrice != null) {
            qualifying.count { p ->
                p.price.isVerified && (p.parsedPriceAmount()?.let { it <= constraints.maxPrice } == true)
            }
        } else {
            qualifying.count { it.price.isVerified }
        }

        val missingReasons = buildList {
            if (ledger.isMultiSiteResearch && inspectedCount < minDistinctSources) {
                add("Only $inspectedCount/$minDistinctSources distinct sources inspected")
            }
            if (qualifying.isEmpty()) {
                add("No qualifying products registered in research ledger (products=0)")
            } else if (qualifying.size < constraints.minProductCount) {
                add("Only ${qualifying.size}/${constraints.minProductCount} qualifying product(s) registered")
            }
            if (constraints.maxPrice != null && verifiedUnderBudgetCount == 0) {
                add("No qualifying product has a verified price <= ${constraints.currencySymbol}${formatAmount(constraints.maxPrice)}")
            }
            if (ledger.isMultiSiteResearch && !hasOfficialSource) {
                add("No official manufacturer source inspected/verified")
            }
        }

        return TaskCompletionAudit(
            passed = missingReasons.isEmpty(),
            qualifyingProductCount = qualifying.size,
            verifiedUnderBudgetCount = verifiedUnderBudgetCount,
            rejectedProductCount = rejected.size,
            inspectedSourceCount = inspectedCount,
            hasOfficialSource = hasOfficialSource,
            missingReasons = missingReasons
        )
    }

    /**
     * Builds a structured comparison table/report honoring exact verification statuses
     * and constraint rejections.
     */
    fun generateComparisonReport(): String {
        val audit = auditCompletionReadiness()
        val sb = StringBuilder()
        sb.appendLine("# Research Comparison Report")
        sb.appendLine("Objective: ${ledger.mainObjective}")
        if (ledger.constraints.hasAny) {
            sb.appendLine("Constraints: ${ledger.constraints.summary()}")
        }
        sb.appendLine("Completion Audit: ${if (audit.passed) "PASSED" else "INCOMPLETE (${audit.missingSummary})"}")
        sb.appendLine("Distinct Sources Opened: ${ledger.distinctHosts.size} | Inspected: ${ledger.inspectedHosts.size} | Blocked: ${ledger.blockedSources.size}")
        if (ledger.blockedSources.isNotEmpty()) {
            sb.appendLine("Blocked Sources (excluded): ${ledger.blockedSources.joinToString(", ") { "${it.host} (${it.blockedReason})" }}")
        }
        val staleSources = ledger.visitedSources.filter { it.freshnessNote.contains("STALE_YEAR") }
        if (staleSources.isNotEmpty()) {
            sb.appendLine("Freshness Warnings: ${staleSources.joinToString("; ") { "${it.host}: ${it.freshnessNote}" }}")
        }
        val scopeMismatchSources = ledger.visitedSources.filter { it.freshnessNote.contains("SCOPE_MISMATCH") && !it.freshnessNote.contains("STALE_YEAR") }
        if (scopeMismatchSources.isNotEmpty()) {
            sb.appendLine("Scope Warnings: ${scopeMismatchSources.joinToString("; ") { "${it.host}: ${it.freshnessNote}" }}")
        }
        sb.appendLine()
        if (ledger.productRecords.isEmpty()) {
            sb.appendLine("No structured product records collected.")
        } else {
            val qualifying = ledger.qualifyingProducts
            val rejected = ledger.rejectedProducts
            if (qualifying.isNotEmpty()) {
                qualifying.forEach { p ->
                    sb.appendLine("## ${p.name}")
                    ProductRecord.REQUIRED_SPEC_FIELDS.forEach { field ->
                        val spec = p.fieldByName(field)
                        if (spec == null || !spec.isKnown) {
                            sb.appendLine("- $field: MISSING [PENDING]")
                        } else {
                            val badge = if (spec.isVerified) "[VERIFIED]" else "[UNVERIFIED]"
                            val src = if (spec.sourceUrl.isNotBlank()) " (${spec.sourceUrl})" else ""
                            sb.appendLine("- $field: ${spec.value} $badge$src")
                        }
                    }
                    if (p.officialSourceUrl.isNotBlank()) {
                        sb.appendLine("- official_source: ${p.officialSourceUrl}")
                    }
                    sb.appendLine()
                }
            }
            if (rejected.isNotEmpty()) {
                sb.appendLine("## Rejected (Failed Constraints)")
                rejected.forEach { p ->
                    sb.appendLine("- ${p.name}: [REJECTED: ${p.constraintStatus}] ${p.rejectedReason}")
                }
                sb.appendLine()
            }
        }
        val missing = ledger.missingInfo
        if (missing.isNotEmpty()) {
            sb.appendLine("Unresolved missing fields: ${missing.joinToString("; ")}")
        }
        return sb.toString().trim()
    }

    internal fun recomputePhase(): ResearchPhase {
        if (!ledger.isMultiSiteResearch) return ledger.researchPhase

        val completed = ledger.completedPhases.toMutableSet()
        val distinctCount = ledger.distinctHosts.size
        val inspectedCount = ledger.inspectedHosts.size
        val qualifying = ledger.qualifyingProducts
        val hasProducts = qualifying.isNotEmpty()
        val hasMissingFields = qualifying.any { it.missingFields().isNotEmpty() }
        val hasOfficialSource = ledger.visitedSources.any { it.isOfficialManufacturer && it.contentInspected } ||
            qualifying.any { it.officialSourceUrl.isNotBlank() }
        val allVerified = hasProducts && qualifying.all {
            it.missingFields().isEmpty() && it.unverifiedFields().isEmpty()
        }
        val audit = auditCompletionReadiness()

        val nextPhase = when {
            distinctCount == 0 -> ResearchPhase.PHASE_A_SEARCH
            distinctCount < minDistinctSources -> {
                completed.add(ResearchPhase.PHASE_A_SEARCH)
                ResearchPhase.PHASE_B_OPEN_SOURCES
            }
            inspectedCount < minDistinctSources -> {
                completed.add(ResearchPhase.PHASE_A_SEARCH)
                completed.add(ResearchPhase.PHASE_B_OPEN_SOURCES)
                ResearchPhase.PHASE_C_INSPECT_SOURCES
            }
            !hasProducts -> {
                completed.addAll(listOf(ResearchPhase.PHASE_A_SEARCH, ResearchPhase.PHASE_B_OPEN_SOURCES, ResearchPhase.PHASE_C_INSPECT_SOURCES))
                ResearchPhase.PHASE_D_IDENTIFY_GAPS
            }
            hasMissingFields && !hasOfficialSource -> {
                completed.addAll(
                    listOf(
                        ResearchPhase.PHASE_A_SEARCH,
                        ResearchPhase.PHASE_B_OPEN_SOURCES,
                        ResearchPhase.PHASE_C_INSPECT_SOURCES,
                        ResearchPhase.PHASE_D_IDENTIFY_GAPS
                    )
                )
                ResearchPhase.PHASE_E_FILL_GAPS
            }
            hasMissingFields -> {
                completed.addAll(
                    listOf(
                        ResearchPhase.PHASE_A_SEARCH,
                        ResearchPhase.PHASE_B_OPEN_SOURCES,
                        ResearchPhase.PHASE_C_INSPECT_SOURCES,
                        ResearchPhase.PHASE_D_IDENTIFY_GAPS
                    )
                )
                ResearchPhase.PHASE_E_FILL_GAPS
            }
            !allVerified || !audit.passed -> {
                completed.addAll(
                    listOf(
                        ResearchPhase.PHASE_A_SEARCH,
                        ResearchPhase.PHASE_B_OPEN_SOURCES,
                        ResearchPhase.PHASE_C_INSPECT_SOURCES,
                        ResearchPhase.PHASE_D_IDENTIFY_GAPS,
                        ResearchPhase.PHASE_E_FILL_GAPS
                    )
                )
                ResearchPhase.PHASE_F_VERIFY_SPECS
            }
            else -> {
                completed.addAll(
                    listOf(
                        ResearchPhase.PHASE_A_SEARCH,
                        ResearchPhase.PHASE_B_OPEN_SOURCES,
                        ResearchPhase.PHASE_C_INSPECT_SOURCES,
                        ResearchPhase.PHASE_D_IDENTIFY_GAPS,
                        ResearchPhase.PHASE_E_FILL_GAPS,
                        ResearchPhase.PHASE_F_VERIFY_SPECS
                    )
                )
                ResearchPhase.PHASE_G_REPORT
            }
        }

        // Never regress back to an already-completed phase, except when completion audit fails.
        val resolvedPhase = if (nextPhase.order < ledger.researchPhase.order && nextPhase in completed && audit.passed) {
            ledger.researchPhase
        } else {
            nextPhase
        }

        val completedSubtasks = ledger.completedSubtasks.toMutableSet()
        completed.forEach { phase ->
            completedSubtasks.add("${phase.name}: ${phase.label}")
        }

        ledger = ledger.copy(
            researchPhase = resolvedPhase,
            completedPhases = completed.sortedBy { it.order },
            completedSubtasks = completedSubtasks.toList(),
            updatedAt = clock()
        )
        return resolvedPhase
    }

    private fun recomputeMissingInfo(records: List<ProductRecord>): List<String> = buildList {
        for (r in records.filter { !it.isRejected }) {
            val missing = r.missingFields()
            if (missing.isNotEmpty()) {
                add("${r.name}: missing ${missing.joinToString(", ")}")
            }
        }
    }

    fun nextRequiredSourceAction(): String {
        if (!ledger.isMultiSiteResearch) return ""
        val uninspectedOpen = ledger.uninspectedSources.firstOrNull { it.tabIndex >= 0 }
        if (uninspectedOpen != null) {
            return "Switch to tab #${uninspectedOpen.tabIndex} (${uninspectedOpen.host}) and run find_in_document or extract_page_content."
        }
        if (ledger.inspectedHosts.size < minDistinctSources) {
            val blockedHosts = ledger.blockedSources.map { it.host }.toSet()
            val nextCandidate = ledger.candidateUrls.firstOrNull {
                !isDeadUrl(it) && extractHost(it) !in ledger.distinctHosts && extractHost(it) !in blockedHosts
            }
            if (nextCandidate != null) {
                val nextHost = extractHost(nextCandidate)
                return "OPEN new_tab('$nextCandidate') to inspect untouched domain '$nextHost' (${ledger.inspectedHosts.size}/$minDistinctSources inspected)."
            }
            return "Search for alternative working websites (have ${ledger.inspectedHosts.size}/$minDistinctSources inspected; skip ${ledger.deadUrls.size} dead & ${blockedHosts.size} blocked source(s))."
        }
        val constraints = ledger.constraints
        if (ledger.qualifyingProducts.isEmpty()) {
            val constraintLabel = constraints.summary().ifBlank { "task requirements" }
            return "Call record_product_spec for qualifying products matching constraints ($constraintLabel) before completing."
        }
        val gapQueries = buildMissingFieldQueries()
        if (gapQueries.isNotEmpty()) {
            return "Search specifically for missing field: '${gapQueries.first()}' (prefer official manufacturer page)."
        }
        val unverified = ledger.qualifyingProducts.firstOrNull { it.unverifiedFields().isNotEmpty() }
        if (unverified != null) {
            return "Verify ${unverified.name} field(s) [${unverified.unverifiedFields().joinToString(", ")}] against an official manufacturer page with matching evidence text."
        }
        val maxPrice = constraints.maxPrice
        if (maxPrice != null && ledger.qualifyingProducts.none { it.price.isVerified && (it.parsedPriceAmount()?.let { p -> p <= maxPrice } == true) }) {
            return "Verify a qualifying product price <= ${constraints.currencySymbol}${formatAmount(maxPrice)} with official source URL and verbatim evidence."
        }
        if (ledger.visitedSources.none { it.isOfficialManufacturer && it.contentInspected } &&
            ledger.qualifyingProducts.none { it.officialSourceUrl.isNotBlank() }
        ) {
            val firstProduct = ledger.qualifyingProducts.first().name
            return "Search and inspect an official manufacturer page for '$firstProduct' to verify specifications."
        }
        return "Call get_research_status and complete_task with the final comparison report."
    }

    private fun detectSourceWarnings(
        objective: String,
        constraints: ResearchConstraints,
        url: String,
        title: String
    ): String {
        val warnings = mutableListOf<String>()
        val goalYears = YEAR_REGEX.findAll(objective).mapNotNull { it.value.toIntOrNull() }.toSet()
        val targetYear = goalYears.maxOrNull()
        val combined = "$title $url"
        if (targetYear != null) {
            val sourceYears = YEAR_REGEX.findAll(combined).mapNotNull { it.value.toIntOrNull() }.toSet()
            if (sourceYears.isNotEmpty() && targetYear !in sourceYears) {
                val newestSourceYear = sourceYears.filter { it < targetYear }.maxOrNull()
                if (newestSourceYear != null) {
                    warnings.add("STALE_YEAR:$newestSourceYear vs $targetYear")
                }
            }
        }
        if (constraints.maxPrice != null) {
            val host = extractHost(url)
            val lower = combined.lowercase()
            val looksLikeGeneralList = GENERAL_LIST_REGEX.containsMatchIn(lower)
            val hasBudgetSignal = BUDGET_SIGNAL_REGEX.containsMatchIn(lower) ||
                PRICE_IN_TITLE_REGEX.findAll(lower).any { match ->
                    match.groupValues[1].replace(",", "").toDoubleOrNull()?.let { it <= constraints.maxPrice } == true
                }
            if (looksLikeGeneralList && !hasBudgetSignal && !isOfficialHost(host)) {
                warnings.add("SCOPE_MISMATCH:not-budget")
            }
        }
        return warnings.joinToString("; ")
    }

    private fun normalizedQueryTokens(query: String): Set<String> {
        val trimmed = query.trim().lowercase()
        if (PAGE_OFFSET_QUERY_REGEX.matches(trimmed)) {
            return setOf(trimmed)
        }
        return DocumentExtractionRouter.extractKeywords(query).toSet()
    }

    private fun refreshNextDirective() {
        val directive = nextRequiredSourceAction()
        if (directive != ledger.nextDirective) {
            ledger = ledger.copy(nextDirective = directive, updatedAt = clock())
        }
    }

    fun evidenceCorroboratesValue(value: String, evidenceText: String): Boolean {
        val valClean = value.trim().lowercase()
        val evClean = evidenceText.trim().lowercase()
        if (valClean.isBlank() || evClean.isBlank()) return false
        if (evClean.contains(valClean)) return true
        val valNumbers = Regex("""\d+(?:\.\d+)?""").findAll(valClean.replace(",", "")).map { it.value }.toList()
        val evNormalized = evClean.replace(",", "")
        if (valNumbers.isNotEmpty()) {
            return valNumbers.all { evNormalized.contains(it) }
        }
        val tokens = valClean.split(Regex("""[^\p{L}\p{N}]+""")).filter { it.length >= 3 }
        if (tokens.isEmpty()) return false
        val hits = tokens.count { evClean.contains(it) }
        return hits >= kotlin.math.ceil(tokens.size * 0.6).toInt().coerceAtLeast(1)
    }

    private fun jaccardSimilarity(a: Set<String>, b: Set<String>): Double {
        if (a.isEmpty() || b.isEmpty()) return 0.0
        val inter = a.intersect(b).size.toDouble()
        val union = a.union(b).size.toDouble()
        return if (union == 0.0) 0.0 else inter / union
    }

    fun isSearchEngineUrl(url: String, host: String = extractHost(url)): Boolean {
        if (host in searchEngineHosts) return true
        val lower = url.lowercase()
        return (host.endsWith("google.com") && !host.startsWith("store.")) &&
            (lower.contains("/search?") || lower.endsWith("/") || lower.contains("/url?"))
    }

    fun isOfficialHost(host: String): Boolean {
        if (host.isBlank()) return false
        return officialManufacturerHosts.any { host == it || host.endsWith(".$it") }
    }

    companion object {
        internal const val NEAR_DUPLICATE_QUERY_THRESHOLD = 0.78

        private val YEAR_REGEX = Regex("""\b(202[0-9]|203[0-5])\b""")
        private val MAX_PRICE_REGEX = Regex(
            """(?:under|below|less\s+than|max(?:imum)?|up\s+to|budget(?:\s+of)?|<=?)\s*([$€£])?\s*(\d{2,5}(?:[.,]\d{1,2})?)""",
            RegexOption.IGNORE_CASE
        )
        private val PRODUCT_COUNT_REGEX = Regex(
            """\b(two|three|four|five|six|[2-6])[\s-]+(?:best\s+)?(?:android\s+|budget\s+|cheap\s+)?(?:phones?|smartphones?|devices?|models?|products?|laptops?|tablets?)\b""",
            RegexOption.IGNORE_CASE
        )
        private val FOLDABLE_REGEX = Regex("""\b(fold\d*|flip\d*|razr\s+ultra|galaxy\s+z|z\s+fold|z\s+flip)\b""", RegexOption.IGNORE_CASE)
        private val FLAGSHIP_REGEX = Regex("""\b(s2\d\s+ultra|ultra\b|pro\s+max\b)\b""", RegexOption.IGNORE_CASE)
        private val NON_ANDROID_REGEX = Regex("""\b(iphone|ios\b|ipad)\b""", RegexOption.IGNORE_CASE)
        private val GENERAL_LIST_REGEX = Regex("""\b(best\s+(?:android\s+)?phones?|best\s+smartphones?|top\s+phones?)\b""", RegexOption.IGNORE_CASE)
        private val BUDGET_SIGNAL_REGEX = Regex("""\b(budget|cheap|under|affordable|inexpensive|mid-?range|value|sub-?\$?\d{2,3})\b""", RegexOption.IGNORE_CASE)
        private val PRICE_IN_TITLE_REGEX = Regex("""[$€£]\s*(\d{2,4}(?:,\d{3})?)""")
        private val PAGE_OFFSET_QUERY_REGEX = Regex("""^page:\d+$""")

        fun formatAmount(amount: Double): String =
            if (amount % 1.0 == 0.0) amount.toInt().toString() else amount.toString()

        fun parseConstraints(goal: String): ResearchConstraints {
            val lower = goal.lowercase()
            val priceMatch = MAX_PRICE_REGEX.find(goal)
            val currencySymbol = priceMatch?.groupValues?.getOrNull(1)?.takeIf { it.isNotBlank() } ?: "$"
            val maxPrice = priceMatch?.groupValues?.getOrNull(2)?.replace(",", "")?.toDoubleOrNull()
            val targetYear = YEAR_REGEX.findAll(goal).mapNotNull { it.value.toIntOrNull() }.maxOrNull()
            val requiredCategory = when {
                lower.contains("android") -> "android"
                lower.contains("iphone") || lower.contains("ios ") -> "ios"
                else -> ""
            }
            val asksForFoldable = lower.contains("foldable") || lower.contains("fold ") || lower.contains("flip ")
            val excludeFoldables = maxPrice != null && maxPrice <= 450.0 && !asksForFoldable
            val countToken = PRODUCT_COUNT_REGEX.find(lower)?.groupValues?.getOrNull(1)
            val minProductCount = when (countToken) {
                "two", "2" -> 2
                "three", "3" -> 3
                "four", "4" -> 4
                "five", "5" -> 5
                "six", "6" -> 6
                else -> 1
            }
            return ResearchConstraints(
                maxPrice = maxPrice,
                currencySymbol = currencySymbol,
                targetYear = targetYear,
                requiredCategory = requiredCategory,
                excludeFoldables = excludeFoldables,
                minProductCount = minProductCount
            )
        }

        fun validateProductConstraints(
            record: ProductRecord,
            constraints: ResearchConstraints
        ): ProductRecord {
            if (!constraints.hasAny) {
                return record.copy(constraintStatus = "OK", rejectedReason = "")
            }
            val parsedPrice = record.parsedPriceAmount()
            if (constraints.maxPrice != null && parsedPrice != null && parsedPrice > constraints.maxPrice) {
                return record.copy(
                    constraintStatus = "VIOLATES_MAX_PRICE",
                    rejectedReason = "Price ${constraints.currencySymbol}${formatAmount(parsedPrice)} exceeds max ${constraints.currencySymbol}${formatAmount(constraints.maxPrice)}"
                )
            }
            if (constraints.excludeFoldables && FOLDABLE_REGEX.containsMatchIn(record.name)) {
                return record.copy(
                    constraintStatus = "WRONG_CATEGORY",
                    rejectedReason = "Foldable device excluded under budget constraint"
                )
            }
            if (constraints.maxPrice != null && constraints.maxPrice <= 450.0 && FLAGSHIP_REGEX.containsMatchIn(record.name)) {
                return record.copy(
                    constraintStatus = "WRONG_CATEGORY",
                    rejectedReason = "Flagship Ultra/Pro Max excluded under budget constraint"
                )
            }
            if (constraints.requiredCategory == "android" && NON_ANDROID_REGEX.containsMatchIn(record.name)) {
                return record.copy(
                    constraintStatus = "WRONG_CATEGORY",
                    rejectedReason = "Non-Android device"
                )
            }
            return record.copy(constraintStatus = "OK", rejectedReason = "")
        }

        fun isMultiSiteResearchGoal(goal: String): Boolean {
            val lower = goal.lowercase()
            val researchSignals = listOf("compare", "comparison", "best ", "research", "multiple", "sources", "websites", "specs", "specifications", "under $", "under £", "under €")
            return researchSignals.count { lower.contains(it) } >= 2 ||
                Regex("""\b(?:compare|research)\b.*\b(?:phones?|laptops?|tablets?|products?|smartphones?|devices?)\b""").containsMatchIn(lower)
        }

        fun normalizeUrlKey(rawUrl: String): String {
            val trimmed = rawUrl.trim()
            if (trimmed.isBlank()) return ""
            return runCatching {
                val uri = URI(if ("://" !in trimmed) "https://$trimmed" else trimmed)
                val host = uri.host?.lowercase()?.removePrefix("www.").orEmpty()
                val path = uri.path?.trimEnd('/').orEmpty()
                val query = uri.query?.takeIf { it.isNotBlank() }?.let { "?$it" }.orEmpty()
                if (host.isBlank()) trimmed.lowercase().trimEnd('/') else "https://$host$path$query"
            }.getOrDefault(trimmed.lowercase().substringBefore('#').trimEnd('/'))
        }

        fun extractHost(rawUrl: String): String {
            if (rawUrl.isBlank()) return ""
            val normalized = if ("://" !in rawUrl) "https://$rawUrl" else rawUrl
            return runCatching {
                URI(normalized).host?.lowercase()?.removePrefix("www.").orEmpty()
            }.getOrDefault("")
        }
    }
}

package de.baumann.browser.ai.research

import de.baumann.browser.ai.model.EvidenceRecord
import de.baumann.browser.ai.model.ExtractedFact
import de.baumann.browser.ai.model.FailedOperationRecord
import de.baumann.browser.ai.model.ProductRecord
import de.baumann.browser.ai.model.ProductSpecField
import de.baumann.browser.ai.model.ResearchPhase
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

    var ledger: TaskExecutionLedger = TaskExecutionLedger()
        private set

    fun restore(persisted: TaskExecutionLedger?) {
        if (persisted != null && persisted.mainObjective.isNotBlank()) {
            ledger = persisted
            refreshNextDirective()
        }
    }

    fun startTask(goal: String) {
        extractionHashesByHost.clear()
        extractionQueriesByHost.clear()
        duplicateExtractionsByHost.clear()
        val multiSite = isMultiSiteResearchGoal(goal)
        val subtasks = if (multiSite) {
            ResearchPhase.entries.map { "${it.name}: ${it.label}" }
        } else {
            listOf("Complete objective: ${goal.take(120)}")
        }
        ledger = TaskExecutionLedger(
            mainObjective = goal,
            isMultiSiteResearch = multiSite,
            subtasks = subtasks,
            researchPhase = ResearchPhase.PHASE_A_SEARCH,
            updatedAt = clock()
        )
        refreshNextDirective()
    }

    fun clear() {
        extractionHashesByHost.clear()
        extractionQueriesByHost.clear()
        duplicateExtractionsByHost.clear()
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
        val freshnessNote = detectFreshnessMismatch(ledger.mainObjective, url, title)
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
     * Prevents getting trapped on a single already-inspected non-official host
     * or looping on near-duplicate extractions before distinct source diversity is met.
     */
    fun checkExtractionAllowed(url: String, query: String): ExtractionGateDecision {
        val host = extractHost(url)
        if (host.isBlank() || isSearchEngineUrl(url, host)) {
            return ExtractionGateDecision(allowed = true)
        }
        val queryTokens = DocumentExtractionRouter.extractKeywords(query).toSet()
        val priorQueries = extractionQueriesByHost[host].orEmpty()
        val isNearDuplicateQuery = queryTokens.isNotEmpty() && priorQueries.any { prev ->
            jaccardSimilarity(queryTokens, prev) >= 0.70
        }
        val dupCount = duplicateExtractionsByHost[host] ?: 0
        val src = ledger.visitedSources.firstOrNull { it.host == host }
        if (src != null && src.isBlocked) {
            return ExtractionGateDecision(
                allowed = false,
                reason = "Source '$host' is blocked (${src.blockedReason}). Skip it and inspect another working domain.",
                recommendedAction = nextRequiredSourceAction()
            )
        }
        val needsMoreHosts = ledger.isMultiSiteResearch && ledger.inspectedHosts.size < minDistinctSources

        if (needsMoreHosts && src != null && src.contentInspected && !src.isOfficialManufacturer) {
            if (isNearDuplicateQuery || dupCount >= 2 || src.extractionCount >= 3) {
                val hint = nextRequiredSourceAction()
                return ExtractionGateDecision(
                    allowed = false,
                    reason = "Source '$host' is already inspected (${src.extractionCount}x, duplicates=$dupCount). Leave this domain to meet the $minDistinctSources-source requirement.",
                    recommendedAction = hint
                )
            }
        }
        if (isNearDuplicateQuery && dupCount >= 1) {
            return ExtractionGateDecision(
                allowed = false,
                reason = "Near-duplicate extraction query on '$host'. Use a different missing-field keyword or switch to another source.",
                recommendedAction = nextRequiredSourceAction()
            )
        }
        return ExtractionGateDecision(allowed = true)
    }

    /**
     * Records an extraction attempt's content fingerprint and query tokens per host.
     * Returns true if the content or query is a duplicate/near-duplicate of a prior attempt on this host.
     */
    fun recordExtractionAttempt(url: String, query: String, excerpt: String): Boolean {
        val host = extractHost(url)
        if (host.isBlank()) return false
        val normalizedExcerpt = excerpt.replace(Regex("\\s+"), " ").trim().lowercase().take(500)
        val contentHash = normalizedExcerpt.hashCode()
        val seenHashes = extractionHashesByHost.getOrPut(host) { mutableSetOf() }
        val hashDup = normalizedExcerpt.isNotEmpty() && !seenHashes.add(contentHash)

        val queryTokens = DocumentExtractionRouter.extractKeywords(query).toSet()
        val seenQueries = extractionQueriesByHost.getOrPut(host) { mutableListOf() }
        val queryDup = queryTokens.isNotEmpty() && seenQueries.any { jaccardSimilarity(queryTokens, it) >= 0.70 }
        if (queryTokens.isNotEmpty() && !queryDup) {
            seenQueries.add(queryTokens)
            while (seenQueries.size > 16) seenQueries.removeAt(0)
        }

        val isDup = hashDup || queryDup
        if (isDup) {
            duplicateExtractionsByHost[host] = (duplicateExtractionsByHost[host] ?: 0) + 1
        }
        return isDup
    }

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
        val updated = existing.withField(normalizedField, spec).copy(officialSourceUrl = nextOfficial)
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
     */
    fun buildMissingFieldQueries(): List<String> = buildList {
        for (record in ledger.productRecords) {
            for (field in record.missingFields()) {
                add("${record.name} $field official specs")
            }
        }
    }

    /**
     * Builds a structured comparison table/report honoring exact verification statuses.
     */
    fun generateComparisonReport(): String {
        val sb = StringBuilder()
        sb.appendLine("# Research Comparison Report")
        sb.appendLine("Objective: ${ledger.mainObjective}")
        sb.appendLine("Distinct Sources Opened: ${ledger.distinctHosts.size} | Inspected: ${ledger.inspectedHosts.size} | Blocked: ${ledger.blockedSources.size}")
        if (ledger.blockedSources.isNotEmpty()) {
            sb.appendLine("Blocked Sources (excluded): ${ledger.blockedSources.joinToString(", ") { "${it.host} (${it.blockedReason})" }}")
        }
        val staleSources = ledger.visitedSources.filter { it.freshnessNote.isNotBlank() }
        if (staleSources.isNotEmpty()) {
            sb.appendLine("Freshness Warnings: ${staleSources.joinToString("; ") { "${it.host}: ${it.freshnessNote}" }}")
        }
        sb.appendLine()
        if (ledger.productRecords.isEmpty()) {
            sb.appendLine("No structured product records collected.")
        } else {
            ledger.productRecords.forEach { p ->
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
        val hasProducts = ledger.productRecords.isNotEmpty()
        val hasMissingFields = ledger.productRecords.any { it.missingFields().isNotEmpty() }
        val hasOfficialSource = ledger.visitedSources.any { it.isOfficialManufacturer && it.contentInspected }
        val allVerified = hasProducts && ledger.productRecords.all {
            it.missingFields().isEmpty() && it.unverifiedFields().isEmpty()
        }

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
            !allVerified -> {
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

        // Never regress back to an already-completed phase.
        val resolvedPhase = if (nextPhase.order < ledger.researchPhase.order && nextPhase in completed) {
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
        for (r in records) {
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
        val gapQueries = buildMissingFieldQueries()
        if (gapQueries.isNotEmpty()) {
            return "Search specifically for missing field: '${gapQueries.first()}' (prefer official manufacturer page)."
        }
        val unverified = ledger.productRecords.firstOrNull { it.unverifiedFields().isNotEmpty() }
        if (unverified != null) {
            return "Verify ${unverified.name} field(s) [${unverified.unverifiedFields().joinToString(", ")}] against an official manufacturer page with matching evidence text."
        }
        return "Call get_research_status and complete_task with the final comparison report."
    }

    private fun detectFreshnessMismatch(objective: String, url: String, title: String): String {
        val goalYears = YEAR_REGEX.findAll(objective).mapNotNull { it.value.toIntOrNull() }.toSet()
        val targetYear = goalYears.maxOrNull() ?: return ""
        val combined = "$title $url"
        val sourceYears = YEAR_REGEX.findAll(combined).mapNotNull { it.value.toIntOrNull() }.toSet()
        if (sourceYears.isEmpty() || targetYear in sourceYears) return ""
        val newestSourceYear = sourceYears.filter { it < targetYear }.maxOrNull() ?: return ""
        return "STALE_YEAR:$newestSourceYear vs $targetYear"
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
        private val YEAR_REGEX = Regex("""\b(202[0-9]|203[0-5])\b""")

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

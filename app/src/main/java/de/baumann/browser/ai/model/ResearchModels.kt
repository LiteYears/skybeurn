package de.baumann.browser.ai.model

/**
 * Explicit phases for multi-website product research orchestration.
 */
enum class ResearchPhase(val order: Int, val label: String) {
    PHASE_A_SEARCH(1, "Search and identify relevant sources"),
    PHASE_B_OPEN_SOURCES(2, "Open at least four distinct websites in separate tabs"),
    PHASE_C_INSPECT_SOURCES(3, "Inspect each source and collect product information"),
    PHASE_D_IDENTIFY_GAPS(4, "Identify missing specifications"),
    PHASE_E_FILL_GAPS(5, "Search for missing information and official manufacturer sources"),
    PHASE_F_VERIFY_SPECS(6, "Verify collected specifications"),
    PHASE_G_REPORT(7, "Generate the comparison report")
}

/**
 * Distinct document query/extraction intents so multi-entity research queries
 * are never confused with literal HTML heading searches.
 */
enum class DocumentQueryIntent(val toolName: String) {
    FIND_IN_DOCUMENT("find_in_document"),
    FIND_HEADING("find_heading"),
    EXTRACT_SECTION("extract_section"),
    EXTRACT_ELEMENT("extract_element"),
    EXTRACT_PAGE_CONTENT("extract_page_content")
}

/**
 * Granular scroll verification outcomes separating scroll mechanics,
 * DOM presence, viewport geometry, and actual overlay occlusion.
 */
enum class ScrollVerificationStatus {
    SCROLL_EXECUTION_FAILED,
    TARGET_NOT_FOUND,
    TARGET_OUTSIDE_VIEWPORT,
    TARGET_OCCLUDED,
    TARGET_VISIBLE
}

/**
 * Explicit termination reasons for condition-based idle waiting.
 */
enum class WaitTerminationReason {
    DOM_STABLE,
    LOAD_COMPLETE,
    NAVIGATION_CHANGED,
    TIMEOUT,
    NETWORK_STALLED,
    NO_WEBVIEW
}

/**
 * Independent tracked specification field for a researched product.
 * Unknown/missing/placeholder values must never be marked VERIFIED.
 */
data class ProductSpecField(
    val value: String = "",
    val sourceUrl: String = "",
    val evidenceText: String = "",
    val verificationStatus: VerificationStatus = VerificationStatus.PENDING
) {
    val isKnown: Boolean
        get() = value.isNotBlank() && !isPlaceholderValue(value)

    val isVerified: Boolean
        get() = isKnown &&
            sourceUrl.isNotBlank() &&
            evidenceText.isNotBlank() &&
            verificationStatus == VerificationStatus.VERIFIED

    companion object {
        private val PLACEHOLDERS = setOf(
            "unknown", "n/a", "na", "tbd", "none", "not specified",
            "not listed", "missing", "-", "--", "?"
        )

        fun isPlaceholderValue(raw: String): Boolean =
            raw.trim().lowercase() in PLACEHOLDERS
    }
}

/**
 * Parsed purchasing/research constraints that every candidate product must satisfy.
 */
data class ResearchConstraints(
    val maxPrice: Double? = null,
    val currencySymbol: String = "$",
    val targetYear: Int? = null,
    val requiredCategory: String = "",
    val excludeFoldables: Boolean = false,
    val minProductCount: Int = 1
) {
    val hasAny: Boolean
        get() = maxPrice != null || targetYear != null || requiredCategory.isNotBlank() || minProductCount > 1

    fun summary(): String = buildList {
        maxPrice?.let { add("maxPrice<=${currencySymbol}${if (it % 1.0 == 0.0) it.toInt() else it}") }
        targetYear?.let { add("year=$it") }
        if (requiredCategory.isNotBlank()) add("category=$requiredCategory")
        if (excludeFoldables) add("no-foldables")
        if (minProductCount > 1) add("minProducts=$minProductCount")
    }.joinToString(", ")
}

/**
 * Distinguishes new information from duplicate queries and duplicate extracted content.
 */
enum class ExtractionOutcome {
    NEW_CONTENT,
    DUPLICATE_QUERY,
    DUPLICATE_CONTENT
}

/**
 * Factual task-completion audit computed purely from verified ledger state,
 * never from merely reaching the end of a planner workflow.
 */
data class TaskCompletionAudit(
    val passed: Boolean,
    val qualifyingProductCount: Int,
    val verifiedUnderBudgetCount: Int,
    val rejectedProductCount: Int,
    val inspectedSourceCount: Int,
    val hasOfficialSource: Boolean,
    val missingReasons: List<String> = emptyList()
) {
    val missingSummary: String
        get() = missingReasons.joinToString("; ")
}

/**
 * Structured product research record tracking all required hardware specs independently.
 */
data class ProductRecord(
    val name: String,
    val price: ProductSpecField = ProductSpecField(),
    val processor: ProductSpecField = ProductSpecField(),
    val ram: ProductSpecField = ProductSpecField(),
    val storage: ProductSpecField = ProductSpecField(),
    val battery: ProductSpecField = ProductSpecField(),
    val display: ProductSpecField = ProductSpecField(),
    val officialSourceUrl: String = "",
    val notes: String = "",
    val constraintStatus: String = "OK",
    val rejectedReason: String = ""
) {
    val isRejected: Boolean get() = rejectedReason.isNotBlank()

    fun parsedPriceAmount(): Double? {
        if (!price.isKnown) return null
        val cleaned = price.value.replace(",", "")
        return Regex("""\d+(?:\.\d{1,2})?""").find(cleaned)?.value?.toDoubleOrNull()
    }

    fun fieldByName(fieldName: String): ProductSpecField? = when (normalizeFieldName(fieldName)) {
        "price" -> price
        "processor" -> processor
        "ram" -> ram
        "storage" -> storage
        "battery" -> battery
        "display" -> display
        else -> null
    }

    fun withField(fieldName: String, spec: ProductSpecField): ProductRecord = when (normalizeFieldName(fieldName)) {
        "price" -> copy(price = spec)
        "processor" -> copy(processor = spec)
        "ram" -> copy(ram = spec)
        "storage" -> copy(storage = spec)
        "battery" -> copy(battery = spec)
        "display" -> copy(display = spec)
        else -> this
    }

    fun missingFields(): List<String> = REQUIRED_SPEC_FIELDS.filter { field ->
        fieldByName(field)?.isKnown != true
    }

    fun unverifiedFields(): List<String> = REQUIRED_SPEC_FIELDS.filter { field ->
        val spec = fieldByName(field)
        spec != null && spec.isKnown && !spec.isVerified
    }

    fun verifiedFieldCount(): Int = REQUIRED_SPEC_FIELDS.count { field ->
        fieldByName(field)?.isVerified == true
    }

    companion object {
        val REQUIRED_SPEC_FIELDS = listOf("price", "processor", "ram", "storage", "battery", "display")

        fun normalizeFieldName(raw: String): String = when (raw.trim().lowercase()) {
            "price", "cost", "msrp", "starting price" -> "price"
            "processor", "cpu", "chip", "chipset", "soc" -> "processor"
            "ram", "memory" -> "ram"
            "storage", "rom", "internal storage", "capacity" -> "storage"
            "battery", "battery capacity", "mah" -> "battery"
            "display", "screen", "panel" -> "display"
            else -> raw.trim().lowercase()
        }
    }
}

/**
 * Tracks a visited website/source and whether its actual content has been accessed.
 */
data class VisitedSource(
    val url: String,
    val host: String,
    val title: String = "",
    val tabIndex: Int = -1,
    val contentInspected: Boolean = false,
    val extractionCount: Int = 0,
    val lastInspectedAt: Long = 0L,
    val isOfficialManufacturer: Boolean = false,
    val blockedReason: String = "",
    val freshnessNote: String = ""
) {
    val isBlocked: Boolean get() = blockedReason.isNotBlank()
}

/**
 * Extracted evidence stored outside the planner prompt context so raw excerpts
 * never bloat token budgets on subsequent planning turns.
 */
data class EvidenceRecord(
    val id: String,
    val sourceUrl: String,
    val host: String,
    val query: String = "",
    val sectionAnchor: String = "",
    val snippet: String = "",
    val recordedAt: Long = System.currentTimeMillis()
)

/**
 * Tracks a single extracted fact with provenance and verification status.
 */
data class ExtractedFact(
    val id: String,
    val key: String,
    val value: String,
    val sourceUrl: String,
    val evidenceText: String = "",
    val verificationStatus: VerificationStatus = VerificationStatus.UNVERIFIED,
    val recordedAt: Long = System.currentTimeMillis()
)

/**
 * Tracks failed operations and recovery attempts to prevent redundant loops.
 */
data class FailedOperationRecord(
    val actionSignature: String,
    val actionName: String,
    val reason: String,
    val recoveryAttempts: Int = 1,
    val lastFailedAt: Long = System.currentTimeMillis(),
    val resolved: Boolean = false
)

/**
 * Configurable execution budget limits per task.
 */
data class ExecutionBudgetConfig(
    val maxRepeatedIdenticalActions: Int = 3,
    val maxRepeatedExtractions: Int = 3,
    val maxConsecutiveFailedNavigations: Int = 3,
    val maxUnproductiveWaits: Int = 2,
    val maxTotalBrowserOperations: Int = 60,
    val reservedVerificationOperations: Int = 5,
    val minDistinctResearchSources: Int = 4
)

/**
 * Snapshot of current budget usage.
 */
data class BudgetCounters(
    val totalBrowserOperations: Int = 0,
    val consecutiveFailedNavigations: Int = 0,
    val unproductiveWaits: Int = 0,
    val repeatedExtractionCount: Int = 0,
    val identicalActionCounts: Map<String, Int> = emptyMap(),
    val activeViolations: List<String> = emptyList()
)

/**
 * Persistent structured task execution ledger inspected before every planner turn.
 */
data class TaskExecutionLedger(
    val mainObjective: String = "",
    val isMultiSiteResearch: Boolean = false,
    val subtasks: List<String> = emptyList(),
    val completedSubtasks: List<String> = emptyList(),
    val visitedSources: List<VisitedSource> = emptyList(),
    val tabSourceMap: Map<Int, String> = emptyMap(),
    val extractedFacts: List<ExtractedFact> = emptyList(),
    val evidenceRecords: List<EvidenceRecord> = emptyList(),
    val productRecords: List<ProductRecord> = emptyList(),
    val missingInfo: List<String> = emptyList(),
    val failedOperations: List<FailedOperationRecord> = emptyList(),
    val deadUrls: Map<String, String> = emptyMap(),
    val candidateUrls: List<String> = emptyList(),
    val nextDirective: String = "",
    val constraints: ResearchConstraints = ResearchConstraints(),
    val researchPhase: ResearchPhase = ResearchPhase.PHASE_A_SEARCH,
    val completedPhases: List<ResearchPhase> = emptyList(),
    val budgetCounters: BudgetCounters = BudgetCounters(),
    val updatedAt: Long = System.currentTimeMillis()
) {
    val qualifyingProducts: List<ProductRecord>
        get() = productRecords.filter { !it.isRejected }

    val rejectedProducts: List<ProductRecord>
        get() = productRecords.filter { it.isRejected }

    val distinctHosts: Set<String>
        get() = visitedSources.filter { !it.isBlocked }.map { it.host }.filter { it.isNotBlank() }.toSet()

    val inspectedHosts: Set<String>
        get() = visitedSources.filter { it.contentInspected && !it.isBlocked }.map { it.host }.filter { it.isNotBlank() }.toSet()

    val blockedSources: List<VisitedSource>
        get() = visitedSources.filter { it.isBlocked }

    val uninspectedSources: List<VisitedSource>
        get() = visitedSources.filter { !it.contentInspected && !it.isBlocked }

    fun toPromptSummary(maxChars: Int = 1400, compact: Boolean = false): String {
        val sb = StringBuilder()
        sb.appendLine("TASK EXECUTION LEDGER:")
        if (!compact && mainObjective.isNotBlank()) {
            sb.appendLine("  Objective: ${mainObjective.take(140)}")
        }
        if (constraints.hasAny) {
            sb.appendLine("  CONSTRAINTS (STRICT): ${constraints.summary()}")
        }
        if (isMultiSiteResearch) {
            sb.appendLine("  Phase: ${researchPhase.name} (${researchPhase.label})")
            if (completedPhases.isNotEmpty()) {
                sb.appendLine("  Done Phases: ${completedPhases.joinToString(", ") { it.name }}")
            }
            val blockedPart = if (blockedSources.isNotEmpty()) " | Blocked: ${blockedSources.size}" else ""
            sb.appendLine("  Hosts: opened=${distinctHosts.size} | inspected=${inspectedHosts.size}$blockedPart | products=${qualifyingProducts.size} (rejected=${rejectedProducts.size})")
        }
        if (nextDirective.isNotBlank()) {
            sb.appendLine("  NEXT REQUIRED ACTION: $nextDirective")
        }
        val sourceLimit = if (compact) 5 else 8
        if (visitedSources.isNotEmpty()) {
            sb.appendLine("  Sources / Tabs (action=tab opened != research=content inspected):")
            visitedSources.takeLast(sourceLimit).forEach { src ->
                val tabTag = if (src.tabIndex >= 0) "tab#${src.tabIndex}" else "no-tab"
                val statusTag = when {
                    src.isBlocked -> "BLOCKED:${src.blockedReason.take(24)}"
                    src.contentInspected -> "INSPECTED(${src.extractionCount}x)"
                    else -> "NOT_INSPECTED"
                }
                val officialTag = if (src.isOfficialManufacturer) " [OFFICIAL]" else ""
                val staleTag = if (src.freshnessNote.isNotBlank()) " [${src.freshnessNote.take(28)}]" else ""
                sb.appendLine("    - [$tabTag] ${src.host}$officialTag [$statusTag]$staleTag ${if (compact) "" else src.url.take(70)}".trimEnd())
            }
        }
        if (deadUrls.isNotEmpty()) {
            sb.appendLine("  DEAD/FAILED URLs (DO NOT retry): ${deadUrls.entries.take(if (compact) 4 else 6).joinToString(" | ") { "${it.key.take(55)} [${it.value.take(18)}]" }}")
        }
        if (candidateUrls.isNotEmpty() && isMultiSiteResearch) {
            sb.appendLine("  UNVISITED CANDIDATE URLs: ${candidateUrls.take(if (compact) 3 else 5).joinToString(" | ") { it.take(80) }}")
        }
        if (evidenceRecords.isNotEmpty()) {
            val latest = evidenceRecords.last()
            val anchorPart = if (latest.sectionAnchor.isNotBlank()) " §'${latest.sectionAnchor.take(36)}'" else ""
            val hosts = evidenceRecords.map { it.host }.distinct().size
            sb.appendLine("  Evidence Store (external): ${evidenceRecords.size} note(s) across $hosts host(s); latest=${latest.host}$anchorPart")
        }
        if (productRecords.isNotEmpty()) {
            sb.appendLine("  Product Records (qualifying=${qualifyingProducts.size}, rejected=${rejectedProducts.size}):")
            productRecords.take(if (compact) 5 else 8).forEach { p ->
                if (p.isRejected) {
                    sb.appendLine("    * ${p.name}: [REJECTED: ${p.rejectedReason.take(40)}]")
                } else {
                    val fields = ProductRecord.REQUIRED_SPEC_FIELDS.joinToString(", ") { f ->
                        val spec = p.fieldByName(f)
                        when {
                            spec == null || !spec.isKnown -> "$f=?"
                            spec.isVerified -> "$f=${spec.value.take(18)}[V]"
                            else -> "$f=${spec.value.take(18)}[U]"
                        }
                    }
                    sb.appendLine("    * ${p.name}: $fields")
                }
            }
        } else if (isMultiSiteResearch) {
            sb.appendLine("  Product Records: NONE YET — call record_product_spec for qualifying phones!")
        }
        if (extractedFacts.isNotEmpty()) {
            sb.appendLine("  Verified Facts: ${extractedFacts.count { it.verificationStatus == VerificationStatus.VERIFIED }}/${extractedFacts.size}")
        }
        if (!compact && missingInfo.isNotEmpty()) {
            sb.appendLine("  Missing: ${missingInfo.take(6).joinToString("; ")}")
        }
        val unresolvedFailures = failedOperations.filter { !it.resolved }
        if (unresolvedFailures.isNotEmpty()) {
            sb.appendLine("  Failures: ${unresolvedFailures.takeLast(if (compact) 2 else 4).joinToString(" | ") { "${it.actionName}(x${it.recoveryAttempts}): ${it.reason.take(40)}" }}")
        }
        if (budgetCounters.activeViolations.isNotEmpty()) {
            sb.appendLine("  BUDGET ALERTS: ${budgetCounters.activeViolations.joinToString(" | ")}")
        }
        return sb.toString().trim().take(maxChars)
    }
}

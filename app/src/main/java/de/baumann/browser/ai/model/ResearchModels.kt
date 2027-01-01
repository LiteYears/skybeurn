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
    val notes: String = ""
) {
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
    val isOfficialManufacturer: Boolean = false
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
    val productRecords: List<ProductRecord> = emptyList(),
    val missingInfo: List<String> = emptyList(),
    val failedOperations: List<FailedOperationRecord> = emptyList(),
    val deadUrls: Map<String, String> = emptyMap(),
    val candidateUrls: List<String> = emptyList(),
    val nextDirective: String = "",
    val researchPhase: ResearchPhase = ResearchPhase.PHASE_A_SEARCH,
    val completedPhases: List<ResearchPhase> = emptyList(),
    val budgetCounters: BudgetCounters = BudgetCounters(),
    val updatedAt: Long = System.currentTimeMillis()
) {
    val distinctHosts: Set<String>
        get() = visitedSources.map { it.host }.filter { it.isNotBlank() }.toSet()

    val inspectedHosts: Set<String>
        get() = visitedSources.filter { it.contentInspected }.map { it.host }.filter { it.isNotBlank() }.toSet()

    val uninspectedSources: List<VisitedSource>
        get() = visitedSources.filter { !it.contentInspected }

    fun toPromptSummary(maxChars: Int = 2200): String {
        val sb = StringBuilder()
        sb.appendLine("TASK EXECUTION LEDGER:")
        if (mainObjective.isNotBlank()) {
            sb.appendLine("  Objective: ${mainObjective.take(180)}")
        }
        if (isMultiSiteResearch) {
            sb.appendLine("  Research Phase: ${researchPhase.name} (${researchPhase.label})")
            if (completedPhases.isNotEmpty()) {
                sb.appendLine("  Completed Phases (DO NOT revisit): ${completedPhases.joinToString(", ") { it.name }}")
            }
            sb.appendLine("  Distinct working hosts opened: ${distinctHosts.size} | Content inspected: ${inspectedHosts.size}")
        }
        if (nextDirective.isNotBlank()) {
            sb.appendLine("  NEXT REQUIRED ACTION: $nextDirective")
        }
        if (completedSubtasks.isNotEmpty()) {
            sb.appendLine("  Completed Subtasks (DO NOT revisit): ${completedSubtasks.takeLast(8).joinToString(" | ")}")
        }
        val remainingSubtasks = subtasks.filter { it !in completedSubtasks }
        if (remainingSubtasks.isNotEmpty()) {
            sb.appendLine("  Remaining Subtasks: ${remainingSubtasks.take(6).joinToString(" | ")}")
        }
        if (visitedSources.isNotEmpty()) {
            sb.appendLine("  Sources / Tabs (action=tab opened != research=content inspected):")
            visitedSources.takeLast(8).forEach { src ->
                val tabTag = if (src.tabIndex >= 0) "tab#${src.tabIndex}" else "no-tab"
                val statusTag = if (src.contentInspected) "INSPECTED(${src.extractionCount}x)" else "NOT_INSPECTED"
                val officialTag = if (src.isOfficialManufacturer) " [OFFICIAL]" else ""
                sb.appendLine("    - [$tabTag] ${src.host}$officialTag [$statusTag] ${src.url.take(80)}")
            }
        }
        if (deadUrls.isNotEmpty()) {
            sb.appendLine("  DEAD/FAILED URLs (DO NOT retry these): ${deadUrls.entries.take(8).joinToString(" | ") { "${it.key.take(70)} [${it.value.take(24)}]" }}")
        }
        if (candidateUrls.isNotEmpty() && isMultiSiteResearch) {
            sb.appendLine("  UNVISITED CANDIDATE URLs (open next distinct domain via new_tab): ${candidateUrls.take(6).joinToString(" | ") { it.take(90) }}")
        }
        if (productRecords.isNotEmpty()) {
            sb.appendLine("  Product Research Records (${productRecords.size}):")
            productRecords.take(8).forEach { p ->
                val fields = ProductRecord.REQUIRED_SPEC_FIELDS.joinToString(", ") { f ->
                    val spec = p.fieldByName(f)
                    when {
                        spec == null || !spec.isKnown -> "$f=MISSING"
                        spec.isVerified -> "$f=${spec.value.take(24)}[V]"
                        else -> "$f=${spec.value.take(24)}[U]"
                    }
                }
                sb.appendLine("    * ${p.name}: $fields")
            }
        }
        if (extractedFacts.isNotEmpty()) {
            sb.appendLine("  Verified Facts: ${extractedFacts.count { it.verificationStatus == VerificationStatus.VERIFIED }}/${extractedFacts.size}")
        }
        if (missingInfo.isNotEmpty()) {
            sb.appendLine("  Missing Information (search specifically for these): ${missingInfo.take(8).joinToString("; ")}")
        }
        val unresolvedFailures = failedOperations.filter { !it.resolved }
        if (unresolvedFailures.isNotEmpty()) {
            sb.appendLine("  Unresolved Failures (avoid repeating): ${unresolvedFailures.takeLast(5).joinToString(" | ") { "${it.actionName}(x${it.recoveryAttempts}): ${it.reason.take(45)}" }}")
        }
        if (budgetCounters.activeViolations.isNotEmpty()) {
            sb.appendLine("  BUDGET ALERTS: ${budgetCounters.activeViolations.joinToString(" | ")}")
        }
        return sb.toString().trim().take(maxChars)
    }
}

package de.baumann.browser.ai.research

import de.baumann.browser.ai.model.DocumentQueryIntent

/**
 * Classifies document inspection / extraction requests into distinct capabilities
 * so multi-entity research queries are never misinterpreted as exact heading lookups.
 */
object DocumentExtractionRouter {

    data class RoutedQuery(
        val intent: DocumentQueryIntent,
        val normalizedQuery: String,
        val keywords: List<String>,
        val selector: String = "",
        val elementId: Int? = null,
        val reason: String
    )

    private val SPEC_KEYWORDS = setOf(
        "price", "cost", "msrp", "processor", "cpu", "chip", "chipset", "soc",
        "ram", "memory", "storage", "rom", "battery", "mah", "display", "screen",
        "oled", "amoled", "lcd", "camera", "charging", "specs", "specification",
        "specifications", "comparison", "compare", "review", "benchmark", "android"
    )

    private val STOP_WORDS = setOf(
        "the", "and", "for", "with", "under", "over", "from", "that", "this",
        "are", "was", "were", "what", "which", "about", "into", "best", "top",
        "all", "find", "get", "show", "read", "extract", "check", "info", "details"
    )

    private val HEADING_HINT_REGEX = Regex("""^(?:h[1-6]\s*:?\s*)""", RegexOption.IGNORE_CASE)

    /**
     * Routes an extraction request to the narrowest appropriate document capability.
     *
     * Rules:
     * - Explicit elementId or selector -> EXTRACT_ELEMENT
     * - Empty/blank query -> EXTRACT_PAGE_CONTENT
     * - Explicit `scope="heading"` or `intent="find_heading"` -> FIND_HEADING (only if not multi-entity!)
     * - Explicit `scope="section"` -> EXTRACT_SECTION (only if short single-topic heading query!)
     * - Multi-entity / multi-keyword / spec-list queries -> FIND_IN_DOCUMENT (NEVER a literal heading!)
     * - Short (<= 4 words) single-topic heading-like phrase -> EXTRACT_SECTION
     */
    fun route(
        query: String?,
        explicitScope: String? = null,
        elementId: Int? = null,
        selector: String? = null
    ): RoutedQuery {
        val cleanQuery = query?.trim().orEmpty()
        val cleanScope = explicitScope?.trim()?.lowercase().orEmpty()

        if (elementId != null || !selector.isNullOrBlank()) {
            return RoutedQuery(
                intent = DocumentQueryIntent.EXTRACT_ELEMENT,
                normalizedQuery = cleanQuery,
                keywords = extractKeywords(cleanQuery),
                selector = selector.orEmpty(),
                elementId = elementId,
                reason = "Explicit DOM elementId or CSS selector provided"
            )
        }

        if (cleanQuery.isEmpty()) {
            return RoutedQuery(
                intent = DocumentQueryIntent.EXTRACT_PAGE_CONTENT,
                normalizedQuery = "",
                keywords = emptyList(),
                reason = "No query provided; extracting main article content"
            )
        }

        if (cleanScope == "page" || cleanScope == "article" || cleanScope == "full") {
            return RoutedQuery(
                intent = DocumentQueryIntent.EXTRACT_PAGE_CONTENT,
                normalizedQuery = cleanQuery,
                keywords = extractKeywords(cleanQuery),
                reason = "Explicit page-level extraction scope"
            )
        }

        val keywords = extractKeywords(cleanQuery)
        val multiEntity = isMultiEntityOrResearchQuery(cleanQuery, keywords)

        if (multiEntity) {
            return RoutedQuery(
                intent = DocumentQueryIntent.FIND_IN_DOCUMENT,
                normalizedQuery = cleanQuery,
                keywords = keywords,
                reason = "Multi-entity or keyword research query must use semantic/keyword document search, never literal heading lookup"
            )
        }

        return when (cleanScope) {
            "search", "find", "keyword", "keywords", "document" -> RoutedQuery(
                intent = DocumentQueryIntent.FIND_IN_DOCUMENT,
                normalizedQuery = cleanQuery,
                keywords = keywords,
                reason = "Explicit document search scope"
            )
            "find_heading", "heading_lookup" -> RoutedQuery(
                intent = DocumentQueryIntent.FIND_HEADING,
                normalizedQuery = HEADING_HINT_REGEX.replace(cleanQuery, "").trim(),
                keywords = keywords,
                reason = "Explicit heading location request"
            )
            "section", "heading" -> RoutedQuery(
                intent = DocumentQueryIntent.EXTRACT_SECTION,
                normalizedQuery = HEADING_HINT_REGEX.replace(cleanQuery, "").trim(),
                keywords = keywords,
                reason = "Short single-heading section extraction request"
            )
            else -> {
                val wordCount = cleanQuery.split(Regex("\\s+")).count { it.isNotBlank() }
                if (wordCount <= 4 && !hasMultipleClauses(cleanQuery) && !isMultipleSpecKeywords(keywords)) {
                    RoutedQuery(
                        intent = DocumentQueryIntent.EXTRACT_SECTION,
                        normalizedQuery = HEADING_HINT_REGEX.replace(cleanQuery, "").trim(),
                        keywords = keywords,
                        reason = "Concise single-topic phrase suitable for section extraction"
                    )
                } else {
                    RoutedQuery(
                        intent = DocumentQueryIntent.FIND_IN_DOCUMENT,
                        normalizedQuery = cleanQuery,
                        keywords = keywords,
                        reason = "Query spans multiple terms; routed to document search"
                    )
                }
            }
        }
    }

    /**
     * Detects queries mentioning multiple products/brands, multiple spec keywords,
     * commas/semicolons/slashes separating entities, or overly long research sentences.
     */
    fun isMultiEntityOrResearchQuery(raw: String, keywords: List<String> = extractKeywords(raw)): Boolean {
        val text = raw.trim()
        if (text.length > 52) return true
        val words = text.split(Regex("\\s+")).filter { it.isNotBlank() }
        if (words.size >= 6) return true
        if (hasMultipleClauses(text)) return true
        if (isMultipleSpecKeywords(keywords)) return true

        val lower = text.lowercase()
        val brandHints = listOf(
            "samsung", "galaxy", "pixel", "google", "moto", "motorola", "oneplus",
            "xiaomi", "redmi", "poco", "nothing", "cmf", "nokia", "tcl", "asus",
            "sony", "realme", "oppo", "vivo", "huawei", "honor", "iphone", "apple"
        )
        val matchedBrands = brandHints.count { Regex("""\b${Regex.escape(it)}\b""").containsMatchIn(lower) }
        if (matchedBrands >= 2) return true

        return false
    }

    fun extractKeywords(raw: String): List<String> {
        if (raw.isBlank()) return emptyList()
        return raw.lowercase()
            .replace(Regex("""[^\p{L}\p{N}\s$+.-]"""), " ")
            .split(Regex("\\s+"))
            .map { it.trim('.', '-', '+') }
            .filter { it.length >= 2 && it !in STOP_WORDS }
            .distinct()
            .take(18)
    }

    /**
     * Detects when a task prompt / mission instruction (e.g. "Compare the best Android
     * smartphones under $300 across 4 websites and create a report") is mistakenly
     * passed as a webpage extraction or heading query.
     */
    fun isTaskInstructionQuery(rawQuery: String, mainObjective: String = ""): Boolean {
        val q = rawQuery.trim().lowercase()
        if (q.isEmpty()) return false
        val instructionPhrases = listOf(
            "across 4", "four websites", "4 websites", "distinct websites", "distinct sources",
            "multiple websites", "separate tabs", "comparison report", "create a report",
            "produce a report", "write a report", "verify against", "official manufacturer",
            "manufacturer product page", "do not stop", "make sure to", "your task",
            "step by step", "in your final", "complete_task", "research the"
        )
        if (instructionPhrases.any { q.contains(it) }) return true

        if (mainObjective.isNotBlank()) {
            val objClean = mainObjective.trim().lowercase()
            if (q == objClean || (q.length >= 28 && objClean.contains(q))) return true
            val qTokens = extractKeywords(q).toSet()
            val oTokens = extractKeywords(objClean).toSet()
            if (qTokens.size >= 4 && oTokens.isNotEmpty()) {
                val overlap = qTokens.intersect(oTokens).size.toDouble() / qTokens.size.toDouble()
                if (overlap >= 0.78 && qTokens.size >= (oTokens.size * 0.6).coerceAtLeast(4.0)) return true
            }
        }
        return false
    }

    /**
     * Returns a clean, short spec-search query when recovering from a task-instruction query,
     * or empty string to indicate main article extraction (EXTRACT_PAGE_CONTENT).
     */
    fun deriveSafeFallbackQuery(mainObjective: String): String {
        val lower = mainObjective.lowercase()
        val isProductResearch = listOf("smartphone", "phone", "laptop", "tablet", "specs", "specification", "compare", "battery", "processor")
            .count { lower.contains(it) } >= 2
        return if (isProductResearch) "price processor ram storage battery display" else ""
    }

    private fun hasMultipleClauses(text: String): Boolean {
        val sepCount = text.count { it == ',' || it == ';' || it == '|' || it == '\n' }
        return sepCount >= 2 || (text.contains(',') && text.split(',').count { it.trim().isNotEmpty() } >= 2)
    }

    private fun isMultipleSpecKeywords(keywords: List<String>): Boolean {
        val specHits = keywords.count { it in SPEC_KEYWORDS }
        return specHits >= 2
    }
}

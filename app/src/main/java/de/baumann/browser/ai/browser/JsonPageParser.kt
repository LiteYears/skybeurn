package de.baumann.browser.ai.browser

import org.json.JSONArray
import org.json.JSONObject

/**
 * Parses JSON / API response bodies rendered as raw text (e.g. inside `<pre>`)
 * so the browser agent can read and search keys directly instead of treating
 * API pages as empty HTML documents.
 */
object JsonPageParser {

    data class JsonEntry(
        val path: String,
        val leafKey: String,
        val value: String
    )

    data class JsonParseResult(
        val isJson: Boolean,
        val entries: List<JsonEntry> = emptyList(),
        val formattedSummary: String = ""
    )

    fun looksLikeJson(rawBody: String, url: String = ""): Boolean {
        val trimmed = rawBody.trim()
        if (trimmed.isEmpty()) return false
        if ((trimmed.startsWith('{') && trimmed.endsWith('}')) ||
            (trimmed.startsWith('[') && trimmed.endsWith(']'))
        ) {
            return true
        }
        val lowerUrl = url.lowercase()
        val apiLike = lowerUrl.contains("/api/") || lowerUrl.contains("api.") || lowerUrl.endsWith(".json")
        return apiLike && (trimmed.startsWith('{') || trimmed.startsWith('['))
    }

    fun parseBody(rawBody: String, url: String = "", maxEntries: Int = 180): JsonParseResult {
        val trimmed = rawBody.trim()
        if (!looksLikeJson(trimmed, url)) return JsonParseResult(isJson = false)

        val entries = mutableListOf<JsonEntry>()
        val ok = runCatching {
            when {
                trimmed.startsWith('{') -> flattenObject(JSONObject(trimmed), "", entries, maxEntries, 0)
                trimmed.startsWith('[') -> flattenArray(JSONArray(trimmed), "", entries, maxEntries, 0)
                else -> Unit
            }
        }.isSuccess
        if (!ok || entries.isEmpty()) return JsonParseResult(isJson = false)

        val formatted = entries.joinToString("\n") { "${it.path}: ${it.value}" }
        return JsonParseResult(
            isJson = true,
            entries = entries,
            formattedSummary = formatted
        )
    }

    /**
     * Searches parsed JSON keys and values directly against query keywords.
     */
    fun searchEntries(
        rawBody: String,
        keywords: List<String>,
        url: String = "",
        maxMatches: Int = 15,
        maxChars: Int = 4000
    ): String {
        val parsed = parseBody(rawBody, url)
        if (!parsed.isJson) return ""
        val cleanKws = keywords.map { it.lowercase().trim() }.filter { it.isNotEmpty() }
        val ranked = if (cleanKws.isEmpty()) {
            parsed.entries.take(maxMatches)
        } else {
            parsed.entries.mapNotNull { entry ->
                val pLow = entry.path.lowercase()
                val kLow = entry.leafKey.lowercase()
                val vLow = entry.value.lowercase()
                var score = 0
                for (kw in cleanKws) {
                    if (kLow == kw || kLow.replace('_', ' ') == kw) score += 20
                    else if (kLow.contains(kw) || pLow.contains(kw)) score += 12
                    if (vLow.contains(kw)) score += 6
                }
                if (score > 0) entry to score else null
            }.sortedByDescending { it.second }.map { it.first }.take(maxMatches)
        }
        val sb = StringBuilder()
        for (entry in ranked) {
            val line = "[json:${entry.path}] ${entry.value}"
            if (sb.length + line.length + 1 > maxChars && sb.isNotEmpty()) break
            if (sb.isNotEmpty()) sb.append('\n')
            sb.append(line)
        }
        return sb.toString()
    }

    /**
     * Returns the first value matching any candidate leaf key (case-insensitive,
     * preferring top-level keys over deeply nested ones).
     */
    fun findFirstValue(entries: List<JsonEntry>, candidateKeys: Set<String>): String? {
        val lower = candidateKeys.map { it.lowercase() }.toSet()
        return entries
            .filter { it.leafKey.lowercase() in lower && it.value.isNotBlank() && it.value != "null" }
            .minByOrNull { it.path.count { c -> c == '.' || c == '[' } }
            ?.value
    }

    private fun flattenObject(
        obj: JSONObject,
        prefix: String,
        out: MutableList<JsonEntry>,
        maxEntries: Int,
        depth: Int
    ) {
        if (depth > 5 || out.size >= maxEntries) return
        val keys = obj.keys()
        while (keys.hasNext() && out.size < maxEntries) {
            val key = keys.next()
            val path = if (prefix.isEmpty()) key else "$prefix.$key"
            val value = obj.opt(key)
            when (value) {
                is JSONObject -> flattenObject(value, path, out, maxEntries, depth + 1)
                is JSONArray -> flattenArray(value, path, out, maxEntries, depth + 1)
                null, JSONObject.NULL -> Unit
                else -> {
                    val str = value.toString().replace(Regex("\\s+"), " ").trim().take(280)
                    if (str.isNotEmpty()) out.add(JsonEntry(path, key, str))
                }
            }
        }
    }

    private fun flattenArray(
        arr: JSONArray,
        prefix: String,
        out: MutableList<JsonEntry>,
        maxEntries: Int,
        depth: Int
    ) {
        if (depth > 5 || out.size >= maxEntries) return
        val limit = arr.length().coerceAtMost(12)
        for (i in 0 until limit) {
            if (out.size >= maxEntries) break
            val item = arr.opt(i) ?: continue
            val path = "$prefix[$i]"
            when (item) {
                is JSONObject -> flattenObject(item, path, out, maxEntries, depth + 1)
                is JSONArray -> flattenArray(item, path, out, maxEntries, depth + 1)
                JSONObject.NULL -> Unit
                else -> {
                    val str = item.toString().replace(Regex("\\s+"), " ").trim().take(280)
                    if (str.isNotEmpty()) out.add(JsonEntry(path, prefix.substringAfterLast('.').ifBlank { "item" }, str))
                }
            }
        }
    }
}

package de.baumann.browser.ai.security

/**
 * Redacts plaintext passwords, tokens, PINs, OTPs, and sensitive form values
 * before they can reach task prompts, chat history, diagnostic logs, or
 * persistent checkpoints.
 */
object CredentialRedactor {

    const val REDACTED_TOKEN = "[REDACTED]"
    const val MASKED_FIELD = "••••••"

    private val INLINE_SECRET_REGEXES = listOf(
        // Key-value style: password=..., password: ..., pass: ..., pwd=..., pin: ..., otp: ..., api_key: ..., token=...
        Regex(
            """(\b(?:password|passwd|pwd|passcode|pass|pin|otp|2fa\s*code|api[_-]?key|access[_-]?token|refresh[_-]?token|secret|cvv|cvc)\b\s*(?:is|=|:)\s*)(["']?)([^\s"',;]+)\2""",
            RegexOption.IGNORE_CASE
        ),
        // Natural phrasing: "with password <secret>" / "enter password <secret>" / "use password <secret>"
        Regex(
            """(\b(?:with|enter|type|use|using|my)\s+(?:the\s+)?(?:password|passwd|pwd|passcode|pin|otp)\s+)(["']?)([^\s"',;]+)\2""",
            RegexOption.IGNORE_CASE
        ),
        // Bearer / auth header tokens
        Regex(
            """(\bBearer\s+)([A-Za-z0-9\-._~+/]+=*)""",
            RegexOption.IGNORE_CASE
        )
    )

    private val SENSITIVE_ARG_KEYS = setOf(
        "password", "passwd", "pwd", "passcode", "token", "secret",
        "api_key", "apikey", "otp", "pin", "cvv", "cvc", "card", "passphrase"
    )

    private val SENSITIVE_FIELD_HINT_REGEX = Regex(
        """\b(password|passwd|pwd|passcode|otp|2fa|pin|cvv|cvc|credit.?card|card.?number|security.?code|secret|token)\b""",
        RegexOption.IGNORE_CASE
    )

    data class RedactionResult(
        val sanitizedText: String,
        val secretsFound: Set<String>
    ) {
        val hadSecrets: Boolean get() = secretsFound.isNotEmpty()
    }

    /**
     * Scans [text] for inline plaintext credentials and returns both the sanitized
     * string and the transient set of raw secret tokens (for in-memory log scrubbing only —
     * callers must NEVER log or persist [secretsFound]).
     */
    fun redactInlineSecretsWithMatches(text: String): RedactionResult {
        if (text.isBlank()) return RedactionResult(text, emptySet())
        val found = mutableSetOf<String>()
        var current = text
        for (regex in INLINE_SECRET_REGEXES) {
            current = regex.replace(current) { match ->
                val prefix = match.groupValues[1]
                val candidate = if (match.groupValues.size >= 4) match.groupValues[3] else match.groupValues[2]
                if (candidate.isBlank() || isAlreadyRedacted(candidate) || isPlaceholderWord(candidate)) {
                    match.value
                } else {
                    found.add(candidate)
                    "$prefix$REDACTED_TOKEN"
                }
            }
        }
        return RedactionResult(current, found)
    }

    fun redactInlineSecrets(text: String): String =
        redactInlineSecretsWithMatches(text).sanitizedText

    fun containsInlineSecret(text: String): Boolean =
        redactInlineSecretsWithMatches(text).hadSecrets

    /**
     * Scrubs both pattern-matched secrets and any exact literal secret values held transiently
     * in memory during the current task.
     */
    fun maskSecrets(text: String, knownSecrets: Set<String> = emptySet()): String {
        if (text.isBlank()) return text
        var scrubbed = redactInlineSecrets(text)
        if (knownSecrets.isNotEmpty()) {
            knownSecrets
                .filter { it.length >= 3 && !isAlreadyRedacted(it) }
                .sortedByDescending { it.length }
                .forEach { secret ->
                    scrubbed = scrubbed.replace(secret, REDACTED_TOKEN)
                }
        }
        return scrubbed
    }

    fun isSensitiveFieldArgs(args: Map<String, String>): Boolean {
        val hintKeys = listOf("label", "selector", "name", "field", "type", "inputType", "placeholder", "ariaLabel")
        val combined = hintKeys.mapNotNull { args[it] }.joinToString(" ")
        return combined.isNotBlank() && SENSITIVE_FIELD_HINT_REGEX.containsMatchIn(combined)
    }

    /**
     * Redacts sensitive action arguments (including `fill_field.text` when targeting a
     * password/OTP/PIN/card input or when the executor reports `sensitive=true`).
     */
    fun redactActionArgs(
        args: Map<String, String>,
        sensitiveFromResult: Boolean = false
    ): Map<String, String> {
        val maskTextValues = sensitiveFromResult || isSensitiveFieldArgs(args)
        return args.mapValues { (k, v) ->
            val keyLower = k.lowercase()
            when {
                SENSITIVE_ARG_KEYS.any { keyLower.contains(it) } -> MASKED_FIELD
                maskTextValues && keyLower in setOf("text", "value") -> MASKED_FIELD
                else -> redactInlineSecrets(v)
            }
        }
    }

    private fun isAlreadyRedacted(value: String): Boolean =
        value.equals(REDACTED_TOKEN, ignoreCase = true) ||
            value.equals("[MASKED]", ignoreCase = true) ||
            value.all { it == '•' || it == '*' }

    private fun isPlaceholderWord(value: String): Boolean =
        value.lowercase() in setOf(
            "field", "input", "box", "prompt", "manually", "here", "securely",
            "manager", "reset", "change", "strength", "policy", "requirements",
            "error", "invalid", "incorrect", "wrong", "missing", "required",
            "and", "then", "button", "link", "form", "page", "screen"
        )
}

package com.doraemon.windsend.diagnostics

/**
 * Redacts credentials, auth headers, clipboard/file payloads, and PEM material before events enter
 * memory buffers or disk sinks so diagnostic exports are safe to share by default.
 */
class DiagnosticRedactor(
    private val maxFieldValueLength: Int = DEFAULT_MAX_VALUE_LENGTH,
    private val maxStackTraceLength: Int = DEFAULT_MAX_STACK_TRACE_LENGTH,
) {
    fun sanitize(event: DiagnosticEvent): DiagnosticEvent {
        if (event.fields.isEmpty()) return event
        val sanitizedFields = LinkedHashMap<String, String>(event.fields.size)
        for ((key, value) in event.fields) {
            sanitizedFields[key] = sanitizeField(key, value)
        }
        return event.copy(fields = sanitizedFields)
    }

    fun sanitizeField(key: String, value: String): String {
        if (isSensitiveKey(key)) {
            return redactedPlaceholder(value.length)
        }
        if (containsPemBlock(value) || isLikelyHexSecret(value)) {
            return redactedPlaceholder(value.length)
        }
        val scrubbed = scrubEmbeddedSecrets(value)
        val limit = if (isStackTraceKey(key)) maxStackTraceLength else maxFieldValueLength
        return if (scrubbed.length > limit) {
            scrubbed.substring(0, limit) + "...<truncated:len=${scrubbed.length}>"
        } else {
            scrubbed
        }
    }

    private fun isSensitiveKey(key: String): Boolean {
        val normalized = key.lowercase()
        return SENSITIVE_KEY_TOKENS.any { token -> normalized.contains(token) }
    }

    private fun containsPemBlock(value: String): Boolean {
        return value.contains("-----BEGIN ") && value.contains("-----END ")
    }

    private fun isLikelyHexSecret(value: String): Boolean {
        if (value.length < MIN_HEX_SECRET_LENGTH || value.length % 2 != 0) {
            return false
        }
        var hasDigit = false
        var hasHexLetter = false
        for (ch in value) {
            when (ch) {
                in '0'..'9' -> hasDigit = true
                in 'a'..'f', in 'A'..'F' -> hasHexLetter = true
                else -> return false
            }
        }
        // Requiring both digits and hex letters avoids false positives on repeated single chars or
        // plain decimal IDs while catching AES keys and hex-encoded ciphertext packets.
        return hasDigit && hasHexLetter
    }

    private fun isStackTraceKey(key: String): Boolean {
        return key.equals(STACK_TRACE_FIELD_KEY, ignoreCase = true)
    }

    private fun scrubEmbeddedSecrets(value: String): String {
        if (value.length < MIN_HEX_SECRET_LENGTH) return value
        return EMBEDDED_HEX_TOKEN_REGEX.replace(value) { match ->
            val token = match.value
            if (isLikelyHexSecret(token)) redactedPlaceholder(token.length) else token
        }
    }

    private fun redactedPlaceholder(originalLength: Int): String = "[REDACTED:len=$originalLength]"

    companion object {
        const val DEFAULT_MAX_VALUE_LENGTH: Int = 512
        const val DEFAULT_MAX_STACK_TRACE_LENGTH: Int = 4096
        const val STACK_TRACE_FIELD_KEY: String = "stackTrace"
        private const val MIN_HEX_SECRET_LENGTH: Int = 32
        private val EMBEDDED_HEX_TOKEN_REGEX: Regex = Regex("[0-9a-fA-F]{32,}")

        private val SENSITIVE_KEY_TOKENS = listOf(
            "secret",
            "password",
            "passwd",
            "token",
            "auth",
            "timeip",
            "payload",
            "clipboard",
            "body",
            "privatekey",
            "pem",
            "credential",
            "salt",
            "cookie",
            "keyhex",
            "sharedkey",
        )
    }
}

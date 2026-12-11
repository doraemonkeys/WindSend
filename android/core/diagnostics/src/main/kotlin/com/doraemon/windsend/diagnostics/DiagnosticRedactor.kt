package com.doraemon.windsend.diagnostics

/**
 * Redacts credentials, auth headers, clipboard/file payloads, and PEM material before events enter
 * memory buffers or disk sinks so diagnostic exports are safe to share by default.
 */
class DiagnosticRedactor(
    private val maxFieldValueLength: Int = DEFAULT_MAX_VALUE_LENGTH,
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
        return if (value.length > maxFieldValueLength) {
            value.substring(0, maxFieldValueLength) + "...<truncated:len=${value.length}>"
        } else {
            value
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

    private fun redactedPlaceholder(originalLength: Int): String = "[REDACTED:len=$originalLength]"

    companion object {
        const val DEFAULT_MAX_VALUE_LENGTH: Int = 512
        private const val MIN_HEX_SECRET_LENGTH: Int = 32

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

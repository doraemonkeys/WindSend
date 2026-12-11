package com.doraemon.windsend.diagnostics

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DiagnosticRedactorTest {
    private val redactor = DiagnosticRedactor(maxFieldValueLength = 32)

    @Test
    fun `redacts sensitive keys and preserves safe telemetry fields`() {
        val raw = DiagnosticEvent(
            tsEpochMs = 1_700_000_000_000L,
            level = DiagnosticLevel.INFO,
            stage = DiagnosticStage.AUTH,
            event = "auth.header.built",
            fields = mapOf(
                "secretKeyHex" to "00112233445566778899aabbccddeeff",
                "timeIp" to "deadbeefcafebabe",
                "relaySecretKey" to "my-relay-password",
                "clipboardContent" to "sensitive user text",
                "payload" to "raw file bytes",
                "mode" to "direct",
                "endpoint" to "192.168.1.10:6779",
            ),
        )

        val sanitized = redactor.sanitize(raw)

        assertEquals("[REDACTED:len=32]", sanitized.fields["secretKeyHex"])
        assertEquals("[REDACTED:len=16]", sanitized.fields["timeIp"])
        assertEquals("[REDACTED:len=17]", sanitized.fields["relaySecretKey"])
        assertEquals("[REDACTED:len=19]", sanitized.fields["clipboardContent"])
        assertEquals("[REDACTED:len=14]", sanitized.fields["payload"])
        assertEquals("direct", sanitized.fields["mode"])
        assertEquals("192.168.1.10:6779", sanitized.fields["endpoint"])
    }

    @Test
    fun `redacts pem blocks and hex secrets even under neutral field names`() {
        val pem = "-----BEGIN CERTIFICATE-----\nMIIBIjANBgkq\n-----END CERTIFICATE-----"
        val hexSecret = "0123456789abcdef0123456789abcdef"

        assertTrue(redactor.sanitizeField("note", pem).startsWith("[REDACTED:"))
        assertTrue(redactor.sanitizeField("detail", hexSecret).startsWith("[REDACTED:"))
        assertFalse(redactor.sanitizeField("detail", "short-id-1234").startsWith("[REDACTED:"))
    }

    @Test
    fun `truncates oversized non-sensitive fields`() {
        val longMessage = "transfer-status-update-".repeat(3)
        val sanitized = redactor.sanitizeField("message", longMessage)

        assertTrue(sanitized.startsWith(longMessage.substring(0, 32)))
        assertTrue(sanitized.endsWith("...<truncated:len=${longMessage.length}>"))
    }

    @Test
    fun `scrubs embedded hex secrets and allows longer stackTrace budget`() {
        val dedicated = DiagnosticRedactor(maxFieldValueLength = 32, maxStackTraceLength = 128)
        val traceWithSecret = "RuntimeException: key=0123456789abcdef0123456789abcdef\n" +
            "\tat com.doraemon.windsend.Foo.bar(Foo.kt:42)"
        val sanitized = dedicated.sanitizeField(DiagnosticRedactor.STACK_TRACE_FIELD_KEY, traceWithSecret)

        assertFalse(sanitized.contains("0123456789abcdef0123456789abcdef"))
        assertTrue(sanitized.contains("[REDACTED:len=32]"))
        assertTrue(sanitized.length > 32)
        assertTrue(sanitized.contains("Foo.kt:42"))
    }
}

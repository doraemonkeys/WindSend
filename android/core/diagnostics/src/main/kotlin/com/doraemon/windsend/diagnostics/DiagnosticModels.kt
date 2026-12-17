package com.doraemon.windsend.diagnostics

import kotlinx.serialization.Serializable

@Serializable
enum class DiagnosticLevel(val priority: Int) {
    TRACE(10),
    DEBUG(20),
    INFO(30),
    WARN(40),
    ERROR(50),
}

@Serializable
enum class DiagnosticStage {
    STARTUP,
    DISCOVERY,
    CONNECTION,
    HANDSHAKE,
    AUTH,
    PROTOCOL,
    TRANSFER,
    CLIPBOARD,
    SHARE,
    STORAGE,
    UI,
    CRASH,
}

/**
 * Classifies failure root causes using WindSend's transport and relay semantics so callers and
 * diagnostics views can distinguish LAN rediscovery candidates from hard relay/auth failures.
 */
@Serializable
enum class DiagnosticErrorKind(
    val isRetryable: Boolean,
    val triggersLanRediscovery: Boolean,
) {
    NETWORK_UNREACHABLE(isRetryable = true, triggersLanRediscovery = true),
    TIMEOUT(isRetryable = true, triggersLanRediscovery = true),
    TLS_HANDSHAKE(isRetryable = false, triggersLanRediscovery = false),
    AUTH_UNAUTHORIZED(isRetryable = false, triggersLanRediscovery = true),
    PAIRING_REJECTED(isRetryable = false, triggersLanRediscovery = false),
    RELAY_DEVICE_BUSY(isRetryable = true, triggersLanRediscovery = false),
    RELAY_DEVICE_OFFLINE(isRetryable = false, triggersLanRediscovery = false),
    RELAY_AUTH_FAILED(isRetryable = false, triggersLanRediscovery = false),
    RELAY_SALT_MISMATCH(isRetryable = true, triggersLanRediscovery = false),
    PROTOCOL_FRAMING(isRetryable = false, triggersLanRediscovery = false),
    CRYPTO_FAILURE(isRetryable = false, triggersLanRediscovery = false),
    STORAGE_PERMISSION(isRetryable = false, triggersLanRediscovery = false),
    IO_SOURCE(isRetryable = false, triggersLanRediscovery = false),
    CANCELLED(isRetryable = false, triggersLanRediscovery = false),
    UNCAUGHT_CRASH(isRetryable = false, triggersLanRediscovery = false),
    UNKNOWN(isRetryable = false, triggersLanRediscovery = false),
}

@Serializable
data class DiagnosticEvent(
    val tsEpochMs: Long,
    val level: DiagnosticLevel,
    val stage: DiagnosticStage,
    val event: String,
    val opId: String? = null,
    val sessionId: String? = null,
    val deviceId: String? = null,
    val durationMs: Long? = null,
    val errorKind: DiagnosticErrorKind? = null,
    val fields: Map<String, String> = emptyMap(),
)

data class DiagnosticStorageStats(
    val fileCount: Int,
    val totalBytes: Long,
)

data class DiagnosticStats(
    val totalRecorded: Long,
    val droppedCount: Long,
    val inMemoryCount: Int,
    val diskFileCount: Int,
    val diskTotalBytes: Long,
)

data class PersistedEventHistory(
    val events: List<DiagnosticEvent>,
    val totalLinesRead: Int,
    val malformedLineCount: Int,
    val truncatedToLimit: Boolean,
)

interface DiagnosticClock {
    fun epochMillis(): Long
    fun monotonicNanos(): Long
}

object SystemDiagnosticClock : DiagnosticClock {
    override fun epochMillis(): Long = System.currentTimeMillis()
    override fun monotonicNanos(): Long = System.nanoTime()
}

// Record actionable failure context; DiagnosticRecorder redacts secrets and caps lengths.
fun MutableMap<String, String>.putFailureDetails(error: Throwable) {
    put("errorType", error.javaClass.simpleName)
    put("errorMessage", error.message ?: "no message")
    error.cause?.let { cause ->
        put("causeType", cause.javaClass.simpleName)
        put("causeMessage", cause.message ?: "no message")
    }
}

// Clipboard IPC providers may embed user URIs or payloads in exception messages; log types only.
fun MutableMap<String, String>.putFailureTypes(error: Throwable) {
    put("errorType", error.javaClass.simpleName)
    error.cause?.let { put("causeType", it.javaClass.simpleName) }
}

interface DiagnosticIdGenerator {
    fun nextOperationId(): String
}

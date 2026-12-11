package com.doraemon.windsend.protocol.sync

import com.doraemon.windsend.diagnostics.DiagnosticClock
import com.doraemon.windsend.diagnostics.SystemDiagnosticClock
import java.util.concurrent.TimeUnit

/**
 * Pure-JVM echo suppression and semantic deduplication filter for continuous clipboard sync.
 *
 * Guarantees three invariants:
 * 1. Opening a session primes the current OS clipboard baseline via [primeBaseline] without
 *    emitting pre-existing (potentially sensitive) clipboard content to the remote peer.
 * 2. Applying a remote payload (or copying an item from the in-app timeline) calls
 *    [recordRemoteApply] BEFORE writing to the OS clipboard so asynchronous OS listener callbacks
 *    cannot bounce the same content back over the network.
 * 3. Explicit user actions (manual text composer or explicit "send current clipboard") may pass
 *    `bypassUnchangedCheck = true` to send while still updating the baseline so subsequent OS
 *    listener callbacks are deduplicated.
 */
class ClipboardEchoFilter(
    private val clock: DiagnosticClock = SystemDiagnosticClock,
    private val suppressionTtlMs: Long = DEFAULT_SUPPRESSION_TTL_MS,
) {
    private data class SuppressionEntry(
        val fingerprint: ClipboardFingerprint,
        val expiresAtNanos: Long,
    )

    private var lastObserved: ClipboardFingerprint? = null
    private val remoteSuppressions = ArrayDeque<SuppressionEntry>()
    private var lastRemoteImageUri: String? = null

    @Synchronized
    fun primeBaseline(fingerprint: ClipboardFingerprint) {
        lastObserved = fingerprint
    }

    @Synchronized
    fun recordRemoteApply(
        fingerprint: ClipboardFingerprint,
        appliedImageUri: String? = null,
    ) {
        val now = clock.monotonicNanos()
        pruneExpired(now)
        lastObserved = fingerprint
        lastRemoteImageUri = appliedImageUri
        remoteSuppressions.addLast(
            SuppressionEntry(
                fingerprint = fingerprint,
                expiresAtNanos = now + TimeUnit.MILLISECONDS.toNanos(suppressionTtlMs),
            ),
        )
        while (remoteSuppressions.size > MAX_SUPPRESSION_ENTRIES) {
            remoteSuppressions.removeFirst()
        }
    }

    /**
     * Fast-path URI check avoiding redundant bitmap decode when Android's `OnPrimaryClipChangedListener`
     * fires immediately after writing a remote image to our own `FileProvider` cache URI.
     */
    @Synchronized
    fun isRecentlyAppliedImageUri(uriString: String?): Boolean {
        if (uriString.isNullOrBlank()) return false
        val now = clock.monotonicNanos()
        pruneExpired(now)
        return lastRemoteImageUri == uriString && remoteSuppressions.isNotEmpty()
    }

    @Synchronized
    fun shouldEmitLocalObservation(
        fingerprint: ClipboardFingerprint,
        bypassUnchangedCheck: Boolean = false,
    ): Boolean {
        val now = clock.monotonicNanos()
        pruneExpired(now)

        if (bypassUnchangedCheck) {
            lastObserved = fingerprint
            lastRemoteImageUri = null
            // Also register a short suppression window so the OS callback triggered by writing
            // manual text to the local clipboard does not emit a duplicate watcher event.
            remoteSuppressions.addLast(
                SuppressionEntry(
                    fingerprint = fingerprint,
                    expiresAtNanos = now + TimeUnit.MILLISECONDS.toNanos(suppressionTtlMs),
                ),
            )
            while (remoteSuppressions.size > MAX_SUPPRESSION_ENTRIES) {
                remoteSuppressions.removeFirst()
            }
            return true
        }

        val suppressedByRemote = remoteSuppressions.any { it.fingerprint.semanticallyMatches(fingerprint) }
        val unchanged = lastObserved?.semanticallyMatches(fingerprint) == true

        lastObserved = fingerprint
        if (suppressedByRemote || unchanged) {
            return false
        }
        lastRemoteImageUri = null
        return true
    }

    @Synchronized
    fun clear() {
        lastObserved = null
        lastRemoteImageUri = null
        remoteSuppressions.clear()
    }

    private fun pruneExpired(nowNanos: Long) {
        while (remoteSuppressions.isNotEmpty() && remoteSuppressions.first().expiresAtNanos <= nowNanos) {
            remoteSuppressions.removeFirst()
        }
        if (remoteSuppressions.isEmpty()) {
            lastRemoteImageUri = null
        }
    }

    companion object {
        // Wider than desktop's 500ms window because Android ClipboardManager IPC callbacks and
        // FileProvider URI reads can lag slightly under foreground transitions.
        const val DEFAULT_SUPPRESSION_TTL_MS: Long = 1_500L
        private const val MAX_SUPPRESSION_ENTRIES: Int = 16
    }
}

package com.doraemon.windsend.platform

import com.doraemon.windsend.platform.PrimaryClipMetadata.Unavailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class PrimaryClipMetadataTest {
    @Test
    fun timestampResolvesOrdinaryCopiesWithoutExtraProbes() {
        for (timestamp in listOf(REQUESTED_AT - 1, REQUESTED_AT, REQUESTED_AT + 1)) {
            val metadata = readPrimaryClipMetadata(
                descriptionTimestamp = { timestamp },
                focusAllowsRead = ::unexpectedProbe,
                isDeviceLocked = ::unexpectedProbe,
                hasPrimaryClip = ::unexpectedProbe,
            )
            val expected = if (timestamp > REQUESTED_AT) {
                ClipboardWriteResult.NEWER_CLIP
            } else ClipboardWriteResult.WRITTEN
            assertEquals(expected, metadata.publishIfCurrent(REQUESTED_AT) { true })
        }
    }

    @Test
    fun firstCopyWorksWhenFocusedAndEmpty() {
        val metadata = observe()
        assertEquals(PrimaryClipMetadata.Empty, metadata)
        val result = metadata.publishIfCurrent(REQUESTED_AT) { true }
        assertEquals(ClipboardWriteResult.WRITTEN, result)
    }

    @Test
    fun missingDescriptionCannotAuthorizeAnUnfocusedOrLockedWrite() {
        assertSkipped(Unavailable.NO_FOCUS, observe(focused = false, hasClip = ::unexpectedProbe))
        assertSkipped(Unavailable.DEVICE_LOCKED, observe(locked = true, hasClip = ::unexpectedProbe))
    }

    @Test
    fun inconsistentOrUnavailableMetadataNeverCountsAsEmpty() {
        assertSkipped(Unavailable.MISSING_DESCRIPTION, observe(hasClip = { true }))
        for (timestamp in listOf(0L, -1L)) {
            assertSkipped(Unavailable.INVALID_TIMESTAMP, observe(timestamp = { timestamp }))
        }
        assertSkipped(Unavailable.READ_FAILED, observe(timestamp = { throw SecurityException() }))
        assertSkipped(Unavailable.READ_FAILED, observe(hasClip = { throw SecurityException() }))
    }

    @Test
    fun cancellationIsNotAnAccessDenial() {
        assertThrows(CancellationException::class.java) { observe(timestamp = { throw CancellationException() }) }
    }

    @Test
    fun onlyMissingFocusCanDelayPublication() = runTest {
        val snapshots = listOf(PrimaryClipMetadata.Empty, PrimaryClipMetadata.Timestamped(REQUESTED_AT)) +
            Unavailable.entries.filterNot { it == Unavailable.NO_FOCUS }
        for (snapshot in snapshots) {
            val result = readMetadataForPublication({ snapshot }, { error("unexpected focus probe") }) { _, _ ->
                error("unexpected wait")
            }
            assertEquals(snapshot, result)
        }
    }

    @Test
    fun focusRecoveryRechecksOnceAndProtectsCopiesMadeDuringTheWait() = runTest {
        val cases = mapOf(
            PrimaryClipMetadata.Empty to ClipboardWriteResult.WRITTEN,
            PrimaryClipMetadata.Timestamped(REQUESTED_AT + 1) to ClipboardWriteResult.NEWER_CLIP,
            Unavailable.DEVICE_LOCKED to ClipboardWriteResult.UNVERIFIED_CLIP,
            Unavailable.NO_FOCUS to ClipboardWriteResult.UNVERIFIED_CLIP,
        )
        for ((fresh, expected) in cases) {
            var reads = 0
            var probes = 0
            val metadata = readMetadataForPublication(
                read = { if (++reads == 1) Unavailable.NO_FOCUS else fresh },
                windowFocus = { if (++probes < 3) WindowFocus.UNFOCUSED else WindowFocus.FOCUSED },
            ) { focus, _ -> assertEquals(WindowFocus.FOCUSED, focus) }
            assertEquals(2, reads)
            assertEquals(expected, metadata.publishIfCurrent(REQUESTED_AT) {
                assertEquals(ClipboardWriteResult.WRITTEN, expected)
                true
            })
        }
    }

    @Test
    fun persistentFocusLossTimesOutWithoutReadingClipboardAgain() = runTest {
        var reads = 0
        val metadata = readMetadataForPublication(
            read = {
                reads++
                Unavailable.NO_FOCUS
            },
            windowFocus = { WindowFocus.UNFOCUSED },
        ) { focus, _ -> assertEquals(WindowFocus.UNFOCUSED, focus) }
        assertEquals(1, reads)
        assertEquals(1_000L, testScheduler.currentTime)
        assertSkipped(Unavailable.NO_FOCUS, metadata)
    }

    @Test
    fun backgroundAndCancellationLeaveNoPendingWrite() = runTest {
        var window = WindowFocus.BACKGROUND
        suspend fun publish() = readMetadataForPublication(
            read = { Unavailable.NO_FOCUS },
            windowFocus = { window },
        ) { focus, _ -> assertEquals(WindowFocus.BACKGROUND, focus) }

        assertSkipped(Unavailable.NO_FOCUS, publish())
        assertEquals(0L, testScheduler.currentTime)
        window = WindowFocus.UNFOCUSED
        val leaving = async(start = CoroutineStart.UNDISPATCHED) { publish() }
        window = WindowFocus.BACKGROUND
        assertSkipped(Unavailable.NO_FOCUS, leaving.await())

        window = WindowFocus.UNFOCUSED
        val cancelled = async(start = CoroutineStart.UNDISPATCHED) {
            publish()
            error("cancelled wait completed")
        }
        cancelled.cancelAndJoin()
    }

    private fun observe(
        timestamp: () -> Long? = { null },
        focused: Boolean = true,
        locked: Boolean = false,
        hasClip: () -> Boolean = { false },
    ) = readPrimaryClipMetadata(timestamp, { focused }, { locked }, hasClip)

    private fun assertSkipped(reason: Unavailable, metadata: PrimaryClipMetadata) {
        assertEquals(reason, metadata)
        val result = metadata.publishIfCurrent(REQUESTED_AT) { error("unexpected clipboard write") }
        assertEquals(ClipboardWriteResult.UNVERIFIED_CLIP, result)
    }

    private fun unexpectedProbe(): Boolean = throw AssertionError("unexpected clipboard probe")

    companion object {
        private const val REQUESTED_AT = 1234L
    }
}

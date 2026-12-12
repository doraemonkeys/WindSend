package com.doraemon.windsend.platform

import com.doraemon.windsend.platform.PrimaryClipMetadata.Unavailable
import com.doraemon.windsend.transfer.DownloadClipboardResult
import kotlinx.coroutines.CancellationException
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
                DownloadClipboardResult.NEWER_CLIP
            } else DownloadClipboardResult.TEXT
            assertEquals(expected, metadata.publishIfCurrent(REQUESTED_AT) { DownloadClipboardResult.TEXT })
        }
    }

    @Test
    fun firstCopyWorksWhenFocusedAndEmpty() {
        val metadata = observe()
        assertEquals(PrimaryClipMetadata.Empty, metadata)
        val result = metadata.publishIfCurrent(REQUESTED_AT) { DownloadClipboardResult.FILE }
        assertEquals(DownloadClipboardResult.FILE, result)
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

    private fun observe(
        timestamp: () -> Long? = { null },
        focused: Boolean = true,
        locked: Boolean = false,
        hasClip: () -> Boolean = { false },
    ) = readPrimaryClipMetadata(timestamp, { focused }, { locked }, hasClip)

    private fun assertSkipped(reason: Unavailable, metadata: PrimaryClipMetadata) {
        assertEquals(reason, metadata)
        val result = metadata.publishIfCurrent(REQUESTED_AT) { error("unexpected clipboard write") }
        assertEquals(DownloadClipboardResult.UNVERIFIED_CLIP, result)
    }

    private fun unexpectedProbe(): Boolean = throw AssertionError("unexpected clipboard probe")

    companion object {
        private const val REQUESTED_AT = 1234L
    }
}

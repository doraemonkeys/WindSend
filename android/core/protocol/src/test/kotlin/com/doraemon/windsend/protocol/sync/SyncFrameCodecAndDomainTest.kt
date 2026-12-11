package com.doraemon.windsend.protocol.sync

import com.doraemon.windsend.diagnostics.DiagnosticClock
import com.doraemon.windsend.protocol.ProtocolException
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit

class SyncFrameCodecAndDomainTest {
    private class FakeClock(
        var epochMs: Long = 1_700_000_000_000L,
        var nanos: Long = 0L,
    ) : DiagnosticClock {
        override fun epochMillis(): Long = epochMs
        override fun monotonicNanos(): Long = nanos
        fun advanceMs(ms: Long) {
            epochMs += ms
            nanos += TimeUnit.MILLISECONDS.toNanos(ms)
        }
    }

    @Test
    fun `text normalization removes single BOM normalizes newlines and applies NFC`() {
        val raw = "\uFEFFA\r\nB\rCe\u0301"
        assertEquals("A\nB\nC\u00E9", TextBundle.normalizePlainText(raw))
        val preservedWhitespace = "\t  keep  spaces\t"
        assertEquals(preservedWhitespace, TextBundle.normalizePlainText(preservedWhitespace))
    }

    @Test
    fun `text payload body omits null html and round-trips with html`() {
        val plainOnly = ClipboardPayload.Text(TextBundle("hello", html = null))
        val encodedPlain = ClipboardPayloadCodec.encodeBody(plainOnly)
        assertEquals("""{"plainText":"hello"}""", String(encodedPlain))
        assertEquals(plainOnly, ClipboardPayloadCodec.decodeBody(ClipboardPayloadKind.TEXT_BUNDLE, encodedPlain))

        val withHtml = ClipboardPayload.Text(TextBundle("hello", html = "<b>hello</b>"))
        val encodedHtml = ClipboardPayloadCodec.encodeBody(withHtml)
        assertEquals(withHtml, ClipboardPayloadCodec.decodeBody(ClipboardPayloadKind.TEXT_BUNDLE, encodedHtml))
        assertTrue(plainOnly.fingerprint().semanticallyMatches(withHtml.fingerprint()))
    }

    @Test
    fun `image fingerprint uses pixel normalizer when available and falls back to raw bytes`() {
        val payloadA = ClipboardPayload.ImagePng(byteArrayOf(1, 2, 3, 4))
        val payloadB = ClipboardPayload.ImagePng(byteArrayOf(9, 8, 7, 6))
        val samePixelsNormalizer = ImagePixelNormalizer { byteArrayOf(0, 0, 0, 1, 0, 0, 0, 1, 10, 20, 30, 40) }

        assertTrue(payloadA.fingerprint(samePixelsNormalizer).semanticallyMatches(payloadB.fingerprint(samePixelsNormalizer)))
        assertFalse(payloadA.fingerprint().semanticallyMatches(payloadB.fingerprint()))
    }

    @Test
    fun `frame codec matches windSend-rs strict wire JSON and rejects unknown fields`() {
        val subscribeStart = SyncFrameHead.Subscribe(
            version = 1,
            request = SubscribeRequest.Start(sessionId = "session-1"),
            capabilities = SyncCapabilities.defaultV1(),
        )
        val encodedJson = SyncFrameCodec.encodeHeadJson(subscribeStart)
        assertEquals(
            """{"kind":"subscribe","version":1,"request":{"kind":"start","sessionId":"session-1"},""" +
                """"capabilities":{"payloadKinds":["imagePng","textBundle"],"htmlMode":"full","maxBodyBytes":8388608}}""",
            encodedJson,
        )
        assertEquals(subscribeStart, SyncFrameCodec.decodeHeadJson(encodedJson))

        assertEquals("""{"kind":"heartbeat"}""", SyncFrameCodec.encodeHeadJson(SyncFrameHead.Heartbeat))
        assertEquals("""{"kind":"heartbeatAck"}""", SyncFrameCodec.encodeHeadJson(SyncFrameHead.HeartbeatAck))
        assertEquals(
            """{"kind":"close","closeCode":"userStopped"}""",
            SyncFrameCodec.encodeHeadJson(SyncFrameHead.Close(SyncCloseCode.USER_STOPPED)),
        )

        // Strict deny_unknown_fields mirrors windSend-rs/src/sync/sync_frame.rs
        assertThrows(ProtocolException.Framing::class.java) {
            SyncFrameCodec.decodeHeadJson("""{"kind":"heartbeat","eventId":42}""")
        }
        assertThrows(ProtocolException.Framing::class.java) {
            SyncFrameCodec.decodeHeadJson(
                """{"kind":"subscribe","version":1,"request":{"kind":"start","sessionId":"s1","resumeToken":"bad"},""" +
                    """"capabilities":{"payloadKinds":["textBundle"],"htmlMode":"full","maxBodyBytes":1024}}""",
            )
        }
    }

    @Test
    fun `frame codec round-trips event and control frames with progress callbacks`() {
        val body = ClipboardPayloadCodec.encodeBody(ClipboardPayload.Text(TextBundle("hello sync")))
        val eventFrame = SyncFrame(
            head = SyncFrameHead.Event(
                eventId = 7L,
                payloadKind = ClipboardPayloadKind.TEXT_BUNDLE,
                bodyLen = body.size,
            ),
            body = body,
        )
        val ackFrame = SyncFrame.headOnly(SyncFrameHead.Ack(ackUpTo = 7L))

        val out = ByteArrayOutputStream()
        SyncFrameCodec.writeFrame(out, eventFrame)
        SyncFrameCodec.writeFrame(out, ackFrame)

        val input = ByteArrayInputStream(out.toByteArray())
        var progressCalls = 0
        val decodedEvent = SyncFrameCodec.readFrameOrNull(input) { progressCalls++ }
        val decodedAck = SyncFrameCodec.readFrameOrNull(input) { progressCalls++ }
        val eof = SyncFrameCodec.readFrameOrNull(input)

        assertEquals(eventFrame, decodedEvent)
        assertArrayEquals(body, decodedEvent!!.body)
        assertEquals(ackFrame, decodedAck)
        assertNull(eof)
        assertTrue(progressCalls >= 4)
    }

    @Test
    fun `outbound queue enforces capability and memory bounds and rejects future acks`() {
        val caps = SyncCapabilities(
            payloadKinds = setOf(ClipboardPayloadKind.TEXT_BUNDLE, ClipboardPayloadKind.IMAGE_PNG),
            htmlMode = SyncHtmlMode.FULL,
            maxBodyBytes = 64,
        )
        val queue = SyncOutboundQueue(
            sessionId = "s-1",
            limits = SyncQueueLimits(maxPendingEvents = 2, maxPendingBytes = 128, maxPendingImageBytes = 40),
        )

        val textA = ClipboardSnapshot.of(ClipboardPayload.Text(TextBundle("alpha")), ClipboardObservationSource.MANUAL_INPUT)
        val res1 = queue.enqueue(textA, caps)
        assertTrue(res1 is SyncQueueEnqueueResult.Accepted)
        assertEquals(1L, (res1 as SyncQueueEnqueueResult.Accepted).entry.eventId)

        val bigImage = ClipboardSnapshot.of(
            ClipboardPayload.ImagePng(ByteArray(50) { 1 }),
            ClipboardObservationSource.FOREGROUND_WATCHER,
        )
        val resBigImg = queue.enqueue(bigImage, caps)
        assertTrue(resBigImg is SyncQueueEnqueueResult.Rejected)
        assertEquals(
            SyncQueueRejectionKind.PENDING_IMAGE_BYTES_LIMIT_EXCEEDED,
            (resBigImg as SyncQueueEnqueueResult.Rejected).kind,
        )

        val smallImage = ClipboardSnapshot.of(
            ClipboardPayload.ImagePng(ByteArray(32) { 2 }),
            ClipboardObservationSource.FOREGROUND_WATCHER,
        )
        assertTrue(queue.enqueue(smallImage, caps) is SyncQueueEnqueueResult.Accepted)
        assertEquals(
            ReplayRequirements(
                payloadKinds = setOf(ClipboardPayloadKind.TEXT_BUNDLE, ClipboardPayloadKind.IMAGE_PNG),
                maxBodyBytes = 32,
            ),
            queue.replayRequirements(),
        )

        val third = ClipboardSnapshot.of(ClipboardPayload.Text(TextBundle("gamma")), ClipboardObservationSource.MANUAL_INPUT)
        val rejectedCount = queue.enqueue(third, caps)
        assertTrue(rejectedCount is SyncQueueEnqueueResult.Rejected)
        assertEquals(
            SyncQueueRejectionKind.PENDING_EVENT_LIMIT_EXCEEDED,
            (rejectedCount as SyncQueueEnqueueResult.Rejected).kind,
        )

        assertTrue(queue.pruneAckedUpTo(1L))
        assertEquals(1, queue.pendingCount())
        assertEquals(32, queue.pendingImageBytes())

        assertThrows(ProtocolException.Framing::class.java) {
            queue.pruneAckedUpTo(99L)
        }
    }

    @Test
    fun `echo filter primes baseline without emitting suppresses remote echo and expires TTL`() {
        val clock = FakeClock()
        val filter = ClipboardEchoFilter(clock = clock, suppressionTtlMs = 1_000L)

        val initialFp = ClipboardPayload.Text(TextBundle("existing password")).fingerprint()
        filter.primeBaseline(initialFp)
        assertFalse(filter.shouldEmitLocalObservation(initialFp))

        val remoteFp = ClipboardPayload.Text(TextBundle("from desktop")).fingerprint()
        filter.recordRemoteApply(remoteFp)
        assertFalse(filter.shouldEmitLocalObservation(remoteFp))

        // Different local copy is emitted immediately.
        val localFp = ClipboardPayload.Text(TextBundle("copied on phone")).fingerprint()
        assertTrue(filter.shouldEmitLocalObservation(localFp))
        // Repeated identical observation is deduplicated.
        assertFalse(filter.shouldEmitLocalObservation(localFp))

        // Explicit manual send bypasses unchanged check but suppresses immediate self-write callback.
        assertTrue(filter.shouldEmitLocalObservation(localFp, bypassUnchangedCheck = true))
        assertFalse(filter.shouldEmitLocalObservation(localFp))

        // Image URI fast-path suppression expires after TTL.
        val imgFp = ClipboardPayload.ImagePng(byteArrayOf(1, 2, 3)).fingerprint()
        filter.recordRemoteApply(imgFp, appliedImageUri = "content://com.doraemon.windsend.fileprovider/clip/1.png")
        assertTrue(filter.isRecentlyAppliedImageUri("content://com.doraemon.windsend.fileprovider/clip/1.png"))
        clock.advanceMs(1_001L)
        assertFalse(filter.isRecentlyAppliedImageUri("content://com.doraemon.windsend.fileprovider/clip/1.png"))
    }
}

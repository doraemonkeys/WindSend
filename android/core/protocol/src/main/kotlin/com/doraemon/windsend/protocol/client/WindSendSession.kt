package com.doraemon.windsend.protocol.client

import com.doraemon.windsend.protocol.ProtocolException
import com.doraemon.windsend.protocol.ProtocolException.UnconfirmedClipboardWrite
import com.doraemon.windsend.protocol.RouteAction
import com.doraemon.windsend.protocol.RouteDataType
import com.doraemon.windsend.protocol.RouteRequestHead
import com.doraemon.windsend.protocol.RouteResponseHead
import com.doraemon.windsend.protocol.RouteTransferInfo
import com.doraemon.windsend.protocol.SetRelayServerRequest
import com.doraemon.windsend.protocol.UploadOperationInfo
import com.doraemon.windsend.protocol.UploadType
import com.doraemon.windsend.protocol.WireFrameCodec
import com.doraemon.windsend.protocol.WireResponseFrame
import com.doraemon.windsend.protocol.crypto.AesGcmCipher
import com.doraemon.windsend.protocol.crypto.AuthHeaderGenerator
import com.doraemon.windsend.protocol.io.PositionedByteSink
import com.doraemon.windsend.protocol.io.PositionedByteSource
import com.doraemon.windsend.protocol.sync.ClipboardSyncTransport
import com.doraemon.windsend.protocol.sync.StreamClipboardSyncTransport
import com.doraemon.windsend.protocol.tls.TransportConnection
import com.doraemon.windsend.protocol.transfer.ConnectionMode
import com.doraemon.windsend.protocol.transfer.DownloadPlan
import kotlinx.serialization.encodeToString
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.Closeable
import java.io.IOException
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException

/**
 * Persistent authenticated WindSend session over an already-established pinned TLS connection.
 *
 * `windSend-rs` keeps a TLS stream open in a loop serving multiple sequential requests until EOF
 * or `endConnection`. Modeling this reusable session separately from single-shot [WindSendClient]
 * helpers lets future connection pooling (chunked file transfer) reuse the exact same wire logic.
 */
class WindSendSession(
    private val connection: TransportConnection,
    private val localDeviceName: String,
    private val targetIp: String,
    private val cipher: AesGcmCipher,
    private val authGenerator: AuthHeaderGenerator,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : Closeable {
    private val closed = AtomicBoolean(false)

    val isClosed: Boolean
        get() = closed.get()

    val sniHost: String?
        get() = connection.sniHost

    suspend fun ping(readTimeoutMs: Int = ClientTimeouts.DEFAULT_PROBE_TIMEOUT_MS) {
        val auth = authGenerator.generate(targetIp)
        val request = RouteRequestHead(
            action = RouteAction.PING,
            deviceName = localDeviceName,
            timeIp = auth.encryptedTimeIpHex,
            aad = auth.aad,
        )
        val response = exchange(
            request = request,
            body = EMPTY_BYTES,
            readTimeoutMs = readTimeoutMs,
            maxResponseBodyBytes = WireFrameCodec.MAX_CONTROL_BODY_BYTES,
        )
        ensureOk(response.head)
        val decrypted = cipher.decrypt(
            packet = response.body,
            aad = auth.aad.toByteArray(StandardCharsets.UTF_8),
        )
        val pongText = String(decrypted, StandardCharsets.UTF_8)
        if (pongText != EXPECTED_PONG) {
            throw ProtocolException.Framing("Unexpected ping challenge response: '$pongText'")
        }
    }

    // Stay on the session worker through decoding and planning. Returning the raw frame to
    // the caller would put work proportional to the file count back on the UI thread.
    suspend fun copy(
        readTimeoutMs: Int = ClientTimeouts.DEFAULT_READ_TIMEOUT_MS,
    ): CopyPayload = withContext(ioDispatcher) {
        val auth = authGenerator.generate(targetIp)
        val request = RouteRequestHead(
            action = RouteAction.COPY,
            deviceName = localDeviceName,
            timeIp = auth.encryptedTimeIpHex,
            aad = auth.aad,
        )
        val response = exchange(
            request = request,
            body = EMPTY_BYTES,
            readTimeoutMs = readTimeoutMs,
            maxResponseBodyBytes = WireFrameCodec.DEFAULT_MAX_BODY_BYTES,
        )
        ensureOk(response.head)
        when (response.head.dataType) {
            RouteDataType.TEXT, RouteDataType.UNKNOWN -> {
                CopyPayload.Text(String(response.body, StandardCharsets.UTF_8))
            }

            RouteDataType.CLIP_IMAGE -> {
                CopyPayload.Image(
                    fileName = response.head.msg,
                    pngBytes = response.body,
                )
            }

            RouteDataType.FILES -> {
                val jsonText = String(response.body, StandardCharsets.UTF_8)
                val items = try {
                    WireFrameCodec.wireJson.decodeFromString<List<RouteTransferInfo>>(jsonText)
                } catch (err: IllegalArgumentException) {
                    throw ProtocolException.Framing("Malformed copy files metadata JSON", err)
                }
                ensureActive()
                CopyPayload.Files(
                    plan = DownloadPlan.fromServerItems(items),
                    reportedTotalBytes = response.head.totalFileSize,
                )
            }

            RouteDataType.BINARY -> {
                throw ProtocolException.Framing("Unexpected binary dataType in copy response")
            }
        }
    }

    suspend fun pasteText(
        text: String,
        readTimeoutMs: Int = ClientTimeouts.DEFAULT_READ_TIMEOUT_MS,
    ) {
        val payloadBytes = text.toByteArray(StandardCharsets.UTF_8)
        val auth = authGenerator.generate(targetIp)
        val request = RouteRequestHead(
            action = RouteAction.PASTE_TEXT,
            deviceName = localDeviceName,
            timeIp = auth.encryptedTimeIpHex,
            aad = auth.aad,
            dataLen = payloadBytes.size.toLong(),
        )
        val response = exchange(
            request = request,
            body = payloadBytes,
            readTimeoutMs = readTimeoutMs,
            maxResponseBodyBytes = WireFrameCodec.MAX_CONTROL_BODY_BYTES,
        )
        ensureOk(response.head)
    }

    suspend fun syncClipboard(
        input: SyncClipboardInput,
        readTimeoutMs: Int = ClientTimeouts.DEFAULT_READ_TIMEOUT_MS,
    ): SyncClipboardPayload {
        val (syncDataType, payloadBytes) = when (input) {
            is SyncClipboardInput.Text -> {
                RouteDataType.TEXT to input.text.toByteArray(StandardCharsets.UTF_8)
            }

            is SyncClipboardInput.Image -> {
                RouteDataType.CLIP_IMAGE to input.imageBytes
            }
        }
        val auth = authGenerator.generate(targetIp)
        val request = RouteRequestHead(
            action = RouteAction.SYNC_TEXT,
            deviceName = localDeviceName,
            timeIp = auth.encryptedTimeIpHex,
            aad = auth.aad,
            dataLen = payloadBytes.size.toLong(),
            syncDataType = syncDataType,
        )
        val response = exchange(
            request = request,
            body = payloadBytes,
            readTimeoutMs = readTimeoutMs,
            maxResponseBodyBytes = WireFrameCodec.DEFAULT_MAX_BODY_BYTES,
        )
        ensureOk(response.head)
        return when (response.head.dataType) {
            RouteDataType.CLIP_IMAGE -> SyncClipboardPayload.Image(
                fileName = response.head.msg,
                pngBytes = response.body,
            )

            RouteDataType.TEXT, RouteDataType.UNKNOWN -> SyncClipboardPayload.Text(
                String(response.body, StandardCharsets.UTF_8),
            )

            RouteDataType.FILES, RouteDataType.BINARY -> {
                throw ProtocolException.Framing(
                    "Unexpected dataType '${response.head.dataType.wireName}' in syncClipboard response",
                )
            }
        }
    }

    /**
     * Announces an upcoming multi-file/directory upload batch (`uploadType = uploadInfo`) and
     * creates any empty directories declared in [info] on the remote peer.
     */
    suspend fun sendUploadOperationInfo(
        opId: Long,
        info: UploadOperationInfo,
        readTimeoutMs: Int = ClientTimeouts.DEFAULT_READ_TIMEOUT_MS,
    ) {
        validateUnsigned32("opId", opId)
        val payloadBytes = WireFrameCodec.wireJson.encodeToString(info)
            .toByteArray(StandardCharsets.UTF_8)
        val auth = authGenerator.generate(targetIp)
        val request = RouteRequestHead(
            action = RouteAction.PASTE_FILE,
            deviceName = localDeviceName,
            timeIp = auth.encryptedTimeIpHex,
            aad = auth.aad,
            uploadType = UploadType.UPLOAD_INFO,
            dataLen = payloadBytes.size.toLong(),
            opID = opId,
        )
        val response = exchange(
            request = request,
            body = payloadBytes,
            readTimeoutMs = readTimeoutMs,
            maxResponseBodyBytes = WireFrameCodec.MAX_CONTROL_BODY_BYTES,
        )
        ensureOk(response.head)
    }

    /**
     * Streams a single file range `[start, end)` directly from [source] over TLS using a
     * caller-owned reusable [buffer], matching `windSend-rs/src/route/paste.rs::paste_file_handler`
     * (including `start == 0 && end == 0` for 0-byte files).
     */
    suspend fun uploadFilePart(
        opId: Long,
        fileId: Long,
        relativePath: String,
        fileSize: Long,
        start: Long,
        end: Long,
        source: PositionedByteSource,
        buffer: ByteArray,
        readTimeoutMs: Int = ClientTimeouts.DEFAULT_TRANSFER_READ_TIMEOUT_MS,
        onBytesWritten: (Int) -> Unit = {},
    ) {
        validateUnsigned32("opId", opId)
        validateUnsigned32("fileId", fileId)
        require(relativePath.isNotBlank()) { "relativePath must not be blank" }
        require(fileSize >= 0L) { "fileSize must be non-negative, got $fileSize" }
        require(start >= 0L && end >= start && end <= fileSize) {
            "Invalid part range [$start, $end) for fileSize=$fileSize"
        }
        if (fileSize == 0L) {
            require(start == 0L && end == 0L) { "Empty file must use range [0, 0)" }
        }

        val auth = authGenerator.generate(targetIp)
        val request = RouteRequestHead(
            action = RouteAction.PASTE_FILE,
            deviceName = localDeviceName,
            timeIp = auth.encryptedTimeIpHex,
            aad = auth.aad,
            fileID = fileId,
            fileSize = fileSize,
            path = relativePath,
            uploadType = UploadType.FILE,
            start = start,
            end = end,
            dataLen = end - start,
            opID = opId,
        )

        // Closing TLS cannot unblock a provider pipe. Shared channels must outlive all their workers.
        val exclusiveSource = source.takeUnless { it.supportsRandomAccess }
        val response = runCancellableIo(readTimeoutMs, closeOnCancel = exclusiveSource) { checkActive ->
            WireFrameCodec.writeRequestHeadAndStreamRange(
                output = connection.output,
                head = request,
                source = source,
                start = start,
                end = end,
                buffer = buffer,
                onBytesWritten = onBytesWritten,
                checkActive = checkActive,
            )
            WireFrameCodec.readResponseFrame(
                input = connection.input,
                maxBodyBytes = WireFrameCodec.MAX_CONTROL_BODY_BYTES,
            )
        }
        ensureOk(response.head)
    }

    /**
     * Streams a single remote file range `[start, end)` directly into [sink] using a caller-owned
     * reusable [buffer], matching `windSend-rs/src/route/copy.rs::download_handler`.
     *
     * Note: [remotePath] must be the exact path returned by `copy()` (preserving Windows `\`
     * separators when talking to a Windows peer) because the server passes `head.path` directly to
     * `tokio::fs::File::open`.
     */
    suspend fun downloadFilePart(
        remotePath: String,
        start: Long,
        end: Long,
        sink: PositionedByteSink,
        buffer: ByteArray,
        readTimeoutMs: Int = ClientTimeouts.DEFAULT_TRANSFER_READ_TIMEOUT_MS,
        onBytesWritten: (Int) -> Unit = {},
    ) {
        require(remotePath.isNotBlank()) { "remotePath must not be blank" }
        require(start >= 0L && end >= start) { "Invalid download range [$start, $end)" }
        require(buffer.isNotEmpty()) { "Streaming scratch buffer must not be empty" }

        val expectedBytes = end - start
        val auth = authGenerator.generate(targetIp)
        val request = RouteRequestHead(
            action = RouteAction.DOWNLOAD,
            deviceName = localDeviceName,
            timeIp = auth.encryptedTimeIpHex,
            aad = auth.aad,
            path = remotePath,
            start = start,
            end = end,
            dataLen = 0L,
        )

        val head = runCancellableIo(readTimeoutMs) { checkActive ->
            checkActive()
            WireFrameCodec.writeRequestFrame(connection.output, request)
            WireFrameCodec.readResponseHeadAndStreamBody(
                input = connection.input,
                expectedBytes = expectedBytes,
                sink = sink,
                startPosition = start,
                buffer = buffer,
                onBytesWritten = onBytesWritten,
                checkActive = checkActive,
            )
        }
        ensureOk(head)
    }

    /**
     * Pushes relay server configuration to desktop `windSend-rs` (`setRelayServer`).
     */
    suspend fun setRelayServer(
        request: SetRelayServerRequest,
        readTimeoutMs: Int = ClientTimeouts.DEFAULT_READ_TIMEOUT_MS,
    ) {
        val payloadBytes = WireFrameCodec.wireJson.encodeToString(request)
            .toByteArray(StandardCharsets.UTF_8)
        val auth = authGenerator.generate(targetIp)
        val head = RouteRequestHead(
            action = RouteAction.SET_RELAY_SERVER,
            deviceName = localDeviceName,
            timeIp = auth.encryptedTimeIpHex,
            aad = auth.aad,
            dataLen = payloadBytes.size.toLong(),
        )
        val response = exchange(
            request = head,
            body = payloadBytes,
            readTimeoutMs = readTimeoutMs,
            maxResponseBodyBytes = WireFrameCodec.MAX_CONTROL_BODY_BYTES,
        )
        ensureOk(response.head)
    }

    /**
     * Upgrades this authenticated WindSend router connection into a full-duplex
     * `subscribeClipboard` v1 frame transport (`windSend-rs/src/route/sync_session.rs`).
     *
     * On success, ownership of the underlying TLS [TransportConnection] transfers to the returned
     * [ClipboardSyncTransport] and this [WindSendSession] is marked closed without closing the
     * socket.
     */
    suspend fun upgradeToClipboardSync(
        mode: ConnectionMode,
        readTimeoutMs: Int = ClientTimeouts.DEFAULT_READ_TIMEOUT_MS,
    ): ClipboardSyncTransport {
        val auth = authGenerator.generate(targetIp)
        val request = RouteRequestHead(
            action = RouteAction.SUBSCRIBE_CLIPBOARD,
            deviceName = localDeviceName,
            timeIp = auth.encryptedTimeIpHex,
            aad = auth.aad,
            dataLen = 0L,
        )
        val response = exchange(
            request = request,
            body = EMPTY_BYTES,
            readTimeoutMs = readTimeoutMs,
            maxResponseBodyBytes = WireFrameCodec.MAX_CONTROL_BODY_BYTES,
        )
        ensureOk(response.head)
        if (response.head.dataLen != 0L || response.body.isNotEmpty()) {
            throw ProtocolException.Framing(
                "subscribeClipboard transport upgrade must not include a response body (dataLen=${response.head.dataLen})",
            )
        }
        closed.set(true)
        return StreamClipboardSyncTransport(
            connection = connection,
            mode = mode,
            ioDispatcher = ioDispatcher,
        )
    }

    /**
     * Signals orderly tunnel close (`endConnection`). The server closes the router loop without
     * returning a response frame.
     */
    suspend fun endConnection(writeTimeoutMs: Int = ClientTimeouts.DEFAULT_PROBE_TIMEOUT_MS) {
        val auth = authGenerator.generate(targetIp)
        val request = RouteRequestHead(
            action = RouteAction.END_CONNECTION,
            deviceName = localDeviceName,
            timeIp = auth.encryptedTimeIpHex,
            aad = auth.aad,
        )
        // Socket.soTimeout only bounds blocking reads; enforce an explicit coroutine timeout so
        // runCancellableIo closes a half-open or backpressured relay socket promptly even inside
        // NonCancellable teardown blocks.
        val finished = withTimeoutOrNull(writeTimeoutMs.toLong().coerceAtLeast(1L)) {
            runCancellableIo(writeTimeoutMs) {
                WireFrameCodec.writeRequestFrame(connection.output, request)
            }
            true
        }
        if (finished != true) {
            throw ProtocolException.Timeout("Timed out sending endConnection after ${writeTimeoutMs}ms")
        }
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            connection.close()
        }
    }

    private suspend fun exchange(
        request: RouteRequestHead,
        body: ByteArray,
        readTimeoutMs: Int,
        maxResponseBodyBytes: Int,
    ): WireResponseFrame {
        return runCancellableIo(readTimeoutMs) { checkActive ->
            val frame = WireFrameCodec.RequestFrame(request, body)
            val output = connection.output
            checkActive()
            // A failed TLS write or flush cannot tell us how many bytes reached the peer.
            // A complete rejection (including 401) is handled separately by ensureOk.
            var phase = UnconfirmedClipboardWrite.Phase.WRITE
            try {
                frame.writeTo(output)
                phase = UnconfirmedClipboardWrite.Phase.RESPONSE
                WireFrameCodec.readResponseFrame(connection.input, maxResponseBodyBytes)
            } catch (err: Exception) {
                val operation = request.clipboardWrite() ?: throw err
                throw UnconfirmedClipboardWrite(operation, phase, mapSessionIoError(err))
            }
        }
    }

    private suspend fun <T> runCancellableIo(
        timeoutMs: Int,
        closeOnCancel: Closeable? = null,
        block: (checkActive: () -> Unit) -> T,
    ): T {
        return runCancellableBlockingIo(
            connection = connection,
            timeoutMs = timeoutMs,
            ioDispatcher = ioDispatcher,
            onCancelledClose = {
                closed.set(true)
                runCatching { closeOnCancel?.close() }
            },
            block = block,
        )
    }

    private fun validateUnsigned32(name: String, value: Long) {
        require(value in 1L..UNSIGNED_32_MAX) {
            "$name must be a non-zero unsigned 32-bit integer, got $value"
        }
    }

    private fun ensureOk(head: RouteResponseHead) {
        if (head.isUnauthorized) {
            throw ProtocolException.Unauthorized(head.msg.ifBlank { "Unauthorized (401)" })
        }
        if (!head.isSuccess) {
            throw ProtocolException.RequestRejected(
                statusCode = head.code,
                message = head.msg.ifBlank { "Server rejected request with code ${head.code}" },
            )
        }
    }

    companion object {
        private const val EXPECTED_PONG: String = "pong"
        private const val UNSIGNED_32_MAX: Long = 0xFFFF_FFFFL
        private val EMPTY_BYTES = ByteArray(0)
    }
}

private fun RouteRequestHead.clipboardWrite(): UnconfirmedClipboardWrite.Operation? = when (action) {
    RouteAction.PASTE_TEXT -> UnconfirmedClipboardWrite.Operation.PUSH_TEXT
    // The desktop only returns a snapshot when there is no swap payload.
    RouteAction.SYNC_TEXT -> if (dataLen > 0) UnconfirmedClipboardWrite.Operation.SWAP else null
    else -> null
}

internal suspend fun <T> runCancellableBlockingIo(
    connection: TransportConnection,
    timeoutMs: Int,
    ioDispatcher: CoroutineDispatcher,
    onCancelledClose: () -> Unit = {},
    block: (checkActive: () -> Unit) -> T,
): T {
    val completed = AtomicBoolean(false)
    val cancelled = AtomicBoolean(false)
    val checkActive: () -> Unit = {
        if (cancelled.get()) {
            throw CancellationException("WindSend blocking I/O cancelled")
        }
    }
    // Enter ioDispatcher before spawning the UNDISPATCHED cancellation watcher so closing the
    // SSLSocket on coroutine cancellation never runs on Android's Main thread.
    return withContext(ioDispatcher) {
        coroutineScope {
            val cancelWatcher = launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    awaitCancellation()
                } finally {
                    if (completed.compareAndSet(false, true)) {
                        cancelled.set(true)
                        onCancelledClose()
                        runCatching { connection.close() }
                    }
                }
            }
            try {
                connection.setReadTimeoutMillis(timeoutMs)
                val result = block(checkActive)
                completed.set(true)
                result
            } catch (err: Throwable) {
                currentCoroutineContext().ensureActive()
                throw mapSessionIoError(err)
            } finally {
                completed.set(true)
                cancelWatcher.cancel()
            }
        }
    }
}

internal fun mapSessionIoError(err: Throwable): ProtocolException {
    return when (err) {
        is CancellationException -> throw err
        is ProtocolException -> err
        is SocketTimeoutException -> ProtocolException.Timeout(
            "Timed out waiting for WindSend response",
            err,
        )

        // Post-handshake socket resets / Wi-Fi drops on Android Conscrypt surface as generic
        // SSLException rather than SocketException; only genuine handshake/verification subtypes
        // should report TLS_HANDSHAKE and suppress LAN rediscovery.
        is SSLHandshakeException, is SSLPeerUnverifiedException -> ProtocolException.TlsHandshake(
            "TLS handshake error during session I/O: ${err.message ?: err::class.java.simpleName}",
            err,
        )

        is SSLException -> ProtocolException.NetworkUnreachable(
            "TLS connection lost during WindSend RPC: ${err.message ?: err::class.java.simpleName}",
            err,
        )

        is IOException -> ProtocolException.NetworkUnreachable(
            "Connection lost during WindSend RPC: ${err.message ?: err::class.java.simpleName}",
            err,
        )

        // A local failure after receiving a reply is not evidence of a stale address.
        is Exception -> ProtocolException.UnexpectedSessionFailure(err)
        else -> throw err
    }
}

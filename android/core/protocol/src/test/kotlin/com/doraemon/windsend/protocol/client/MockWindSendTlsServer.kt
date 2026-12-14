package com.doraemon.windsend.protocol.client

import com.doraemon.windsend.protocol.MatchResponseBody
import com.doraemon.windsend.protocol.PathType
import com.doraemon.windsend.protocol.RouteAction
import com.doraemon.windsend.protocol.RouteDataType
import com.doraemon.windsend.protocol.RouteRequestHead
import com.doraemon.windsend.protocol.RouteResponseHead
import com.doraemon.windsend.protocol.RouteTransferInfo
import com.doraemon.windsend.protocol.SetRelayServerRequest
import com.doraemon.windsend.protocol.UploadOperationInfo
import com.doraemon.windsend.protocol.UploadType
import com.doraemon.windsend.protocol.WireFrameCodec
import com.doraemon.windsend.protocol.crypto.AesGcmCipher
import com.doraemon.windsend.protocol.crypto.HexEncoding
import com.doraemon.windsend.protocol.tls.TestCertificateAuthority
import kotlinx.serialization.encodeToString
import java.io.Closeable
import java.net.InetAddress
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket

/**
 * Real in-process TLS mock implementing `windSend-rs`'s framing, auth, match, ping, copy,
 * pasteText, syncText swap, and endConnection wire semantics for JVM integration tests.
 */
internal class MockWindSendTlsServer(
    val certPair: TestCertificateAuthority.IssuedCertPair,
    val secretKeyHex: String = DEFAULT_SECRET_KEY_HEX,
    val serverDeviceName: String = "Desktop-RS",
    var allowMatch: Boolean = true,
    var matchOverrideCaPem: String? = null,
) : Closeable {
    private val cipher = AesGcmCipher.fromHex(secretKeyHex)
    private val sslServerSocket: SSLServerSocket = certPair.buildServerSslContext()
        .serverSocketFactory
        .createServerSocket(0, 16, InetAddress.getByName("127.0.0.1")) as SSLServerSocket
    private val executor: ExecutorService = Executors.newCachedThreadPool()
    private val running = AtomicBoolean(true)

    val port: Int get() = sslServerSocket.localPort
    val receivedActions = CopyOnWriteArrayList<RouteAction>()
    val clipboardText = AtomicReference("initial-desktop-text")
    val clipboardImage = AtomicReference<Pair<String, ByteArray>?>(null)
    val clipboardFiles = AtomicReference<List<RouteTransferInfo>?>(null)
    val rejectNextWithBadRequest = AtomicReference<String?>(null)
    val receivedOpInfos = ConcurrentHashMap<Long, UploadOperationInfo>()
    val receivedUploads = ConcurrentHashMap<Long, ReceivedUploadedFile>()
    val downloadableFiles = ConcurrentHashMap<String, ByteArray>()
    val downloadRequests = CopyOnWriteArrayList<Triple<String, Long, Long>>()
    val totalConnectionsAccepted = AtomicInteger(0)
    val endConnectionCount = AtomicInteger(0)
    val lastSetRelayServerRequest = AtomicReference<SetRelayServerRequest?>(null)
    val filePartDelayMs = AtomicLong(0L)
    val pingDelayMs = AtomicLong(0L)
    val beforeNextFilePart = AtomicReference<(() -> Unit)?>(null)
    val beforeNextClipboardReply = AtomicReference<(() -> Unit)?>(null)
    val dropConnectionOnFilePart = AtomicBoolean(false)
    val dropConnectionOnDownload = AtomicBoolean(false)
    val truncateDownloadBytes = AtomicLong(0L)
    val clipboardSyncTakeOverHandler = AtomicReference<((java.io.InputStream, java.io.OutputStream) -> Unit)?>(null)

    class ReceivedUploadedFile(
        val fileId: Long,
        val opId: Long,
        val path: String,
        val expectedSize: Long,
    ) {
        val bytes: ByteArray = ByteArray(expectedSize.toInt())
        val ranges: MutableList<Pair<Long, Long>> = CopyOnWriteArrayList()

        @Synchronized
        fun writeRange(start: Long, data: ByteArray) {
            if (data.isNotEmpty()) {
                System.arraycopy(data, 0, bytes, start.toInt(), data.size)
            }
            ranges.add(start to (start + data.size))
        }
    }

    init {
        executor.submit { acceptLoop() }
    }

    private fun acceptLoop() {
        while (running.get()) {
            val socket = try {
                sslServerSocket.accept() as SSLSocket
            } catch (_: Throwable) {
                break
            }
            totalConnectionsAccepted.incrementAndGet()
            executor.submit { handleClient(socket) }
        }
    }

    private fun handleClient(socket: SSLSocket) {
        socket.use { conn ->
            runCatching {
                conn.startHandshake()
                val input = conn.inputStream
                val output = conn.outputStream
                while (running.get()) {
                    val head = try {
                        WireFrameCodec.readRequestHead(input)
                    } catch (_: Throwable) {
                        break
                    }
                    receivedActions.add(head.action)

                    if (head.action == RouteAction.MATCH) {
                        handleMatch(output)
                        continue
                    }

                    if (!verifyAuth(head)) {
                        WireFrameCodec.writeResponseFrame(
                            output = output,
                            head = RouteResponseHead(
                                code = RouteResponseHead.HTTP_UNAUTHORIZED,
                                msg = "decrypt failed",
                            ),
                        )
                        break
                    }

                    val forcedBadReq = rejectNextWithBadRequest.getAndSet(null)
                    if (forcedBadReq != null) {
                        if (head.dataLen > 0) {
                            WireFrameCodec.readExactBytes(input, head.dataLen.toInt())
                        }
                        WireFrameCodec.writeResponseFrame(
                            output = output,
                            head = RouteResponseHead(
                                code = RouteResponseHead.HTTP_BAD_REQUEST,
                                msg = forcedBadReq,
                            ),
                        )
                        continue
                    }

                    when (head.action) {
                        RouteAction.PING -> {
                            val delayMs = pingDelayMs.get()
                            if (delayMs > 0L) {
                                Thread.sleep(delayMs)
                            }
                            val encryptedPong = cipher.encrypt(
                                plaintext = "pong".toByteArray(StandardCharsets.UTF_8),
                                aad = head.aad.toByteArray(StandardCharsets.UTF_8),
                            )
                            WireFrameCodec.writeResponseFrame(
                                output = output,
                                head = RouteResponseHead(
                                    code = RouteResponseHead.HTTP_OK,
                                    msg = "verify success",
                                    dataType = RouteDataType.TEXT,
                                    dataLen = encryptedPong.size.toLong(),
                                ),
                                body = encryptedPong,
                            )
                        }

                        RouteAction.COPY -> {
                            beforeNextClipboardReply.getAndSet(null)?.invoke()
                            handleCopy(output)
                        }

                        RouteAction.PASTE_TEXT -> {
                            val body = WireFrameCodec.readExactBytes(input, head.dataLen.toInt())
                            clipboardText.set(String(body, StandardCharsets.UTF_8))
                            clipboardImage.set(null)
                            beforeNextClipboardReply.getAndSet(null)?.invoke()
                            WireFrameCodec.writeResponseFrame(
                                output = output,
                                head = RouteResponseHead(
                                    code = RouteResponseHead.HTTP_OK,
                                    msg = "Paste success",
                                ),
                            )
                        }

                        RouteAction.PASTE_FILE -> {
                            val keepAlive = handlePasteFile(head, input, output)
                            if (!keepAlive) break
                        }

                        RouteAction.DOWNLOAD -> {
                            val keepAlive = handleDownload(head, output)
                            if (!keepAlive) break
                        }

                        RouteAction.SYNC_TEXT -> handleSyncText(head, input, output)

                        RouteAction.SET_RELAY_SERVER -> {
                            val body = WireFrameCodec.readExactBytes(input, head.dataLen.toInt())
                            val req = WireFrameCodec.wireJson.decodeFromString<SetRelayServerRequest>(
                                String(body, StandardCharsets.UTF_8),
                            )
                            lastSetRelayServerRequest.set(req)
                            WireFrameCodec.writeResponseFrame(
                                output = output,
                                head = RouteResponseHead(
                                    code = RouteResponseHead.HTTP_OK,
                                    msg = "success",
                                ),
                            )
                        }

                        RouteAction.END_CONNECTION -> {
                            endConnectionCount.incrementAndGet()
                            break
                        }

                        RouteAction.SUBSCRIBE_CLIPBOARD -> {
                            val handler = clipboardSyncTakeOverHandler.get()
                            if (handler == null) {
                                WireFrameCodec.writeResponseFrame(
                                    output = output,
                                    head = RouteResponseHead(
                                        code = RouteResponseHead.HTTP_BAD_REQUEST,
                                        msg = "unknown action: \"subscribeClipboard\"",
                                    ),
                                )
                            } else {
                                // Mirror `windSend-rs/src/route/sync_session.rs::prepare_subscription_take_over`
                                WireFrameCodec.writeResponseFrame(
                                    output = output,
                                    head = RouteResponseHead(
                                        code = RouteResponseHead.HTTP_OK,
                                        msg = "",
                                        dataType = RouteDataType.TEXT,
                                        dataLen = 0L,
                                    ),
                                )
                                handler(input, output)
                                break
                            }
                        }

                        else -> {
                            WireFrameCodec.writeResponseFrame(
                                output = output,
                                head = RouteResponseHead(
                                    code = RouteResponseHead.HTTP_BAD_REQUEST,
                                    msg = "unsupported action: ${head.action.wireName}",
                                ),
                            )
                        }
                    }
                }
            }
        }
    }

    private fun handleMatch(output: java.io.OutputStream) {
        if (!allowMatch) {
            WireFrameCodec.writeResponseFrame(
                output = output,
                head = RouteResponseHead(
                    code = RouteResponseHead.HTTP_UNAUTHORIZED,
                    msg = "search not allowed",
                ),
            )
            return
        }
        val bodyJson = WireFrameCodec.wireJson.encodeToString(
            MatchResponseBody(
                deviceName = serverDeviceName,
                secretKeyHex = secretKeyHex,
                caCertificate = matchOverrideCaPem ?: certPair.caPem,
            ),
        )
        WireFrameCodec.writeResponseFrame(
            output = output,
            head = RouteResponseHead(
                code = RouteResponseHead.HTTP_OK,
                msg = bodyJson,
                dataType = RouteDataType.TEXT,
                dataLen = 0L,
            ),
        )
    }

    private fun handleCopy(output: java.io.OutputStream) {
        val files = clipboardFiles.get()
        if (!files.isNullOrEmpty()) {
            val body = WireFrameCodec.wireJson.encodeToString(files).toByteArray(StandardCharsets.UTF_8)
            val total = files.filter { it.type == PathType.FILE }.sumOf { it.size }
            WireFrameCodec.writeResponseFrame(
                output = output,
                head = RouteResponseHead(
                    code = RouteResponseHead.HTTP_OK,
                    msg = "copy success",
                    totalFileSize = total,
                    dataType = RouteDataType.FILES,
                    dataLen = body.size.toLong(),
                ),
                body = body,
            )
            return
        }
        val img = clipboardImage.get()
        if (img != null) {
            WireFrameCodec.writeResponseFrame(
                output = output,
                head = RouteResponseHead(
                    code = RouteResponseHead.HTTP_OK,
                    msg = img.first,
                    dataType = RouteDataType.CLIP_IMAGE,
                    dataLen = img.second.size.toLong(),
                ),
                body = img.second,
            )
            return
        }
        val textBytes = clipboardText.get().toByteArray(StandardCharsets.UTF_8)
        WireFrameCodec.writeResponseFrame(
            output = output,
            head = RouteResponseHead(
                code = RouteResponseHead.HTTP_OK,
                msg = "",
                dataType = RouteDataType.TEXT,
                dataLen = textBytes.size.toLong(),
            ),
            body = textBytes,
        )
    }

    private fun handleSyncText(
        head: RouteRequestHead,
        input: java.io.InputStream,
        output: java.io.OutputStream,
    ) {
        // Mirror windSend-rs swap semantics: snapshot before applying client payload.
        val prevImage = clipboardImage.get()
        val prevText = clipboardText.get()

        val incoming = if (head.dataLen > 0) {
            WireFrameCodec.readExactBytes(input, head.dataLen.toInt())
        } else {
            ByteArray(0)
        }
        if (head.syncDataType == RouteDataType.CLIP_IMAGE) {
            clipboardImage.set("received.png" to incoming)
        } else if (incoming.isNotEmpty()) {
            clipboardText.set(String(incoming, StandardCharsets.UTF_8))
            clipboardImage.set(null)
        }

        beforeNextClipboardReply.getAndSet(null)?.invoke()
        if (prevImage != null) {
            WireFrameCodec.writeResponseFrame(
                output = output,
                head = RouteResponseHead(
                    code = RouteResponseHead.HTTP_OK,
                    msg = prevImage.first,
                    dataType = RouteDataType.CLIP_IMAGE,
                    dataLen = prevImage.second.size.toLong(),
                ),
                body = prevImage.second,
            )
        } else {
            val prevBytes = prevText.toByteArray(StandardCharsets.UTF_8)
            WireFrameCodec.writeResponseFrame(
                output = output,
                head = RouteResponseHead(
                    code = RouteResponseHead.HTTP_OK,
                    msg = "",
                    dataType = RouteDataType.TEXT,
                    dataLen = prevBytes.size.toLong(),
                ),
                body = prevBytes,
            )
        }
    }

    private fun handlePasteFile(
        head: RouteRequestHead,
        input: java.io.InputStream,
        output: java.io.OutputStream,
    ): Boolean {
        if (head.uploadType == UploadType.UPLOAD_INFO) {
            val payload = WireFrameCodec.readExactBytes(input, head.dataLen.toInt())
            val opInfo = WireFrameCodec.wireJson.decodeFromString<UploadOperationInfo>(
                String(payload, StandardCharsets.UTF_8),
            )
            val existing = receivedOpInfos.putIfAbsent(head.opID, opInfo)
            if (existing != null) {
                WireFrameCodec.writeResponseFrame(
                    output = output,
                    head = RouteResponseHead(
                        code = RouteResponseHead.HTTP_BAD_REQUEST,
                        msg = "opID: ${head.opID} already exist",
                    ),
                )
                return true
            }
            WireFrameCodec.writeResponseFrame(
                output = output,
                head = RouteResponseHead(
                    code = RouteResponseHead.HTTP_OK,
                    msg = "create dirs success",
                ),
            )
            return true
        }

        if (head.end <= head.start && !(head.end == 0L && head.start == 0L)) {
            WireFrameCodec.writeResponseFrame(
                output = output,
                head = RouteResponseHead(
                    code = RouteResponseHead.HTTP_BAD_REQUEST,
                    msg = "invalid file part, start:${head.start}, end:${head.end}",
                ),
            )
            return true
        }
        val expectedLen = head.end - head.start
        if (head.dataLen != expectedLen) {
            WireFrameCodec.writeResponseFrame(
                output = output,
                head = RouteResponseHead(
                    code = RouteResponseHead.HTTP_BAD_REQUEST,
                    msg = "invalid file part dataLen",
                ),
            )
            return true
        }
        if (!receivedOpInfos.containsKey(head.opID)) {
            return false
        }

        if (dropConnectionOnFilePart.get()) {
            return false
        }
        beforeNextFilePart.getAndSet(null)?.invoke()
        val delay = filePartDelayMs.get()
        if (delay > 0L) {
            Thread.sleep(delay)
        }

        val partData = WireFrameCodec.readExactBytes(input, expectedLen.toInt())
        val record = receivedUploads.computeIfAbsent(head.fileID) {
            ReceivedUploadedFile(
                fileId = head.fileID,
                opId = head.opID,
                path = head.path,
                expectedSize = head.fileSize,
            )
        }
        record.writeRange(head.start, partData)

        WireFrameCodec.writeResponseFrame(
            output = output,
            head = RouteResponseHead(
                code = RouteResponseHead.HTTP_OK,
                msg = "file part written successfully, fileID:${head.fileID}, start:${head.start}, end:${head.end}",
            ),
        )
        return true
    }

    private fun handleDownload(
        head: RouteRequestHead,
        output: java.io.OutputStream,
    ): Boolean {
        downloadRequests.add(Triple(head.path, head.start, head.end))
        val fileBytes = downloadableFiles[head.path]
        if (fileBytes == null) {
            WireFrameCodec.writeResponseFrame(
                output = output,
                head = RouteResponseHead(
                    code = RouteResponseHead.HTTP_BAD_REQUEST,
                    msg = "file not exists: ${head.path}",
                ),
            )
            return true
        }
        val start = head.start.toInt()
        val end = head.end.toInt()
        if (start < 0 || end < start || end > fileBytes.size) {
            WireFrameCodec.writeResponseFrame(
                output = output,
                head = RouteResponseHead(
                    code = RouteResponseHead.HTTP_BAD_REQUEST,
                    msg = "invalid range [$start, $end)",
                ),
            )
            return true
        }
        beforeNextFilePart.getAndSet(null)?.invoke()
        val delay = filePartDelayMs.get()
        if (delay > 0L) {
            Thread.sleep(delay)
        }
        if (dropConnectionOnDownload.get()) {
            return false
        }
        val expectedLen = (end - start).toLong()
        val slice = fileBytes.copyOfRange(start, end)
        val truncate = truncateDownloadBytes.get().toInt().coerceAtLeast(0)
        if (truncate > 0 && slice.size > truncate) {
            output.write(
                WireFrameCodec.encodeResponseHead(
                    RouteResponseHead(
                        code = RouteResponseHead.HTTP_OK,
                        msg = "start download",
                        dataType = RouteDataType.BINARY,
                        dataLen = expectedLen,
                    ),
                ),
            )
            output.write(slice, 0, slice.size - truncate)
            output.flush()
            return false
        }
        WireFrameCodec.writeResponseFrame(
            output = output,
            head = RouteResponseHead(
                code = RouteResponseHead.HTTP_OK,
                msg = "start download",
                dataType = RouteDataType.BINARY,
                dataLen = expectedLen,
            ),
            body = slice,
        )
        return true
    }

    private fun verifyAuth(head: RouteRequestHead): Boolean {
        if (head.timeIp.isBlank()) return false
        return runCatching {
            val encrypted = HexEncoding.decode(head.timeIp)
            cipher.decrypt(encrypted, head.aad.toByteArray(StandardCharsets.UTF_8))
            true
        }.getOrDefault(false)
    }

    /**
     * Wraps an already-connected plaintext TCP [rawSocket] (bridged by a mock relay server) in
     * server-mode TLS and runs the exact same WindSend router loop as direct connections.
     */
    fun acceptBridgedSocket(rawSocket: java.net.Socket) {
        totalConnectionsAccepted.incrementAndGet()
        executor.submit {
            runCatching {
                val sslSocket = certPair.buildServerSslContext().socketFactory.createSocket(
                    rawSocket,
                    rawSocket.inetAddress?.hostAddress ?: "127.0.0.1",
                    rawSocket.port,
                    true,
                ) as SSLSocket
                sslSocket.useClientMode = false
                handleClient(sslSocket)
            }.onFailure {
                runCatching { rawSocket.close() }
            }
        }
    }

    override fun close() {
        running.set(false)
        runCatching { sslServerSocket.close() }
        executor.shutdownNow()
    }

    companion object {
        const val DEFAULT_SECRET_KEY_HEX: String =
            "00112233445566778899aabbccddeeff00112233445566778899aabbccddeeff"
    }
}

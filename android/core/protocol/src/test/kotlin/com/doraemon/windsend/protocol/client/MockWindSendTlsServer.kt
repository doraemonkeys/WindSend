package com.doraemon.windsend.protocol.client

import com.doraemon.windsend.protocol.MatchResponseBody
import com.doraemon.windsend.protocol.PathType
import com.doraemon.windsend.protocol.RouteAction
import com.doraemon.windsend.protocol.RouteDataType
import com.doraemon.windsend.protocol.RouteRequestHead
import com.doraemon.windsend.protocol.RouteResponseHead
import com.doraemon.windsend.protocol.RouteTransferInfo
import com.doraemon.windsend.protocol.WireFrameCodec
import com.doraemon.windsend.protocol.crypto.AesGcmCipher
import com.doraemon.windsend.protocol.crypto.HexEncoding
import com.doraemon.windsend.protocol.tls.TestCertificateAuthority
import kotlinx.serialization.encodeToString
import java.io.Closeable
import java.net.InetAddress
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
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

                        RouteAction.COPY -> handleCopy(output)

                        RouteAction.PASTE_TEXT -> {
                            val body = WireFrameCodec.readExactBytes(input, head.dataLen.toInt())
                            clipboardText.set(String(body, StandardCharsets.UTF_8))
                            clipboardImage.set(null)
                            WireFrameCodec.writeResponseFrame(
                                output = output,
                                head = RouteResponseHead(
                                    code = RouteResponseHead.HTTP_OK,
                                    msg = "Paste success",
                                ),
                            )
                        }

                        RouteAction.SYNC_TEXT -> handleSyncText(head, input, output)

                        RouteAction.END_CONNECTION -> break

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

    private fun verifyAuth(head: RouteRequestHead): Boolean {
        if (head.timeIp.isBlank()) return false
        return runCatching {
            val encrypted = HexEncoding.decode(head.timeIp)
            cipher.decrypt(encrypted, head.aad.toByteArray(StandardCharsets.UTF_8))
            true
        }.getOrDefault(false)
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

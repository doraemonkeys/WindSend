package com.doraemon.windsend.io

import android.content.ContentResolver
import android.net.Uri
import android.os.ParcelFileDescriptor
import com.doraemon.windsend.protocol.io.FileChannelByteSink
import com.doraemon.windsend.protocol.io.PositionedByteSink
import com.doraemon.windsend.protocol.io.SequentialStreamByteSink
import java.io.Closeable
import java.io.FileOutputStream
import java.io.IOException

/**
 * Zero-copy bridge from Android `MediaStore` and SAF `content://` URIs to `:core:protocol`'s
 * [PositionedByteSink].
 *
 * High-frequency fast path: opens a read-write [ParcelFileDescriptor] (`"rw"`), verifies that its
 * `FileChannel` supports random-access positioning (`size()` succeeds), and exposes
 * [FileChannelByteSink] so parallel download workers write disjoint ranges directly to storage
 * without staging through temporary files.
 *
 * Low-frequency fallback: third-party DocumentProviders that reject `"rw"` or expose non-seekable
 * pipes fall back transparently to [SequentialStreamByteSink] (`supportsRandomAccess = false`),
 * causing `FileDownloader` to stream the file sequentially in a single range with zero temp copies.
 */
object ContentUriByteSink {
    @Throws(IOException::class)
    fun open(
        contentResolver: ContentResolver,
        uri: Uri,
        onCommit: () -> Unit = {},
        onAbort: () -> Unit = {},
    ): PositionedByteSink {
        val seekable = runCatching {
            openSeekable(contentResolver, uri, onCommit, onAbort)
        }.getOrNull()
        if (seekable != null) {
            return seekable
        }

        val output = contentResolver.openOutputStream(uri, "w")
            ?: throw IOException("ContentResolver returned null OutputStream for $uri")
        return SequentialStreamByteSink(
            output = output,
            onCommit = onCommit,
            onAbort = onAbort,
        )
    }

    @Throws(IOException::class)
    private fun openSeekable(
        contentResolver: ContentResolver,
        uri: Uri,
        onCommit: () -> Unit,
        onAbort: () -> Unit,
    ): FileChannelByteSink {
        val pfd: ParcelFileDescriptor = contentResolver.openFileDescriptor(uri, "rw")
            ?: throw IOException("ContentResolver returned null rw ParcelFileDescriptor for $uri")
        var stream: FileOutputStream? = null
        return try {
            stream = FileOutputStream(pfd.fileDescriptor)
            val channel = stream.channel
            // Probe seekability (pipes/sockets fail channel.size() with ESPIPE / IOException).
            channel.size()
            val owner = Closeable {
                var firstError: Throwable? = null
                try {
                    stream.close()
                } catch (err: Throwable) {
                    firstError = err
                }
                try {
                    pfd.close()
                } catch (err: Throwable) {
                    if (firstError == null) firstError = err else firstError.addSuppressed(err)
                }
                if (firstError != null) throw firstError
            }
            FileChannelByteSink(
                channel = channel,
                owner = owner,
                onCommit = onCommit,
                onAbort = onAbort,
            )
        } catch (err: Throwable) {
            runCatching { stream?.close() }
            runCatching { pfd.close() }
            if (err is IOException) throw err
            throw IOException("Failed to open seekable FileChannel sink for $uri", err)
        }
    }
}

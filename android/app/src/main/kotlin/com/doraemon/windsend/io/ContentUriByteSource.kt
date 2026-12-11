package com.doraemon.windsend.io

import android.content.ContentResolver
import android.net.Uri
import android.os.ParcelFileDescriptor
import com.doraemon.windsend.protocol.io.FileChannelByteSource
import com.doraemon.windsend.protocol.io.PositionedByteSource
import com.doraemon.windsend.protocol.io.SequentialStreamByteSource
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.IOException

/**
 * Zero-copy bridge from Android `content://` and `file://` URIs to `:core:protocol`'s
 * [PositionedByteSource].
 *
 * High-frequency fast path: opens a read-only [ParcelFileDescriptor], verifies `statSize >= 0`
 * (excluding non-seekable pipes/sockets), and exposes the underlying `FileChannel` directly so
 * multi-worker chunk uploads read straight from storage with zero cache copies.
 */
object ContentUriByteSource {
    @Throws(IOException::class)
    fun open(contentResolver: ContentResolver, uri: Uri): PositionedByteSource {
        if (uri.scheme == ContentResolver.SCHEME_FILE) {
            val filePath = uri.path ?: throw IOException("File URI has null path: $uri")
            return FileChannelByteSource.open(File(filePath).toPath())
        }
        val pfd = contentResolver.openFileDescriptor(uri, "r")
            ?: throw IOException("ContentResolver returned null file descriptor for $uri")
        var stream: FileInputStream? = null
        return try {
            val statSize = pfd.statSize
            if (statSize < 0L) {
                throw IOException("File descriptor for $uri is non-seekable (statSize=$statSize)")
            }
            stream = FileInputStream(pfd.fileDescriptor)
            val channel = stream.channel
            val channelSize = channel.size()
            if (channelSize != statSize) {
                throw IOException(
                    "File descriptor for $uri reported inconsistent size (stat=$statSize, channel=$channelSize)",
                )
            }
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
            FileChannelByteSource(channel = channel, owner = owner)
        } catch (err: Throwable) {
            runCatching { stream?.close() }
            runCatching { pfd.close() }
            if (err is IOException) throw err
            throw IOException("Failed to open zero-copy channel for $uri", err)
        }
    }

    /**
     * Probes whether [uri] is backed by a regular seekable file and returns its exact byte size
     * without leaving any descriptor open. Returns `null` for non-seekable pipes or virtual docs.
     */
    fun probeSeekableFileSize(contentResolver: ContentResolver, uri: Uri): Long? {
        if (uri.scheme == ContentResolver.SCHEME_FILE) {
            val file = uri.path?.let(::File) ?: return null
            return if (file.isFile && file.canRead()) file.length() else null
        }
        return runCatching {
            contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                val statSize = pfd.statSize
                if (statSize < 0L) return@use null
                FileInputStream(pfd.fileDescriptor).use { fis ->
                    val channelSize = fis.channel.size()
                    if (channelSize == statSize) statSize else null
                }
            }
        }.getOrNull()
    }

    /**
     * Opens [uri] preferring seekable zero-copy [FileChannelByteSource], falling back to zero-copy
     * [SequentialStreamByteSource] when a provider exposes a non-seekable stream of known size.
     */
    @Throws(IOException::class)
    fun openForUpload(
        contentResolver: ContentResolver,
        uri: Uri,
        knownSizeBytes: Long?,
    ): PositionedByteSource {
        try {
            return open(contentResolver, uri)
        } catch (seekableErr: IOException) {
            if (knownSizeBytes == null || knownSizeBytes < 0L) {
                throw seekableErr
            }
            return openSequential(contentResolver, uri, knownSizeBytes)
        }
    }

    @Throws(IOException::class)
    fun openSequential(
        contentResolver: ContentResolver,
        uri: Uri,
        expectedSizeBytes: Long,
    ): PositionedByteSource {
        val input = contentResolver.openInputStream(uri)
            ?: throw IOException("ContentResolver returned null InputStream for $uri")
        return SequentialStreamByteSource(
            input = input,
            sizeBytes = expectedSizeBytes,
        )
    }
}

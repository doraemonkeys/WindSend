package com.doraemon.windsend.io

import android.content.ContentResolver
import android.net.Uri
import android.os.ParcelFileDescriptor
import com.doraemon.windsend.protocol.io.FileChannelByteSource
import com.doraemon.windsend.protocol.io.PositionedByteSource
import java.io.Closeable
import java.io.FileInputStream
import java.io.IOException

/**
 * Zero-copy bridge from an Android `content://` URI to `:core:protocol`'s [PositionedByteSource].
 *
 * Opens a read-only [ParcelFileDescriptor] and exposes its underlying `FileChannel` directly so
 * multi-worker chunk uploads read straight from storage without copying the file to app cache.
 */
object ContentUriByteSource {
    @Throws(IOException::class)
    fun open(contentResolver: ContentResolver, uri: Uri): PositionedByteSource {
        val pfd = contentResolver.openFileDescriptor(uri, "r")
            ?: throw IOException("ContentResolver returned null file descriptor for $uri")
        var stream: FileInputStream? = null
        return try {
            stream = FileInputStream(pfd.fileDescriptor)
            val channel = stream.channel
            // Probe channel.size() eagerly so non-seekable pipes fail fast before transfer starts.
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
            FileChannelByteSource(channel = channel, owner = owner)
        } catch (err: Throwable) {
            runCatching { stream?.close() }
            runCatching { pfd.close() }
            if (err is IOException) throw err
            throw IOException("Failed to open zero-copy channel for $uri", err)
        }
    }
}

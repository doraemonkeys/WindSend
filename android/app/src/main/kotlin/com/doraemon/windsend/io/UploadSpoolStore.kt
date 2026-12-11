package com.doraemon.windsend.io

import android.content.ContentResolver
import android.net.Uri
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.Collections
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.coroutineContext

internal data class SpooledUploadFile(
    val file: File,
    val sizeBytes: Long,
    val exportedMimeType: String?,
)

/**
 * Manages rare temporary spool files for non-seekable virtual/pipe `content://` URIs whose byte
 * length cannot be known upfront (`windSend-rs` requires `fileSize`/`dataLen` before streaming).
 */
internal class UploadSpoolStore(
    private val contentResolver: ContentResolver,
    private val spoolRootDir: File,
) {
    private val liveSpoolFiles: MutableSet<File> =
        Collections.newSetFromMap(ConcurrentHashMap<File, Boolean>())

    fun cleanupOrphanedFiles(): Int = cleanupOrphanedFiles(spoolRootDir, liveSpoolFiles)

    fun release(file: File) {
        runCatching { file.delete() }
        liveSpoolFiles.remove(file)
    }

    fun releaseAll(files: List<File>) {
        for (file in files) {
            release(file)
        }
    }

    fun markReleased(file: File) {
        liveSpoolFiles.remove(file)
    }

    suspend fun spool(
        uri: Uri,
        mimeType: String?,
        isVirtualDocument: Boolean,
    ): SpooledUploadFile {
        if (!spoolRootDir.exists()) {
            spoolRootDir.mkdirs()
        }
        val tempFile = File(spoolRootDir, "$SPOOL_FILE_PREFIX${UUID.randomUUID()}.tmp")
        liveSpoolFiles.add(tempFile)
        var total = 0L
        try {
            val openedVirtual = if (isVirtualDocument) openVirtualInputStream(uri, mimeType) else null
            val stream = openedVirtual?.stream
                ?: contentResolver.openInputStream(uri)
                ?: throw IOException("Unable to open stream for $uri")

            stream.use { input ->
                FileOutputStream(tempFile).use { output ->
                    val buf = ByteArray(SPOOL_BUFFER_BYTES)
                    while (true) {
                        coroutineContext.ensureActive()
                        val read = input.read(buf)
                        if (read < 0) break
                        if (read > 0) {
                            output.write(buf, 0, read)
                            total += read
                        }
                    }
                    output.flush()
                }
            }
            return SpooledUploadFile(
                file = tempFile,
                sizeBytes = total,
                exportedMimeType = openedVirtual?.exportedMimeType,
            )
        } catch (err: Throwable) {
            release(tempFile)
            throw err
        }
    }

    private fun openVirtualInputStream(uri: Uri, fallbackMimeType: String?): OpenedVirtualStream? {
        val streamTypes = runCatching { contentResolver.getStreamTypes(uri, "*/*") }.getOrNull()
        val targetMime = streamTypes?.firstOrNull() ?: fallbackMimeType ?: "*/*"
        val afd = contentResolver.openTypedAssetFileDescriptor(uri, targetMime, null) ?: return null
        val stream = try {
            afd.createInputStream()
        } catch (err: Throwable) {
            runCatching { afd.close() }
            throw err
        }
        return OpenedVirtualStream(
            stream = stream,
            exportedMimeType = targetMime.takeIf { it != "*/*" },
        )
    }

    private data class OpenedVirtualStream(
        val stream: InputStream,
        val exportedMimeType: String?,
    )

    companion object {
        private const val SPOOL_BUFFER_BYTES: Int = 64 * 1024
        private const val SPOOL_FILE_PREFIX: String = "spool-"

        fun cleanupOrphanedFiles(
            spoolRootDir: File,
            liveSpoolFiles: Set<File>,
        ): Int {
            val candidates = spoolRootDir.listFiles() ?: return 0
            var removed = 0
            for (file in candidates) {
                if (!file.isFile || !file.name.startsWith(SPOOL_FILE_PREFIX)) continue
                if (file in liveSpoolFiles) continue
                if (runCatching { file.delete() }.getOrDefault(false)) {
                    removed++
                }
            }
            return removed
        }
    }
}

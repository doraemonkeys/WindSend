package com.doraemon.windsend.protocol.transfer

import com.doraemon.windsend.protocol.PathInfo
import com.doraemon.windsend.protocol.PathType
import com.doraemon.windsend.protocol.UploadOperationInfo
import com.doraemon.windsend.protocol.io.PositionedByteSource

enum class UploadReadMode(
    val wireTag: String,
    val isZeroCopy: Boolean,
) {
    FILE_CHANNEL("file_channel", isZeroCopy = true),
    SEQUENTIAL_STREAM("sequential_stream", isZeroCopy = true),
    MEMORY("memory", isZeroCopy = true),
    TEMP_SPOOL("temp_spool", isZeroCopy = false),
}

/**
 * Lightweight descriptor for a single file scheduled for upload.
 *
 * Keeping [openSource] lazy avoids Android FD exhaustion (`EMFILE`) when resolving large folders
 * and allows [com.doraemon.windsend.protocol.device.DeviceActionExecutor] to re-open entries on a
 * single LAN-rediscovery retry without holding open descriptors or consuming one-shot streams.
 */
data class UploadSourceEntry(
    val relativePath: String,
    val displayName: String,
    val sizeBytes: Long,
    val readMode: UploadReadMode,
    val openSource: () -> PositionedByteSource,
) {
    init {
        require(relativePath.isNotBlank()) { "relativePath must not be blank" }
        require(displayName.isNotBlank()) { "displayName must not be blank" }
        require(sizeBytes >= 0L) { "sizeBytes must be non-negative, got $sizeBytes" }
    }
}

data class UploadPlan(
    val files: List<UploadSourceEntry>,
    val emptyDirs: List<String> = emptyList(),
) {
    val totalBytes: Long = files.sumOf { it.sizeBytes }
    val totalFiles: Int = files.size
    val zeroCopyFileCount: Int = files.count { it.readMode.isZeroCopy }
    val spoolFallbackFileCount: Int = files.count { !it.readMode.isZeroCopy }
    val isEmpty: Boolean = files.isEmpty() && emptyDirs.isEmpty()

    fun toOperationInfo(): UploadOperationInfo {
        val uploadPaths = if (files.isEmpty() && emptyDirs.isEmpty()) {
            null
        } else {
            LinkedHashMap<String, PathInfo>(files.size + emptyDirs.size).apply {
                for (file in files) {
                    put(
                        file.relativePath,
                        PathInfo(
                            path = file.relativePath,
                            type = PathType.FILE,
                            size = file.sizeBytes,
                        ),
                    )
                }
                for (dir in emptyDirs) {
                    put(
                        dir,
                        PathInfo(
                            path = dir,
                            type = PathType.DIR,
                        ),
                    )
                }
            }
        }
        return UploadOperationInfo(
            filesSizeInThisOp = totalBytes,
            filesCountInThisOp = files.size,
            uploadPaths = uploadPaths,
            emptyDirs = emptyDirs.ifEmpty { null },
        )
    }
}

data class TransferProgressSnapshot(
    val transferredBytes: Long,
    val totalBytes: Long,
    val completedFiles: Int,
    val totalFiles: Int,
    val currentFileName: String,
    val bytesPerSecond: Long,
    val activeConnections: Int,
) {
    val fraction: Float
        get() = when {
            totalBytes > 0L -> (transferredBytes.toDouble() / totalBytes.toDouble()).toFloat().coerceIn(0f, 1f)
            totalFiles > 0 -> (completedFiles.toFloat() / totalFiles.toFloat()).coerceIn(0f, 1f)
            else -> 1f
        }
}

data class UploadResult(
    val opId: Long,
    val fileCount: Int,
    val emptyDirCount: Int,
    val totalBytes: Long,
    val elapsedMs: Long,
    val averageBytesPerSecond: Long,
    val peakConnections: Int,
    val reusedSessions: Int,
    val connectionMode: ConnectionMode,
    val allZeroCopy: Boolean,
)

/**
 * Normalizes filenames and relative upload paths into safe POSIX-style segments compatible with
 * `windSend-rs`'s `NormalizePath` across Windows, macOS, and Linux desktops.
 */
object TransferPathSanitizer {
    private val FORBIDDEN_CHARS = Regex("""[\\/:*?"<>|\u0000-\u001F]""")

    fun sanitizeFileName(raw: String?, fallback: String = DEFAULT_FILE_NAME): String {
        val candidate = raw
            ?.trim()
            ?.replace(FORBIDDEN_CHARS, "_")
            // Only strip trailing dots/spaces (illegal on Windows) so Unix dotfiles like
            // `.gitignore` and `.env` keep their leading dot while `.` / `..` / `...` still fall back.
            ?.trimEnd('.', ' ')
            ?.trim()
            .orEmpty()
        if (candidate.isEmpty() || candidate == "." || candidate == "..") {
            return fallback
        }
        return candidate
    }

    fun joinRelativePath(vararg segments: String): String {
        val cleanSegments = mutableListOf<String>()
        for (rawSegment in segments) {
            if (rawSegment.isBlank()) continue
            for (part in rawSegment.replace('\\', '/').split('/')) {
                val trimmed = part.trim()
                if (trimmed.isEmpty() || trimmed == "." || trimmed == "..") continue
                val sanitized = sanitizeFileName(trimmed, fallback = "")
                if (sanitized.isNotEmpty()) {
                    cleanSegments.add(sanitized)
                }
            }
        }
        return cleanSegments.joinToString("/")
    }

    fun extractRemoteBaseName(rawRemotePath: String, fallback: String = DEFAULT_FILE_NAME): String {
        val normalized = rawRemotePath.replace('\\', '/').trimEnd('/')
        val segment = normalized.substringAfterLast('/')
        return sanitizeFileName(segment, fallback = fallback)
    }

    fun isImageFileName(name: String): Boolean {
        val dotIdx = name.lastIndexOf('.')
        if (dotIdx <= 0 || dotIdx == name.lastIndex) return false
        return name.substring(dotIdx + 1).lowercase() in IMAGE_EXTENSIONS
    }

    fun isVideoFileName(name: String): Boolean {
        val dotIdx = name.lastIndexOf('.')
        if (dotIdx <= 0 || dotIdx == name.lastIndex) return false
        return name.substring(dotIdx + 1).lowercase() in VIDEO_EXTENSIONS
    }

    const val DEFAULT_FILE_NAME: String = "untitled"

    private val IMAGE_EXTENSIONS: Set<String> = setOf(
        "jpg", "jpeg", "png", "gif", "bmp", "webp", "svg", "ico", "tif", "tiff", "heic", "heif", "avif",
    )

    private val VIDEO_EXTENSIONS: Set<String> = setOf(
        "mp4", "mov", "m4v", "avi", "mpeg", "mpg", "webm", "ogg", "wmv", "flv", "mkv", "ts",
    )
}

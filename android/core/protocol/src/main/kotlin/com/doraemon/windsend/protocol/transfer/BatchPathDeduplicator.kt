package com.doraemon.windsend.protocol.transfer

import java.util.Locale

data class DeduplicatedRelativePath(
    val relativePath: String,
    val displayName: String,
    val wasRenamed: Boolean,
)

/**
 * Guarantees unique relative upload paths within a single transfer batch without extra I/O.
 *
 * Uses case-insensitive path keys so batches uploaded from Android to case-insensitive Windows or
 * macOS desktops never collide in `UploadOperationInfo.uploadPaths` or race on the same target
 * filename. Follows WindSend's `name(1).ext` suffix convention.
 */
class BatchPathDeduplicator {
    private val reservedKeys = HashSet<String>()

    fun reserveFilePath(relativePath: String): DeduplicatedRelativePath {
        return reservePath(relativePath = relativePath, splitExtension = true)
    }

    fun reserveDirectoryPath(relativeDirPath: String): DeduplicatedRelativePath {
        return reservePath(relativePath = relativeDirPath, splitExtension = false)
    }

    private fun reservePath(relativePath: String, splitExtension: Boolean): DeduplicatedRelativePath {
        val slashIdx = relativePath.lastIndexOf('/')
        val parentDir = if (slashIdx >= 0) relativePath.substring(0, slashIdx) else ""
        val leafName = if (slashIdx >= 0) relativePath.substring(slashIdx + 1) else relativePath

        if (reservedKeys.add(relativePath.lowercase(Locale.ROOT))) {
            return DeduplicatedRelativePath(
                relativePath = relativePath,
                displayName = leafName,
                wasRenamed = false,
            )
        }

        val dotIdx = if (splitExtension) leafName.lastIndexOf('.') else -1
        val hasExtension = dotIdx > 0 && dotIdx < leafName.lastIndex
        val baseName = if (hasExtension) leafName.substring(0, dotIdx) else leafName
        val extension = if (hasExtension) leafName.substring(dotIdx) else ""

        var suffix = 1
        while (true) {
            val candidateLeaf = "$baseName($suffix)$extension"
            val candidatePath = if (parentDir.isEmpty()) candidateLeaf else "$parentDir/$candidateLeaf"
            if (reservedKeys.add(candidatePath.lowercase(Locale.ROOT))) {
                return DeduplicatedRelativePath(
                    relativePath = candidatePath,
                    displayName = candidateLeaf,
                    wasRenamed = true,
                )
            }
            suffix++
        }
    }
}

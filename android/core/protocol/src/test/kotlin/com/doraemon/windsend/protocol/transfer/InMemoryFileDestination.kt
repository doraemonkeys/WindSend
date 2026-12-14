package com.doraemon.windsend.protocol.transfer

import com.doraemon.windsend.protocol.io.ByteArrayByteSink

internal class InMemoryFileDestination(private val file: DownloadFileEntry) : DownloadDestinationFactory {
    val sink = ByteArrayByteSink(Math.toIntExact(file.sizeBytes))

    override suspend fun createDirectory(relativePath: String) = error("Unexpected directory: $relativePath")

    override suspend fun openFileSink(entry: DownloadFileEntry): OpenedDownloadTarget {
        check(entry == file)
        return OpenedDownloadTarget(
            sink = sink,
            descriptor = SavedDownloadItem(
                entry.fileName, entry.relativePath, entry.sizeBytes, entry.bucket,
                "memory://${entry.relativePath}", "application/octet-stream",
            ),
        )
    }
}

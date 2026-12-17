package com.doraemon.windsend.history

import com.doraemon.windsend.protocol.transfer.DownloadTargetBucket
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * Explicit, reflection-free JSON codec for [HistoryFilesPayload].
 *
 * Uses `kotlinx.serialization.json` builders directly so Release R8 needs zero generated
 * serializer keep-rules and pure JVM unit tests run without Android `org.json` stubs.
 */
object HistoryFilesCodec {
    const val MAX_STORED_ITEMS: Int = 200
    private const val MAX_SEARCH_TEXT_CHARS: Int = 4_096
    private const val STANDALONE_DOWNLOAD_BUCKET = "standaloneDownloadBucket"

    private val json = Json {
        ignoreUnknownKeys = true
    }

    fun buildPayload(
        items: List<HistoryFileItem>,
        totalBytes: Long,
        totalFileCount: Int = items.count { !it.isDirectory },
        totalDirectoryCount: Int = items.count { it.isDirectory },
    ): HistoryFilesPayload {
        val boundedItems = if (items.size > MAX_STORED_ITEMS) {
            items.take(MAX_STORED_ITEMS)
        } else {
            items
        }
        val effectiveFiles = maxOf(totalFileCount, boundedItems.count { !it.isDirectory })
        val effectiveDirs = maxOf(totalDirectoryCount, boundedItems.count { it.isDirectory })
        return HistoryFilesPayload(
            items = boundedItems,
            totalBytes = totalBytes.coerceAtLeast(0L),
            totalFileCount = effectiveFiles,
            totalDirectoryCount = effectiveDirs,
        )
    }

    fun encode(payload: HistoryFilesPayload): String {
        val root = buildJsonObject {
            put("totalBytes", payload.totalBytes)
            put("totalFileCount", payload.totalFileCount)
            put("totalDirectoryCount", payload.totalDirectoryCount)
            put(
                "items",
                buildJsonArray {
                    for (item in payload.items) {
                        add(
                            buildJsonObject {
                                put("name", item.name)
                                if (item.relativePath != item.name) {
                                    put("relativePath", item.relativePath)
                                }
                                put("sizeBytes", item.sizeBytes)
                                if (item.isDirectory) {
                                    put("isDirectory", true)
                                }
                                item.mimeType?.takeIf { it.isNotBlank() }?.let { put("mimeType", it) }
                                item.locationUri?.takeIf { it.isNotBlank() }?.let { put("locationUri", it) }
                                when (val origin = item.origin) {
                                    is HistoryFileOrigin.StandaloneDownload -> put(STANDALONE_DOWNLOAD_BUCKET, origin.bucket.name)
                                    HistoryFileOrigin.Unspecified -> Unit
                                }
                                if (item.uriAccess != HistoryUriAccess.UNAVAILABLE) {
                                    put("uriAccess", item.uriAccess.wireValue)
                                }
                            },
                        )
                    }
                },
            )
        }
        return root.toString()
    }

    fun decode(rawJson: String?): HistoryFilesPayload {
        if (rawJson.isNullOrBlank()) return HistoryFilesPayload.EMPTY
        return runCatching {
            val obj = json.parseToJsonElement(rawJson).jsonObject
            val rawItems = (obj["items"] as? JsonArray)?.jsonArray.orEmpty()
            val parsedItems = ArrayList<HistoryFileItem>(rawItems.size)
            for (element in rawItems) {
                val itemObj = element as? JsonObject ?: continue
                val name = itemObj.stringOrNull("name")?.takeIf { it.isNotEmpty() } ?: continue
                val relativePath = itemObj.stringOrNull("relativePath")?.takeIf { it.isNotEmpty() } ?: name
                val sizeBytes = itemObj.longOrNull("sizeBytes")?.coerceAtLeast(0L) ?: 0L
                val isDirectory = itemObj.booleanOrNull("isDirectory") ?: false
                val mimeType = itemObj.stringOrNull("mimeType")
                val locationUri = itemObj.stringOrNull("locationUri")
                val uriAccess = HistoryUriAccess.fromWireValue(itemObj.stringOrNull("uriAccess"))
                parsedItems.add(
                    HistoryFileItem(
                        name = name,
                        relativePath = relativePath,
                        sizeBytes = sizeBytes,
                        isDirectory = isDirectory,
                        mimeType = mimeType,
                        locationUri = locationUri,
                        uriAccess = uriAccess,
                        origin = itemObj.fileOrigin(),
                    ),
                )
            }
            val totalBytes = obj.longOrNull("totalBytes")?.coerceAtLeast(0L)
                ?: parsedItems.sumOf { it.sizeBytes }
            val totalFileCount = obj.intOrNull("totalFileCount")
                ?: parsedItems.count { !it.isDirectory }
            val totalDirectoryCount = obj.intOrNull("totalDirectoryCount")
                ?: parsedItems.count { it.isDirectory }
            HistoryFilesPayload(
                items = parsedItems,
                totalBytes = totalBytes,
                totalFileCount = totalFileCount,
                totalDirectoryCount = totalDirectoryCount,
            )
        }.getOrDefault(HistoryFilesPayload.EMPTY)
    }

    /**
     * Builds a dedicated plain-text search index combining filenames, relative paths, and the peer
     * device name so SQL `LIKE` search never falsely matches JSON structure keys such as
     * `"mimeType"` or `"uriAccess"`.
     */
    fun buildFileSearchText(
        items: List<HistoryFileItem>,
        peerDeviceName: String,
    ): String {
        val builder = StringBuilder()
        if (peerDeviceName.isNotBlank()) {
            builder.append(peerDeviceName)
        }
        for (item in items) {
            if (builder.length >= MAX_SEARCH_TEXT_CHARS) break
            if (builder.isNotEmpty()) builder.append('\n')
            builder.append(item.name)
            if (item.relativePath.isNotBlank() && item.relativePath != item.name) {
                builder.append(' ')
                builder.append(item.relativePath)
            }
        }
        return if (builder.length > MAX_SEARCH_TEXT_CHARS) {
            builder.substring(0, MAX_SEARCH_TEXT_CHARS)
        } else {
            builder.toString()
        }
    }

    fun classifyFileTransferType(payload: HistoryFilesPayload): HistoryContentType {
        if (payload.totalFileCount != 1 || payload.totalDirectoryCount != 0) {
            return HistoryContentType.BATCH
        }
        val single = payload.items.firstOrNull() ?: return HistoryContentType.BATCH
        return when {
            single.isDirectory -> HistoryContentType.BATCH
            single.isImage -> HistoryContentType.IMAGE
            else -> HistoryContentType.FILE
        }
    }

    fun classifyFileTransferType(items: List<HistoryFileItem>): HistoryContentType {
        return classifyFileTransferType(buildPayload(items, totalBytes = 0L))
    }

    private fun JsonObject.fileOrigin(): HistoryFileOrigin {
        val name = stringOrNull(STANDALONE_DOWNLOAD_BUCKET) ?: return HistoryFileOrigin.Unspecified
        val bucket = DownloadTargetBucket.entries.find { it.name == name } ?: return HistoryFileOrigin.Unspecified
        return HistoryFileOrigin.StandaloneDownload(bucket)
    }

    private fun JsonObject.stringOrNull(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull

    private fun JsonObject.longOrNull(key: String): Long? =
        (this[key] as? JsonPrimitive)?.longOrNull

    private fun JsonObject.intOrNull(key: String): Int? =
        (this[key] as? JsonPrimitive)?.intOrNull

    private fun JsonObject.booleanOrNull(key: String): Boolean? =
        (this[key] as? JsonPrimitive)?.booleanOrNull
}

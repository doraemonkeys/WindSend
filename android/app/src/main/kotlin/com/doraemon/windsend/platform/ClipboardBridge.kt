package com.doraemon.windsend.platform

import android.net.Uri
import com.doraemon.windsend.protocol.WireFrameCodec
import com.doraemon.windsend.protocol.sync.ClipboardRevision
import java.io.IOException

data class ClipboardRead(val content: LocalClipboardContent, val revision: ClipboardRevision?)

sealed interface LocalClipboardContent {
    data object Empty : LocalClipboardContent

    data class Text(
        val text: String,
        val html: String? = null,
    ) : LocalClipboardContent

    data class Image(
        val uri: Uri,
        val mimeType: String,
    ) : LocalClipboardContent

    data class Files(
        val uris: List<Uri>,
    ) : LocalClipboardContent
}

class ClipboardImageTooLargeException(
    val actualBytes: Long,
    val maxBytes: Int,
) : IOException("Clipboard image exceeds ${maxBytes / (1024 * 1024)} MiB protocol limit ($actualBytes bytes)")

data class EncodedClipboardImage(
    val bytes: ByteArray,
    val mimeType: String,
    val fileExtension: String,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is EncodedClipboardImage) return false
        return mimeType == other.mimeType &&
            fileExtension == other.fileExtension &&
            bytes.contentEquals(other.bytes)
    }

    override fun hashCode(): Int {
        var result = bytes.contentHashCode()
        result = 31 * result + mimeType.hashCode()
        result = 31 * result + fileExtension.hashCode()
        return result
    }
}

/** Staging can suspend. Publication is synchronous on the main thread so navigation
 * cannot interleave between the caller's final eligibility check and setPrimaryClip. */
fun interface PreparedClipboardImage {
    fun publish(): String?
}

interface ClipboardBridge {
    /** Takes one snapshot and resolves it without blocking the caller on content providers. */
    suspend fun readContent(): LocalClipboardContent

    suspend fun readImagePayload(uri: Uri, mimeType: String): EncodedClipboardImage

    suspend fun readImagePng(
        uri: Uri,
        mimeType: String,
        maxBytes: Int = WireFrameCodec.DEFAULT_MAX_BODY_BYTES,
    ): ByteArray = readImagePayload(uri, mimeType).bytes

    fun writeText(label: String, text: String, opId: String? = null): Boolean

    fun writeTextWithHtml(label: String, text: String, html: String?): Boolean {
        return writeText(label, text)
    }

    fun addPrimaryClipChangedListener(listener: () -> Unit): () -> Unit = {}

    /** Description only. Avoid triggering the clipboard read notice on every focus change. */
    fun primaryClipRevision(): ClipboardRevision?

    /** Null means access was unavailable. A snapshot carries the revision of its own ClipData. */
    suspend fun readForSync(): ClipboardRead?

    suspend fun prepareImage(
        fileName: String,
        bytes: ByteArray,
        mimeType: String = "image/png",
    ): PreparedClipboardImage?

    suspend fun writeImageFromUri(
        sourceUri: Uri,
        fileName: String,
        mimeType: String,
        maxBytes: Long = DEFAULT_MAX_CLIPBOARD_MIRROR_BYTES,
    ): Uri?

    companion object {
        const val DEFAULT_MAX_CLIPBOARD_MIRROR_BYTES: Long = 20L * 1024L * 1024L
    }
}

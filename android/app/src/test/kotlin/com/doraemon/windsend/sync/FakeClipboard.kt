package com.doraemon.windsend.sync

import android.net.Uri
import com.doraemon.windsend.platform.ClipboardBridge
import com.doraemon.windsend.platform.ClipboardRead
import com.doraemon.windsend.platform.EncodedClipboardImage
import com.doraemon.windsend.platform.LocalClipboardContent
import com.doraemon.windsend.platform.PreparedClipboardImage
import com.doraemon.windsend.protocol.sync.ClipboardRevision
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers

/** A provider read may see a different transaction from the preceding description peek. */
internal class FakeClipboard : ClipboardBridge {
    private var version = 1L
    @Volatile var revision: ClipboardRevision? = ClipboardRevision.External(version)
    @Volatile private var text: String? = "preexisting-secret"
    var currentText: String?
        get() = text
        set(value) {
            text = value
            revision = value?.let { ClipboardRevision.External(++version) }
        }
    @Volatile var acceptWrites = true
    val writes = CopyOnWriteArrayList<String>()
    var beforeRead: (() -> Unit)? = null
    var reads = 0
    private var watcher: (() -> Unit)? = null
    val watcherAttachCount = AtomicInteger()
    val watcherDetachCount = AtomicInteger()

    fun adapter() = AndroidClipboardSyncAdapter(
        clipboardBridge = this,
        mainDispatcher = Dispatchers.Unconfined,
        ioDispatcher = Dispatchers.Unconfined,
    )

    override fun primaryClipRevision() = revision
    override suspend fun readContent() = text?.let { LocalClipboardContent.Text(it) } ?: LocalClipboardContent.Empty

    override suspend fun readForSync(): ClipboardRead {
        reads++
        beforeRead?.invoke()
        return ClipboardRead(readContent(), revision)
    }

    override fun writeText(label: String, text: String, opId: String?): Boolean {
        if (!acceptWrites) return false
        writes.add(text)
        this.text = text
        revision = ClipboardRevision.AppWrite
        notifyChanged()
        return true
    }

    fun notifyChanged() = watcher?.invoke()

    override fun addPrimaryClipChangedListener(listener: () -> Unit): () -> Unit {
        watcherAttachCount.incrementAndGet()
        watcher = listener
        return {
            watcherDetachCount.incrementAndGet()
            if (watcher === listener) watcher = null
        }
    }

    override suspend fun readImagePayload(uri: Uri, mimeType: String): EncodedClipboardImage = error("unused")
    var onPrepareImage: (suspend () -> PreparedClipboardImage?)? = null
    override suspend fun prepareImage(fileName: String, bytes: ByteArray, mimeType: String) = onPrepareImage?.invoke()
    override suspend fun writeImageFromUri(sourceUri: Uri, fileName: String, mimeType: String, maxBytes: Long): Uri? = null
}

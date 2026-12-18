package com.doraemon.windsend.io

import android.content.ContentProvider
import android.content.ContentResolver
import android.content.ContentValues
import android.content.ContextWrapper
import android.database.Cursor
import android.database.MatrixCursor
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.provider.MediaStore.MediaColumns.IS_PENDING
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import com.doraemon.windsend.diagnostics.DiagnosticOperationContext
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.protocol.io.PositionedByteSink
import com.doraemon.windsend.protocol.transfer.DownloadFileEntry
import com.doraemon.windsend.protocol.transfer.DownloadTargetBucket
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test

@SdkSuppress(minSdkVersion = Build.VERSION_CODES.Q)
class MediaStorePublicationTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val resolver = context.contentResolver
    private val provider = TestMediaProvider(resolver)
    private val diagnostics = DiagnosticRecorder()
    private val store = DownloadStorageStore(
        context = object : ContextWrapper(context) {
            private val wrapped = ContentResolver.wrap(provider)
            override fun getContentResolver(): ContentResolver = wrapped
        },
        diagnostics = diagnostics,
        configProvider = { SaveDirectoryConfig() },
    )

    @After
    fun cleanup() {
        // MediaStore.Images may reject a second delete after the app has lost ownership.
        for (uri in provider.created) {
            if (pendingFlag(uri) != null) resolver.delete(uri, null, null)
        }
        diagnostics.close()
    }

    @Test
    fun successfulDownloadsNeedNoReadBack() {
        openDownload().use { it.commit() }
        assertEquals(1, provider.updates)
        assertEquals(0, provider.queries)
        assertEquals(0, provider.deletes)
        assertEquals(0, pendingFlag())
    }

    @Test
    fun zeroUpdatesWhilePendingFailsAndDiscardsExactlyOnce() {
        provider.updateRow = { _, _ -> 0 }
        openDownload().use { sink ->
            assertThrows(IOException::class.java) { sink.commit() }
            sink.abort()
        }
        assertEquals(1, provider.queries)
        assertEquals(1, provider.deletes)
        assertNull(pendingFlag())
        val event = diagnostics.recentEvents().single { it.event == "storage.mediastore.publish_checked" }
        assertEquals(OP_ID, event.opId)
        assertEquals("0", event.fields["updatedRows"])
        assertEquals("PENDING", event.fields["state"])
    }

    @Test
    fun lostReplyAfterPublishingClipboardImageRecoversWithoutDeletion() {
        provider.updateRow = { uri, values ->
            resolver.update(uri, values, null, null)
            -1
        }
        val saved = saveImage()
        assertEquals(provider.created.single(), saved.uri)
        assertEquals(1, provider.queries)
        assertEquals(0, provider.deletes)
        assertEquals(0, pendingFlag())
    }

    @Test
    fun failedClipboardPublicationPropagatesTheProviderErrorAndCleansUp() {
        val denied = SecurityException("Write denied")
        provider.updateRow = { _, _ -> throw denied }
        assertSame(denied, assertThrows(SecurityException::class.java) { saveImage() })
        assertEquals(1, provider.queries)
        assertEquals(1, provider.deletes)
        assertNull(pendingFlag())
    }

    @Test
    fun cancellationSkipsRecoveryAndDiscardsTheUnpublishedRow() {
        provider.updateRow = { _, _ -> throw CancellationException() }
        openDownload().use { sink -> assertThrows(CancellationException::class.java) { sink.commit() } }
        assertEquals(0, provider.queries)
        assertEquals(1, provider.deletes)
        assertNull(pendingFlag())
    }

    @Test
    fun vanishedRowCannotCommit() {
        provider.updateRow = { uri, _ ->
            resolver.delete(uri, null, null)
            0
        }
        openDownload().use { sink -> assertThrows(IOException::class.java) { sink.commit() } }
        assertEquals(1, provider.queries)
        assertEquals(0, provider.deletes)
    }

    @Test
    fun unverifiedPublicationNeverDeletesOrReportsSuccess() {
        provider.updateRow = { _, _ -> 0 }
        provider.queryRow = { throw SecurityException("Cannot check publication") }
        openDownload().use { sink -> assertThrows(IOException::class.java) { sink.commit() } }
        assertEquals(1, provider.queries)
        assertEquals(0, provider.deletes)
        assertEquals(1, pendingFlag())
    }

    @Test
    fun nullFlagIsNotInterpretedAsPublished() {
        provider.updateRow = { _, _ -> 2 }
        provider.queryRow = { MatrixCursor(arrayOf(IS_PENDING)).apply { addRow(arrayOfNulls<Any>(1)) } }
        openDownload().use { sink -> assertThrows(IOException::class.java) { sink.commit() } }
        assertEquals(0, provider.deletes)
        assertEquals(1, pendingFlag())
    }

    @Test
    fun abortPreservesARowPublishedAfterTheLastObservation() {
        openDownload().use { sink ->
            val ready = ContentValues().apply { put(IS_PENDING, 0) }
            assertEquals(1, resolver.update(provider.created.single(), ready, null, null))
            sink.abort()
        }
        assertEquals(1, provider.deletes)
        assertEquals(0, pendingFlag())
    }

    private fun saveImage() = runBlocking(DiagnosticOperationContext(OP_ID)) {
        val bytes = ByteArrayOutputStream().apply {
            Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG, 100, this)
        }.toByteArray()
        store.saveClipboardImage("windsend-test-${UUID.randomUUID()}.png", bytes)
    }

    private fun openDownload(): PositionedByteSink = runBlocking(DiagnosticOperationContext(OP_ID)) {
        val name = "windsend-test-${UUID.randomUUID()}.txt"
        val entry = DownloadFileEntry(name, name, "", 1L, DownloadTargetBucket.FILES)
        store.createBatchDestinationFactory().openFileSink(entry).sink.apply {
            writeAt(0, ByteBuffer.wrap(byteArrayOf(42)))
        }
    }

    private fun pendingFlag(uri: Uri = provider.created.single()): Int? =
        resolver.query(uri, arrayOf(IS_PENDING), null, null, null)?.use {
            if (it.moveToFirst()) it.getInt(0) else null
        }

    // Keep real MediaStore permissions, descriptors and delete predicates while varying provider replies.
    private class TestMediaProvider(private val resolver: ContentResolver) : ContentProvider() {
        val created = mutableListOf<Uri>()
        var updates = 0
        var queries = 0
        var deletes = 0
        var updateRow: (Uri, ContentValues?) -> Int = { uri, values -> resolver.update(uri, values, null, null) }
        var queryRow: (Uri) -> Cursor? = { resolver.query(it, arrayOf(IS_PENDING), null, null, null) }

        override fun onCreate() = true
        override fun getType(uri: Uri): String? = resolver.getType(uri)
        override fun insert(uri: Uri, values: ContentValues?): Uri? = resolver.insert(uri, values)?.also(created::add)
        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? = resolver.openFileDescriptor(uri, mode)

        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int {
            updates++
            return updateRow(uri, values)
        }

        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?,
        ): Cursor? {
            queries++
            return queryRow(uri)
        }

        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int {
            deletes++
            return resolver.delete(uri, selection, selectionArgs)
        }
    }

    private companion object {
        const val OP_ID = "test-publication"
    }
}

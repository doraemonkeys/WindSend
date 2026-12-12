package com.doraemon.windsend.io

import android.provider.DocumentsContract.Document
import com.doraemon.windsend.history.HistoryUriAccess
import com.doraemon.windsend.io.FolderScanException.Reason
import com.doraemon.windsend.protocol.transfer.UploadReadMode
import com.doraemon.windsend.protocol.transfer.UploadSourceEntry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class SafTreeScannerTest {
    @Test
    fun onlyCompleteEmptyListingsBecomeEmptyDirectories() {
        val empty = Listing()
        val folder = scan { empty }
        assertFalse(folder.plan.isEmpty)
        assertTrue(folder.plan.files.isEmpty())
        assertEquals(listOf("Root"), folder.plan.emptyDirs)
        assertTrue(folder.historyItems.single().isDirectory)
        assertEquals(HistoryUriAccess.UNAVAILABLE, folder.historyItems.single().uriAccess)
        assertTrue(empty.closed)

        val failure = failure { null }
        assertEquals(Reason.NO_CURSOR, failure.reason)
        assertEquals(1, failure.directoryIndex)
        assertEquals(0, failure.rowsRead)
    }

    @Test
    fun rejectsIncompleteListingsBeforeResolvingEvenOneFile() {
        for (rows in listOf(emptyList(), listOf(Row("file")))) {
            for ((listing, reason) in listOf(
                Listing(rows, listingFailure = Reason.LOADING) to Reason.LOADING,
                Listing(rows, listingFailure = Reason.PROVIDER_ERROR) to Reason.PROVIDER_ERROR,
                Listing(rows, listingFailure = Reason.MISSING_ID) to Reason.MISSING_ID,
                Listing(rows, listingFailure = Reason.MISSING_MIME_TYPE) to Reason.MISSING_MIME_TYPE,
                Listing(rows, totalCount = rows.size + 2) to Reason.INCOMPLETE_LISTING,
            )) {
                assertEquals(reason, failure { listing }.reason)
                assertEquals(0, listing.moves)
                assertTrue(listing.closed)
            }
        }
    }

    @Test
    fun aSingleInvalidRowInvalidatesTheEntireTree() {
        for ((row, reason) in listOf(
            Row(null) to Reason.MISSING_ID,
            Row(" ") to Reason.MISSING_ID,
            Row("bad", mime = null) to Reason.MISSING_MIME_TYPE,
            Row("bad", mime = " ") to Reason.MISSING_MIME_TYPE,
            Row("bad", flags = Document.FLAG_PARTIAL) to Reason.PARTIAL_DOCUMENT,
        )) {
            val root = Listing(listOf(Row("first"), directory("sub")))
            val sub = Listing(listOf(Row("second"), row))
            val err = failure { if (it == "root") root else sub }
            assertEquals(reason, err.reason)
            assertEquals(2, err.directoryIndex)
            assertEquals(2, err.rowsRead)
            assertTrue(root.closed && sub.closed)
        }
    }

    @Test
    fun sanitizesEachDirectorySegmentAndPreservesSafeParentPaths() {
        val scanner = SafTreeScanner({ id ->
            when (id) {
                "root" -> Listing(listOf(directory("nested", "A/B")))
                "nested" -> Listing(listOf(directory("empty", "..")))
                else -> Listing()
            }
        }, ::resolve)
        val folder = runBlocking { scanner.scan("root", "Ro:ot") }
        assertEquals(listOf("Ro_ot/A_B/folder_1"), folder.plan.emptyDirs)
    }

    @Test
    fun aCursorThatStopsEarlyOrGrowsIsNotACompleteListing() {
        for (advertised in listOf(0, 2)) {
            val listing = Listing(listOf(Row("a")), rowCount = advertised)
            assertEquals(Reason.INCOMPLETE_LISTING, failure { listing }.reason)
            assertTrue(listing.closed)
        }
    }

    @Test
    fun preservesDirectoryAndExportCollisionsAndQueriesEachDirectoryOnce() {
        val queries = mutableListOf<String>()
        val root = Listing(
            listOf(
                directory("sub", "Reports"),
                directory("empty", "reports"),
                Row("paper", name = "Report.pdf"),
                Row("virtual", name = "report", flags = Document.FLAG_VIRTUAL_DOCUMENT),
            ),
        )
        val folder = scan { id ->
            queries.add(id)
            when (id) {
                "root" -> root
                "sub" -> {
                    assertTrue(root.closed)
                    Listing(listOf(Row("child", name = "nested.txt")))
                }
                "empty" -> Listing()
                else -> error("Unexpected query")
            }
        }

        assertEquals(listOf("root", "sub", "empty"), queries)
        val files = listOf("Root/Report.pdf", "Root/report(1).pdf", "Root/Reports/nested.txt")
        assertEquals(files, folder.plan.files.map { it.relativePath })
        assertEquals(listOf("Root/reports(1)"), folder.plan.emptyDirs)
        assertEquals(files + folder.plan.emptyDirs, folder.historyItems.map { it.relativePath })
        assertEquals(2, folder.duplicateRenamedCount)
        assertEquals("report(1).pdf", folder.historyItems[1].name)
        assertEquals("uri:virtual", folder.historyItems[1].locationUri)
        assertEquals(HistoryUriAccess.TEMPORARY, folder.historyItems[1].uriAccess)
    }

    @Test
    fun regularFilesStayLazyAndOnlyAmbiguousSizesOrVirtualFilesNeedProbing() {
        val listing = Listing(
            listOf(
                Row("known", size = 10),
                Row("zero", size = 0),
                Row("unknown", size = null),
                Row("negative", size = -1),
                Row("virtual", size = 10, flags = Document.FLAG_VIRTUAL_DOCUMENT),
            ),
        )
        val probed = mutableListOf<String>()
        val scanner = SafTreeScanner({ listing }) { file, parent, index ->
            if (file.needsProbe) probed.add(file.documentId)
            resolve(file, parent, index)
        }
        val result = runBlocking { scanner.scan("root", "Root") }
        assertEquals(listOf("zero", "unknown", "negative", "virtual"), probed)
        assertEquals(5, result.plan.totalFiles)
    }

    @Test
    fun failsOnAncestorCyclesButKeepsSharedSubtreesUnderDifferentParents() {
        val cycle = failure { if (it == "root") Listing(listOf(directory("a"))) else Listing(listOf(directory("root"))) }
        assertEquals(Reason.DIRECTORY_CYCLE, cycle.reason)
        val shared = scan { id ->
            when (id) {
                "root" -> Listing(listOf(directory("a"), directory("b")))
                "shared" -> Listing()
                else -> Listing(listOf(directory("shared")))
            }
        }
        assertEquals(listOf("Root/a/shared", "Root/b/shared"), shared.plan.emptyDirs)
    }

    @Test
    fun closesOnFailurePreservesCausesAndPropagatesCancellation() {
        val denied = SecurityException("grant revoked")
        val err = failure { throw denied }
        assertEquals(Reason.PERMISSION_DENIED, err.reason)
        assertSame(denied, err.cause)

        val listing = Listing(listOf(Row("a")))
        val readError = IOException("sensitive provider detail")
        val scanner = SafTreeScanner({ listing }) { _, _, _ -> throw readError }
        val read = assertThrows(FolderScanException::class.java) {
            runBlocking { scanner.scan("root", "Root") }
        }
        assertEquals(Reason.READ_FAILED, read.reason)
        assertSame(readError, read.cause)
        assertFalse(read.message.orEmpty().contains("sensitive"))
        assertTrue(listing.closed)

        val cancelled = CancellationException("cancelled")
        val next = Listing(listOf(Row("b")))
        val cancelling = SafTreeScanner({ next }) { _, _, _ -> throw cancelled }
        assertSame(cancelled, assertThrows(CancellationException::class.java) {
            runBlocking { cancelling.scan("root", "Root") }
        })
        assertTrue(next.closed)
    }

    private fun scan(query: (String) -> Listing?): ScannedFolder = runBlocking {
        SafTreeScanner(query, ::resolve).scan("root", "Root")
    }

    private fun failure(query: (String) -> Listing?): FolderScanException =
        assertThrows(FolderScanException::class.java) { scan(query) }

    private fun resolve(file: SafFile, parent: String, index: Int): ResolvedSafFile {
        val base = file.displayName ?: "file_$index"
        val name = if (file.isVirtual) "$base.pdf" else base
        val entry = UploadSourceEntry("$parent/$name", name, 10L, UploadReadMode.FILE_CHANNEL) {
            error("Scanning must not open a source")
        }
        return ResolvedSafFile(entry, "uri:${file.documentId}")
    }

    private fun directory(id: String, name: String = id) = Row(id, name, Document.MIME_TYPE_DIR)

    private data class Row(
        val id: String?,
        val name: String? = null,
        val mime: String? = "text/plain",
        val size: Long? = 10,
        val flags: Int = 0,
    )

    private class Listing(
        val rows: List<Row> = emptyList(),
        override val rowCount: Int = rows.size,
        override val totalCount: Int? = null,
        override val listingFailure: Reason? = null,
    ) : SafDirectoryCursor {
        var closed = false
        var moves = 0
        private val row get() = rows[moves - 1]
        override fun moveToNext(): Boolean = ++moves <= rows.size
        override val documentId get() = row.id
        override val mimeType get() = row.mime
        override val displayName get() = row.name
        override val sizeBytes get() = row.size
        override val flags get() = row.flags
        override fun close() {
            check(!closed)
            closed = true
        }
    }
}

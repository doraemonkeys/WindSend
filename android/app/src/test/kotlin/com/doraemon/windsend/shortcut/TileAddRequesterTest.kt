package com.doraemon.windsend.shortcut

import android.app.StatusBarManager
import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.transfer.TransferDirection.DOWNLOAD
import com.doraemon.windsend.transfer.TransferDirection.UPLOAD
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TileAddRequesterTest {
    private val diagnostics = DiagnosticRecorder()
    private val saved = TileAppearances(download = TileAppearance("Office PC", TilePreset.DEVICE))

    @Test
    fun promptsForOneDirectionAndWaitsForSystemConfirmation() {
        lateinit var confirm: (Int) -> Unit
        val requester = TileAddRequester(diagnostics) { direction, appearance, callback ->
            assertEquals(DOWNLOAD, direction)
            assertEquals(saved.download, appearance)
            confirm = callback
        }
        val results = mutableListOf<TileAddResult>()
        requester.request(DOWNLOAD, saved) { results += it }
        assertTrue(results.isEmpty())
        confirm(StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED)
        assertEquals(listOf(TileAddResult.ADDED), results)
        val events = diagnostics.recentEvents()
        assertEquals(listOf("tiles.add.start", "tiles.add.result"), events.map { it.event })
        assertNotNull(events.first().opId)
        assertEquals(events.first().opId, events.last().opId)
        assertEquals(DOWNLOAD.name, events.first().fields["direction"])
        assertFalse(events.toString().contains(saved.download.name))
    }

    @Test
    fun anExistingTileAndADismissedPromptAreNormalOutcomes() {
        for ((code, result) in listOf(
            StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED to TileAddResult.ALREADY_ADDED,
            StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_NOT_ADDED to TileAddResult.NOT_ADDED,
        )) {
            val requester = TileAddRequester(diagnostics) { direction, appearance, callback ->
                assertEquals(UPLOAD, direction)
                assertEquals(TileAppearance(), appearance)
                callback(code)
            }
            val results = mutableListOf<TileAddResult>()
            requester.request(UPLOAD, saved) { results += it }
            assertEquals(listOf(result), results)
            assertEquals(DiagnosticLevel.INFO, diagnostics.recentEvents().last().level)
        }
    }

    @Test
    fun systemErrorsAndUnavailableServicesReturnFailureWithoutRetrying() {
        val code = StatusBarManager.TILE_ADD_REQUEST_ERROR_REQUEST_IN_PROGRESS
        val results = mutableListOf<TileAddResult>()
        val rejected = TileAddRequester(diagnostics) { _, _, callback -> callback(code) }
        rejected.request(UPLOAD, saved) { results += it }
        assertEquals(code.toString(), diagnostics.recentEvents().last().fields["code"])
        val unavailable = TileAddRequester(diagnostics) { _, _, _ -> throw IllegalStateException() }
        unavailable.request(DOWNLOAD, saved) { results += it }
        assertEquals(listOf(TileAddResult.FAILED, TileAddResult.FAILED), results)
        assertEquals(2, diagnostics.recentEvents().count { it.event == "tiles.add.failed" })
    }
}

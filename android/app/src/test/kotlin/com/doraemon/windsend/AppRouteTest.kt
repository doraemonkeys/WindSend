package com.doraemon.windsend

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AppRouteTest {
    private val pages = listOf(
        AppRoute.Home, AppRoute.Settings, AppRoute.Backup(), AppRoute.Backup(AppRoute.Home),
        AppRoute.DeviceSort, AppRoute.DeviceSettings("dev:1"),
        AppRoute.TextComposer("dev:1"), AppRoute.CertificateDetail("dev:1"), AppRoute.ClipboardSync("dev:1"),
    )

    @Test
    fun backupReturnsToItsEntryPageWithoutSavingAnyFormOrArchiveData() {
        val fromSettings = AppRoute.Backup(AppRoute.Settings)
        assertEquals(listOf("backup"), fromSettings.save())
        assertEquals(AppRoute.Settings, roundTrip(fromSettings).parent())
        assertEquals(AppRoute.Settings.depth() + 1, fromSettings.depth())

        val fromHome = AppRoute.Backup(AppRoute.Home)
        assertEquals(listOf("backup:home"), fromHome.save())
        assertEquals(fromHome, roundTrip(fromHome))
        assertEquals(AppRoute.Home, roundTrip(fromHome).parent())
        assertEquals(AppRoute.Home.depth() + 1, fromHome.depth())
        assertEquals(fromHome, roundTrip(fromHome.openDiagnostics("devices.load.failed")).parent())
    }

    @Test
    fun coldStartAndExistingTaskReturnToTheirWorkingPage() {
        for (page in pages) {
            for (route in listOf(page.openHistory("result"), page.openDiagnostics("failure"))) {
                assertEquals(page, route.parent())
                assertEquals(page, roundTrip(route).parent())
                assertEquals(page.depth() + 1, route.depth())
            }
        }
    }

    @Test
    fun replacingARecordKeepsTheListOwnerAndNeverReplaysThePreviousRequest() {
        val list = AppRoute.Settings.openHistory()
        val replacement = list.openHistory("first").openHistory("second")
        assertEquals(list.stateKey(), replacement.stateKey())
        assertEquals(list.depth(), replacement.depth())
        assertEquals("second", replacement.incomingOpId)
        assertEquals(list, roundTrip(replacement.copy(incomingOpId = null)))
        assertEquals(AppRoute.Settings, replacement.parent())
    }

    @Test
    fun alternatingHistoryAndDiagnosticsPreservesSyncAcrossRestorationWithoutGrowingTheStack() {
        val sync = AppRoute.ClipboardSync("A")
        var current: AppRoute = sync
        repeat(20) { index ->
            val diagnostics = roundTrip(current.openDiagnostics("op:$index"))
            assertEquals("A", diagnostics.syncDestination?.deviceId)
            assertEquals("op:$index", (diagnostics as AppRoute.Diagnostics).pendingQuery)
            val history = roundTrip(diagnostics.openHistory("other:$index"))
            assertEquals(3, history.depth())
            assertEquals("A", history.syncDestination?.deviceId)
            assertEquals(AppRoute.Diagnostics(sync), history.parent())
            assertEquals(sync, history.parent().parent())
            assertNull(history.parent().parent().parent().syncDestination?.deviceId)
            current = history
        }
        val diagnostics = roundTrip(current.openDiagnostics("transfer_history"))
        assertEquals(sync.openHistory(), diagnostics.parent())
        assertEquals(sync, diagnostics.parent().parent())
    }

    @Test
    fun activeAndConsumedRequestsHaveUnambiguousSavedForms() {
        val page = AppRoute.CertificateDetail("id:with:separators")
        for (route in listOf(
            page.openHistory("diagnostics"), page.openDiagnostics("transfer_history"),
            page.openDiagnostics(), page.openDiagnostics().copy(pendingQuery = null),
            page.openHistory().openDiagnostics("event:42").openHistory("op:7"),
        )) {
            assertEquals(route, roundTrip(route))
            assertEquals(AppRoute.DeviceSettings(page.deviceId), route.page.parent())
        }
    }

    private fun roundTrip(route: AppRoute): AppRoute = AppRoute.restore(route.save())
}

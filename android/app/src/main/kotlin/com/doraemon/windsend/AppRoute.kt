package com.doraemon.windsend

import com.doraemon.windsend.sync.SyncDestination
import com.doraemon.windsend.sync.SyncPlacement

/** A task has one working page. History and diagnostics can each cover it once. */
internal sealed interface AppRoute {
    sealed interface Page : AppRoute
    sealed interface BackupParent : Page
    data object Home : BackupParent
    data object Settings : BackupParent
    data class Backup(val returnPage: BackupParent = Settings) : Page
    data object DeviceSort : Page
    data class DeviceSettings(val deviceId: String) : Page
    data class CertificateDetail(val deviceId: String) : Page
    data class TextComposer(val deviceId: String) : Page
    data class ClipboardSync(val deviceId: String) : Page

    data class TransferHistory(val returnRoute: AppRoute, val incomingOpId: String? = null) : AppRoute
    data class Diagnostics(val returnRoute: AppRoute, val pendingQuery: String? = null) : AppRoute

    val page: Page
        get() = when (this) {
            is Page -> this
            is TransferHistory -> returnRoute.page
            is Diagnostics -> returnRoute.page
        }

    val syncDestination: SyncDestination?
        get() = (page as? ClipboardSync)?.let {
            SyncDestination(it.deviceId, if (this is ClipboardSync) SyncPlacement.CURRENT else SyncPlacement.COVERED)
        }

    // Bring the requested screen to the front, preserving the other screen as a return
    // destination. A pending lookup belongs only to the visible screen, never its parent.
    fun openHistory(opId: String? = null): TransferHistory {
        val parent = when (this) {
            is Page -> this
            is TransferHistory -> returnRoute
            is Diagnostics -> Diagnostics(page)
        }
        return TransferHistory(parent, opId)
    }

    fun openDiagnostics(query: String? = ""): Diagnostics {
        val parent = when (this) {
            is Page -> this
            is Diagnostics -> returnRoute
            is TransferHistory -> TransferHistory(page)
        }
        return Diagnostics(parent, query)
    }

    fun parent(): AppRoute = when (this) {
        is Backup -> returnPage
        is CertificateDetail -> DeviceSettings(deviceId)
        is Page -> Home
        is TransferHistory -> returnRoute
        is Diagnostics -> returnRoute
    }

    fun depth(): Int = when (this) {
        Home -> 0
        is Backup -> returnPage.depth() + 1
        is CertificateDetail -> 2
        is Page -> 1
        is TransferHistory -> returnRoute.depth() + 1
        is Diagnostics -> returnRoute.depth() + 1
    }

    fun stateKey(): String = when (this) {
        Home -> "home"
        Settings -> "settings"
        is Backup -> if (returnPage == Home) "backup:home" else "backup"
        DeviceSort -> "device_sort"
        is TransferHistory -> "transfer_history"
        is DeviceSettings -> "device_settings:$deviceId"
        is CertificateDetail -> "cert_detail:$deviceId"
        is TextComposer -> "text_composer:$deviceId"
        is ClipboardSync -> "clipboard_sync:$deviceId"
        is Diagnostics -> "diagnostics"
    }

    // Only save an unconsumed request. Once displayed, the screen owns its query/selection.
    fun save(): List<String> = when (this) {
        is Page -> listOf(stateKey())
        is TransferHistory -> returnRoute.save() + savedScreen(incomingOpId)
        is Diagnostics -> returnRoute.save() + savedScreen(pendingQuery)
    }

    private fun savedScreen(request: String?): String =
        if (request == null) stateKey() else "${stateKey()}:$request"

    companion object {
        fun restore(saved: List<String>): AppRoute {
            val key = saved.firstOrNull() ?: return Home
            val id = key.substringAfter(':', "")
            val page = when (key.substringBefore(':')) {
                "settings" -> Settings
                "backup" -> if (id == "home") Backup(Home) else Backup(Settings)
                "device_sort" -> DeviceSort
                "device_settings" -> DeviceSettings(id)
                "cert_detail" -> CertificateDetail(id)
                "text_composer" -> TextComposer(id)
                "clipboard_sync" -> ClipboardSync(id)
                else -> Home
            }
            return saved.drop(1).fold<String, AppRoute>(page) { route, screen ->
                val request = if (':' in screen) screen.substringAfter(':') else null
                when (screen.substringBefore(':')) {
                    "transfer_history" -> route.openHistory(request)
                    "diagnostics" -> route.openDiagnostics(request)
                    else -> route
                }
            }
        }
    }
}

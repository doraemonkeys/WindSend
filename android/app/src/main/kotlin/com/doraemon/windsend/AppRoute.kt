package com.doraemon.windsend

import androidx.compose.runtime.saveable.Saver

/**
 * In-app navigation graph for [MainActivity], preserving explicit parent hierarchy, transition
 * direction depth, and process-death-safe state serialization.
 */
internal sealed interface AppRoute {
    data object Home : AppRoute
    data object Settings : AppRoute
    data class Diagnostics(
        val initialQuery: String = "",
        val returnRoute: AppRoute = Settings,
        val deepLinkToken: Long = 0L,
    ) : AppRoute

    data object DeviceSort : AppRoute
    data class TransferHistory(val returnRoute: AppRoute = Home, val incomingOpId: String? = null) : AppRoute
    data class DeviceSettings(val deviceId: String) : AppRoute
    data class CertificateDetail(val deviceId: String) : AppRoute
    data class TextComposer(val deviceId: String) : AppRoute
    data class ClipboardSync(val deviceId: String) : AppRoute

    fun parent(): AppRoute = when (this) {
        Home -> Home
        Settings, DeviceSort, is DeviceSettings, is TextComposer, is ClipboardSync -> Home
        is TransferHistory -> returnRoute
        is Diagnostics -> returnRoute
        is CertificateDetail -> DeviceSettings(deviceId)
    }

    fun depth(): Int = when (this) {
        Home -> 0
        Settings, DeviceSort, is DeviceSettings, is TextComposer, is ClipboardSync -> 1
        is TransferHistory -> returnRoute.depth() + 1
        is CertificateDetail -> 2
        is Diagnostics -> returnRoute.depth() + 1
    }

    fun stateKey(): String = when (this) {
        Home -> "home"
        Settings -> "settings"
        DeviceSort -> "device_sort"
        is TransferHistory -> "transfer_history"
        is DeviceSettings -> "device_settings:$deviceId"
        is CertificateDetail -> "cert_detail:$deviceId"
        is TextComposer -> "text_composer:$deviceId"
        is ClipboardSync -> "clipboard_sync:$deviceId"
        is Diagnostics -> "diagnostics"
    }

    companion object {
        private fun encodeSimpleRoute(route: AppRoute): List<String> = when (route) {
            Home -> listOf("home")
            Settings -> listOf("settings")
            DeviceSort -> listOf("device_sort")
            is TransferHistory -> listOf("transfer_history", route.incomingOpId.orEmpty()) + encodeSimpleRoute(route.returnRoute)
            is DeviceSettings -> listOf("device_settings", route.deviceId)
            is CertificateDetail -> listOf("cert_detail", route.deviceId)
            is TextComposer -> listOf("text_composer", route.deviceId)
            is ClipboardSync -> listOf("clipboard_sync", route.deviceId)
            is Diagnostics -> listOf("settings")
        }

        private fun decodeSimpleRoute(tokens: List<String>): AppRoute = when (tokens.firstOrNull()) {
            "settings" -> Settings
            "device_sort" -> DeviceSort
            "transfer_history" -> {
                TransferHistory(
                    returnRoute = decodeSimpleRoute(tokens.drop(2)),
                    incomingOpId = tokens.getOrNull(1)?.takeIf(String::isNotBlank),
                )
            }
            "device_settings" -> tokens.getOrNull(1)?.let(::DeviceSettings) ?: Home
            "cert_detail" -> tokens.getOrNull(1)?.let(::CertificateDetail) ?: Home
            "text_composer" -> tokens.getOrNull(1)?.let(::TextComposer) ?: Home
            "clipboard_sync" -> tokens.getOrNull(1)?.let(::ClipboardSync) ?: Home
            else -> Home
        }

        val Saver: Saver<AppRoute, List<String>> = Saver(
            save = { route ->
                when (route) {
                    is Diagnostics -> listOf("diagnostics", route.initialQuery) + encodeSimpleRoute(route.returnRoute)
                    else -> encodeSimpleRoute(route)
                }
            },
            restore = { saved ->
                if (saved.firstOrNull() == "diagnostics") {
                    val query = saved.getOrNull(1).orEmpty()
                    val returnTokens = if (saved.size > 2) saved.drop(2) else listOf("settings")
                    Diagnostics(initialQuery = query, returnRoute = decodeSimpleRoute(returnTokens))
                } else {
                    decodeSimpleRoute(saved)
                }
            },
        )
    }
}

package com.doraemon.windsend

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.core.content.FileProvider
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.core.view.doOnPreDraw
import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticStage
import com.doraemon.windsend.runtime.AppGraph
import com.doraemon.windsend.ui.diagnostics.DiagnosticsScreen
import com.doraemon.windsend.ui.home.HomeScreen
import com.doraemon.windsend.ui.settings.SettingsScreen
import com.doraemon.windsend.ui.theme.ThemePreference
import com.doraemon.windsend.ui.theme.WindSendTheme

private enum class AppDestination {
    HOME,
    SETTINGS,
    DIAGNOSTICS,
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        val graph = (application as WindSendApplication).appGraph
        graph.diagnostics.record(
            level = DiagnosticLevel.DEBUG,
            stage = DiagnosticStage.STARTUP,
            event = "main_activity.created",
            fields = mapOf("recreated" to (savedInstanceState != null).toString()),
        )

        window.decorView.doOnPreDraw {
            graph.recordFirstFrameDrawn()
            reportFullyDrawn()
        }

        setContent {
            val settings by graph.settings.collectAsState()
            val startupMetrics by graph.startupMetrics.collectAsState()
            val deviceStoreState by graph.deviceStoreState.collectAsState()
            val activeTransfers by graph.activeTransfers.collectAsState()
            var destination by rememberSaveable { mutableStateOf(AppDestination.HOME) }

            val systemDark = isSystemInDarkTheme()
            val effectiveDark = when (settings.themePreference) {
                ThemePreference.FOLLOW_SYSTEM -> systemDark
                ThemePreference.LIGHT -> false
                ThemePreference.DARK -> true
            }

            WindSendTheme(
                themePreference = settings.themePreference,
                colorSeed = settings.colorSeed,
                useDynamicColor = settings.useDynamicColor,
            ) {
                BackHandler(enabled = destination != AppDestination.HOME) {
                    destination = when (destination) {
                        AppDestination.DIAGNOSTICS -> AppDestination.SETTINGS
                        AppDestination.SETTINGS -> AppDestination.HOME
                        AppDestination.HOME -> AppDestination.HOME
                    }
                }

                when (destination) {
                    AppDestination.HOME -> HomeScreen(
                        isDarkTheme = effectiveDark,
                        selectedSeed = settings.colorSeed,
                        fileSaveTreeUri = settings.fileSaveTreeUri,
                        imageSaveTreeUri = settings.imageSaveTreeUri,
                        deviceStoreState = deviceStoreState,
                        activeTransfers = activeTransfers,
                        transferCompletions = graph.transferCompletions,
                        onToggleBrightness = {
                            val next = if (effectiveDark) {
                                ThemePreference.LIGHT
                            } else {
                                ThemePreference.DARK
                            }
                            graph.updateThemePreference(next)
                        },
                        onSelectColorSeed = graph::updateColorSeed,
                        onOpenSettings = { destination = AppDestination.SETTINGS },
                        onDiscoverDevice = graph::discoverDevice,
                        onPairDeviceAt = graph::pairDeviceAt,
                        onCreateFromMatch = graph::createProfileFromMatch,
                        onSaveDevice = { profile -> graph.saveDevice(profile) },
                        onDeleteDevice = graph::deleteDevice,
                        onToggleDeviceExpanded = graph::toggleDeviceExpanded,
                        onPingDevice = graph::pingDevice,
                        onCopyFromDevice = graph::copyFromDevice,
                        onPushClipboardToDevice = graph::pushClipboardToDevice,
                        onSendTextToDevice = graph::sendTextToDevice,
                        onSyncClipboardWithDevice = graph::syncClipboardWithDevice,
                        onUploadFilesToDevice = { deviceId, uris ->
                            graph.startFileUpload(deviceId = deviceId, uris = uris)
                        },
                        onUploadFolderToDevice = { deviceId, treeUri ->
                            graph.startFolderUpload(deviceId = deviceId, treeUri = treeUri)
                        },
                        onCancelDeviceTransfer = graph::cancelDeviceTransfer,
                    )

                    AppDestination.SETTINGS -> SettingsScreen(
                        settings = settings,
                        startupMetrics = startupMetrics,
                        recordedEventCount = graph.diagnostics.stats().totalRecorded,
                        onBack = { destination = AppDestination.HOME },
                        onLocalDeviceNameChanged = graph::updateLocalDeviceName,
                        onFileSaveTreeChanged = graph::updateFileSaveTreeUri,
                        onImageSaveTreeChanged = graph::updateImageSaveTreeUri,
                        onFollowSystemThemeChanged = { followSystem ->
                            val next = if (followSystem) {
                                ThemePreference.FOLLOW_SYSTEM
                            } else if (effectiveDark) {
                                ThemePreference.DARK
                            } else {
                                ThemePreference.LIGHT
                            }
                            graph.updateThemePreference(next)
                        },
                        onDynamicColorChanged = graph::updateUseDynamicColor,
                        onDiagnosticLevelChanged = graph::updateDiagnosticMinLevel,
                        onOpenDiagnostics = { destination = AppDestination.DIAGNOSTICS },
                    )

                    AppDestination.DIAGNOSTICS -> DiagnosticsScreen(
                        recorder = graph.diagnostics,
                        startupMetrics = startupMetrics,
                        onBack = { destination = AppDestination.SETTINGS },
                        onExportBundle = { shareDiagnosticBundle(graph) },
                    )
                }
            }
        }
    }

    private suspend fun shareDiagnosticBundle(graph: AppGraph): Result<Unit> = runCatching {
        val file = graph.exportDiagnosticBundle()
        val uri = FileProvider.getUriForFile(
            this,
            "${BuildConfig.APPLICATION_ID}.fileprovider",
            file,
        )
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, getString(R.string.diagnostics_export_subject))
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(shareIntent, getString(R.string.diagnostics_export_chooser)))
    }
}

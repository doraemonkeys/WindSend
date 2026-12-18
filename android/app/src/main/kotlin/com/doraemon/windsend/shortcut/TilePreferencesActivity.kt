package com.doraemon.windsend.shortcut

import android.content.ComponentName
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.core.content.IntentCompat
import androidx.core.view.doOnPreDraw
import com.doraemon.windsend.R
import com.doraemon.windsend.WindSendApplication
import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticStage
import com.doraemon.windsend.platform.ProvideAppLocale
import com.doraemon.windsend.runtime.EntryPoint
import com.doraemon.windsend.transfer.TransferDirection
import com.doraemon.windsend.ui.theme.WindSendTheme

class TilePreferencesActivity : ComponentActivity() {
    private val graph get() = (application as WindSendApplication).appGraph
    private val opId by lazy { graph.diagnostics.nextOperationId() }
    private var direction by mutableStateOf(TransferDirection.UPLOAD)

    override fun onCreate(savedInstanceState: Bundle?) {
        val started = SystemClock.elapsedRealtime()
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val launch = graph.launches.begin(EntryPoint.TILE_PREFERENCES, started, savedInstanceState != null, opId)
        window.decorView.doOnPreDraw { launch.onPreDraw() }
        val restored = savedInstanceState?.getString(SAVED_DIRECTION)
        if (restored != null) direction = TransferDirection.valueOf(restored) else selectTile(intent)
        setContent {
            val settings by graph.settings.collectAsState()
            ProvideAppLocale(settings.appLanguage) {
                WindSendTheme(settings.themePreference, settings.colorSeed, settings.useDynamicColor) {
                    val saved = stringResource(R.string.tile_saved)
                    TileEditorSheet(
                        tiles = graph.clipboardTiles,
                        direction = direction,
                        onSelect = { direction = it },
                        onDismiss = ::finish,
                        onSaved = {
                            Toast.makeText(this, saved, Toast.LENGTH_SHORT).show()
                            finish()
                        },
                    )
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString(SAVED_DIRECTION, direction.name)
        super.onSaveInstanceState(outState)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // A second long press selects another preview without replacing the two unsaved names and icons.
        selectTile(intent)
    }

    private fun selectTile(source: Intent) {
        // System UI may omit the component. Keep the current selection for a generic settings request.
        val component = IntentCompat.getParcelableExtra(source, Intent.EXTRA_COMPONENT_NAME, ComponentName::class.java)
        val requested = TransferDirection.entries.firstOrNull { it.tileComponent(this) == component }
        if (requested != null) direction = requested
        graph.diagnostics.record(
            level = DiagnosticLevel.DEBUG, stage = DiagnosticStage.UI, event = "tiles.preferences.open",
            opId = opId,
            fields = mapOf("requested" to (requested?.name ?: "unspecified"), "selected" to direction.name),
        )
    }

    private companion object {
        const val SAVED_DIRECTION = "tile.direction"
    }
}

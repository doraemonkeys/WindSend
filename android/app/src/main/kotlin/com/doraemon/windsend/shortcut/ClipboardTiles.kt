package com.doraemon.windsend.shortcut

import android.app.StatusBarManager
import android.content.ComponentName
import android.content.Context
import android.content.SharedPreferences
import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.TileService
import androidx.annotation.RequiresApi
import com.doraemon.windsend.diagnostics.DiagnosticErrorKind
import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.diagnostics.DiagnosticStage
import com.doraemon.windsend.diagnostics.putFailureDetails
import com.doraemon.windsend.transfer.TransferDirection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

internal fun TransferDirection.tileComponent(context: Context): ComponentName = ComponentName(
    context,
    when (this) {
        TransferDirection.UPLOAD -> UploadTileService::class.java
        TransferDirection.DOWNLOAD -> DownloadTileService::class.java
    },
)

// System UI caches active tiles, but removing a tile also removes its cached appearance.
// Keep the user's choices on this phone independently of pins and paired devices.
internal class ClipboardTiles(
    private val preferences: () -> SharedPreferences,
    private val diagnostics: DiagnosticRecorder,
    private val requestListening: (TransferDirection) -> Unit,
    val addRequester: TileAddRequester?,
) {
    constructor(context: Context, diagnostics: DiagnosticRecorder) : this(
        preferences = { context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE) },
        diagnostics = diagnostics,
        requestListening = { direction ->
            TileService.requestListeningState(context, direction.tileComponent(context))
        },
        addRequester = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            TileAddRequester(context, diagnostics)
        } else null,
    )

    suspend fun load(): TileAppearances? = withContext(Dispatchers.IO) {
        try {
            val values = preferences().all
            TileAppearances(
                upload = TileAppearance.restore(values[UPLOAD_NAME] as? String, values[UPLOAD_PRESET] as? String),
                download = TileAppearance.restore(values[DOWNLOAD_NAME] as? String, values[DOWNLOAD_PRESET] as? String),
            )
        } catch (error: RuntimeException) {
            diagnostics.record(
                level = DiagnosticLevel.ERROR, stage = DiagnosticStage.STORAGE, event = "tiles.load.failed",
                fields = buildMap { putFailureDetails(error) },
            )
            null
        }
    }

    // Once Save is tapped a rotation must not split persistence from the system refresh.
    suspend fun save(styles: TileAppearances): Boolean = withContext(NonCancellable + Dispatchers.IO) {
        val trace = diagnostics.startOperation(
            stage = DiagnosticStage.STORAGE, event = "tiles.save",
            fields = mapOf("upload" to styles.upload.preset.key, "download" to styles.download.preset.key),
        )
        try {
            // Publish only after the pair survives process death. apply() cannot report a failed write.
            val saved = preferences().edit()
                .putString(UPLOAD_NAME, styles.upload.name.trim())
                .putString(UPLOAD_PRESET, styles.upload.preset.key)
                .putString(DOWNLOAD_NAME, styles.download.name.trim())
                .putString(DOWNLOAD_PRESET, styles.download.preset.key)
                .commit()
            if (!saved) {
                trace.fail(DiagnosticErrorKind.IO_SOURCE, "tiles.save.failed")
                return@withContext false
            }
        } catch (error: RuntimeException) {
            trace.fail(DiagnosticErrorKind.IO_SOURCE, "tiles.save.failed", error)
            return@withContext false
        }
        refreshAll(trace.opId)
        trace.complete("tiles.saved")
        true
    }

    fun refreshAll(opId: String = diagnostics.nextOperationId()) {
        TransferDirection.entries.forEach { refresh(it, opId) }
    }

    fun refresh(direction: TransferDirection, opId: String = diagnostics.nextOperationId()) {
        try {
            requestListening(direction)
        } catch (error: RuntimeException) {
            // The saved preference is still valid when System UI declines a refresh.
            diagnostics.record(
                level = DiagnosticLevel.WARN, stage = DiagnosticStage.UI, event = "tiles.refresh.failed", opId = opId,
                fields = buildMap {
                    put("direction", direction.name)
                    putFailureDetails(error)
                },
            )
        }
    }

    private companion object {
        const val PREFERENCES = "quick_settings_tiles"
        const val UPLOAD_NAME = "upload.name"
        const val UPLOAD_PRESET = "upload.preset"
        const val DOWNLOAD_NAME = "download.name"
        const val DOWNLOAD_PRESET = "download.preset"
    }
}

internal enum class TileAddResult { ADDED, ALREADY_ADDED, NOT_ADDED, FAILED }

internal class TileAddRequester(
    private val diagnostics: DiagnosticRecorder,
    private val prompt: (TransferDirection, TileAppearance, (Int) -> Unit) -> Unit,
) {
    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    constructor(context: Context, diagnostics: DiagnosticRecorder) : this(
        diagnostics,
        prompt = { direction, appearance, callback ->
            val manager = checkNotNull(context.getSystemService(StatusBarManager::class.java))
            manager.requestAddTileService(
                direction.tileComponent(context),
                appearance.label(context.getString(direction.clipboardLabel)),
                Icon.createWithResource(context, appearance.preset.icon(direction)),
                context.mainExecutor,
                callback,
            )
        },
    )

    fun request(direction: TransferDirection, saved: TileAppearances, onResult: (TileAddResult) -> Unit) {
        val trace = diagnostics.startOperation(
            stage = DiagnosticStage.UI, event = "tiles.add.start",
            fields = mapOf("direction" to direction.name),
        )
        try {
            // System UI only uses these values in its prompt. The service publishes the saved style on add.
            prompt(direction, saved[direction]) { code ->
                val result = when (code) {
                    StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED -> TileAddResult.ADDED
                    StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED -> TileAddResult.ALREADY_ADDED
                    StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_NOT_ADDED -> TileAddResult.NOT_ADDED
                    else -> TileAddResult.FAILED
                }
                val fields = mapOf("result" to result.name, "code" to code.toString())
                if (result == TileAddResult.FAILED) {
                    trace.fail(DiagnosticErrorKind.UNKNOWN, "tiles.add.failed", fields = fields)
                } else {
                    trace.complete("tiles.add.result", fields)
                }
                onResult(result)
            }
        } catch (error: RuntimeException) {
            trace.fail(DiagnosticErrorKind.UNKNOWN, "tiles.add.failed", error)
            onResult(TileAddResult.FAILED)
        }
    }
}

package com.doraemon.windsend.ui.home

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalResources
import com.doraemon.windsend.R
import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticOperationContext
import com.doraemon.windsend.diagnostics.RequestTiming
import com.doraemon.windsend.platform.ContentPickerRequest
import com.doraemon.windsend.platform.FilePickerAttemptOutcome
import com.doraemon.windsend.platform.FilePickerIntentFactory
import com.doraemon.windsend.platform.FilePickerLaunchCoordinator
import com.doraemon.windsend.platform.FilePickerPreference
import com.doraemon.windsend.platform.GuardedPickerAttemptOutcome
import com.doraemon.windsend.platform.OpenContentDocumentsContract
import com.doraemon.windsend.platform.PickerDiagnosticEvent
import com.doraemon.windsend.ui.feedback.ActionFeedback

// Android may recreate the entire process before dispatching the result. No URI or file
// content belongs in saved state, only the user's original choice and correlation data.
private data class PendingPicker(
    val deviceId: String,
    val opId: String,
    val kind: String,
    val startedNanos: Long,
) : java.io.Serializable

/**
 * Orchestrates Home file, photo/video, and folder pickers with saved target-device state,
 * stripped-ROM fallbacks, non-crashing error feedback, and structured diagnostics.
 */
internal class HomeFilePickers(
    private val launchFiles: (deviceId: String, preference: FilePickerPreference) -> Unit,
    private val launchMedia: (deviceId: String) -> Unit,
    private val launchFolder: (deviceId: String) -> Unit,
) {
    fun pickFiles(deviceId: String, preference: FilePickerPreference) = launchFiles(deviceId, preference)

    fun pickVisualMedia(deviceId: String) = launchMedia(deviceId)

    fun pickFolder(deviceId: String) = launchFolder(deviceId)
}

@Composable
internal fun rememberHomeFilePickers(
    onUploadFilesToDevice: (String, List<Uri>, DiagnosticOperationContext) -> Unit,
    onUploadFolderToDevice: (String, Uri, DiagnosticOperationContext) -> Unit,
    onPostFeedback: (ActionFeedback) -> Unit,
    nextDiagnosticOpId: () -> String,
    onRecordPickerDiagnostic: (PickerDiagnosticEvent) -> Unit,
): HomeFilePickers {
    val resources = LocalResources.current
    val latestUploadFiles by rememberUpdatedState(onUploadFilesToDevice)
    val latestUploadFolder by rememberUpdatedState(onUploadFolderToDevice)
    val latestPostFeedback by rememberUpdatedState(onPostFeedback)
    val latestNextOpId by rememberUpdatedState(nextDiagnosticOpId)
    val latestRecordDiagnostic by rememberUpdatedState(onRecordPickerDiagnostic)

    var pending by rememberSaveable { mutableStateOf<PendingPicker?>(null) }

    fun begin(deviceId: String, kind: String): String? {
        if (pending != null) return null
        val started = System.nanoTime()
        val opId = latestNextOpId()
        pending = PendingPicker(deviceId, opId, kind, started)
        latestRecordDiagnostic(
            PickerDiagnosticEvent(DiagnosticLevel.INFO, "ui.$kind.open", opId, deviceId),
        )
        return opId
    }

    fun consume(count: Int, upload: (String, DiagnosticOperationContext) -> Unit) {
        val request = pending ?: return
        pending = null
        val returned = System.nanoTime()
        val result = if (count == 0) "cancelled" else "selected"
        latestRecordDiagnostic(
            PickerDiagnosticEvent(
                level = DiagnosticLevel.INFO,
                event = "ui.${request.kind}.$result",
                opId = request.opId,
                deviceId = request.deviceId,
                fields = mapOf("count" to count.toString()),
            ),
        )
        if (count > 0) {
            val timing = RequestTiming(request.kind, request.startedNanos, returned)
            upload(request.deviceId, DiagnosticOperationContext(request.opId, timing))
        }
    }

    fun deliverPickedFiles(uris: List<Uri>) {
        consume(uris.size) { id, operation -> latestUploadFiles(id, uris, operation) }
    }

    val openDocumentsLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments(),
    ) { uris ->
        deliverPickedFiles(uris)
    }

    val getContentLauncher = rememberLauncherForActivityResult(
        contract = OpenContentDocumentsContract(),
    ) { uris ->
        deliverPickedFiles(uris)
    }

    val visualMediaLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickMultipleVisualMedia(),
    ) { uris ->
        deliverPickedFiles(uris)
    }

    val folderPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree(),
    ) { treeUri ->
        consume(if (treeUri != null) 1 else 0) { id, operation ->
            latestUploadFolder(id, checkNotNull(treeUri), operation)
        }
    }

    return remember(
        resources,
        openDocumentsLauncher,
        getContentLauncher,
        visualMediaLauncher,
        folderPickerLauncher,
    ) {
        HomeFilePickers(
            launchFiles = launch@{ deviceId, preference ->
                val opId = begin(deviceId, "file_picker") ?: return@launch
                val outcome = FilePickerLaunchCoordinator.launchFilePicker(
                    preference = preference,
                    launchSystemDocument = { openDocumentsLauncher.launch(arrayOf("*/*")) },
                    launchSystemContent = { getContentLauncher.launch(ContentPickerRequest()) },
                    launchCustomApp = { packageName ->
                        getContentLauncher.launch(ContentPickerRequest(packageName = packageName))
                    },
                )
                when (outcome) {
                    is FilePickerAttemptOutcome.Launched -> {
                        val fallbackFrom = outcome.fallbackFrom
                        if (fallbackFrom != null) {
                            val err = outcome.fallbackError
                            latestRecordDiagnostic(
                                PickerDiagnosticEvent(
                                    level = DiagnosticLevel.WARN,
                                    event = "ui.file_picker.fallback",
                                    opId = opId,
                                    deviceId = deviceId,
                                    fields = mapOf(
                                        "configuredMode" to fallbackFrom.wireMode,
                                        "fallbackMode" to outcome.modeUsed.wireMode,
                                        "errorType" to (err?.let { it::class.java.simpleName } ?: "unknown"),
                                    ),
                                ),
                            )
                        }
                    }

                    is FilePickerAttemptOutcome.Failed -> {
                        pending = null
                        val customPkg = (outcome.configuredPreference as? FilePickerPreference.CustomApp)?.packageName
                        val fields = LinkedHashMap<String, String>(5).apply {
                            put("configuredMode", outcome.configuredPreference.wireMode)
                            put("fallbackAttempted", outcome.fallbackAttempted.toString())
                            if (customPkg != null) {
                                put("targetPackage", customPkg)
                            }
                            put("errorType", outcome.error::class.java.simpleName)
                            put("errorMessage", outcome.error.message ?: "no message")
                        }
                        latestRecordDiagnostic(
                            PickerDiagnosticEvent(
                                level = DiagnosticLevel.ERROR,
                                event = "ui.file_picker.launch_failed",
                                opId = opId,
                                deviceId = deviceId,
                                errorKind = FilePickerLaunchCoordinator.classifyLaunchError(outcome.error),
                                fields = fields,
                            ),
                        )
                        val message = if (customPkg != null) {
                            resources.getString(R.string.err_custom_file_picker_unavailable, customPkg)
                        } else {
                            resources.getString(R.string.err_file_picker_unavailable)
                        }
                        latestPostFeedback(
                            ActionFeedback(
                                id = 0L,
                                message = message,
                                isError = true,
                                diagnosticOpId = opId,
                            ),
                        )
                    }
                }
            },
            launchMedia = launch@{ deviceId ->
                val opId = begin(deviceId, "media_picker") ?: return@launch
                val outcome = FilePickerLaunchCoordinator.launchGuarded(
                    primary = {
                        visualMediaLauncher.launch(
                            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo),
                        )
                    },
                    fallback = {
                        getContentLauncher.launch(
                            ContentPickerRequest(mimeTypes = FilePickerIntentFactory.VISUAL_MEDIA_MIME_TYPES),
                        )
                    },
                )
                when (outcome) {
                    is GuardedPickerAttemptOutcome.Launched -> {
                        if (outcome.usedFallback) {
                            val err = outcome.fallbackError
                            latestRecordDiagnostic(
                                PickerDiagnosticEvent(
                                    level = DiagnosticLevel.WARN,
                                    event = "ui.media_picker.fallback",
                                    opId = opId,
                                    deviceId = deviceId,
                                    fields = mapOf(
                                        "fallbackAction" to Intent.ACTION_GET_CONTENT,
                                        "errorType" to (err?.let { it::class.java.simpleName } ?: "unknown"),
                                    ),
                                ),
                            )
                        }
                    }

                    is GuardedPickerAttemptOutcome.Failed -> {
                        pending = null
                        latestRecordDiagnostic(
                            PickerDiagnosticEvent(
                                level = DiagnosticLevel.ERROR,
                                event = "ui.media_picker.launch_failed",
                                opId = opId,
                                deviceId = deviceId,
                                errorKind = FilePickerLaunchCoordinator.classifyLaunchError(outcome.error),
                                fields = mapOf(
                                    "fallbackAttempted" to outcome.fallbackAttempted.toString(),
                                    "errorType" to outcome.error::class.java.simpleName,
                                    "errorMessage" to (outcome.error.message ?: "no message"),
                                ),
                            ),
                        )
                        latestPostFeedback(
                            ActionFeedback(
                                id = 0L,
                                message = resources.getString(R.string.err_media_picker_unavailable),
                                isError = true,
                                diagnosticOpId = opId,
                            ),
                        )
                    }
                }
            },
            launchFolder = launch@{ deviceId ->
                val opId = begin(deviceId, "folder_picker") ?: return@launch
                val outcome = FilePickerLaunchCoordinator.launchGuarded(
                    primary = { folderPickerLauncher.launch(null) },
                )
                if (outcome is GuardedPickerAttemptOutcome.Failed) {
                    pending = null
                    latestRecordDiagnostic(
                        PickerDiagnosticEvent(
                            level = DiagnosticLevel.ERROR,
                            event = "ui.folder_picker.launch_failed",
                            opId = opId,
                            deviceId = deviceId,
                            errorKind = FilePickerLaunchCoordinator.classifyLaunchError(outcome.error),
                            fields = mapOf(
                                "purpose" to PURPOSE_UPLOAD_FOLDER,
                                "action" to Intent.ACTION_OPEN_DOCUMENT_TREE,
                                "errorType" to outcome.error::class.java.simpleName,
                                "errorMessage" to (outcome.error.message ?: "no message"),
                            ),
                        ),
                    )
                    latestPostFeedback(
                        ActionFeedback(
                            id = 0L,
                            message = resources.getString(R.string.err_folder_picker_unavailable),
                            isError = true,
                            diagnosticOpId = opId,
                        ),
                    )
                }
            },
        )
    }
}

private const val PURPOSE_UPLOAD_FOLDER = "upload_folder"

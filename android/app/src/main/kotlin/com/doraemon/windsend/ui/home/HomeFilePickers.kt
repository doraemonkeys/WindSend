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
import com.doraemon.windsend.platform.ContentPickerRequest
import com.doraemon.windsend.platform.FilePickerAttemptOutcome
import com.doraemon.windsend.platform.FilePickerIntentFactory
import com.doraemon.windsend.platform.FilePickerLaunchCoordinator
import com.doraemon.windsend.platform.FilePickerPreference
import com.doraemon.windsend.platform.GuardedPickerAttemptOutcome
import com.doraemon.windsend.platform.OpenContentDocumentsContract
import com.doraemon.windsend.platform.PickerDiagnosticEvent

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
    onUploadFilesToDevice: (String, List<Uri>) -> Unit,
    onUploadFolderToDevice: (String, Uri) -> Unit,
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

    // Save across Activity state save/restore while an external picker Activity is in foreground.
    var pendingTransferDeviceId by rememberSaveable { mutableStateOf<String?>(null) }

    fun deliverPickedFiles(uris: List<Uri>) {
        val targetDeviceId = pendingTransferDeviceId
        pendingTransferDeviceId = null
        if (targetDeviceId != null && uris.isNotEmpty()) {
            latestUploadFiles(targetDeviceId, uris)
        }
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
        val targetDeviceId = pendingTransferDeviceId
        pendingTransferDeviceId = null
        if (targetDeviceId != null && treeUri != null) {
            latestUploadFolder(targetDeviceId, treeUri)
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
            launchFiles = { deviceId, preference ->
                pendingTransferDeviceId = deviceId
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
                        pendingTransferDeviceId = null
                        val opId = latestNextOpId()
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
            launchMedia = { deviceId ->
                pendingTransferDeviceId = deviceId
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
                        pendingTransferDeviceId = null
                        val opId = latestNextOpId()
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
            launchFolder = { deviceId ->
                pendingTransferDeviceId = deviceId
                val outcome = FilePickerLaunchCoordinator.launchGuarded(
                    primary = { folderPickerLauncher.launch(null) },
                )
                if (outcome is GuardedPickerAttemptOutcome.Failed) {
                    pendingTransferDeviceId = null
                    val opId = latestNextOpId()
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

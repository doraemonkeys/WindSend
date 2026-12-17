package com.doraemon.windsend.ui.backup

import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.add
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.exclude
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.doraemon.windsend.R
import com.doraemon.windsend.data.DeviceStoreState
import com.doraemon.windsend.platform.FilePickerLaunchCoordinator
import com.doraemon.windsend.platform.GuardedPickerAttemptOutcome
import com.doraemon.windsend.runtime.AppUiSettings
import com.doraemon.windsend.ui.home.StatusBanner
import com.doraemon.windsend.ui.home.StatusBannerAction
import com.doraemon.windsend.ui.layout.centeredMaxContentWidth
import com.doraemon.windsend.ui.layout.withoutBottom
import com.doraemon.windsend.ui.settings.SettingsSectionCard
import com.doraemon.windsend.ui.settings.SwitchSettingRow
import com.doraemon.windsend.ui.settings.listItemColorsForEnabled
import com.doraemon.windsend.ui.theme.scaffoldTopBarColors
import kotlinx.coroutines.delay
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun BackupScreen(
    session: BackupSession,
    isCurrentRoute: Boolean,
    deviceStoreState: DeviceStoreState,
    settings: AppUiSettings,
    onOpenDiagnostics: (String) -> Unit,
    onReturnHome: (() -> Unit)? = null,
    onBack: () -> Unit,
) {
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        session.save(uri?.toString())
    }
    val openDocument = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        session.open(uri?.toString())
    }
    val openContentFallback = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        session.open(uri?.toString())
    }
    val readyDevices = (deviceStoreState as? DeviceStoreState.Ready)?.devices
    val exportableDeviceCount = readyDevices?.size ?: 0
    val step = session.step
    val progress = session.progress
    val working = session.isWorking
    val awaitingSave = session.isAwaitingSavePicker
    val busy = working || awaitingSave
    val back = {
        when {
            working -> Unit
            awaitingSave -> session.cancelSave()
            step is BackupStep.Unlock || step is BackupStep.Review -> session.reset()
            else -> onBack()
        }
    }
    // BackupSession stays alive while covered by Diagnostics or History, so only the foreground
    // route may intercept Back, auto-launch CreateDocument, or host the error AlertDialog.
    BackHandler(
        enabled = isCurrentRoute && (busy || step is BackupStep.Unlock || step is BackupStep.Review),
        onBack = back,
    )

    var showSaveCancelAction by remember { mutableStateOf(false) }
    LaunchedEffect(awaitingSave, step) {
        showSaveCancelAction = false
        if (awaitingSave) {
            delay(SAVE_CANCEL_ACTION_DELAY_MS)
            showSaveCancelAction = true
        }
    }

    LaunchedEffect(isCurrentRoute, step) {
        if (isCurrentRoute && step is BackupStep.Save && session.consumeSavePickerLaunch(step)) {
            val date = LocalDateTime.now().format(BACKUP_FILE_DATE_FORMATTER)
            val outcome = FilePickerLaunchCoordinator.launchGuarded(
                primary = { save.launch("WindSend-$date.json") },
            )
            if (outcome is GuardedPickerAttemptOutcome.Failed) {
                session.pickerFailed(outcome.error)
            }
        }
    }

    val layoutDirection = LocalLayoutDirection.current
    Scaffold(
        topBar = {
            TopAppBar(
                colors = scaffoldTopBarColors(),
                title = { Text(stringResource(if (step is BackupStep.Review) R.string.backup_review else R.string.backup_title)) },
                navigationIcon = {
                    IconButton(enabled = !working, onClick = back) {
                        Icon(Icons.AutoMirrored.Outlined.ArrowBack, stringResource(R.string.common_back))
                    }
                },
            )
        },
    ) { padding ->
        // Keep Scaffold's Surface full-screen behind the IME, consume top/horizontal safe-area
        // insets before imePadding() so child navigationBarsPadding() never double-pads landscape
        // 3-button bars, and let the busy scrim + scrollable form glide behind the gesture bar.
        val outerPadding = padding.withoutBottom(layoutDirection)
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(outerPadding)
                .consumeWindowInsets(outerPadding)
                .imePadding(),
            contentAlignment = Alignment.TopCenter,
        ) {
            // Keep active forms mounted underneath the progress scrim so picker cancellation,
            // write failures, or incorrect passwords never discard user input or scroll position.
            if (step is BackupStep.Review) {
                RestorePreview(step, deviceStoreState, settings, session::confirm)
            } else {
                val listState = rememberLazyListState()
                // Scroll back to the top once per completion notice so an Exported banner inserted
                // above a scrolled form is immediately visible, while keeping cancel/error scroll
                // positions and post-rotation scroll offsets intact.
                var scrolledForNotice by rememberSaveable { mutableStateOf(false) }
                LaunchedEffect(session.notice, isCurrentRoute) {
                    if (session.notice == null) {
                        scrolledForNotice = false
                    } else if (isCurrentRoute && !scrolledForNotice) {
                        scrolledForNotice = true
                        listState.animateScrollToItem(0)
                    }
                }
                val listContentPadding = backupListContentInsets(
                    basePadding = BACKUP_LIST_CONTENT_PADDING,
                    navigationBars = WindowInsets.navigationBars,
                    ime = WindowInsets.ime,
                ).asPaddingValues()
                LazyColumn(
                    state = listState,
                    modifier = Modifier.centeredMaxContentWidth().fillMaxHeight(),
                    contentPadding = listContentPadding,
                    verticalArrangement = Arrangement.spacedBy(BACKUP_LIST_CONTENT_PADDING),
                ) {
                    if (step is BackupStep.Unlock) {
                        item(key = ITEM_KEY_UNLOCK) { UnlockForm(session) }
                    } else {
                        session.notice?.let { notice ->
                            item(key = ITEM_KEY_NOTICE) {
                                BackupNoticeBanner(notice, onOpenDiagnostics, onReturnHome)
                            }
                        }
                        if (deviceStoreState is DeviceStoreState.Failed) {
                            item(key = ITEM_KEY_UNREADABLE_DEVICES) {
                                StatusBanner(
                                    containerColor = MaterialTheme.colorScheme.errorContainer,
                                    contentColor = MaterialTheme.colorScheme.onErrorContainer,
                                    text = stringResource(R.string.backup_unreadable_devices_notice),
                                )
                            }
                        }
                        item(key = ITEM_KEY_RESTORE) {
                            SettingsSectionCard {
                                ListItem(
                                    modifier = Modifier.clickable(enabled = !busy) {
                                        val outcome = FilePickerLaunchCoordinator.launchGuarded(
                                            primary = { openDocument.launch(arrayOf("*/*")) },
                                            fallback = { openContentFallback.launch("*/*") },
                                        )
                                        when (outcome) {
                                            is GuardedPickerAttemptOutcome.Launched -> if (outcome.usedFallback) {
                                                session.pickerFallback(Intent.ACTION_GET_CONTENT, outcome.fallbackError)
                                            }

                                            is GuardedPickerAttemptOutcome.Failed -> session.pickerFailed(outcome.error)
                                        }
                                    },
                                    colors = listItemColorsForEnabled(!busy),
                                    headlineContent = { Text(stringResource(R.string.backup_open)) },
                                    supportingContent = { Text(stringResource(R.string.backup_open_hint)) },
                                    leadingContent = { Icon(painterResource(R.drawable.ic_download), null) },
                                    trailingContent = { Icon(painterResource(R.drawable.ic_chevron_right), null) },
                                )
                            }
                        }
                        item(key = ITEM_KEY_EXPORT) {
                            ExportForm(
                                session = session,
                                deviceCount = exportableDeviceCount,
                                devicesUnreadable = deviceStoreState is DeviceStoreState.Failed,
                                canExportDevices = readyDevices != null && readyDevices.isNotEmpty(),
                                enabled = !busy,
                            )
                        }
                    }
                }
            }

            if (busy) {
                Surface(
                    modifier = Modifier
                        .fillMaxSize()
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = {},
                        ),
                    color = MaterialTheme.colorScheme.scrim.copy(alpha = BUSY_SCRIM_ALPHA),
                ) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        ElevatedCard {
                            Column(
                                modifier = Modifier.padding(horizontal = 28.dp, vertical = 24.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(16.dp),
                            ) {
                                CircularProgressIndicator()
                                Text(stringResource(progress ?: R.string.backup_destination))
                                if (awaitingSave && showSaveCancelAction) {
                                    TextButton(onClick = session::cancelSave) {
                                        Text(stringResource(R.string.common_cancel))
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (isCurrentRoute) {
        session.error?.let { err ->
            AlertDialog(
                onDismissRequest = session::dismissError,
                text = { Text(stringResource(err.messageRes)) },
                dismissButton = err.opId?.let { opId ->
                    {
                        TextButton(
                            onClick = {
                                session.dismissError()
                                onOpenDiagnostics(opId)
                            },
                        ) {
                            Text(stringResource(R.string.feedback_action_diagnostics))
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = session::dismissError) { Text(stringResource(R.string.common_close)) }
                },
            )
        }
    }
}

@Composable
private fun BackupNoticeBanner(
    notice: BackupNotice,
    onOpenDiagnostics: (String) -> Unit,
    onReturnHome: (() -> Unit)?,
) {
    val isWarning = (notice as? BackupNotice.Restored)?.isWarning == true
    val message = when (notice) {
        BackupNotice.Exported -> stringResource(R.string.backup_saved)
        is BackupNotice.Restored -> {
            val headline = stringResource(
                when (notice.warning) {
                    null -> R.string.backup_restored
                    RestoreWarning.LOCALE_REFRESH_FAILED -> R.string.backup_refresh_error
                    RestoreWarning.PARTIAL_COMMIT -> R.string.backup_partial_commit_error
                },
            )
            val summary = stringResource(R.string.backup_counts, notice.added, notice.updated, notice.skipped)
            listOfNotNull(
                headline,
                summary.takeIf { notice.added + notice.updated + notice.skipped > 0 },
                stringResource(R.string.backup_settings_restored).takeIf { notice.settingsRestored },
            ).joinToString("\n")
        }
    }
    val action = when (val resolved = resolveBackupNoticeAction(notice, hasReturnHomeAction = onReturnHome != null)) {
        is BackupNoticeAction.OpenDiagnostics -> StatusBannerAction(
            label = stringResource(R.string.feedback_action_diagnostics),
            iconRes = R.drawable.ic_bug_report,
            onClick = { onOpenDiagnostics(resolved.opId) },
        )

        BackupNoticeAction.ReturnHome -> onReturnHome?.let { returnHome ->
            StatusBannerAction(
                label = stringResource(R.string.backup_return_home),
                onClick = returnHome,
            )
        }

        null -> null
    }
    StatusBanner(
        containerColor = if (isWarning) {
            MaterialTheme.colorScheme.errorContainer
        } else {
            MaterialTheme.colorScheme.primaryContainer
        },
        contentColor = if (isWarning) {
            MaterialTheme.colorScheme.onErrorContainer
        } else {
            MaterialTheme.colorScheme.onPrimaryContainer
        },
        text = message,
        action = action,
    )
}

@Composable
private fun ExportForm(
    session: BackupSession,
    deviceCount: Int,
    devicesUnreadable: Boolean,
    canExportDevices: Boolean,
    enabled: Boolean,
) {
    val devices = session.isIncludeDevicesSelected(canExportDevices)
    val settings = session.includeSettings
    val encrypt = session.encrypt
    val password = session.exportPassword
    val confirmation = session.exportConfirmation
    val canCreate = enabled &&
        (devices || settings) &&
        (!encrypt || (password.isNotBlank() && password == confirmation))
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(stringResource(R.string.backup_create), style = MaterialTheme.typography.titleMedium)
        SettingsSectionCard {
            SwitchSettingRow(
                headlineContent = {
                    Text(
                        if (devicesUnreadable) {
                            stringResource(R.string.backup_devices_unavailable)
                        } else {
                            stringResource(R.string.backup_devices, deviceCount)
                        },
                    )
                },
                supportingContent = { Text(stringResource(R.string.backup_devices_hint)) },
                checked = devices,
                enabled = enabled && canExportDevices,
                onCheckedChange = session::updateIncludeDevices,
            )
            HorizontalDivider()
            SwitchSettingRow(
                headlineContent = { Text(stringResource(R.string.backup_settings)) },
                supportingContent = { Text(stringResource(R.string.backup_settings_hint)) },
                checked = settings,
                enabled = enabled,
                onCheckedChange = session::updateIncludeSettings,
            )
            HorizontalDivider()
            SwitchSettingRow(
                headlineContent = { Text(stringResource(R.string.backup_encryption)) },
                leadingContent = { Icon(painterResource(R.drawable.ic_key), null) },
                checked = encrypt,
                enabled = enabled,
                onCheckedChange = session::updateEncrypt,
            )
        }
        if (encrypt) {
            PasswordField(
                label = R.string.backup_password,
                value = password,
                enabled = enabled,
                imeAction = ImeAction.Next,
                onChange = session::updateExportPassword,
            )
            PasswordField(
                label = R.string.backup_confirm_password,
                value = confirmation,
                enabled = enabled,
                imeAction = ImeAction.Done,
                onDone = { if (canCreate) session.prepare(canExportDevices) },
                onChange = session::updateExportConfirmation,
            )
            val mismatch = confirmation.isNotEmpty() && password != confirmation
            Text(
                stringResource(if (mismatch) R.string.backup_mismatch else R.string.backup_password_hint),
                color = if (mismatch) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
            )
        } else {
            plainBackupWarningOrNull(includeDevices = devices, includeSettings = settings)?.let { warning ->
                Text(
                    stringResource(warning.messageRes),
                    color = if (warning.containsSecrets) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
        Button(
            modifier = Modifier.fillMaxWidth(),
            enabled = canCreate,
            onClick = { session.prepare(canExportDevices) },
        ) {
            Text(stringResource(R.string.backup_destination))
        }
    }
}

@Composable
private fun UnlockForm(session: BackupSession) {
    val password = session.unlockPassword
    val canUnlock = password.isNotBlank() && session.progress == null
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Text(stringResource(R.string.backup_locked), style = MaterialTheme.typography.titleMedium)
        PasswordField(
            label = R.string.backup_password,
            value = password,
            enabled = session.progress == null,
            imeAction = ImeAction.Done,
            onDone = { if (canUnlock) session.unlock() },
            onChange = session::updateUnlockPassword,
        )
        Button(
            modifier = Modifier.fillMaxWidth(),
            enabled = canUnlock,
            onClick = session::unlock,
        ) {
            Text(stringResource(R.string.backup_unlock))
        }
    }
}

@Composable
private fun PasswordField(
    label: Int,
    value: String,
    enabled: Boolean,
    imeAction: ImeAction,
    onDone: () -> Unit = {},
    onChange: (String) -> Unit,
) {
    var visible by remember { mutableStateOf(false) }
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        enabled = enabled,
        modifier = Modifier.fillMaxWidth(),
        label = { Text(stringResource(label)) },
        singleLine = true,
        visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(
            keyboardType = KeyboardType.Password,
            autoCorrectEnabled = false,
            imeAction = imeAction,
        ),
        keyboardActions = KeyboardActions(onDone = { onDone() }),
        trailingIcon = {
            IconButton(onClick = { visible = !visible }, enabled = enabled) {
                Icon(
                    painterResource(if (visible) R.drawable.ic_visibility_off else R.drawable.ic_visibility),
                    stringResource(if (visible) R.string.backup_hide_password else R.string.backup_show_password),
                )
            }
        },
    )
}

private const val BUSY_SCRIM_ALPHA: Float = 0.32f
private val BACKUP_LIST_CONTENT_PADDING: Dp = 16.dp
private const val ITEM_KEY_UNLOCK: String = "unlock"
private const val ITEM_KEY_NOTICE: String = "notice"
private const val ITEM_KEY_UNREADABLE_DEVICES: String = "unreadable_devices"
private const val ITEM_KEY_RESTORE: String = "restore"
private const val ITEM_KEY_EXPORT: String = "export"
// Delay revealing the scrim's cancel button so normal CreateDocument launches never flash
// a height jump before the system picker covers the screen, while dropped or stalled pickers
// still present an immediate escape hatch once visible.
private const val SAVE_CANCEL_ACTION_DELAY_MS: Long = 600L
private val BACKUP_FILE_DATE_FORMATTER: DateTimeFormatter =
    DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss", Locale.ROOT)

internal data class PlainBackupWarning(
    @param:StringRes val messageRes: Int,
    val containsSecrets: Boolean,
)

internal fun plainBackupWarningOrNull(
    includeDevices: Boolean,
    includeSettings: Boolean,
): PlainBackupWarning? = when {
    includeDevices && includeSettings -> PlainBackupWarning(
        messageRes = R.string.backup_plain_warning,
        containsSecrets = true,
    )

    includeDevices -> PlainBackupWarning(
        messageRes = R.string.backup_plain_devices_warning,
        containsSecrets = true,
    )

    includeSettings -> PlainBackupWarning(
        messageRes = R.string.backup_plain_settings_warning,
        containsSecrets = false,
    )

    else -> null
}

internal sealed interface BackupNoticeAction {
    data class OpenDiagnostics(val opId: String) : BackupNoticeAction
    data object ReturnHome : BackupNoticeAction
}

internal fun resolveBackupNoticeAction(
    notice: BackupNotice,
    hasReturnHomeAction: Boolean,
): BackupNoticeAction? = when (notice) {
    BackupNotice.Exported -> null
    is BackupNotice.Restored -> if (notice.isWarning) {
        notice.opId?.takeIf { it.isNotBlank() }?.let(BackupNoticeAction::OpenDiagnostics)
    } else if (hasReturnHomeAction) {
        BackupNoticeAction.ReturnHome
    } else {
        null
    }
}

// The outer container already applies imePadding(), so the scroll list only reserves the portion
// of the bottom navigation bar not covered by the IME (avoiding stacked navBar + IME tail space
// while still gliding edge-to-edge behind the translucent gesture bar when the keyboard is hidden).
internal fun backupListContentInsets(
    basePadding: Dp,
    navigationBars: WindowInsets,
    ime: WindowInsets,
): WindowInsets = WindowInsets(
    left = basePadding,
    top = basePadding,
    right = basePadding,
    bottom = basePadding,
).add(
    navigationBars.only(WindowInsetsSides.Bottom).exclude(ime),
)

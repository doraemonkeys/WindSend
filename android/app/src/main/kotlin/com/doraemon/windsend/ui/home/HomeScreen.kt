package com.doraemon.windsend.ui.home

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.doraemon.windsend.BuildConfig
import com.doraemon.windsend.R
import com.doraemon.windsend.ui.theme.AppColorSeed
import kotlinx.coroutines.launch

/**
 * High-frequency primary surface modeled directly after WindSend's existing home shell:
 * TopAppBar + immediate Device List canvas + Add Device FAB.
 *
 * Diagnostics and debug tooling stay intentionally tucked inside Settings so low-frequency
 * inspection never crowds the primary copy/paste/send workflow.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    isDarkTheme: Boolean,
    selectedSeed: AppColorSeed,
    onToggleBrightness: () -> Unit,
    onSelectColorSeed: (AppColorSeed) -> Unit,
    onOpenSettings: () -> Unit,
    onAddDeviceClick: () -> Unit,
) {
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    var showColorMenu by remember { mutableStateOf(false) }
    var showOverflowMenu by remember { mutableStateOf(false) }
    var showAboutDialog by remember { mutableStateOf(false) }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            TopAppBar(
                title = { Text("WindSend") },
                actions = {
                    IconButton(onClick = onToggleBrightness) {
                        Icon(
                            painter = painterResource(
                                if (isDarkTheme) R.drawable.ic_light_mode else R.drawable.ic_dark_mode,
                            ),
                            contentDescription = "Toggle theme brightness",
                        )
                    }

                    Box {
                        IconButton(onClick = { showColorMenu = true }) {
                            Icon(
                                painter = painterResource(R.drawable.ic_palette),
                                contentDescription = "Select theme color",
                            )
                        }
                        DropdownMenu(
                            expanded = showColorMenu,
                            onDismissRequest = { showColorMenu = false },
                        ) {
                            AppColorSeed.entries.forEach { seed ->
                                DropdownMenuItem(
                                    text = { Text(seed.label) },
                                    leadingIcon = {
                                        Icon(
                                            painter = painterResource(R.drawable.ic_color_lens),
                                            contentDescription = null,
                                            tint = seed.seedColor,
                                        )
                                    },
                                    enabled = seed != selectedSeed,
                                    onClick = {
                                        showColorMenu = false
                                        onSelectColorSeed(seed)
                                    },
                                )
                            }
                        }
                    }

                    Box {
                        IconButton(onClick = { showOverflowMenu = true }) {
                            Icon(
                                imageVector = Icons.Outlined.MoreVert,
                                contentDescription = "More options",
                            )
                        }
                        DropdownMenu(
                            expanded = showOverflowMenu,
                            onDismissRequest = { showOverflowMenu = false },
                        ) {
                            DropdownMenuItem(
                                text = { Text("Settings") },
                                leadingIcon = { Icon(Icons.Outlined.Settings, contentDescription = null) },
                                onClick = {
                                    showOverflowMenu = false
                                    onOpenSettings()
                                },
                            )
                            DropdownMenuItem(
                                text = { Text("Transfer History") },
                                leadingIcon = {
                                    Icon(painterResource(R.drawable.ic_history), contentDescription = null)
                                },
                                onClick = {
                                    showOverflowMenu = false
                                    scope.launch {
                                        snackbarHostState.showSnackbar("Transfer history arrives with device transfers")
                                    }
                                },
                            )
                            DropdownMenuItem(
                                text = { Text("About") },
                                leadingIcon = { Icon(Icons.Outlined.Info, contentDescription = null) },
                                onClick = {
                                    showOverflowMenu = false
                                    showAboutDialog = true
                                },
                            )
                        }
                    }
                },
            )
        },
        floatingActionButton = {
            FloatingActionButton(
                onClick = {
                    onAddDeviceClick()
                    scope.launch {
                        snackbarHostState.showSnackbar("Device pairing arrives in the next milestone")
                    }
                },
                shape = RoundedCornerShape(20.dp),
            ) {
                Icon(Icons.Outlined.Add, contentDescription = "Add device")
            }
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(horizontal = 32.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_devices),
                contentDescription = null,
                modifier = Modifier.size(56.dp),
                tint = MaterialTheme.colorScheme.primary.copy(alpha = 0.78f),
            )
            Spacer(modifier = Modifier.height(16.dp))
            Text(
                text = "No devices yet",
                style = MaterialTheme.typography.titleMedium,
            )
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = "Tap + to pair a desktop peer once LAN discovery and protocol transport are wired up.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
    }

    if (showAboutDialog) {
        AlertDialog(
            onDismissRequest = { showAboutDialog = false },
            title = { Text("WindSend Native") },
            text = {
                Text(
                    "Version ${BuildConfig.VERSION_NAME}\n" +
                        "Package: ${BuildConfig.APPLICATION_ID}\n\n" +
                        "Native Kotlin foundation built for fast cold start, zero-copy file streaming, and structured diagnostics.",
                )
            },
            confirmButton = {
                TextButton(onClick = { showAboutDialog = false }) {
                    Text("Close")
                }
            },
        )
    }
}

package com.doraemon.windsend.ui.settings

import android.os.Build
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material3.Card
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import com.doraemon.windsend.R
import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.runtime.AppUiSettings
import com.doraemon.windsend.runtime.StartupMetrics
import com.doraemon.windsend.ui.theme.ThemePreference

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    settings: AppUiSettings,
    startupMetrics: StartupMetrics,
    recordedEventCount: Long,
    onBack: () -> Unit,
    onFollowSystemThemeChanged: (Boolean) -> Unit,
    onDynamicColorChanged: (Boolean) -> Unit,
    onDiagnosticLevelChanged: (DiagnosticLevel) -> Unit,
    onOpenDiagnostics: () -> Unit,
) {
    var showLevelMenu by remember { mutableStateOf(false) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Settings") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "Back")
                    }
                },
            )
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            SectionTitle("Appearance")
            Card(modifier = Modifier.fillMaxWidth()) {
                ListItem(
                    headlineContent = { Text("Follow system theme") },
                    leadingContent = {
                        Icon(painterResource(R.drawable.ic_brightness_auto), contentDescription = null)
                    },
                    trailingContent = {
                        Switch(
                            checked = settings.themePreference == ThemePreference.FOLLOW_SYSTEM,
                            onCheckedChange = onFollowSystemThemeChanged,
                        )
                    },
                )
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    HorizontalDivider()
                    ListItem(
                        headlineContent = { Text("Dynamic color (Material You)") },
                        supportingContent = { Text("Adapt accents to device wallpaper") },
                        leadingContent = {
                            Icon(painterResource(R.drawable.ic_palette), contentDescription = null)
                        },
                        trailingContent = {
                            Switch(
                                checked = settings.useDynamicColor,
                                onCheckedChange = onDynamicColorChanged,
                            )
                        },
                    )
                }
            }

            SectionTitle("Diagnostics & Debug")
            Card(modifier = Modifier.fillMaxWidth()) {
                Box {
                    ListItem(
                        modifier = Modifier.clickable { showLevelMenu = true },
                        headlineContent = { Text("Minimum log level") },
                        supportingContent = { Text(settings.diagnosticMinLevel.name) },
                        leadingContent = {
                            Icon(painterResource(R.drawable.ic_tune), contentDescription = null)
                        },
                        trailingContent = {
                            Icon(painterResource(R.drawable.ic_chevron_right), contentDescription = null)
                        },
                    )
                    DropdownMenu(
                        expanded = showLevelMenu,
                        onDismissRequest = { showLevelMenu = false },
                    ) {
                        DiagnosticLevel.entries.forEach { level ->
                            DropdownMenuItem(
                                text = { Text(level.name) },
                                onClick = {
                                    showLevelMenu = false
                                    onDiagnosticLevelChanged(level)
                                },
                            )
                        }
                    }
                }
                HorizontalDivider()
                val startupSummary = startupMetrics.firstFrameMillis?.let { "${it} ms first frame" }
                    ?: "Measuring cold start"
                ListItem(
                    modifier = Modifier.clickable(onClick = onOpenDiagnostics),
                    headlineContent = { Text("Diagnostics & Debug Logs") },
                    supportingContent = { Text("$recordedEventCount events · $startupSummary") },
                    leadingContent = {
                        Icon(painterResource(R.drawable.ic_bug_report), contentDescription = null)
                    },
                    trailingContent = {
                        Icon(painterResource(R.drawable.ic_chevron_right), contentDescription = null)
                    },
                )
            }
        }
    }
}

@Composable
private fun SectionTitle(title: String) {
    Text(
        text = title,
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(horizontal = 4.dp),
    )
}

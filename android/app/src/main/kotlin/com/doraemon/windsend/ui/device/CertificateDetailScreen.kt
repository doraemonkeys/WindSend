package com.doraemon.windsend.ui.device

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.AssistChip
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.doraemon.windsend.R
import com.doraemon.windsend.protocol.device.DeviceProfile
import com.doraemon.windsend.protocol.tls.CertificateInspector
import com.doraemon.windsend.protocol.tls.CertificateSummary
import com.doraemon.windsend.protocol.tls.SniSelector
import com.doraemon.windsend.protocol.tls.TlsServerIdentity
import com.doraemon.windsend.ui.home.StatusBanner
import com.doraemon.windsend.ui.layout.centeredMaxContentWidth
import com.doraemon.windsend.ui.layout.withoutBottom
import com.doraemon.windsend.ui.settings.SettingsSectionCard
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private data class ParsedCertView(
    val summary: CertificateSummary,
    val identity: TlsServerIdentity,
)

private sealed interface CertParseOutcome {
    data object Empty : CertParseOutcome
    data class Parsed(val view: ParsedCertView) : CertParseOutcome
    data class Error(val message: String) : CertParseOutcome
}

private fun parseCertificatePem(rawPem: String): CertParseOutcome {
    val trimmed = rawPem.trim()
    if (trimmed.isEmpty()) return CertParseOutcome.Empty
    return runCatching {
        val cert = CertificateInspector.parsePemCertificates(trimmed).first()
        CertParseOutcome.Parsed(
            ParsedCertView(
                summary = CertificateInspector.inspect(cert),
                identity = SniSelector.selectIdentity(cert),
            ),
        )
    }.getOrElse { err ->
        CertParseOutcome.Error(err.message ?: err::class.java.simpleName)
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun CertificateDetailScreen(
    device: DeviceProfile?,
    onBack: () -> Unit,
    onSaveCertificate: (DeviceProfile, String) -> Unit,
) {
    if (device == null) {
        Scaffold(
            topBar = {
                TopAppBar(
                    title = { Text(stringResource(R.string.cert_detail_title)) },
                    navigationIcon = {
                        IconButton(onClick = onBack) {
                            Icon(
                                Icons.AutoMirrored.Outlined.ArrowBack,
                                contentDescription = stringResource(R.string.common_back),
                            )
                        }
                    },
                )
            },
        ) { innerPadding ->
            Column(modifier = Modifier.fillMaxSize().padding(innerPadding).padding(24.dp)) {
                Text(stringResource(R.string.device_settings_missing))
            }
        }
        return
    }

    val layoutDirection = LocalLayoutDirection.current
    val resources = LocalResources.current
    var draftPem by remember(device.id) { mutableStateOf(device.trustedCertificatePem) }
    var parseOutcome by remember(device.id) {
        mutableStateOf(parseCertificatePem(device.trustedCertificatePem))
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.cert_detail_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            Icons.AutoMirrored.Outlined.ArrowBack,
                            contentDescription = stringResource(R.string.common_back),
                        )
                    }
                },
                actions = {
                    IconButton(
                        onClick = {
                            when (val checked = parseCertificatePem(draftPem)) {
                                is CertParseOutcome.Parsed -> {
                                    parseOutcome = checked
                                    onSaveCertificate(device, draftPem.trim())
                                    onBack()
                                }

                                CertParseOutcome.Empty -> {
                                    parseOutcome = CertParseOutcome.Error(
                                        resources.getString(R.string.cert_detail_empty_error),
                                    )
                                }

                                is CertParseOutcome.Error -> {
                                    parseOutcome = checked
                                }
                            }
                        },
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Check,
                            contentDescription = stringResource(R.string.common_save),
                        )
                    }
                },
            )
        },
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding.withoutBottom(layoutDirection))
                .verticalScroll(rememberScrollState()),
            contentAlignment = Alignment.TopCenter,
        ) {
            Column(
                modifier = Modifier
                    .centeredMaxContentWidth()
                    .padding(
                        start = 16.dp,
                        top = 16.dp,
                        end = 16.dp,
                        bottom = 16.dp + innerPadding.calculateBottomPadding(),
                    ),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                SettingsSectionCard {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = stringResource(R.string.cert_detail_pem_title),
                                style = MaterialTheme.typography.titleMedium,
                            )
                            TextButton(onClick = { parseOutcome = parseCertificatePem(draftPem) }) {
                                Icon(
                                    imageVector = Icons.Outlined.Refresh,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp),
                                )
                                Spacer(modifier = Modifier.size(6.dp))
                                Text(stringResource(R.string.cert_detail_parse))
                            }
                        }

                        OutlinedTextField(
                            value = draftPem,
                            onValueChange = { next ->
                                draftPem = next
                                if (parseOutcome is CertParseOutcome.Error) {
                                    parseOutcome = CertParseOutcome.Empty
                                }
                            },
                            minLines = 5,
                            maxLines = 10,
                            textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }

                when (val current = parseOutcome) {
                    CertParseOutcome.Empty -> Unit
                    is CertParseOutcome.Error -> StatusBanner(
                        containerColor = MaterialTheme.colorScheme.errorContainer,
                        contentColor = MaterialTheme.colorScheme.onErrorContainer,
                        text = "${stringResource(R.string.cert_detail_parse_error)}: ${current.message}",
                    )

                    is CertParseOutcome.Parsed -> CertificateMetadataCard(parsed = current.view)
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CertificateMetadataCard(parsed: ParsedCertView) {
    val summary = parsed.summary
    val nowMs = System.currentTimeMillis()
    val statusText = when {
        nowMs < summary.notBeforeEpochMs -> stringResource(R.string.cert_detail_status_not_yet)
        nowMs > summary.notAfterEpochMs -> stringResource(R.string.cert_detail_status_expired)
        else -> stringResource(R.string.cert_detail_status_valid)
    }
    val validityRange = "${formatCertEpoch(summary.notBeforeEpochMs)} – ${formatCertEpoch(summary.notAfterEpochMs)} ($statusText)"
    val allSans = summary.dnsSans + summary.ipSans

    SettingsSectionCard {
        SelectionContainer {
            Column(
                modifier = Modifier.fillMaxWidth().padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = stringResource(R.string.cert_detail_info_title),
                    style = MaterialTheme.typography.titleMedium,
                )
                CertInfoBlock(
                    label = stringResource(R.string.cert_detail_validity),
                    value = validityRange,
                )
                HorizontalDivider()
                CertInfoBlock(
                    label = stringResource(R.string.cert_detail_subject),
                    value = summary.subjectDn.ifBlank { "-" },
                )
                HorizontalDivider()
                CertInfoBlock(
                    label = stringResource(R.string.cert_detail_issuer),
                    value = summary.issuerDn.ifBlank { "-" },
                )
                HorizontalDivider()
                CertInfoBlock(
                    label = stringResource(R.string.cert_detail_serial),
                    value = summary.serialHex,
                    monospace = true,
                )
                HorizontalDivider()
                CertInfoBlock(
                    label = stringResource(R.string.cert_detail_fingerprint),
                    value = summary.sha256Fingerprint,
                    monospace = true,
                )
                HorizontalDivider()
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = stringResource(R.string.cert_detail_domains),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    if (allSans.isEmpty()) {
                        Text(
                            text = stringResource(R.string.cert_detail_no_domains),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            allSans.forEach { entry ->
                                val isSelectedSni = entry.equals(parsed.identity.sniHostName, ignoreCase = true)
                                AssistChip(
                                    onClick = {},
                                    label = { Text(entry) },
                                    leadingIcon = if (isSelectedSni) {
                                        {
                                            Icon(
                                                painter = painterResource(R.drawable.ic_star),
                                                contentDescription = null,
                                                modifier = Modifier.size(16.dp),
                                                tint = MaterialTheme.colorScheme.primary,
                                            )
                                        }
                                    } else {
                                        null
                                    },
                                )
                            }
                        }
                    }
                    parsed.identity.sniHostName?.let { sni ->
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = stringResource(R.string.cert_detail_sni_selected, sni),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun CertInfoBlock(
    label: String,
    value: String,
    monospace: Boolean = false,
) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.primary,
        )
        Text(
            text = value,
            style = if (monospace) {
                MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace)
            } else {
                MaterialTheme.typography.bodyMedium
            },
        )
    }
}

private val CERT_DATE_FORMATTER: DateTimeFormatter =
    DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.systemDefault())

private fun formatCertEpoch(epochMs: Long): String {
    return CERT_DATE_FORMATTER.format(Instant.ofEpochMilli(epochMs))
}

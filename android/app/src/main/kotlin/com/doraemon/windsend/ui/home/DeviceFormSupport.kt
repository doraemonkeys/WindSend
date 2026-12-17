package com.doraemon.windsend.ui.home

import android.content.res.Resources
import androidx.annotation.DrawableRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.doraemon.windsend.ui.settings.DISABLED_CONTENT_ALPHA
import com.doraemon.windsend.R
import com.doraemon.windsend.platform.UserErrorMessageMapper
import com.doraemon.windsend.protocol.crypto.AesGcmCipher
import com.doraemon.windsend.protocol.device.DeviceEndpoint
import com.doraemon.windsend.protocol.device.DeviceProfile
import com.doraemon.windsend.protocol.tls.CertificateInspector
import java.util.UUID

@Composable
internal fun AutoSelectSwitchRow(
    checked: Boolean,
    enabled: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .toggleable(
                value = checked,
                enabled = enabled,
                role = Role.Switch,
                onValueChange = onCheckedChange,
            )
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = stringResource(R.string.pairing_auto_select_ip),
            style = MaterialTheme.typography.bodyMedium,
            color = if (enabled) {
                MaterialTheme.colorScheme.onSurface
            } else {
                MaterialTheme.colorScheme.onSurface.copy(alpha = DISABLED_CONTENT_ALPHA)
            },
            modifier = Modifier.weight(1f),
        )
        Switch(checked = checked, enabled = enabled, onCheckedChange = null)
    }
}

internal data class StatusBannerAction(
    val label: String,
    @param:DrawableRes val iconRes: Int? = null,
    val onClick: () -> Unit,
)

@Composable
internal fun StatusBanner(
    containerColor: Color,
    contentColor: Color,
    text: String,
    action: StatusBannerAction? = null,
) {
    Surface(
        color = containerColor,
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(
                    start = 12.dp,
                    end = 12.dp,
                    top = 10.dp,
                    bottom = if (action != null) 4.dp else 10.dp,
                ),
        ) {
            Text(
                text = text,
                style = MaterialTheme.typography.bodySmall,
                color = contentColor,
            )
            if (action != null) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                ) {
                    TextButton(
                        onClick = action.onClick,
                        colors = ButtonDefaults.textButtonColors(contentColor = contentColor),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                    ) {
                        action.iconRes?.let { iconRes ->
                            Icon(
                                painter = painterResource(iconRes),
                                contentDescription = null,
                                modifier = Modifier.size(15.dp),
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                        }
                        Text(
                            text = action.label,
                            style = MaterialTheme.typography.labelMedium,
                        )
                    }
                }
            }
        }
    }
}

internal fun mapDiscoveryFailureMessage(resources: Resources, err: Throwable): String {
    return UserErrorMessageMapper.formatThrowable(resources, err)
}

internal fun validateManualDevice(
    resources: Resources,
    existingDevices: List<DeviceProfile>,
    editingId: String?,
    name: String,
    host: String,
    portText: String,
    secretKey: String,
    certPem: String,
    autoSelect: Boolean,
): Result<DeviceProfile> {
    val cleanName = name.trim()
    if (cleanName.isEmpty()) {
        return Result.failure(IllegalArgumentException(resources.getString(R.string.pairing_err_name_empty)))
    }
    if (existingDevices.any { it.id != editingId && it.name == cleanName }) {
        return Result.failure(IllegalArgumentException(resources.getString(R.string.pairing_err_name_duplicate)))
    }
    val cleanHost = host.trim()
    if (cleanHost.isEmpty()) {
        return Result.failure(IllegalArgumentException(resources.getString(R.string.pairing_err_host_empty)))
    }
    val port = portText.trim().toIntOrNull()
    if (port == null || port !in DeviceEndpoint.MIN_PORT..DeviceEndpoint.MAX_PORT) {
        return Result.failure(IllegalArgumentException(resources.getString(R.string.pairing_err_port_invalid)))
    }
    val endpoint = DeviceEndpoint.parseOrNull(cleanHost, port)
        ?: return Result.failure(IllegalArgumentException(resources.getString(R.string.pairing_err_host_empty)))
    val cleanSecret = secretKey.trim()
    if (runCatching { AesGcmCipher.fromHex(cleanSecret) }.isFailure) {
        return Result.failure(IllegalArgumentException(resources.getString(R.string.pairing_err_secret_invalid)))
    }
    val cleanCert = certPem.trim()
    if (runCatching { CertificateInspector.parsePemCertificates(cleanCert) }.isFailure) {
        return Result.failure(IllegalArgumentException(resources.getString(R.string.pairing_err_cert_invalid)))
    }
    val existing = existingDevices.firstOrNull { it.id == editingId }
    val profile = existing?.copy(
        name = cleanName,
        ip = endpoint.host,
        port = endpoint.port,
        secretKeyHex = cleanSecret,
        trustedCertificatePem = cleanCert,
        autoSelect = autoSelect,
    ) ?: DeviceProfile(
        id = UUID.randomUUID().toString(),
        name = cleanName,
        ip = endpoint.host,
        port = endpoint.port,
        secretKeyHex = cleanSecret,
        trustedCertificatePem = cleanCert,
        autoSelect = autoSelect,
    )
    return Result.success(profile)
}

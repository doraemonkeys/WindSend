package com.doraemon.windsend.ui.device

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.doraemon.windsend.R
import com.doraemon.windsend.protocol.device.DeviceProfile

@Composable
internal fun RowScope.DeviceIdentity(
    device: DeviceProfile,
    nameStyle: TextStyle = MaterialTheme.typography.titleMedium,
) {
    DeviceIcon(device)
    Spacer(Modifier.width(14.dp))
    Column(Modifier.weight(1f)) {
        DeviceName(device, nameStyle)
        DeviceAddress(device, MaterialTheme.typography.bodySmall)
    }
}

@Composable
internal fun DeviceIcon(device: DeviceProfile) {
    Icon(
        painter = painterResource(if (device.isRelayOnly) R.drawable.ic_cloud else R.drawable.ic_computer),
        contentDescription = null,
        tint = MaterialTheme.colorScheme.primary,
    )
}

@Composable
internal fun DeviceName(device: DeviceProfile, style: TextStyle = LocalTextStyle.current) {
    // The endpoint can be shared and the only distinguishing part can be a suffix like "(2)".
    // Let Text wrap naturally so short names need neither a second line nor a measurement pass.
    Text(device.name, style = style)
}

@Composable
internal fun DeviceAddress(device: DeviceProfile, style: TextStyle = LocalTextStyle.current) {
    val address = when {
        device.isRelayOnly -> stringResource(R.string.device_subtitle_relay_only, device.displayAuthority)
        device.canUseRelay -> stringResource(R.string.device_subtitle_with_relay, device.displayAuthority)
        else -> device.displayAuthority
    }
    Text(
        text = address,
        style = style,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

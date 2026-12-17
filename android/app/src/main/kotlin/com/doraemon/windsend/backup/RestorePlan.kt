package com.doraemon.windsend.backup

import com.doraemon.windsend.data.DeviceNameResolver
import com.doraemon.windsend.data.DeviceRestoreBase
import com.doraemon.windsend.data.DeviceStoreState
import com.doraemon.windsend.protocol.device.DeviceProfile
import com.doraemon.windsend.runtime.PortableSettings
import com.doraemon.windsend.runtime.PullSyncTarget

internal enum class ConflictPolicy { SKIP, UPDATE }

internal data class RestoreSelection(
    val ids: Set<String>,
    val includeSettings: Boolean,
    val conflicts: ConflictPolicy = ConflictPolicy.SKIP,
) {
    constructor(backup: BackupContents) : this(backup.devices.mapTo(mutableSetOf()) { it.id }, backup.settings != null)
}

internal data class RestorePlan(
    val base: DeviceRestoreBase,
    val devices: List<DeviceProfile>,
    val settings: PortableSettings?,
    val matches: Map<String, DeviceProfile>,
    val renamed: Map<String, String>,
    val updated: List<DeviceProfile>,
    val skipped: Int,
) {
    val originalCount: Int get() = (base as? DeviceRestoreBase.Reviewed)?.devices?.size ?: 0
    val added: Int get() = devices.size - originalCount
    val hasDeviceChanges: Boolean get() = added > 0 || updated.isNotEmpty()
    val canApply: Boolean get() = hasDeviceChanges || settings != null
}

private fun DeviceProfile.samePairing(other: DeviceProfile) =
    secretKeyHex.equals(other.secretKeyHex, ignoreCase = true) &&
        trustedCertificatePem.trim() == other.trustedCertificatePem.trim()

internal fun BackupContents.plan(state: DeviceStoreState.Settled, selection: RestoreSelection): RestorePlan {
    val base = when (state) {
        is DeviceStoreState.Ready -> DeviceRestoreBase.Reviewed(state.devices)
        DeviceStoreState.Failed -> DeviceRestoreBase.ReplaceUnreadable
    }
    return plan(base, selection)
}

internal fun BackupContents.plan(local: List<DeviceProfile>, selection: RestoreSelection): RestorePlan =
    plan(DeviceRestoreBase.Reviewed(local), selection)

internal fun BackupContents.plan(base: DeviceRestoreBase, selection: RestoreSelection): RestorePlan {
    val local = (base as? DeviceRestoreBase.Reviewed)?.devices.orEmpty()
    val positions = local.mapIndexed { index, device -> device.id to index }.toMap()
    val result = local.toMutableList()
    val matches = mutableMapOf<String, DeviceProfile>()

    // Re-pairing creates a new UUID. Only credentials can identify such a peer, never a
    // reused LAN address or a display name. Reserve exact matches before matching aliases.
    val reserved = devices.mapTo(mutableSetOf()) { it.id }
    for (source in devices) {
        val existing = positions[source.id]?.let(local::get)
            ?: local.singleOrNull { it.id !in reserved && source.samePairing(it) }
        if (existing != null) {
            matches[source.id] = existing
            reserved.add(existing.id)
        }
    }

    // Release old names of every peer being updated before assigning names so two peers
    // that swapped names do not spuriously receive "(2)" suffixes.
    val takenNames = local.mapTo(mutableSetOf()) { it.name }
    if (selection.conflicts == ConflictPolicy.UPDATE) {
        for (source in devices) {
            if (source.id in selection.ids) {
                matches[source.id]?.let { takenNames.remove(it.name) }
            }
        }
    }

    val renamed = mutableMapOf<String, String>()
    val updated = mutableListOf<DeviceProfile>()
    var skipped = 0
    for (source in devices) {
        if (source.id !in selection.ids) continue
        val existing = matches[source.id]
        if (existing != null && selection.conflicts == ConflictPolicy.SKIP) {
            skipped++
            continue
        }
        val name = DeviceNameResolver.nextAvailableName(source.name, takenNames)
        if (name != source.name) renamed[source.id] = name
        takenNames.add(name)
        if (existing == null) {
            result.add(source.copy(name = name))
        } else {
            // Local shortcuts and history refer to the existing ID.
            val replacement = source.copy(id = existing.id, name = name)
            result[positions.getValue(existing.id)] = replacement
            updated.add(replacement)
        }
    }

    val restored = settings?.takeIf { selection.includeSettings }?.let { prefs ->
        val requestedTarget = prefs.pullTarget
        if (requestedTarget == null || (devices.isEmpty() && requestedTarget != PullSyncTarget.Disabled)) {
            // Settings-only backups have no device credentials to verify a pull recipient;
            // keep the destination phone's existing pull-sync target instead of wiping it.
            prefs.withTarget(null)
        } else {
            // Never redirect clipboard contents to the new first card after a partial import.
            val source = requestedTarget.resolve(devices)
            val id = source?.let { matches[it.id]?.id ?: it.id }
            val recipient = result.find { it.id == id }
            val target = when {
                source == null || recipient == null || !source.samePairing(recipient) -> PullSyncTarget.Disabled
                requestedTarget == PullSyncTarget.FirstDevice && recipient == result.first() -> PullSyncTarget.FirstDevice
                else -> PullSyncTarget.Specific(recipient.id)
            }
            prefs.withTarget(target)
        }
    }
    return RestorePlan(base, result, restored, matches, renamed, updated, skipped)
}

package com.doraemon.windsend.backup

import com.doraemon.windsend.data.DeviceNameResolver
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
    val original: List<DeviceProfile>,
    val devices: List<DeviceProfile>,
    val settings: PortableSettings?,
    val matches: Map<String, DeviceProfile>,
    val renamed: Map<String, String>,
    val updated: List<DeviceProfile>,
    val skipped: Int,
) {
    val added get() = devices.size - original.size
    val canApply get() = added > 0 || updated.isNotEmpty() || settings != null
}

private fun DeviceProfile.samePairing(other: DeviceProfile) =
    secretKeyHex.equals(other.secretKeyHex, ignoreCase = true) &&
        trustedCertificatePem.trim() == other.trustedCertificatePem.trim()

internal fun BackupContents.plan(local: List<DeviceProfile>, selection: RestoreSelection): RestorePlan {
    val positions = local.mapIndexed { index, device -> device.id to index }.toMap()
    val result = local.toMutableList()
    val takenNames = local.mapTo(mutableSetOf()) { it.name }
    val matches = mutableMapOf<String, DeviceProfile>()
    val renamed = mutableMapOf<String, String>()
    val updated = mutableListOf<DeviceProfile>()
    var skipped = 0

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
        if (source.id !in selection.ids) continue
        if (existing != null && selection.conflicts == ConflictPolicy.SKIP) {
            skipped++
            continue
        }
        if (existing != null) takenNames.remove(existing.name)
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
        // Never redirect clipboard contents to the new first card after a partial import.
        val source = prefs.pullTarget.resolve(devices)
        val id = source?.let { matches[it.id]?.id ?: it.id }
        val recipient = result.find { it.id == id }
        val target = when {
            source == null || recipient == null || !source.samePairing(recipient) -> PullSyncTarget.Disabled
            prefs.pullTarget == PullSyncTarget.FirstDevice && recipient == result.first() -> PullSyncTarget.FirstDevice
            else -> PullSyncTarget.Specific(recipient.id)
        }
        prefs.withTarget(target)
    }
    return RestorePlan(local, result, restored, matches, renamed, updated, skipped)
}

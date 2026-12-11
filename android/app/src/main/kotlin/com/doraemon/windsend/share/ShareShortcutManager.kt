package com.doraemon.windsend.share

import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Paint
import android.os.PersistableBundle
import androidx.core.app.Person
import androidx.core.content.ContextCompat
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.createBitmap
import androidx.core.graphics.drawable.DrawableCompat
import androidx.core.graphics.drawable.IconCompat
import com.doraemon.windsend.MainActivity
import com.doraemon.windsend.R
import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.diagnostics.DiagnosticStage
import com.doraemon.windsend.protocol.device.DeviceProfile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

interface ShareShortcutPublisher {
    fun syncDevicesAsync(devices: List<DeviceProfile>)

    fun reportDeviceUsedAsync(deviceId: String)

    companion object {
        val NoOp: ShareShortcutPublisher = object : ShareShortcutPublisher {
            override fun syncDevicesAsync(devices: List<DeviceProfile>) = Unit
            override fun reportDeviceUsedAsync(deviceId: String) = Unit
        }
    }
}

data class PublishedShortcutSnapshot(
    val id: String,
    val label: String,
    val rank: Int,
    val isRelayOnly: Boolean = false,
)

data class ShortcutSyncPlan(
    val desiredDevices: List<DeviceProfile>,
    val staleIdsToRemove: List<String>,
    val needsPublish: Boolean,
)

/**
 * Pure JVM planner computing Direct Share shortcut IDs, ordering, diffing, and stale cleanup
 * without touching Android framework APIs.
 */
object ShareShortcutPlanner {
    const val SHARE_TARGET_CATEGORY: String = "com.doraemon.windsend.category.DEVICE_SHARE_TARGET"
    private const val DEVICE_SHORTCUT_PREFIX: String = "device:"

    fun shortcutIdForDevice(deviceId: String): String = "$DEVICE_SHORTCUT_PREFIX$deviceId"

    fun deviceIdFromShortcutId(shortcutId: String?): String? {
        if (shortcutId.isNullOrBlank()) return null
        if (!shortcutId.startsWith(DEVICE_SHORTCUT_PREFIX)) return null
        return shortcutId.removePrefix(DEVICE_SHORTCUT_PREFIX).takeIf { it.isNotBlank() }
    }

    fun plan(
        devices: List<DeviceProfile>,
        publishedDynamic: List<PublishedShortcutSnapshot>,
        publishedCachedIds: Set<String>,
        maxShortcuts: Int,
    ): ShortcutSyncPlan {
        val cap = maxShortcuts.coerceAtLeast(0)
        val desiredDevices = devices.take(cap)
        val desiredIds = desiredDevices.mapTo(LinkedHashSet(desiredDevices.size)) {
            shortcutIdForDevice(it.id)
        }

        val knownDeviceShortcutIds = LinkedHashSet<String>()
        publishedDynamic.forEach { snap ->
            if (snap.id.startsWith(DEVICE_SHORTCUT_PREFIX)) {
                knownDeviceShortcutIds.add(snap.id)
            }
        }
        publishedCachedIds.forEach { id ->
            if (id.startsWith(DEVICE_SHORTCUT_PREFIX)) {
                knownDeviceShortcutIds.add(id)
            }
        }

        val staleIds = knownDeviceShortcutIds.filter { it !in desiredIds }
        val existingOrdered = publishedDynamic
            .filter { it.id.startsWith(DEVICE_SHORTCUT_PREFIX) }
            .sortedBy { it.rank }
        val desiredSnapshots = desiredDevices.mapIndexed { index, device ->
            PublishedShortcutSnapshot(
                id = shortcutIdForDevice(device.id),
                label = device.name,
                rank = index,
                isRelayOnly = device.isRelayOnly,
            )
        }
        val needsPublish = existingOrdered != desiredSnapshots

        return ShortcutSyncPlan(
            desiredDevices = desiredDevices,
            staleIdsToRemove = staleIds,
            needsPublish = needsPublish,
        )
    }
}

/**
 * Asynchronous Android Direct Share shortcut publisher keeping paired desktop targets available
 * in the top row of the system Sharesheet with zero cold-start main-thread IPC.
 *
 * Design notes:
 * - Diffs against currently published shortcuts so idle startup reconciliation skips redundant
 *   `ShortcutManager` writes.
 * - Explicitly removes deleted device IDs via `removeLongLivedShortcuts` so removed computers
 *   never linger as ghost targets in the Android Sharesheet.
 */
class AndroidShareShortcutPublisher(
    private val context: Context,
    private val scope: CoroutineScope,
    private val diagnostics: DiagnosticRecorder,
) : ShareShortcutPublisher {
    private val syncMutex = Mutex()

    override fun syncDevicesAsync(devices: List<DeviceProfile>) {
        val snapshot = devices.toList()
        scope.launch {
            syncMutex.withLock {
                syncLocked(snapshot)
            }
        }
    }

    override fun reportDeviceUsedAsync(deviceId: String) {
        if (deviceId.isBlank()) return
        scope.launch {
            runCatching {
                ShortcutManagerCompat.reportShortcutUsed(
                    context,
                    ShareShortcutPlanner.shortcutIdForDevice(deviceId),
                )
            }
        }
    }

    private fun syncLocked(devices: List<DeviceProfile>) {
        runCatching {
            val maxSupported = ShortcutManagerCompat.getMaxShortcutCountPerActivity(context)
                .coerceIn(1, MAX_PUBLISHED_SHARE_TARGETS)
            val dynamicShortcuts = ShortcutManagerCompat.getDynamicShortcuts(context)
            val cachedShortcuts = ShortcutManagerCompat.getShortcuts(
                context,
                ShortcutManagerCompat.FLAG_MATCH_CACHED,
            )

            val plan = ShareShortcutPlanner.plan(
                devices = devices,
                publishedDynamic = dynamicShortcuts.map { info ->
                    PublishedShortcutSnapshot(
                        id = info.id,
                        label = info.shortLabel.toString(),
                        rank = info.rank,
                        isRelayOnly = info.extras?.getBoolean(EXTRA_IS_RELAY_ONLY, false) == true,
                    )
                },
                publishedCachedIds = cachedShortcuts.mapTo(HashSet()) { it.id },
                maxShortcuts = maxSupported,
            )

            if (plan.staleIdsToRemove.isNotEmpty()) {
                ShortcutManagerCompat.removeDynamicShortcuts(context, plan.staleIdsToRemove)
                ShortcutManagerCompat.removeLongLivedShortcuts(context, plan.staleIdsToRemove)
            }

            if (plan.needsPublish) {
                val shortcuts = plan.desiredDevices.mapIndexed { index, device ->
                    buildDeviceShortcut(device = device, rank = index)
                }
                ShortcutManagerCompat.setDynamicShortcuts(context, shortcuts)
            }

            if (plan.needsPublish || plan.staleIdsToRemove.isNotEmpty()) {
                diagnostics.record(
                    level = DiagnosticLevel.DEBUG,
                    stage = DiagnosticStage.SHARE,
                    event = "share.shortcuts.synced",
                    fields = mapOf(
                        "publishedCount" to plan.desiredDevices.size.toString(),
                        "removedCount" to plan.staleIdsToRemove.size.toString(),
                    ),
                )
            }
        }.onFailure { err ->
            diagnostics.record(
                level = DiagnosticLevel.WARN,
                stage = DiagnosticStage.SHARE,
                event = "share.shortcuts.sync_failed",
                fields = mapOf("error" to (err.message ?: err::class.java.simpleName)),
            )
        }
    }

    private fun buildDeviceShortcut(device: DeviceProfile, rank: Int): ShortcutInfoCompat {
        val shortcutId = ShareShortcutPlanner.shortcutIdForDevice(device.id)
        val launchIntent = Intent(context, MainActivity::class.java).apply {
            action = Intent.ACTION_VIEW
            addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        val person = Person.Builder()
            .setName(device.name)
            .setKey(shortcutId)
            .build()

        val extras = PersistableBundle().apply {
            putBoolean(EXTRA_IS_RELAY_ONLY, device.isRelayOnly)
        }

        return ShortcutInfoCompat.Builder(context, shortcutId)
            .setShortLabel(device.name)
            .setLongLabel(device.name)
            .setRank(rank)
            .setLongLived(true)
            .setCategories(setOf(ShareShortcutPlanner.SHARE_TARGET_CATEGORY))
            .setPerson(person)
            .setIcon(renderDeviceShortcutIcon(isRelayOnly = device.isRelayOnly))
            .setExtras(extras)
            .setIntent(launchIntent)
            .build()
    }

    /**
     * Renders an adaptive bitmap icon with high-contrast Material tonal badge + device glyph so
     * Direct Share badges stay legible on both light and dark OEM Sharesheet themes.
     */
    private fun renderDeviceShortcutIcon(isRelayOnly: Boolean): IconCompat {
        val sizePx = ADAPTIVE_ICON_SIZE_PX
        val bitmap = createBitmap(sizePx, sizePx)
        val canvas = Canvas(bitmap)

        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (isRelayOnly) RELAY_BADGE_BG_COLOR else DIRECT_BADGE_BG_COLOR
        }
        canvas.drawRect(0f, 0f, sizePx.toFloat(), sizePx.toFloat(), bgPaint)

        val drawableRes = if (isRelayOnly) R.drawable.ic_cloud else R.drawable.ic_computer
        val rawDrawable = ContextCompat.getDrawable(context, drawableRes)?.mutate()
        if (rawDrawable != null) {
            val wrapped = DrawableCompat.wrap(rawDrawable)
            DrawableCompat.setTint(
                wrapped,
                if (isRelayOnly) RELAY_BADGE_FG_COLOR else DIRECT_BADGE_FG_COLOR,
            )
            val glyphSize = (sizePx * ICON_GLYPH_RATIO).toInt()
            val inset = (sizePx - glyphSize) / 2
            wrapped.setBounds(inset, inset, inset + glyphSize, inset + glyphSize)
            wrapped.draw(canvas)
        }
        return IconCompat.createWithAdaptiveBitmap(bitmap)
    }

    companion object {
        private const val EXTRA_IS_RELAY_ONLY: String = "is_relay_only"
        private const val MAX_PUBLISHED_SHARE_TARGETS: Int = 8
        private const val ADAPTIVE_ICON_SIZE_PX: Int = 108
        private const val ICON_GLYPH_RATIO: Float = 0.44f
        private const val DIRECT_BADGE_BG_COLOR: Int = 0xFFEADDFF.toInt()
        private const val DIRECT_BADGE_FG_COLOR: Int = 0xFF21005D.toInt()
        private const val RELAY_BADGE_BG_COLOR: Int = 0xFFC2E7FF.toInt()
        private const val RELAY_BADGE_FG_COLOR: Int = 0xFF001D35.toInt()
    }
}

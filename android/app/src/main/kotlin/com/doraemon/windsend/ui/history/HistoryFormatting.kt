package com.doraemon.windsend.ui.history

import android.content.res.Resources
import com.doraemon.windsend.R
import com.doraemon.windsend.history.HistoryDateBucket
import com.doraemon.windsend.history.HistoryFileItem
import com.doraemon.windsend.history.HistoryFilesPayload
import java.text.NumberFormat
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

internal fun fileIconRes(file: HistoryFileItem?): Int {
    return when {
        file == null -> R.drawable.ic_file_present
        file.isDirectory -> R.drawable.ic_folder
        file.isImage -> R.drawable.ic_image
        else -> R.drawable.ic_file_present
    }
}

internal fun formatBatchSummary(resources: Resources, payload: HistoryFilesPayload): String {
    if (payload.isEmpty) return resources.getString(R.string.history_type_batch)
    if (payload.imagesOnly) {
        return resources.getQuantityString(
            R.plurals.history_image_count,
            payload.totalFileCount,
            payload.totalFileCount,
        )
    }
    val parts = ArrayList<String>(2)
    if (payload.totalDirectoryCount > 0) {
        parts.add(
            resources.getQuantityString(
                R.plurals.history_folder_count,
                payload.totalDirectoryCount,
                payload.totalDirectoryCount,
            ),
        )
    }
    if (payload.totalFileCount > 0) {
        parts.add(
            resources.getQuantityString(
                R.plurals.history_file_count,
                payload.totalFileCount,
                payload.totalFileCount,
            ),
        )
    }
    return if (parts.isEmpty()) resources.getString(R.string.history_type_batch) else parts.joinToString(" + ")
}

internal fun formatHistoryDateBucket(resources: Resources, bucket: HistoryDateBucket): String {
    return when (bucket) {
        HistoryDateBucket.Today -> resources.getString(R.string.history_date_today)
        HistoryDateBucket.Yesterday -> resources.getString(R.string.history_date_yesterday)
        HistoryDateBucket.Last7Days -> resources.getString(R.string.history_date_last_7_days)
        is HistoryDateBucket.SpecificDate -> {
            val locale = resources.configuration.locales[0] ?: Locale.getDefault()
            val pattern = if (bucket.isCurrentYear) {
                if (locale.language == Locale.CHINESE.language) "M月d日" else "MMM d"
            } else {
                if (locale.language == Locale.CHINESE.language) "yyyy年M月d日" else "yyyy-MM-dd"
            }
            bucket.date.format(DateTimeFormatter.ofPattern(pattern, locale))
        }
    }
}

internal fun formatRetentionDays(resources: Resources, days: Int): String {
    return if (days <= 0) {
        resources.getString(R.string.settings_history_days_forever)
    } else {
        resources.getQuantityString(R.plurals.settings_history_days_value, days, days)
    }
}

internal fun formatRetentionCount(resources: Resources, count: Int): String {
    return if (count <= 0) {
        resources.getString(R.string.settings_history_count_unlimited)
    } else {
        val locale = resources.configuration.locales[0] ?: Locale.getDefault()
        val formatted = NumberFormat.getIntegerInstance(locale).format(count)
        resources.getQuantityString(R.plurals.settings_history_count_value, count, formatted)
    }
}

internal fun formatHistoryTime(
    epochMs: Long,
    zoneId: ZoneId = ZoneId.systemDefault(),
): String {
    return TIME_HM_FORMATTER.withZone(zoneId).format(Instant.ofEpochMilli(epochMs))
}

internal fun formatHistoryFullTimestamp(
    resources: Resources,
    epochMs: Long,
    zoneId: ZoneId = ZoneId.systemDefault(),
): String {
    val locale = resources.configuration.locales[0] ?: Locale.getDefault()
    return DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.MEDIUM)
        .withLocale(locale)
        .withZone(zoneId)
        .format(Instant.ofEpochMilli(epochMs))
}

private val TIME_HM_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")

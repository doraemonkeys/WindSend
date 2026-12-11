package com.doraemon.windsend.history

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit

sealed interface HistoryDateBucket {
    data object Today : HistoryDateBucket
    data object Yesterday : HistoryDateBucket
    data object Last7Days : HistoryDateBucket
    data class SpecificDate(
        val date: LocalDate,
        val isCurrentYear: Boolean,
    ) : HistoryDateBucket
}

data class HistoryDateSection(
    val bucket: HistoryDateBucket,
    val items: List<TransferHistoryEntry>,
)

/**
 * Calendar-day grouping for unpinned history entries, preserving reverse-chronological bucket
 * order across midnight and year boundaries.
 */
object HistoryDateGrouper {
    fun bucketForTimestamp(
        epochMs: Long,
        nowEpochMs: Long = System.currentTimeMillis(),
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): HistoryDateBucket {
        val today = Instant.ofEpochMilli(nowEpochMs).atZone(zoneId).toLocalDate()
        val itemDay = Instant.ofEpochMilli(epochMs).atZone(zoneId).toLocalDate()
        val diffDays = ChronoUnit.DAYS.between(itemDay, today)
        return when {
            diffDays <= 0L -> HistoryDateBucket.Today
            diffDays == 1L -> HistoryDateBucket.Yesterday
            diffDays <= 7L -> HistoryDateBucket.Last7Days
            else -> HistoryDateBucket.SpecificDate(
                date = itemDay,
                isCurrentYear = itemDay.year == today.year,
            )
        }
    }

    fun group(
        entries: List<TransferHistoryEntry>,
        nowEpochMs: Long = System.currentTimeMillis(),
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): List<HistoryDateSection> {
        if (entries.isEmpty()) return emptyList()
        val grouped = LinkedHashMap<HistoryDateBucket, MutableList<TransferHistoryEntry>>()
        for (entry in entries) {
            val bucket = bucketForTimestamp(entry.createdAtEpochMs, nowEpochMs, zoneId)
            grouped.getOrPut(bucket) { ArrayList() }.add(entry)
        }
        return grouped.entries.map { (bucket, items) ->
            HistoryDateSection(bucket = bucket, items = items)
        }
    }
}

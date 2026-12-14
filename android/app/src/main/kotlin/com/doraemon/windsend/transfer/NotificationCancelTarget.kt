package com.doraemon.windsend.transfer

/** A notification can outlive any of its transfers. Only IDs travel with the action. */
internal class NotificationCancelTarget private constructor(val transferIds: Set<TransferId>) {
    // PendingIntent identity must be stable across progress and display-order changes.
    val pathSegments: List<String> get() = transferIds.map { it.value }.sorted()

    companion object {
        fun snapshot(transfers: Collection<ActiveTransferState>): NotificationCancelTarget? {
            // Android may require a final promotion after the registry has already drained.
            if (transfers.isEmpty()) return null
            return NotificationCancelTarget(buildSet { transfers.mapTo(this) { it.transferId } })
        }

        fun fromPathSegments(segments: List<String>): NotificationCancelTarget? {
            if (segments.isEmpty() || segments.any { it.isBlank() }) return null
            return NotificationCancelTarget(buildSet { segments.mapTo(this, ::TransferId) })
        }
    }
}

package com.doraemon.windsend.transfer

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import com.doraemon.windsend.WindSendApplication
import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticStage

/** A delayed tap must not start a service or change the latest service start ID. */
class TransferCancelReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val data = intent.data ?: return
        if (data.scheme != CANCEL_SCHEME || data.authority != TRANSFERS_AUTHORITY) return
        val target = NotificationCancelTarget.fromPathSegments(data.pathSegments) ?: return
        val graph = (context.applicationContext as WindSendApplication).appGraph
        val matched = graph.transferRegistry.cancelTransfers(target.transferIds)
        graph.diagnostics.record(
            level = if (matched > 0) DiagnosticLevel.INFO else DiagnosticLevel.DEBUG,
            stage = DiagnosticStage.TRANSFER,
            event = if (matched > 0) {
                "transfer_notification.cancel_requested"
            } else {
                "transfer_notification.stale_cancel_ignored"
            },
            fields = mapOf(
                "transferIds" to target.transferIds.joinToString { it.value },
                "targetCount" to target.transferIds.size.toString(),
                "matchedCount" to matched.toString(),
            ),
        )
    }

    companion object {
        private const val CANCEL_SCHEME = "windsend-cancel"
        private const val TRANSFERS_AUTHORITY = "transfers"

        internal fun pendingIntent(context: Context, target: NotificationCancelTarget): PendingIntent {
            // Extras do not distinguish PendingIntents. One URI segment per ID keeps a
            // delayed broadcast bound to its original targets even after a notification update.
            val uri = Uri.Builder().scheme(CANCEL_SCHEME).authority(TRANSFERS_AUTHORITY)
            target.pathSegments.forEach { uri.appendPath(it) }
            val cancel = Intent(context, TransferCancelReceiver::class.java).setData(uri.build())
            return PendingIntent.getBroadcast(context, 0, cancel, PendingIntent.FLAG_IMMUTABLE)
        }
    }
}

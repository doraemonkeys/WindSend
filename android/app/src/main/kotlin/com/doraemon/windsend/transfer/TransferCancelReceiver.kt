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
        val sessionId = intent.data?.schemeSpecificPart ?: return
        val graph = (context.applicationContext as WindSendApplication).appGraph
        val accepted = graph.transferRegistry.cancelSession(sessionId)
        graph.diagnostics.record(
            level = if (accepted) DiagnosticLevel.INFO else DiagnosticLevel.DEBUG,
            stage = DiagnosticStage.TRANSFER,
            event = if (accepted) "transfer_service.cancel_all_requested" else "transfer_service.stale_cancel_ignored",
            sessionId = sessionId,
        )
    }

    companion object {
        private const val CANCEL_SCHEME = "windsend-cancel"

        internal fun pendingIntent(context: Context, sessionId: String): PendingIntent {
            val cancel = Intent(context, TransferCancelReceiver::class.java).apply {
                // Extras alone do not participate in PendingIntent identity.
                data = Uri.fromParts(CANCEL_SCHEME, sessionId, null)
            }
            return PendingIntent.getBroadcast(context, 0, cancel, PendingIntent.FLAG_IMMUTABLE)
        }
    }
}

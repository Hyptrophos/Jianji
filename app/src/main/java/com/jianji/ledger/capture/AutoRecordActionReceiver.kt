package com.jianji.ledger.capture

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class AutoRecordActionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != ACTION_CANCEL_OR_UNDO) return
        val txId = intent.getLongExtra(EXTRA_TX_ID, -1L)
        val notificationId = intent.getIntExtra(EXTRA_NOTIFICATION_ID, -1)
        val pendingResult = goAsync()
        AutoCaptureCoordinator.cancelOrUndoTransactionAsync(
            context = context,
            txId = txId,
            fallbackNotificationId = notificationId
        ) {
            pendingResult.finish()
        }
    }

    companion object {
        const val ACTION_CANCEL_OR_UNDO = "com.jianji.ledger.ACTION_CANCEL_OR_UNDO"
        const val EXTRA_TX_ID = "extra_tx_id"
        const val EXTRA_NOTIFICATION_ID = "extra_notification_id"
    }
}

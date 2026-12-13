package com.jianji.ledger.capture

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony
import com.jianji.ledger.capture.parser.BankSmsParser
import com.jianji.ledger.data.AppPreferences

class BankSmsReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
        val prefs = AppPreferences(context)
        if (!prefs.autoSmsCapture) return

        val messages = Telephony.Sms.Intents.getMessagesFromIntent(intent) ?: return
        if (messages.isEmpty()) return

        // Concatenate multipart SMS PDUs per sender before parsing.
        val groupedBodies = linkedMapOf<String, StringBuilder>()
        var latestTs = System.currentTimeMillis()
        for (msg in messages) {
            val sender = msg.displayOriginatingAddress ?: msg.originatingAddress.orEmpty()
            val body = msg.displayMessageBody ?: msg.messageBody.orEmpty()
            groupedBodies.getOrPut(sender) { StringBuilder() }.append(body)
            if (msg.timestampMillis > 0L) {
                latestTs = msg.timestampMillis
            }
        }

        val parsedEvents = groupedBodies.mapNotNull { (sender, bodyBuilder) ->
            BankSmsParser.parse(sender, bodyBuilder.toString(), latestTs)
        }
        if (parsedEvents.isEmpty()) return

        val pendingResult = goAsync()
        AutoCaptureCoordinator.submitCapturedBatchAsync(context, parsedEvents) {
            pendingResult.finish()
        }
    }
}

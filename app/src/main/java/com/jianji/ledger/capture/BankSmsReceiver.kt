package com.jianji.ledger.capture

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony
import com.jianji.ledger.capture.ai.HybridBillAnalyzer
import com.jianji.ledger.capture.ai.LocalLlmEngine
import com.jianji.ledger.capture.parser.BankSmsParser
import com.jianji.ledger.capture.parser.NotificationBillParser
import com.jianji.ledger.data.AppPreferences
import com.jianji.ledger.model.CaptureSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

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

        if (!LocalLlmEngine.isReady(context)) {
            val parsedEvents = groupedBodies.mapNotNull { (sender, bodyBuilder) ->
                BankSmsParser.parse(sender, bodyBuilder.toString(), latestTs)
            }
            if (parsedEvents.isEmpty()) return

            val pendingResult = goAsync()
            AutoCaptureCoordinator.submitCapturedBatchAsync(context, parsedEvents) {
                pendingResult.finish()
            }
            return
        }

        val appCtx = context.applicationContext
        val pendingResult = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                val events = groupedBodies.mapNotNull { (sender, bodyBuilder) ->
                    val raw = bodyBuilder.toString()
                    val ruleEvent = BankSmsParser.parse(sender, raw, latestTs)
                    val allowAiFallback = ruleEvent == null &&
                        !NotificationBillParser.isAiFallbackNoise(raw) &&
                        !raw.contains("验证码") &&
                        !raw.contains("动态码") &&
                        smsBankCueRegex.containsMatchIn(raw)
                    if (ruleEvent == null && !allowAiFallback) {
                        null
                    } else {
                        HybridBillAnalyzer.refineOrFallbackBlocking(
                            context = appCtx,
                            channelLabel = "银行短信($sender)",
                            source = CaptureSource.BANK_SMS,
                            rawText = raw,
                            ruleEvent = ruleEvent,
                            timestampMs = latestTs,
                            allowFallbackWhenRuleNull = allowAiFallback
                        ).event
                    }
                }
                if (events.isNotEmpty()) {
                    AutoCaptureCoordinator.submitCapturedBatchAsync(appCtx, events) {
                        pendingResult.finish()
                    }
                } else {
                    pendingResult.finish()
                }
            } catch (_: Throwable) {
                pendingResult.finish()
            }
        }
    }

    companion object {
        private val smsBankCueRegex = Regex("银行|尾号|储蓄卡|信用卡|借记卡|消费|支出|扣款|入账|转账|退款")
    }
}

package com.jianji.ledger.capture

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.jianji.ledger.capture.ai.HybridBillAnalyzer
import com.jianji.ledger.capture.ai.LocalLlmEngine
import com.jianji.ledger.capture.parser.NotificationBillParser
import com.jianji.ledger.data.AppPreferences
import com.jianji.ledger.data.CsvCodec
import com.jianji.ledger.model.CaptureSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

class PaymentNotificationService : NotificationListenerService() {

    private var serviceJob = SupervisorJob()
    private var serviceScope = CoroutineScope(serviceJob + Dispatchers.IO)

    private fun ensureServiceScopeActive() {
        val job = serviceScope.coroutineContext[Job]
        if (job == null || !job.isActive) {
            serviceJob = SupervisorJob()
            serviceScope = CoroutineScope(serviceJob + Dispatchers.IO)
        }
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        ensureServiceScopeActive()
    }

    override fun onListenerDisconnected() {
        serviceScope.cancel()
        LocalLlmEngine.releaseNow()
        super.onListenerDisconnected()
    }

    override fun onDestroy() {
        serviceScope.cancel()
        LocalLlmEngine.releaseNow()
        super.onDestroy()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        val pkg = sbn.packageName ?: return
        if (pkg == packageName) return

        // Strict package whitelist checked BEFORE reading any notification extras.
        if (!NotificationBillParser.isAllowedPackage(pkg)) return

        val prefs = AppPreferences(this)
        if (!prefs.autoNotificationListener) return

        val extras = sbn.notification?.extras ?: return
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
        val bigText = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()
        val postTime = sbn.postTime.takeIf { it > 0L } ?: System.currentTimeMillis()
        val fullText = listOfNotNull(title.trim(), bigText?.trim()?.ifEmpty { null } ?: text.trim())
            .filter { it.isNotEmpty() }
            .joinToString("\n")

        val ruleParsed = NotificationBillParser.parse(
            packageName = pkg,
            title = title,
            text = text,
            bigText = bigText,
            timestampMs = postTime
        )

        if (ruleParsed == null && NotificationBillParser.isAiFallbackNoise(fullText)) {
            val isSystemPaySender = pkg != PaymentAccessibilityService.PKG_WECHAT ||
                title.contains("微信支付") || title.contains("服务通知") || title.contains("微信收款助手")
            if (isSystemPaySender) {
                CaptureDiagnostics.record("通知监听", "已拦截非交易通知: ${fullText.replace('\n', ' ').take(48)}")
            }
            return
        }

        if (ruleParsed == null && !LocalLlmEngine.isReady(this)) {
            if ((pkg == PaymentAccessibilityService.PKG_WECHAT || pkg == PaymentAccessibilityService.PKG_ALIPAY) &&
                (title.contains("微信支付") || title.contains("服务通知") || title.contains("支付宝") ||
                    text.contains("付款") || text.contains("支付") || text.contains("消费"))
            ) {
                val preview = fullText.replace('\n', ' ').take(48)
                CaptureDiagnostics.record("通知监听", "未解析 [$pkg|$title]: $preview")
            }
            return
        }

        if (!LocalLlmEngine.isReady(this)) {
            val event = ruleParsed ?: return
            if (pkg == PaymentAccessibilityService.PKG_WECHAT || pkg == PaymentAccessibilityService.PKG_ALIPAY) {
                CaptureDiagnostics.record(
                    "通知监听",
                    "通知识别成功 ¥${CsvCodec.formatCentsPlain(event.amountCents)} (${event.merchant})"
                )
            }
            AutoCaptureCoordinator.submitCapturedEvent(this, event)
            return
        }

        val fallbackSource = when (pkg) {
            PaymentAccessibilityService.PKG_WECHAT -> CaptureSource.WECHAT_NOTIFICATION
            PaymentAccessibilityService.PKG_ALIPAY -> CaptureSource.ALIPAY_NOTIFICATION
            else -> CaptureSource.BANK_NOTIFICATION
        }
        val allowAiFallback = when (pkg) {
            PaymentAccessibilityService.PKG_WECHAT ->
                title.contains("微信支付") || title.contains("服务通知") || title.contains("微信收款助手")
            PaymentAccessibilityService.PKG_ALIPAY ->
                fullText.contains("付款") || fullText.contains("支付") || fullText.contains("消费") ||
                    fullText.contains("收款") || fullText.contains("支出") || fullText.contains("扣款") ||
                    fullText.contains("转账") || fullText.contains("入账")
            else -> true
        }
        if (ruleParsed == null && !allowAiFallback) return

        val appCtx = applicationContext
        ensureServiceScopeActive()
        serviceScope.launch {
            val hybrid = HybridBillAnalyzer.refineOrFallbackBlocking(
                context = appCtx,
                channelLabel = "系统通知($pkg)",
                source = ruleParsed?.source ?: fallbackSource,
                rawText = fullText,
                ruleEvent = ruleParsed,
                timestampMs = postTime,
                allowFallbackWhenRuleNull = allowAiFallback
            )
            // Re-check cancellation after blocking native inference before recording any bill.
            currentCoroutineContext().ensureActive()
            val finalEvent = hybrid.event
            if (finalEvent != null) {
                CaptureDiagnostics.record(
                    if (hybrid.usedAi) "通知+AI" else "通知监听",
                    "识别成功 ¥${CsvCodec.formatCentsPlain(finalEvent.amountCents)} (${finalEvent.merchant}·${finalEvent.categoryName}) [${hybrid.elapsedMs}ms]"
                )
                AutoCaptureCoordinator.submitCapturedEvent(appCtx, finalEvent)
            } else if (pkg == PaymentAccessibilityService.PKG_WECHAT || pkg == PaymentAccessibilityService.PKG_ALIPAY) {
                val preview = fullText.replace('\n', ' ').take(48)
                CaptureDiagnostics.record("通知+AI", "已拦截/未解析 (${hybrid.aiNote}): $preview")
            }
        }
    }
}

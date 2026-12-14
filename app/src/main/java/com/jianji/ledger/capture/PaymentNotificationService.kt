package com.jianji.ledger.capture

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.jianji.ledger.capture.parser.NotificationBillParser
import com.jianji.ledger.data.AppPreferences
import com.jianji.ledger.data.CsvCodec

class PaymentNotificationService : NotificationListenerService() {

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

        val parsed = NotificationBillParser.parse(
            packageName = pkg,
            title = title,
            text = text,
            bigText = bigText,
            timestampMs = postTime
        )
        if (parsed == null) {
            if ((pkg == PaymentAccessibilityService.PKG_WECHAT || pkg == PaymentAccessibilityService.PKG_ALIPAY) &&
                (title.contains("微信支付") || title.contains("服务通知") || title.contains("支付宝"))
            ) {
                CaptureDiagnostics.record("通知监听", "通知未解析 (title=$title, len=${text.length})")
            }
            return
        }

        if (pkg == PaymentAccessibilityService.PKG_WECHAT || pkg == PaymentAccessibilityService.PKG_ALIPAY) {
            CaptureDiagnostics.record(
                "通知监听",
                "通知识别成功 ¥${CsvCodec.formatCentsPlain(parsed.amountCents)} (${parsed.merchant})"
            )
        }

        AutoCaptureCoordinator.submitCapturedEvent(this, parsed)
    }
}

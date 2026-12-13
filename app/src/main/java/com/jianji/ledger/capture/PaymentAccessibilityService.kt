package com.jianji.ledger.capture

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.jianji.ledger.capture.parser.AlipayAccessibilityParser
import com.jianji.ledger.capture.parser.WeChatAccessibilityParser
import com.jianji.ledger.data.AppPreferences

class PaymentAccessibilityService : AccessibilityService() {

    private var lastScanTimeMs = 0L
    private var lastSignature = ""
    private var lastSignatureTimeMs = 0L

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val pkg = event.packageName?.toString() ?: return
        if (pkg != PKG_WECHAT && pkg != PKG_ALIPAY) return

        val prefs = AppPreferences(this)
        if (pkg == PKG_WECHAT && !prefs.autoWeChatAccessibility) return
        if (pkg == PKG_ALIPAY && !prefs.autoAlipayAccessibility) return

        val now = System.currentTimeMillis()
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED &&
            now - lastScanTimeMs < 350L
        ) {
            return
        }
        lastScanTimeMs = now

        val root = rootInActiveWindow ?: return
        val texts = ArrayList<String>(40)
        try {
            collectTexts(root, texts, 0)
        } finally {
            @Suppress("DEPRECATION")
            root.recycle()
        }
        if (texts.isEmpty()) return

        val windowClass = event.className?.toString().orEmpty()
        val parsed = when (pkg) {
            PKG_WECHAT -> WeChatAccessibilityParser.parse(windowClass, texts, now)
            PKG_ALIPAY -> AlipayAccessibilityParser.parse(windowClass, texts, now)
            else -> null
        } ?: return

        val sig = "${parsed.source.code}|${parsed.type.code}|${parsed.amountCents}|${parsed.merchant}"
        if (sig == lastSignature && now - lastSignatureTimeMs < 5_000L) {
            return
        }
        lastSignature = sig
        lastSignatureTimeMs = now

        AutoCaptureCoordinator.submitCapturedEvent(this, parsed)
    }

    override fun onInterrupt() = Unit

    private fun collectTexts(
        node: AccessibilityNodeInfo?,
        out: MutableList<String>,
        depth: Int
    ) {
        if (node == null || depth > 14 || out.size >= 80) return
        val text = node.text?.toString()?.trim()
        if (!text.isNullOrEmpty()) {
            out.add(text)
        } else {
            val desc = node.contentDescription?.toString()?.trim()
            if (!desc.isNullOrEmpty()) {
                out.add(desc)
            }
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            try {
                collectTexts(child, out, depth + 1)
            } finally {
                @Suppress("DEPRECATION")
                child.recycle()
            }
        }
    }

    companion object {
        const val PKG_WECHAT = "com.tencent.mm"
        const val PKG_ALIPAY = "com.eg.android.AlipayGphone"
    }
}

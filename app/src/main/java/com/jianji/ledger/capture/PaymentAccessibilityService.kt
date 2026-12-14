package com.jianji.ledger.capture

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.jianji.ledger.capture.parser.AlipayAccessibilityParser
import com.jianji.ledger.capture.parser.WeChatAccessibilityParser
import com.jianji.ledger.data.AppPreferences
import com.jianji.ledger.data.CsvCodec

class PaymentAccessibilityService : AccessibilityService() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val lastWindowClassByPkg = HashMap<String, String>()

    private var lastScanTimeMs = 0L
    private var lastSignature = ""
    private var lastSignatureTimeMs = 0L
    private var lastDiagLine = ""
    private var lastDiagTimeMs = 0L

    private var trailingScanPkg: String? = null
    private val trailingScanRunnable = Runnable {
        val pkg = trailingScanPkg ?: return@Runnable
        trailingScanPkg = null
        scanPackage(pkg)
    }

    private var followupScanPkg: String? = null
    private val followupScanRunnable = Runnable {
        val pkg = followupScanPkg ?: return@Runnable
        followupScanPkg = null
        scanPackage(pkg)
    }

    override fun onCreate() {
        super.onCreate()
        onCreateCount++
        CaptureDiagnostics.record("无障碍", "Service onCreate (#$onCreateCount)")
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        isServiceConnected = true
        CaptureDiagnostics.record("无障碍", "服务已连接")
    }

    override fun onUnbind(intent: Intent?): Boolean {
        isServiceConnected = false
        clearPendingCallbacks()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        isServiceConnected = false
        clearPendingCallbacks()
        super.onDestroy()
    }

    override fun onInterrupt() {
        clearPendingCallbacks()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val pkg = event.packageName?.toString() ?: return
        if (pkg != PKG_WECHAT && pkg != PKG_ALIPAY) return

        if (pkg == PKG_WECHAT) {
            weChatEventCount++
        } else {
            alipayEventCount++
        }

        val prefs = AppPreferences(this)
        if (pkg == PKG_WECHAT && !prefs.autoWeChatAccessibility) return
        if (pkg == PKG_ALIPAY && !prefs.autoAlipayAccessibility) return

        val rawClass = event.className?.toString().orEmpty()
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            if (rawClass.isNotEmpty() &&
                !rawClass.startsWith("android.widget.") &&
                !rawClass.startsWith("android.view.")
            ) {
                lastWindowClassByPkg[pkg] = rawClass
            }
            mainHandler.removeCallbacks(trailingScanRunnable)
            trailingScanPkg = null
            scanPackage(pkg)

            // Re-scan shortly after window state transitions so asynchronously inflated pages are captured.
            mainHandler.removeCallbacks(followupScanRunnable)
            followupScanPkg = pkg
            mainHandler.postDelayed(followupScanRunnable, POST_STATE_FOLLOWUP_MS)
            return
        }

        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
            val now = System.currentTimeMillis()
            val elapsed = now - lastScanTimeMs
            if (elapsed < SCAN_THROTTLE_MS) {
                val delay = (SCAN_THROTTLE_MS - elapsed).coerceAtLeast(30L)
                trailingScanPkg = pkg
                mainHandler.removeCallbacks(trailingScanRunnable)
                mainHandler.postDelayed(trailingScanRunnable, delay)
                return
            }
            mainHandler.removeCallbacks(trailingScanRunnable)
            trailingScanPkg = null
            scanPackage(pkg)
        }
    }

    private fun scanPackage(pkg: String) {
        val now = System.currentTimeMillis()
        lastScanTimeMs = now

        val windowClass = lastWindowClassByPkg[pkg].orEmpty()
        val shortWin = windowClass.substringAfterLast('.').ifBlank { "unknown" }

        // Never inspect or log inside WeChat chat rooms.
        if (pkg == PKG_WECHAT && windowClass.contains("ChattingUI", ignoreCase = true)) {
            return
        }

        val roots = ArrayList<AccessibilityNodeInfo>(3)
        val activeRoot = runCatching { rootInActiveWindow }.getOrNull()
        if (activeRoot != null) {
            if (activeRoot.packageName?.toString() == pkg) {
                roots.add(activeRoot)
            } else {
                safeRecycle(activeRoot)
            }
        }
        val windowList = runCatching { windows }.getOrNull().orEmpty()
        for (win in windowList) {
            if (win.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
            val wRoot = runCatching { win.root }.getOrNull() ?: continue
            val wPkg = wRoot.packageName?.toString()
            if (wPkg == pkg && roots.none { it == wRoot }) {
                roots.add(wRoot)
            } else {
                safeRecycle(wRoot)
            }
        }

        if (roots.isEmpty()) return

        val texts = ArrayList<String>(64)
        try {
            for (r in roots) {
                if (texts.size >= MAX_TEXTS) break
                collectTexts(r, texts, 0)
            }
        } catch (_: Exception) {
        } finally {
            for (r in roots) {
                safeRecycle(r)
            }
        }

        if (texts.isEmpty()) {
            if (pkg == PKG_WECHAT) {
                recordDiagThrottled("微信无障碍", "界面节点为空 [win=$shortWin]", now)
            }
            return
        }

        val parsed = when (pkg) {
            PKG_WECHAT -> {
                val outcome = WeChatAccessibilityParser.parseWithReason(windowClass, texts, now)
                if (outcome.event == null) {
                    val isChatContent = texts.any { it.contains("按住 说话") || it.contains("切换到键盘") }
                    val hasPayCue = !isChatContent && texts.any { line ->
                        line.contains("支付") || line.contains("付款") || line.contains("转账") ||
                            line.contains("收款") || line.contains("扣费") || line.contains("¥") || line.contains("￥")
                    }
                    if (hasPayCue) {
                        val preview = texts.take(6).joinToString("|").take(60)
                        recordDiagThrottled(
                            "微信无障碍",
                            "未命中(${outcome.reason}) [win=$shortWin, nodes=${texts.size}, preview=$preview]",
                            now
                        )
                    }
                }
                outcome.event
            }
            PKG_ALIPAY -> AlipayAccessibilityParser.parse(windowClass, texts, now)
            else -> null
        } ?: return

        val sig = "${parsed.source.code}|${parsed.type.code}|${parsed.amountCents}|${parsed.merchant}"
        if (sig == lastSignature && now - lastSignatureTimeMs < 5_000L) {
            return
        }
        lastSignature = sig
        lastSignatureTimeMs = now

        val channel = if (pkg == PKG_WECHAT) "微信无障碍" else "支付宝无障碍"
        CaptureDiagnostics.record(
            channel,
            "识别成功 ${parsed.type.displayName} ¥${CsvCodec.formatCentsPlain(parsed.amountCents)} (${parsed.merchant}) [win=$shortWin]"
        )

        AutoCaptureCoordinator.submitCapturedEvent(this, parsed)
    }

    private fun recordDiagThrottled(channel: String, message: String, now: Long) {
        if (message == lastDiagLine && now - lastDiagTimeMs < 3_000L) return
        lastDiagLine = message
        lastDiagTimeMs = now
        CaptureDiagnostics.record(channel, message)
    }

    private fun clearPendingCallbacks() {
        mainHandler.removeCallbacks(trailingScanRunnable)
        mainHandler.removeCallbacks(followupScanRunnable)
        trailingScanPkg = null
        followupScanPkg = null
    }

    private fun collectTexts(
        node: AccessibilityNodeInfo?,
        out: MutableList<String>,
        depth: Int
    ) {
        if (node == null || depth > MAX_DEPTH || out.size >= MAX_TEXTS) return
        val text = node.text?.toString()?.trim()
        if (!text.isNullOrEmpty()) {
            out.add(text)
        }
        if (out.size < MAX_TEXTS) {
            val desc = node.contentDescription?.toString()?.trim()
            if (!desc.isNullOrEmpty() && desc != text) {
                out.add(desc)
            }
        }
        for (i in 0 until node.childCount) {
            if (out.size >= MAX_TEXTS) break
            val child = runCatching { node.getChild(i) }.getOrNull() ?: continue
            try {
                collectTexts(child, out, depth + 1)
            } finally {
                safeRecycle(child)
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun safeRecycle(node: AccessibilityNodeInfo?) {
        try {
            node?.recycle()
        } catch (_: Exception) {
        }
    }

    companion object {
        const val PKG_WECHAT = "com.tencent.mm"
        const val PKG_ALIPAY = "com.eg.android.AlipayGphone"

        private const val SCAN_THROTTLE_MS = 300L
        private const val POST_STATE_FOLLOWUP_MS = 320L
        private const val MAX_DEPTH = 28
        private const val MAX_TEXTS = 180

        @Volatile
        var isServiceConnected: Boolean = false

        @Volatile
        var onCreateCount: Int = 0

        @Volatile
        var weChatEventCount: Int = 0

        @Volatile
        var alipayEventCount: Int = 0

        fun isEnabledInAccessibilityManager(context: Context): Boolean {
            val am = context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
                ?: return false
            val enabledServices = am.getEnabledAccessibilityServiceList(
                AccessibilityServiceInfo.FEEDBACK_ALL_MASK
            )
            val expectedComponent = ComponentName(context, PaymentAccessibilityService::class.java)
            return enabledServices.any { info ->
                info.resolveInfo?.serviceInfo?.let { serviceInfo ->
                    ComponentName(serviceInfo.packageName, serviceInfo.name) == expectedComponent
                } == true
            }
        }
    }
}

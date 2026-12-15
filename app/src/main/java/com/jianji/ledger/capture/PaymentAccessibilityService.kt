package com.jianji.ledger.capture

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.annotation.RequiresApi
import com.jianji.ledger.capture.ai.HybridBillAnalyzer
import com.jianji.ledger.capture.ai.LocalLlmEngine
import com.jianji.ledger.capture.parser.AlipayAccessibilityParser
import com.jianji.ledger.capture.parser.WeChatAccessibilityParser
import com.jianji.ledger.capture.parser.WeChatOcrPolicy
import com.jianji.ledger.data.AppPreferences
import com.jianji.ledger.data.CsvCodec
import com.jianji.ledger.model.CaptureSource
import com.jianji.ledger.model.ParsedBillEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class PaymentAccessibilityService : AccessibilityService() {

    private var aiScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val mainHandler = Handler(Looper.getMainLooper())
    private val lastWindowClassByPkg = HashMap<String, String>()
    private var lastForegroundPkg: String = ""

    private var lastScanTimeMs = 0L
    private var lastSignature = ""
    private var lastSignatureTimeMs = 0L
    private var lastCaptureSuccessMs = 0L
    private var lastOcrAttemptMs = 0L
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

    private var ocrSettleWindow: String? = null
    private val ocrSettleRunnable = Runnable {
        val expectedWindow = ocrSettleWindow ?: return@Runnable
        ocrSettleWindow = null
        if (lastWindowClassByPkg[PKG_WECHAT] == expectedWindow) {
            scanPackage(PKG_WECHAT)
        }
    }

    private fun ensureAiScopeActive() {
        val job = aiScope.coroutineContext[kotlinx.coroutines.Job]
        if (job == null || !job.isActive) {
            aiScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        }
    }

    override fun onCreate() {
        super.onCreate()
        ensureAiScopeActive()
        onCreateCount++
        CaptureDiagnostics.record("无障碍", "Service onCreate (#$onCreateCount)")
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        ensureAiScopeActive()
        isServiceConnected = true
        CaptureDiagnostics.record("无障碍", "服务已连接")
    }

    override fun onUnbind(intent: Intent?): Boolean {
        isServiceConnected = false
        clearPendingCallbacks()
        aiScope.cancel()
        WeChatOcrEngine.releaseNow()
        LocalLlmEngine.releaseNow()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        isServiceConnected = false
        clearPendingCallbacks()
        aiScope.cancel()
        WeChatOcrEngine.releaseNow()
        LocalLlmEngine.releaseNow()
        super.onDestroy()
    }

    override fun onInterrupt() {
        clearPendingCallbacks()
        aiScope.cancel()
        WeChatOcrEngine.releaseNow()
        LocalLlmEngine.releaseNow()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val pkg = event.packageName?.toString() ?: return
        val rawClass = event.className?.toString().orEmpty()
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            pkg != "com.android.systemui" &&
            !rawClass.startsWith("android.widget.") &&
            !rawClass.startsWith("android.view.")
        ) {
            lastForegroundPkg = pkg
        }
        if (pkg != PKG_WECHAT && pkg != PKG_ALIPAY) return

        if (pkg == PKG_WECHAT) {
            weChatEventCount++
        } else {
            alipayEventCount++
        }

        val prefs = AppPreferences(this)
        if (pkg == PKG_WECHAT && !prefs.autoWeChatAccessibility) return
        if (pkg == PKG_ALIPAY && !prefs.autoAlipayAccessibility) return

        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            if (rawClass.isNotEmpty() &&
                !rawClass.startsWith("android.widget.") &&
                !rawClass.startsWith("android.view.")
            ) {
                lastWindowClassByPkg[pkg] = rawClass
            }
            mainHandler.removeCallbacks(trailingScanRunnable)
            trailingScanPkg = null
            mainHandler.removeCallbacks(ocrSettleRunnable)
            ocrSettleWindow = null

            scanPackage(pkg)

            // Re-scan shortly after window state transitions so asynchronously inflated pages are captured.
            mainHandler.removeCallbacks(followupScanRunnable)
            followupScanPkg = pkg
            mainHandler.postDelayed(followupScanRunnable, POST_STATE_FOLLOWUP_MS)

            if (pkg == PKG_WECHAT) {
                val activeWin = lastWindowClassByPkg[PKG_WECHAT].orEmpty()
                if (WeChatOcrPolicy.isOcrCandidateWindow(activeWin)) {
                    ocrSettleWindow = activeWin
                    mainHandler.postDelayed(ocrSettleRunnable, OCR_SETTLE_DELAY_MS)
                }
            }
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

        // Never inspect, screenshot, or log inside WeChat chat rooms.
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
                val triggered = maybeTriggerWeChatOcr(windowClass, shortWin, now)
                if (!triggered && (Build.VERSION.SDK_INT < Build.VERSION_CODES.R ||
                        !WeChatOcrPolicy.isOcrCandidateWindow(windowClass))
                ) {
                    recordDiagThrottled("微信无障碍", "界面节点为空 [win=$shortWin]", now)
                }
            }
            return
        }

        val parsed = when (pkg) {
            PKG_WECHAT -> {
                val outcome = WeChatAccessibilityParser.parseWithReason(windowClass, texts, now)
                if (outcome.event == null) {
                    logRejectedTexts("微信无障碍", outcome.reason, shortWin, texts, now)
                    // Some WeChat builds expose partial labels but omit amount or terminal status.
                    // Trigger OCR fallback only for incomplete payment-result text; chat/history blockers stay excluded.
                    if (outcome.reason == "no_success_marker" || outcome.reason == "no_amount") {
                        maybeTriggerWeChatOcr(windowClass, shortWin, now)
                    }
                }
                outcome.event
            }
            PKG_ALIPAY -> AlipayAccessibilityParser.parse(windowClass, texts, now)
            else -> null
        } ?: return

        val channel = if (pkg == PKG_WECHAT) "微信无障碍" else "支付宝无障碍"
        if (!LocalLlmEngine.isReady(this)) {
            submitParsedBill(pkg, shortWin, channel, parsed, now)
            return
        }
        val appCtx = applicationContext
        val rawJoined = texts.joinToString("\n")
        ensureAiScopeActive()
        aiScope.launch {
            val hybrid = HybridBillAnalyzer.refineOrFallbackBlocking(
                context = appCtx,
                channelLabel = channel,
                source = parsed.source,
                rawText = rawJoined,
                ruleEvent = parsed,
                timestampMs = now,
                allowFallbackWhenRuleNull = false
            )
            currentCoroutineContext().ensureActive()
            val finalEvent = hybrid.event ?: return@launch
            withContext(Dispatchers.Main) {
                val tag = if (hybrid.usedAi) "$channel+AI" else channel
                submitParsedBill(pkg, shortWin, tag, finalEvent, System.currentTimeMillis())
            }
        }
    }

    private fun maybeTriggerWeChatOcr(windowClass: String, shortWin: String, now: Long): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R ||
            !WeChatOcrPolicy.isOcrCandidateWindow(windowClass)
        ) {
            return false
        }
        val withinSuccessCooldown = now - lastCaptureSuccessMs < 5_000L
        val withinOcrCooldown = now - lastOcrAttemptMs < OCR_MIN_INTERVAL_MS
        if (!withinSuccessCooldown && !withinOcrCooldown && !WeChatOcrEngine.isBusy()) {
            triggerWeChatOcr(windowClass, shortWin)
            return true
        }
        return false
    }

    private fun isStillExpectedWeChatWindow(expectedWindowClass: String): Boolean {
        if (lastWindowClassByPkg[PKG_WECHAT] != expectedWindowClass) return false
        if (lastForegroundPkg.isNotEmpty() && lastForegroundPkg != PKG_WECHAT) return false
        val root = runCatching { rootInActiveWindow }.getOrNull()
        if (root != null) {
            val activePkg = try {
                root.packageName?.toString()
            } finally {
                safeRecycle(root)
            }
            if (!activePkg.isNullOrEmpty() && activePkg != PKG_WECHAT) {
                return false
            }
        }
        return true
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun triggerWeChatOcr(expectedWindowClass: String, shortWin: String) {
        lastOcrAttemptMs = System.currentTimeMillis()
        try {
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                mainExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(screenshot: ScreenshotResult) {
                        // Discard stale screenshot before OCR if user has already left the expected WeChat window.
                        if (!isStillExpectedWeChatWindow(expectedWindowClass)) {
                            runCatching { screenshot.hardwareBuffer.close() }
                            recordDiagThrottled(
                                "微信OCR",
                                "界面已切换，丢弃过期截屏 [win=$shortWin]",
                                System.currentTimeMillis()
                            )
                            return
                        }
                        WeChatOcrEngine.recognizeHardwareBuffer(
                            hardwareBuffer = screenshot.hardwareBuffer,
                            colorSpace = screenshot.colorSpace
                        ) { ocrLines, heroAmountCents, error ->
                            val now = System.currentTimeMillis()
                            if (error != null) {
                                recordDiagThrottled("微信OCR", "识别异常: $error [win=$shortWin]", now)
                                return@recognizeHardwareBuffer
                            }
                            if (ocrLines.isEmpty()) {
                                recordDiagThrottled("微信OCR", "截屏无文字 [win=$shortWin]", now)
                                return@recognizeHardwareBuffer
                            }
                            val outcome = WeChatAccessibilityParser.parseWithReason(
                                windowClassName = expectedWindowClass,
                                texts = ocrLines,
                                timestampMs = now,
                                preferredAmountCents = heroAmountCents
                            )
                            val ruleEvent = outcome.event
                            val canUseAiFallback = outcome.reason == "no_success_marker" ||
                                outcome.reason == "no_amount"
                            if (!LocalLlmEngine.isReady(this@PaymentAccessibilityService) ||
                                (ruleEvent == null && !canUseAiFallback)
                            ) {
                                if (ruleEvent != null) {
                                    submitParsedBill(PKG_WECHAT, shortWin, "微信OCR", ruleEvent, now)
                                } else {
                                    logRejectedTexts("微信OCR", outcome.reason, shortWin, ocrLines, now)
                                }
                                return@recognizeHardwareBuffer
                            }

                            val appCtx = applicationContext
                            val joinedOcr = ocrLines.joinToString("\n")
                            ensureAiScopeActive()
                            aiScope.launch {
                                val hybrid = HybridBillAnalyzer.refineOrFallbackBlocking(
                                    context = appCtx,
                                    channelLabel = "微信OCR($shortWin)",
                                    source = CaptureSource.WECHAT_ACCESSIBILITY,
                                    rawText = joinedOcr,
                                    ruleEvent = ruleEvent,
                                    heroAmountHintCents = heroAmountCents,
                                    timestampMs = now,
                                    allowFallbackWhenRuleNull = canUseAiFallback
                                )
                                currentCoroutineContext().ensureActive()
                                withContext(Dispatchers.Main) {
                                    val doneNow = System.currentTimeMillis()
                                    val finalEvent = hybrid.event
                                    if (finalEvent != null) {
                                        val tag = if (hybrid.usedAi) "微信OCR+AI" else "微信OCR"
                                        submitParsedBill(PKG_WECHAT, shortWin, tag, finalEvent, doneNow)
                                    } else {
                                        logRejectedTexts(
                                            "微信OCR+AI",
                                            hybrid.aiNote,
                                            shortWin,
                                            ocrLines,
                                            doneNow
                                        )
                                    }
                                }
                            }
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        recordDiagThrottled(
                            "微信OCR",
                            "截屏跳过/失败 (code=$errorCode) [win=$shortWin]",
                            System.currentTimeMillis()
                        )
                    }
                }
            )
        } catch (t: Throwable) {
            recordDiagThrottled(
                "微信OCR",
                "截屏调用异常 (${t.message ?: t.javaClass.simpleName}) [win=$shortWin]",
                System.currentTimeMillis()
            )
        }
    }

    private fun submitParsedBill(
        pkg: String,
        shortWin: String,
        channel: String,
        parsed: ParsedBillEvent,
        now: Long
    ) {
        val sig = "${parsed.source.code}|${parsed.type.code}|${parsed.amountCents}|${parsed.merchant}"
        if (sig == lastSignature && now - lastSignatureTimeMs < 5_000L) {
            return
        }
        lastSignature = sig
        lastSignatureTimeMs = now
        if (pkg == PKG_WECHAT) {
            lastCaptureSuccessMs = now
        }

        CaptureDiagnostics.record(
            channel,
            "识别成功 ${parsed.type.displayName} ¥${CsvCodec.formatCentsPlain(parsed.amountCents)} (${parsed.merchant}) [win=$shortWin]"
        )

        AutoCaptureCoordinator.submitCapturedEvent(this, parsed)
    }

    private fun logRejectedTexts(
        channel: String,
        reason: String,
        shortWin: String,
        lines: List<String>,
        now: Long
    ) {
        val isChatContent = lines.any {
            it.contains("按住 说话") || it.contains("切换到键盘") || it.contains("Hold to Talk", ignoreCase = true)
        }
        val hasPayCue = !isChatContent && lines.any { line ->
            line.contains("支付") || line.contains("付款") || line.contains("转账") ||
                line.contains("收款") || line.contains("扣费") || line.contains("¥") || line.contains("￥") ||
                line.contains("payment", ignoreCase = true) || line.contains("transfer", ignoreCase = true) ||
                line.contains("paid", ignoreCase = true) || line.contains("received", ignoreCase = true)
        }
        if (hasPayCue) {
            val preview = lines.take(6).joinToString("|").take(60)
            recordDiagThrottled(
                channel,
                "未命中($reason) [win=$shortWin, lines=${lines.size}, preview=$preview]",
                now
            )
        }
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
        mainHandler.removeCallbacks(ocrSettleRunnable)
        trailingScanPkg = null
        followupScanPkg = null
        ocrSettleWindow = null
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
        private const val OCR_SETTLE_DELAY_MS = 650L
        private const val OCR_MIN_INTERVAL_MS = 1_200L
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

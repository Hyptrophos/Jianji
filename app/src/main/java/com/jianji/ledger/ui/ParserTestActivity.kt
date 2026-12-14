package com.jianji.ledger.ui

import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.jianji.ledger.capture.AutoCaptureCoordinator
import com.jianji.ledger.capture.CaptureDiagnostics
import com.jianji.ledger.capture.PaymentAccessibilityService
import com.jianji.ledger.capture.ai.HybridBillAnalyzer
import com.jianji.ledger.capture.ai.LocalLlmEngine
import com.jianji.ledger.capture.parser.BankSmsParser
import com.jianji.ledger.capture.parser.NotificationBillParser
import com.jianji.ledger.data.CsvCodec
import com.jianji.ledger.databinding.ActivityParserTestBinding
import com.jianji.ledger.model.CaptureSource
import com.jianji.ledger.model.ParsedBillEvent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class ParserTestActivity : AppCompatActivity() {

    private lateinit var binding: ActivityParserTestBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityParserTestBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.btnBack.setOnClickListener { finish() }

        binding.btnTestSms.setOnClickListener {
            val raw = binding.etSampleInput.text?.toString().orEmpty()
            if (raw.isBlank()) {
                Toast.makeText(this, "请先粘贴一条短信或通知文本", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val parsed = BankSmsParser.parse("", raw)
                ?: NotificationBillParser.parse("com.tencent.mm", "微信支付", raw)
                ?: NotificationBillParser.parse("com.eg.android.AlipayGphone", "支付宝", raw)
                ?: NotificationBillParser.parse("com.cmbchina.pb", "招商银行", raw)

            val ruleText = formatParsed("规则解析", parsed)
            if (!LocalLlmEngine.isReady(this)) {
                binding.tvTestResult.text = ruleText
                return@setOnClickListener
            }

            binding.tvTestResult.text = "$ruleText\n\n本地 AI 正在分析中，请稍候…"
            val source = parsed?.source ?: CaptureSource.ALIPAY_NOTIFICATION
            lifecycleScope.launch(Dispatchers.IO) {
                val hybrid = HybridBillAnalyzer.refineOrFallbackBlocking(
                    context = this@ParserTestActivity,
                    channelLabel = "测试台文本",
                    source = source,
                    rawText = raw,
                    ruleEvent = parsed
                )
                withContext(Dispatchers.Main) {
                    if (isFinishing || isDestroyed) return@withContext
                    val aiHeader = "本地 AI 复核（${hybrid.aiNote} · ${hybrid.elapsedMs}ms）"
                    val aiText = if (hybrid.aiNote == "ai_veto_non_bill") {
                        "$aiHeader：判定为非账单（营销券/非真实扣款），已拦截。"
                    } else {
                        formatParsed(aiHeader, hybrid.event)
                    }
                    binding.tvTestResult.text = "$ruleText\n\n$aiText"
                }
            }
        }

        binding.btnSimulateFlow.setOnClickListener {
            val raw = binding.etSampleInput.text?.toString().orEmpty().ifBlank {
                "【招商银行】您尾号1234的储蓄卡12月13日10:36快捷支付（财付通-瑞幸咖啡）支出人民币35.00元，可用余额1280.00元。"
            }
            val parsed = BankSmsParser.parse("95555", raw)
            if (parsed == null) {
                Toast.makeText(this, "文本无法解析，请调整输入", Toast.LENGTH_SHORT).show()
            } else {
                AutoCaptureCoordinator.submitCapturedEvent(this, parsed)
                Toast.makeText(this, "已触发识别通知，请看状态栏（3秒无操作自动入账）", Toast.LENGTH_LONG).show()
            }
        }

        binding.btnRefreshDiag.setOnClickListener { refreshDiagnostics() }
        binding.btnClearDiag.setOnClickListener {
            CaptureDiagnostics.clear()
            refreshDiagnostics()
        }

        refreshDiagnostics()
    }

    override fun onResume() {
        super.onResume()
        refreshDiagnostics()
    }

    private fun formatParsed(header: String, parsed: ParsedBillEvent?): String {
        if (parsed == null) {
            return "$header：未能识别出有效交易金额或交易关键词。"
        }
        return buildString {
            appendLine("$header：")
            appendLine("• 类型：${parsed.type.displayName}")
            appendLine("• 金额：¥${CsvCodec.formatCentsPlain(parsed.amountCents)}")
            appendLine("• 商户：${parsed.merchant}")
            appendLine("• 分类：${parsed.categoryName}")
            appendLine("• 账户：${parsed.paymentAccount.ifBlank { "未提取" }}")
            appendLine("• 渠道：${parsed.source.badgeLabel}")
            appendLine("• 含第三方支付关键词：${if (parsed.mentionsThirdPartyGateway) "是（将自动关联微信/支付宝去重）" else "否"}")
            append("• 不计入预算：${if (parsed.excludeFromBudget) "是" else "否"}")
        }
    }

    private fun refreshDiagnostics() {
        val amEnabled = PaymentAccessibilityService.isEnabledInAccessibilityManager(this)
        val statusText = buildString {
            append(
                if (PaymentAccessibilityService.isServiceConnected) {
                    "无障碍服务连接状态：运行中"
                } else {
                    "无障碍服务连接状态：未连接（请去设置开启无障碍或重开一次）"
                }
            )
            append("\n系统绑定检查：AccessibilityManager=")
            append(if (amEnabled) "已启用" else "未启用")
            append(" · onCreate=").append(PaymentAccessibilityService.onCreateCount).append("次")
            append("\n已收到事件：微信 ")
            append(PaymentAccessibilityService.weChatEventCount)
            append(" 次 / 支付宝 ")
            append(PaymentAccessibilityService.alipayEventCount)
            append(" 次")
        }
        binding.tvServiceLiveStatus.text = statusText

        val logs = CaptureDiagnostics.snapshot()
        binding.tvDiagnosticsLog.text = if (logs.isEmpty()) {
            "暂无日志。请先做一笔微信/支付宝操作，再回来点「刷新日志」。"
        } else {
            logs.joinToString("\n")
        }
    }
}

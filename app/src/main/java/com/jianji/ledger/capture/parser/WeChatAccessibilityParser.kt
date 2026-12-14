package com.jianji.ledger.capture.parser

import com.jianji.ledger.model.CaptureSource
import com.jianji.ledger.model.ParsedBillEvent
import com.jianji.ledger.model.TransactionType

object WeChatAccessibilityParser {

    data class ParseOutcome(
        val event: ParsedBillEvent?,
        val reason: String
    )

    private val blockedHistoryMarkers = listOf(
        "全部账单", "账单详情", "账单明细", "零钱明细", "收支明细",
        "交易单号", "商户单号", "退款详情", "已退回", "定位到聊天位置", "查看收款记录",
        "按住 说话", "切换到键盘", "表情"
    )

    private val successMarkers = listOf(
        "支付成功", "付款成功", "支付完成", "付款完成",
        "转账成功", "扣费成功", "免密支付成功",
        "对方已收款", "已转账",
        "已支付", "已收款", "待对方收款",
        "对方已收钱", "已存入零钱", "你已发出转账", "红包已发出"
    )

    private val successRegexes = listOf(
        Regex("待[^\\n]{1,12}收款"),
        Regex("已向[^\\n]{1,16}转账")
    )

    private val discountNoiseMarkers = listOf(
        "立减", "满减", "优惠", "代金券", "抵扣", "返现", "随机减", "原价", "订单金额"
    )

    private val ignoreExactLines = setOf(
        "完成", "返回", "关闭", "支付成功", "付款成功", "支付完成", "付款完成",
        "转账成功", "扣费成功", "免密支付成功", "对方已收款", "已转账", "微信支付", "商家小程序",
        "微信记账本", "收款方", "付款方式", "支付方式", "优惠", "当前状态",
        "转账时间", "收款时间", "立即评价", "查看账单", "消费券", "商家优惠",
        "账单", "更多", "已收款", "待对方收款", "对方已收钱", "已存入零钱", "微信红包"
    )

    private val splitNumberRegex = Regex("^[+-]?[\\d,]+(?:\\.\\d{1,2})?$")

    fun parse(
        windowClassName: String,
        texts: List<String>,
        timestampMs: Long = System.currentTimeMillis()
    ): ParsedBillEvent? = parseWithReason(windowClassName, texts, timestampMs).event

    fun parseWithReason(
        windowClassName: String,
        texts: List<String>,
        timestampMs: Long = System.currentTimeMillis()
    ): ParseOutcome {
        val rawClean = texts.map { it.trim() }.filter { it.isNotEmpty() }
        if (rawClean.isEmpty()) return ParseOutcome(null, "empty_texts")

        val cleanLines = mergeSplitCurrencyLines(rawClean)
        val joined = cleanLines.joinToString("\n")

        // Never capture inside chat windows or bill history lists.
        if (windowClassName.contains("ChattingUI", ignoreCase = true) ||
            windowClassName.contains("WalletBalanceDetailUI", ignoreCase = true)
        ) {
            return ParseOutcome(null, "blocked_window:$windowClassName")
        }
        val blockedHit = blockedHistoryMarkers.firstOrNull { joined.contains(it) }
        if (blockedHit != null) {
            return ParseOutcome(null, "blocked_marker:$blockedHit")
        }

        // Require explicit terminal success text; never treat window class names alone as payment success.
        val hasSuccessMarker = successMarkers.any { joined.contains(it) } ||
            successRegexes.any { it.containsMatchIn(joined) }

        if (!hasSuccessMarker) {
            return ParseOutcome(null, "no_success_marker")
        }

        val amountLines = cleanLines.filterNot { line ->
            discountNoiseMarkers.any { line.contains(it) }
        }
        val joinedNoDiscount = amountLines.joinToString("\n")
        val amountCents = amountLines.firstNotNullOfOrNull {
            AmountExtractor.extractExactStandaloneAmountCents(it)
        }
            ?: AmountExtractor.extractAmountCents(joinedNoDiscount)
            ?: AmountExtractor.extractAmountCents(joined)
            ?: return ParseOutcome(null, "no_amount")

        val joinedWithoutOtherParty = joined
            .replace("对方已收款", "")
            .replace("对方已收钱", "")
        val isIncome = joinedWithoutOtherParty.contains("已收款") ||
            joinedWithoutOtherParty.contains("已存入零钱") ||
            (joinedWithoutOtherParty.contains("收到") && joinedWithoutOtherParty.contains("转账"))

        val type = if (isIncome) TransactionType.INCOME else TransactionType.EXPENSE

        val merchant = extractMerchant(cleanLines, joined, isIncome)
        val account = extractPaymentAccount(cleanLines, joined)
        val category = if (type == TransactionType.INCOME) {
            CategoryClassifier.classifyIncome(merchant.ifEmpty { joined })
        } else {
            CategoryClassifier.classifyExpense(merchant.ifEmpty { joined })
        }
        val excluded = CategoryClassifier.isBudgetExcluded(type, "$merchant $joined")

        val event = ParsedBillEvent(
            type = type,
            amountCents = amountCents,
            merchant = merchant.ifEmpty { if (isIncome) "微信收款" else "微信支付" },
            categoryName = category,
            source = CaptureSource.WECHAT_ACCESSIBILITY,
            paymentAccount = account,
            rawSnippet = cleanLines.take(8).joinToString(" | "),
            timestampMs = timestampMs,
            excludeFromBudget = excluded,
            isGenericGatewayMerchant = false,
            mentionsThirdPartyGateway = true
        )
        return ParseOutcome(event, "ok")
    }

    private fun mergeSplitCurrencyLines(lines: List<String>): List<String> {
        val merged = ArrayList<String>(lines.size)
        var i = 0
        while (i < lines.size) {
            val cur = lines[i]
            val next = lines.getOrNull(i + 1)
            if ((cur == "¥" || cur == "￥") && next != null && splitNumberRegex.matches(next)) {
                merged.add("¥$next")
                i += 2
            } else {
                merged.add(cur)
                i++
            }
        }
        return merged
    }

    private fun extractMerchant(lines: List<String>, joined: String, isIncome: Boolean): String {
        val labelPrefixes = listOf("收款方", "商户全称", "收款商户", "商品", "收款人", "付款给")
        for (i in lines.indices) {
            val line = lines[i]
            for (prefix in labelPrefixes) {
                if (line.startsWith(prefix)) {
                    val tail = line.removePrefix(prefix).trim('：', ':', ' ')
                    if (tail.isNotEmpty() && !isAmountLine(tail)) return tail
                    val next = lines.getOrNull(i + 1)
                    if (!next.isNullOrBlank() && next !in ignoreExactLines && !isAmountLine(next)) {
                        return next
                    }
                }
            }
        }

        // In WeChat WalletPayUI, the merchant name usually sits right before or right after the ¥xx.xx line.
        val amountIdx = lines.indexOfFirst { line ->
            !discountNoiseMarkers.any { line.contains(it) } &&
                AmountExtractor.extractExactStandaloneAmountCents(line) != null
        }
        if (amountIdx > 0) {
            for (idx in (amountIdx - 1) downTo 0) {
                val candidate = lines[idx]
                if (isCandidateMerchant(candidate)) {
                    return candidate
                }
            }
        }
        if (amountIdx in 0 until lines.lastIndex) {
            for (idx in (amountIdx + 1) until lines.size) {
                val candidate = lines[idx]
                if (isCandidateMerchant(candidate)) {
                    return candidate
                }
            }
        }

        return when {
            joined.contains("红包") -> if (isIncome) "微信收红包" else "微信红包"
            joined.contains("转账") -> if (isIncome) "微信收转账" else "微信转账"
            else -> ""
        }
    }

    private fun extractPaymentAccount(lines: List<String>, joined: String): String {
        val bankLine = lines.firstOrNull { line ->
            (line.contains("银行") || line.contains("零钱") || line.contains("亲属卡")) &&
                !line.contains("支付成功") && !line.contains("已存入")
        }
        if (!bankLine.isNullOrBlank()) {
            return bankLine.removePrefix("付款方式").removePrefix("支付方式").trim('：', ':', ' ')
        }
        val m = Regex("([\\u4e00-\\u9fa5]{2,8}银行[^\\s|]*\\(\\d{4}\\))").find(joined)
        return m?.groupValues?.getOrNull(1).orEmpty()
    }

    private fun isCandidateMerchant(text: String): Boolean {
        if (text.length < 2 || text.length > 36) return false
        if (text in ignoreExactLines) return false
        if (isAmountLine(text)) return false
        if (discountNoiseMarkers.any { text.contains(it) }) return false
        if (text.contains("银行") && text.contains("(")) return false
        if (text.startsWith("优惠") || text.startsWith("付款") || text.startsWith("支付")) return false
        if (text.contains("记账本") || text.contains("本周支出")) return false
        if (text.matches(Regex("^\\d{4}[-/]\\d{2}.*"))) return false
        return true
    }

    private fun isAmountLine(text: String): Boolean =
        AmountExtractor.extractExactStandaloneAmountCents(text) != null ||
            text.matches(Regex("^[¥￥]?\\s*[\\d,]+\\.\\d{2}\\s*元?$"))
}

package com.jianji.ledger.capture.parser

import com.jianji.ledger.model.CaptureSource
import com.jianji.ledger.model.ParsedBillEvent
import com.jianji.ledger.model.TransactionType

object AlipayAccessibilityParser {

    private val blockedHistoryMarkers = listOf(
        "全部账单", "账单详情", "账单分类", "月度账单", "筛选", "搜索账单",
        "交易单号", "商户单号", "退款详情", "已退回", "查看收款记录",
        "支付消息", "服务消息", "统计支出", "本月支出", "大额消费", "查看详情"
    )

    private val discountNoiseMarkers = listOf(
        "立减", "满减", "优惠", "代金券", "话费券", "抵扣", "返现", "红包", "原价", "积分", "消费金"
    )

    private val splitNumberRegex = Regex("^[+-]?[\\d,]+(?:\\.\\d{1,2})?$")

    private val successMarkers = listOf(
        "支付成功", "付款成功", "转账成功", "已支付", "消费成功"
    )

    private val ignoreExactLines = setOf(
        "完成", "关闭", "返回", "支付成功", "付款成功", "转账成功", "支付宝",
        "付款方式", "订单信息", "商家服务", "消费权益", "查看账单", "评价"
    )

    fun parse(
        windowClassName: String,
        texts: List<String>,
        timestampMs: Long = System.currentTimeMillis()
    ): ParsedBillEvent? {
        val rawClean = texts.map { it.trim() }.filter { it.isNotEmpty() }
        if (rawClean.isEmpty()) return null
        val cleanLines = mergeSplitCurrencyLines(rawClean)

        val joined = cleanLines.joinToString("\n")
        if (blockedHistoryMarkers.any { joined.contains(it) }) return null
        if (!successMarkers.any { joined.contains(it) }) return null

        val amountLines = cleanLines.filterNot { line ->
            discountNoiseMarkers.any { line.contains(it) }
        }
        val joinedNoDiscount = amountLines.joinToString("\n")
        val amountCents = amountLines.firstNotNullOfOrNull {
            AmountExtractor.extractExactStandaloneAmountCents(it)
        }
            ?: AmountExtractor.extractAmountCents(joinedNoDiscount)
            ?: AmountExtractor.extractAmountCents(joined)
            ?: return null

        val isIncome = joined.contains("收款成功") || joined.contains("已转入余额")
        val type = if (isIncome) TransactionType.INCOME else TransactionType.EXPENSE

        val merchant = extractMerchant(cleanLines, joined)
        val account = cleanLines.firstOrNull {
            (it.contains("花呗") || it.contains("余额宝") || it.contains("银行")) &&
                !it.contains("支付成功")
        }?.removePrefix("付款方式")?.trim('：', ':', ' ').orEmpty()

        val category = if (type == TransactionType.INCOME) {
            CategoryClassifier.classifyIncome(merchant.ifEmpty { joined })
        } else {
            CategoryClassifier.classifyExpense(merchant.ifEmpty { joined })
        }
        val excluded = CategoryClassifier.isBudgetExcluded(type, "$merchant $joined")

        return ParsedBillEvent(
            type = type,
            amountCents = amountCents,
            merchant = merchant.ifEmpty { "支付宝付款" },
            categoryName = category,
            source = CaptureSource.ALIPAY_ACCESSIBILITY,
            paymentAccount = account,
            rawSnippet = cleanLines.take(8).joinToString(" | "),
            timestampMs = timestampMs,
            excludeFromBudget = excluded,
            isGenericGatewayMerchant = false,
            mentionsThirdPartyGateway = true
        )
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

    private fun extractMerchant(lines: List<String>, joined: String): String {
        for (line in lines) {
            if (line.startsWith("付款给")) {
                val tail = line.removePrefix("付款给").trim('：', ':', ' ')
                if (tail.isNotEmpty()) return tail
            }
        }
        val amountIdx = lines.indexOfFirst { line ->
            !discountNoiseMarkers.any { line.contains(it) } &&
                AmountExtractor.extractExactStandaloneAmountCents(line) != null
        }
        if (amountIdx > 0) {
            for (idx in (amountIdx - 1) downTo 0) {
                val c = lines[idx]
                if (c !in ignoreExactLines &&
                    !c.contains("花呗") &&
                    !c.contains("银行") &&
                    c.length in 2..36 &&
                    AmountExtractor.extractExactStandaloneAmountCents(c) == null
                ) {
                    return c
                }
            }
        }
        return if (joined.contains("转账")) "支付宝转账" else ""
    }
}

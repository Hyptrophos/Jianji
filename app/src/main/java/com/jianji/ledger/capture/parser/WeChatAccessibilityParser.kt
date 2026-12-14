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
        "按住 说话", "切换到键盘", "表情",
        "All Transactions", "Transaction Details", "Balance Details",
        "Transaction ID", "Merchant ID", "Refund Details", "Hold to Talk"
    )

    private val successMarkers = listOf(
        "支付成功", "付款成功", "支付完成", "付款完成",
        "转账成功", "扣费成功", "免密支付成功",
        "对方已收款", "已转账",
        "已支付", "已收款", "待对方收款",
        "对方已收钱", "已存入零钱", "你已发出转账", "红包已发出",
        "Payment successful", "Payment success", "Payment complete", "Paid successfully",
        "Transfer successful", "You've made a transfer", "You've made a trans",
        "Red Packet sent", "Deposited to Balance", "Saved to Balance",
        "Money received", "Transfer received", "Payment received",
        "Waiting for confirmation", "Pending confirmation", "Awaiting receipt"
    )

    private val successRegexes = listOf(
        Regex("待[^\\n]{1,12}收款"),
        Regex("已向[^\\n]{1,16}转账"),
        Regex("Waiting for [^\\n]{1,24} to (?:accept|confirm|receive)", RegexOption.IGNORE_CASE),
        Regex("Awaiting\\s+[^\\n]{1,24}", RegexOption.IGNORE_CASE)
    )

    private val awaitingNameRegex = Regex(
        "(?:Awaiting|Waiting for)\\s+(.+?)(?:\\s+to\\s+(?:accept|confirm|receive)|\\.{2,}|…|$)",
        RegexOption.IGNORE_CASE
    )

    private val discountNoiseMarkers = listOf(
        "立减", "满减", "优惠", "代金券", "抵扣", "返现", "随机减", "原价", "订单金额",
        "Discount", "Coupon", "Original price"
    )

    private val ignoreExactLines = setOf(
        "完成", "返回", "关闭", "支付成功", "付款成功", "支付完成", "付款完成",
        "转账成功", "扣费成功", "免密支付成功", "对方已收款", "已转账", "微信支付", "商家小程序",
        "微信记账本", "收款方", "付款方式", "支付方式", "优惠", "当前状态",
        "转账时间", "收款时间", "立即评价", "查看账单", "消费券", "商家优惠",
        "账单", "更多", "已收款", "待对方收款", "对方已收钱", "已存入零钱", "微信红包",
        "done", "complete", "close", "back", "payment successful", "payment success",
        "payment complete", "paid successfully", "transfer successful", "weixin pay",
        "wechat pay", "payment method", "payee", "merchant", "discount", "status",
        "more", "view details", "wallet", "balance", "bank cards", "relative cards",
        "you've made a transfer", "you've made a trans.", "you've made a trans",
        "money received", "transfer received", "payment received",
        "deposited to balance", "saved to balance"
    )

    private val splitNumberRegex = Regex("^[+-]?[\\d,]+(?:\\.\\d{1,2})?$")
    private val clockLineRegex = Regex("^\\d{1,2}:\\d{2}(?::\\d{2})?(?:\\s*[)）]*)?$")

    fun parse(
        windowClassName: String,
        texts: List<String>,
        timestampMs: Long = System.currentTimeMillis(),
        preferredAmountCents: Long? = null
    ): ParsedBillEvent? = parseWithReason(windowClassName, texts, timestampMs, preferredAmountCents).event

    fun parseWithReason(
        windowClassName: String,
        texts: List<String>,
        timestampMs: Long = System.currentTimeMillis(),
        preferredAmountCents: Long? = null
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
        val blockedHit = blockedHistoryMarkers.firstOrNull { joined.contains(it, ignoreCase = true) }
        if (blockedHit != null) {
            return ParseOutcome(null, "blocked_marker:$blockedHit")
        }

        // Require explicit terminal success text; never treat window class names alone as payment success.
        val hasSuccessMarker = successMarkers.any { joined.contains(it, ignoreCase = true) } ||
            successRegexes.any { it.containsMatchIn(joined) }

        if (!hasSuccessMarker) {
            return ParseOutcome(null, "no_success_marker")
        }

        val amountLines = cleanLines.filterNot { line ->
            discountNoiseMarkers.any { line.contains(it, ignoreCase = true) }
        }
        val joinedNoDiscount = amountLines.joinToString("\n")
        val amountCents = preferredAmountCents?.takeIf { it > 0L }
            ?: amountLines.firstNotNullOfOrNull {
                AmountExtractor.extractExactStandaloneAmountCents(it)
            }
            ?: AmountExtractor.extractAmountCents(joinedNoDiscount)
            ?: AmountExtractor.extractAmountCents(joined)
            ?: return ParseOutcome(null, "no_amount")

        val joinedWithoutOtherParty = joined
            .replace("对方已收款", "", ignoreCase = true)
            .replace("对方已收钱", "", ignoreCase = true)
            .replace("Received by", "", ignoreCase = true)
            .replace("Accepted by", "", ignoreCase = true)

        val isIncome = joinedWithoutOtherParty.contains("已收款") ||
            joinedWithoutOtherParty.contains("已存入零钱") ||
            (joinedWithoutOtherParty.contains("收到") && joinedWithoutOtherParty.contains("转账")) ||
            joinedWithoutOtherParty.contains("Deposited to Balance", ignoreCase = true) ||
            joinedWithoutOtherParty.contains("Saved to Balance", ignoreCase = true) ||
            joinedWithoutOtherParty.contains("Added to Balance", ignoreCase = true) ||
            joinedWithoutOtherParty.contains("Money received", ignoreCase = true) ||
            joinedWithoutOtherParty.contains("Transfer received", ignoreCase = true) ||
            joinedWithoutOtherParty.contains("Payment received", ignoreCase = true) ||
            joinedWithoutOtherParty.contains("You've received", ignoreCase = true)

        val type = if (isIncome) TransactionType.INCOME else TransactionType.EXPENSE

        val merchant = extractMerchant(cleanLines, joined, isIncome)
        val account = extractPaymentAccount(cleanLines, joined)
        val category = if (type == TransactionType.INCOME) {
            CategoryClassifier.classifyIncome(merchant).let {
                if (it == "其他") CategoryClassifier.classifyIncome(joined) else it
            }
        } else {
            val baseCat = CategoryClassifier.classifyExpense(merchant).let {
                if (it == "消费") CategoryClassifier.classifyExpense(joined) else it
            }
            if (baseCat == "消费" && awaitingNameRegex.containsMatchIn(joined)) "转账" else baseCat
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
        val labelPrefixes = listOf(
            "收款方", "商户全称", "收款商户", "商品", "收款人", "付款给",
            "Payee", "Transfer to", "Paid to", "Merchant"
        )
        for (i in lines.indices) {
            val line = lines[i]
            for (prefix in labelPrefixes) {
                if (line.startsWith(prefix, ignoreCase = true)) {
                    val tail = line.substring(prefix.length).trim('：', ':', ' ')
                    if (tail.isNotEmpty() && !isAmountLine(tail) && isCandidateMerchant(tail)) return tail
                    val next = lines.getOrNull(i + 1)
                    if (!next.isNullOrBlank() && next.lowercase() !in ignoreExactLines && !isAmountLine(next)) {
                        return next
                    }
                }
            }
        }

        for (line in lines) {
            val m = awaitingNameRegex.find(line)
            if (m != null) {
                val candidate = m.groupValues[1].trim(' ', '.', '…', ':', '：')
                if (candidate.length >= 2 &&
                    !candidate.equals("receipt", ignoreCase = true) &&
                    !candidate.equals("confirmation", ignoreCase = true) &&
                    !isAmountLine(candidate)
                ) {
                    return candidate
                }
            }
        }

        // In WeChat WalletPayUI, the merchant name usually sits right before or right after the ¥xx.xx line.
        val amountIdx = lines.indexOfFirst { line ->
            !discountNoiseMarkers.any { line.contains(it, ignoreCase = true) } &&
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
            joined.contains("红包") || joined.contains("Red Packet", ignoreCase = true) ->
                if (isIncome) "微信收红包" else "微信红包"
            joined.contains("转账") ||
                joined.contains("Transfer", ignoreCase = true) ||
                joined.contains("made a trans", ignoreCase = true) ->
                if (isIncome) "微信收转账" else "微信转账"
            else -> ""
        }
    }

    private fun extractPaymentAccount(lines: List<String>, joined: String): String {
        val bankLine = lines.firstOrNull { line ->
            val hasAccountCue = line.contains("银行") ||
                line.contains("零钱") ||
                line.contains("亲属卡") ||
                line.contains("Debit Card", ignoreCase = true) ||
                line.contains("Credit Card", ignoreCase = true) ||
                line.contains("Relative Card", ignoreCase = true) ||
                line.contains("Bank", ignoreCase = true) ||
                line.equals("Balance", ignoreCase = true)
            val isStatusOrNoise = line.contains("支付成功") ||
                line.contains("已存入") ||
                line.contains("Payment success", ignoreCase = true) ||
                line.contains("Deposited to Balance", ignoreCase = true) ||
                line.contains("Saved to Balance", ignoreCase = true) ||
                line.contains("Added to Balance", ignoreCase = true)
            hasAccountCue && !isStatusOrNoise
        }
        if (!bankLine.isNullOrBlank()) {
            return stripPrefixIgnoreCase(bankLine, listOf("付款方式", "支付方式", "Payment Method"))
        }
        val m = Regex("([\\u4e00-\\u9fa5]{2,8}银行[^\\s|]*\\(\\d{4}\\))").find(joined)
        return m?.groupValues?.getOrNull(1).orEmpty()
    }

    private fun stripPrefixIgnoreCase(raw: String, prefixes: List<String>): String {
        for (p in prefixes) {
            if (raw.startsWith(p, ignoreCase = true)) {
                return raw.substring(p.length).trim('：', ':', ' ')
            }
        }
        return raw.trim('：', ':', ' ')
    }

    private fun isCandidateMerchant(text: String): Boolean {
        if (text.length < 2 || text.length > 36) return false
        if (text.lowercase() in ignoreExactLines) return false
        if (clockLineRegex.matches(text)) return false
        if (isAmountLine(text)) return false
        if (discountNoiseMarkers.any { text.contains(it, ignoreCase = true) }) return false
        if ((text.contains("银行") || text.contains("Bank", ignoreCase = true) || text.contains("Card", ignoreCase = true)) &&
            text.contains("(")
        ) {
            return false
        }
        if (text.startsWith("优惠") || text.startsWith("付款") || text.startsWith("支付")) return false
        if (text.startsWith("You've made a trans", ignoreCase = true) ||
            text.startsWith("Payment ", ignoreCase = true) ||
            text.startsWith("Transfer ", ignoreCase = true) ||
            text.startsWith("Awaiting ", ignoreCase = true) ||
            text.startsWith("Waiting for ", ignoreCase = true)
        ) {
            return false
        }
        if (text.contains("记账本") || text.contains("本周支出")) return false
        if (text.matches(Regex("^\\d{4}[-/]\\d{2}.*"))) return false
        return true
    }

    private fun isAmountLine(text: String): Boolean =
        AmountExtractor.extractExactStandaloneAmountCents(text) != null ||
            text.matches(Regex("^[¥￥]?\\s*[\\d,]+\\.\\d{2}\\s*元?$"))
}

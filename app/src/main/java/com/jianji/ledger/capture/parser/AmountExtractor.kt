package com.jianji.ledger.capture.parser

import java.math.BigDecimal
import java.math.RoundingMode

object AmountExtractor {

    private val balanceClauseRegex = Regex(
        "(?:可用)?(?:账户)?(?:活期|当前|卡内|剩余)?(?:余额|可用额度|信用额度|欠款|授信额度)[：:为是\\s]*(?:人民币|RMB|CNY|¥|￥)?[\\d,]+(?:\\.\\d{1,2})?元?"
    )

    private val currencyPrefixedRegex = Regex(
        "(?:¥|￥|RMB|CNY|人民币)\\s*([\\d,]+(?:\\.\\d{1,2})?)"
    )

    private val actionCurrencyAmountRegex = Regex(
        "(?:支出|消费|扣款|付款|支付|转出|转账|汇出|取款|代扣|入账|收入|收款|转入|到账|退回|退款|存入|发放)[^\\d\\n]{0,12}(?:人民币|RMB|CNY|¥|￥)\\s*([\\d,]+(?:\\.\\d{1,2})?)\\s*元?"
    )

    private val actionUnitOrDecimalRegex = Regex(
        "(?:支出|消费|扣款|付款|支付|转出|转账|汇出|取款|代扣|入账|收入|收款|转入|到账|退回|退款|存入|发放)[^\\d\\n]{0,12}(?:([\\d,]+(?:\\.\\d{1,2})?)\\s*元|([\\d,]+\\.\\d{2})(?!\\d))"
    )

    private val yuanSuffixRegex = Regex(
        "([\\d,]+(?:\\.\\d{1,2})?)\\s*元"
    )

    private val decimalNumberRegex = Regex(
        "^\\s*[+-]?\\s*(?:¥|￥)?\\s*([\\d,]+\\.\\d{2})\\s*$"
    )

    private val inlineDecimalRegex = Regex(
        "(?<![\\d.])([\\d,]+\\.\\d{2})(?!\\d)"
    )

    fun stripBalanceClauses(text: String): String =
        balanceClauseRegex.replace(text, " ")

    fun extractAmountCents(rawText: String): Long? {
        val cleaned = stripBalanceClauses(rawText)
        val currencyActionMatch = actionCurrencyAmountRegex.find(cleaned)
        if (currencyActionMatch != null) {
            return parseCents(currencyActionMatch.groupValues[1])
        }
        val unitOrDecMatch = actionUnitOrDecimalRegex.find(cleaned)
        if (unitOrDecMatch != null) {
            val num = unitOrDecMatch.groupValues[1].ifEmpty { unitOrDecMatch.groupValues[2] }
            if (num.isNotEmpty()) return parseCents(num)
        }
        val fallback = currencyPrefixedRegex.find(cleaned)
            ?: yuanSuffixRegex.find(cleaned)
            ?: decimalNumberRegex.find(cleaned)
            ?: return null
        return parseCents(fallback.groupValues[1])
    }

    fun extractAllCandidateAmountsCents(rawText: String): Set<Long> {
        val cleaned = stripBalanceClauses(rawText)
        val result = LinkedHashSet<Long>()
        for (m in currencyPrefixedRegex.findAll(cleaned)) {
            parseCents(m.groupValues[1])?.let { result.add(it) }
        }
        for (m in yuanSuffixRegex.findAll(cleaned)) {
            parseCents(m.groupValues[1])?.let { result.add(it) }
        }
        for (m in inlineDecimalRegex.findAll(cleaned)) {
            parseCents(m.groupValues[1])?.let { result.add(it) }
        }
        for (line in cleaned.split('\n')) {
            extractExactStandaloneAmountCents(line.trim())?.let { result.add(it) }
        }
        return result
    }

    fun extractExactStandaloneAmountCents(line: String): Long? {
        val trimmed = line.trim()
        val m1 = decimalNumberRegex.find(trimmed)
        if (m1 != null) return parseCents(m1.groupValues[1])
        val m2 = Regex("^[+-]?\\s*(?:¥|￥)\\s*([\\d,]+(?:\\.\\d{1,2})?)\\s*$").find(trimmed)
        if (m2 != null) return parseCents(m2.groupValues[1])
        return null
    }

    fun parseCents(numberText: String): Long? {
        val normalized = numberText.replace(",", "").trim()
        val cents = runCatching {
            BigDecimal(normalized)
                .movePointRight(2)
                .setScale(0, RoundingMode.HALF_UP)
                .toLong()
        }.getOrNull() ?: return null
        // Guard against misreading card numbers or dates as huge monetary values (> 100M RMB)
        if (cents <= 0L || cents > 10_000_000_000L) return null
        return cents
    }
}

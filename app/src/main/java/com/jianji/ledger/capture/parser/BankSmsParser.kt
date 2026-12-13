package com.jianji.ledger.capture.parser

import com.jianji.ledger.model.CaptureSource
import com.jianji.ledger.model.ParsedBillEvent
import com.jianji.ledger.model.TransactionType

object BankSmsParser {

    private val verificationOrPromoRegex = Regex(
        "验证码|动态码|校验码|动态密码|短信密码|防欺诈|温馨提示.*切勿|推荐|营销|分期邀请|额度提升至|申请进度|" +
            "本期账单|账单金额|账单汇总|应还款|最低还款|最后还款日|还款提醒|账单日|自动还款失败|余额不足|" +
            "消费笔数|累计消费|总消费|对账单|账单已出"
    )

    private val expenseKeywords = listOf(
        "消费", "支出", "扣款", "付款", "支付", "快捷支付", "网上支付", "条码支付",
        "取款", "ATM取现", "转出", "汇出", "代扣", "自动扣款", "消费人民币"
    )

    private val incomeKeywords = listOf(
        "收入", "入账", "存入", "工资", "代发", "转入", "收款", "退款", "退回", "到账", "汇入"
    )

    private val bankMap = listOf(
        "工商银行" to "工商银行",
        "农业银行" to "农业银行",
        "中国银行" to "中国银行",
        "建设银行" to "建设银行",
        "交通银行" to "交通银行",
        "招商银行" to "招商银行",
        "邮储银行" to "邮储银行",
        "中国邮政储蓄" to "邮储银行",
        "中信银行" to "中信银行",
        "浦发银行" to "浦发银行",
        "兴业银行" to "兴业银行",
        "民生银行" to "民生银行",
        "光大银行" to "光大银行",
        "广发银行" to "广发银行",
        "平安银行" to "平安银行",
        "华夏银行" to "华夏银行",
        "北京银行" to "北京银行",
        "上海银行" to "上海银行",
        "江苏银行" to "江苏银行",
        "宁波银行" to "宁波银行",
        "银联" to "银联"
    )

    private val senderCodeMap = mapOf(
        "95588" to "工商银行",
        "95599" to "农业银行",
        "95566" to "中国银行",
        "95533" to "建设银行",
        "95559" to "交通银行",
        "95555" to "招商银行",
        "95580" to "邮储银行",
        "95558" to "中信银行",
        "95528" to "浦发银行",
        "95561" to "兴业银行",
        "95568" to "民生银行",
        "95595" to "光大银行",
        "95508" to "广发银行",
        "95511" to "平安银行",
        "95577" to "华夏银行"
    )

    fun parse(
        sender: String,
        body: String,
        timestampMs: Long = System.currentTimeMillis()
    ): ParsedBillEvent? {
        val text = body.trim()
        if (text.isEmpty()) return null
        if (verificationOrPromoRegex.containsMatchIn(text)) return null

        val hasExpense = expenseKeywords.any { text.contains(it) }
        val hasIncome = incomeKeywords.any { text.contains(it) }
        if (!hasExpense && !hasIncome) return null

        val amountCents = AmountExtractor.extractAmountCents(text) ?: return null

        val type = when {
            hasIncome && !hasExpense -> TransactionType.INCOME
            text.contains("退款") || text.contains("退回") -> TransactionType.INCOME
            hasExpense -> TransactionType.EXPENSE
            else -> TransactionType.INCOME
        }

        val bankName = extractBankName(sender, text)
        val tail = extractCardTail(text)
        val paymentAccount = listOf(bankName, if (tail.isNotEmpty()) "尾号$tail" else "")
            .filter { it.isNotEmpty() }
            .joinToString("")

        val subMerchant = extractMerchantFromSms(text)
        val mentionsGateway = CategoryClassifier.mentionsThirdPartyGateway(text)
        val isGenericGateway = subMerchant.isNotEmpty() &&
            CategoryClassifier.isGenericGatewayMerchant(subMerchant)

        val displayMerchant = when {
            subMerchant.isNotEmpty() -> subMerchant
            paymentAccount.isNotEmpty() -> "${paymentAccount}消费"
            else -> if (type == TransactionType.INCOME) "银行入账" else "银行卡支出"
        }

        val category = if (type == TransactionType.INCOME) {
            CategoryClassifier.classifyIncome("$displayMerchant $text")
        } else {
            CategoryClassifier.classifyExpense("$displayMerchant $text")
        }
        val excluded = CategoryClassifier.isBudgetExcluded(type, text)

        return ParsedBillEvent(
            type = type,
            amountCents = amountCents,
            merchant = displayMerchant,
            categoryName = category,
            source = CaptureSource.BANK_SMS,
            paymentAccount = paymentAccount,
            rawSnippet = text.take(180),
            timestampMs = timestampMs,
            excludeFromBudget = excluded,
            isGenericGatewayMerchant = isGenericGateway || subMerchant.isEmpty(),
            mentionsThirdPartyGateway = mentionsGateway
        )
    }

    private fun extractBankName(sender: String, body: String): String {
        val bracketMatch = Regex("【([^】]{2,12})】").find(body)
        if (bracketMatch != null) {
            val tag = bracketMatch.groupValues[1]
            val mapped = bankMap.firstOrNull { tag.contains(it.first) }?.second
            if (mapped != null) return mapped
            if (tag.contains("银行")) return tag
        }
        bankMap.firstOrNull { body.contains(it.first) }?.let { return it.second }
        val cleanSender = sender.trim()
        senderCodeMap.entries.firstOrNull { cleanSender.contains(it.key) }?.let { return it.value }
        return ""
    }

    private fun extractCardTail(body: String): String {
        val patterns = listOf(
            Regex("(?:尾号|卡号|\\*{2,}|账户)[^\\d]{0,4}(\\d{4})"),
            Regex("卡\\((\\d{4})\\)"),
            Regex("(\\d{4})卡")
        )
        for (p in patterns) {
            val m = p.find(body)
            if (m != null) return m.groupValues[1]
        }
        return ""
    }

    private fun extractMerchantFromSms(body: String): String {
        // Examples: "商户：瑞幸咖啡" / "在【美团】消费" / "（财付通-瑞幸咖啡）" / "快捷支付（支付宝-淘宝）"
        val patterns = listOf(
            Regex("(?:商户名称|收款方|交易商户|对方户名|商户)[：:为]?\\s*([^，。,.;；\\n\\r]{2,28})"),
            Regex("财付通[-－—]([^）)\\s，。]{2,24})"),
            Regex("支付宝[-－—]([^）)\\s，。]{2,24})"),
            Regex("(?:快捷支付|条码支付|网上支付)[（(]([^）)]{2,28})[）)]"),
            Regex("在([^消费支出]{2,20})(?:消费|支出|付款)")
        )
        for (p in patterns) {
            val m = p.find(body)
            if (m != null) {
                val candidate = m.groupValues[1].trim()
                if (candidate.isNotEmpty() && AmountExtractor.extractExactStandaloneAmountCents(candidate) == null) {
                    return candidate
                }
            }
        }
        return when {
            body.contains("财付通") -> "财付通"
            body.contains("支付宝") -> "支付宝"
            body.contains("微信") -> "微信支付"
            else -> ""
        }
    }
}

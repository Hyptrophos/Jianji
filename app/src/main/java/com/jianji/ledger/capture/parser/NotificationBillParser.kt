package com.jianji.ledger.capture.parser

import com.jianji.ledger.model.CaptureSource
import com.jianji.ledger.model.ParsedBillEvent
import com.jianji.ledger.model.TransactionType

object NotificationBillParser {

    private const val PKG_WECHAT = "com.tencent.mm"
    private const val PKG_ALIPAY = "com.eg.android.AlipayGphone"
    private const val PKG_UNIONPAY = "com.unionpay"

    private val smsNotificationPackages = setOf(
        "com.android.mms",
        "com.google.android.apps.messaging",
        "com.android.messaging"
    )

    private val bankAppPackages = mapOf(
        "com.cmbchina.pb" to "招商银行",
        "com.cmbchina.cmblife" to "招商银行",
        "com.icbc" to "工商银行",
        "com.icbc.im" to "工商银行",
        "com.chinamworld.main" to "建设银行",
        "com.ccb.longzhifu" to "建设银行",
        "com.android.bankabc" to "农业银行",
        "com.chinamworld.bocmbci" to "中国银行",
        "com.boc.bocsoft.mobilebanking" to "中国银行",
        "com.bankcomm.Bankcomm" to "交通银行",
        "com.bankcomm.maidanba" to "交通银行",
        "com.yitong.mbank.psbc" to "邮储银行",
        "cn.com.spdb.mobilebank.per" to "浦发银行",
        "com.spdbccc.app" to "浦发银行",
        "com.cib.cibmb" to "兴业银行",
        "com.ecitic.bank.mobile" to "中信银行",
        "com.citiccard.mobilebank" to "中信银行",
        "com.pingan.paces.ccms" to "平安银行",
        "com.pingan.pocketbank" to "平安银行",
        "com.cmbc.cc.mbank" to "民生银行",
        "cn.com.cmbc.newmbank" to "民生银行",
        "com.cebbank.ebank" to "光大银行",
        "com.cebbank.bankebb" to "光大银行",
        "com.cgbchina.xpt" to "广发银行",
        "com.hxb.mobile.client" to "华夏银行",
        "com.bob.mobile" to "北京银行",
        "cn.com.bosc.mobilebank" to "上海银行",
        "cn.com.jsbank" to "江苏银行",
        "com.nbcb.mobilebank" to "宁波银行",
        "com.webank.wemoney" to "微众银行",
        "com.mybank.android.phone" to "网商银行"
    )

    val ALLOWED_PACKAGES: Set<String> =
        setOf(PKG_WECHAT, PKG_ALIPAY, PKG_UNIONPAY) +
            smsNotificationPackages +
            bankAppPackages.keys

    private val blockedNoiseRegex = Regex(
        "验证码|登录|好友请求|正在运行|消息免打扰|新消息|条新消息|下载完成|已连接|本期账单|应还款|最低还款"
    )

    fun isAllowedPackage(packageName: String): Boolean = packageName in ALLOWED_PACKAGES

    fun parse(
        packageName: String,
        title: String,
        text: String,
        bigText: String? = null,
        timestampMs: Long = System.currentTimeMillis()
    ): ParsedBillEvent? {
        if (!isAllowedPackage(packageName)) return null

        val fullText = listOfNotNull(title.trim(), bigText?.trim()?.ifEmpty { null } ?: text.trim())
            .filter { it.isNotEmpty() }
            .joinToString("\n")

        if (fullText.isEmpty() || blockedNoiseRegex.containsMatchIn(fullText)) return null

        if (packageName in smsNotificationPackages) {
            return BankSmsParser.parse(title, fullText, timestampMs)
        }

        return when {
            packageName == PKG_WECHAT -> parseWeChatNotification(title, fullText, timestampMs)
            packageName == PKG_ALIPAY -> parseAlipayNotification(fullText, timestampMs)
            packageName == PKG_UNIONPAY || bankAppPackages.containsKey(packageName) ->
                parseBankAppNotification(packageName, title, fullText, timestampMs)
            else -> null
        }
    }

    private fun parseWeChatNotification(
        title: String,
        fullText: String,
        timestampMs: Long
    ): ParsedBillEvent? {
        val isWeChatPay = title.contains("微信支付") ||
            fullText.contains("微信支付") ||
            fullText.contains("付款金额") ||
            fullText.contains("扣费金额") ||
            fullText.contains("消费金额") ||
            fullText.contains("支付成功") ||
            fullText.contains("扣费成功") ||
            fullText.contains("已存入零钱") ||
            (title.contains("服务通知") &&
                (fullText.contains("支付") || fullText.contains("扣费") || fullText.contains("付款")))
        if (!isWeChatPay) return null

        val amountCents = AmountExtractor.extractAmountCents(fullText) ?: return null
        val cleanedForDirection = fullText
            .replace("收款方", "")
            .replace("收款商户", "")
            .replace("收款人", "")
        val isIncome = cleanedForDirection.contains("收款") ||
            cleanedForDirection.contains("已存入零钱") ||
            cleanedForDirection.contains("收到")
        val type = if (isIncome) TransactionType.INCOME else TransactionType.EXPENSE

        val merchant = extractLabeledValue(fullText, listOf("收款方", "付款商家", "扣费商家", "商户", "付款给"))
            .ifEmpty { if (isIncome) "微信收款" else "微信支付" }
        val account = extractLabeledValue(fullText, listOf("支付方式", "付款方式"))
        val category = if (type == TransactionType.INCOME) {
            CategoryClassifier.classifyIncome("$merchant $fullText")
        } else {
            CategoryClassifier.classifyExpense("$merchant $fullText")
        }
        val excluded = CategoryClassifier.isBudgetExcluded(type, fullText)

        return ParsedBillEvent(
            type = type,
            amountCents = amountCents,
            merchant = merchant,
            categoryName = category,
            source = CaptureSource.WECHAT_NOTIFICATION,
            paymentAccount = account,
            rawSnippet = fullText.take(180),
            timestampMs = timestampMs,
            excludeFromBudget = excluded,
            isGenericGatewayMerchant = CategoryClassifier.isGenericGatewayMerchant(merchant),
            mentionsThirdPartyGateway = true
        )
    }

    private fun parseAlipayNotification(
        fullText: String,
        timestampMs: Long
    ): ParsedBillEvent? {
        val isBill = fullText.contains("付款") ||
            fullText.contains("支出") ||
            fullText.contains("收款") ||
            fullText.contains("消费") ||
            fullText.contains("扣款") ||
            fullText.contains("转入")
        if (!isBill) return null

        val amountCents = AmountExtractor.extractAmountCents(fullText) ?: return null
        val cleanedForDirection = fullText
            .replace("收款方", "")
            .replace("收款商户", "")
            .replace("收款人", "")
        val isIncome = cleanedForDirection.contains("收款") ||
            cleanedForDirection.contains("向你付款") ||
            cleanedForDirection.contains("转入") ||
            cleanedForDirection.contains("退款")
        val type = if (isIncome) TransactionType.INCOME else TransactionType.EXPENSE

        val merchant = extractLabeledValue(fullText, listOf("收款方", "付款给", "商户"))
            .ifEmpty {
                Regex("在([^消费支出]{2,20})(?:消费|付款)").find(fullText)?.groupValues?.getOrNull(1).orEmpty()
            }
            .ifEmpty { if (isIncome) "支付宝收款" else "支付宝消费" }

        val category = if (type == TransactionType.INCOME) {
            CategoryClassifier.classifyIncome("$merchant $fullText")
        } else {
            CategoryClassifier.classifyExpense("$merchant $fullText")
        }
        val excluded = CategoryClassifier.isBudgetExcluded(type, fullText)

        return ParsedBillEvent(
            type = type,
            amountCents = amountCents,
            merchant = merchant,
            categoryName = category,
            source = CaptureSource.ALIPAY_NOTIFICATION,
            paymentAccount = "",
            rawSnippet = fullText.take(180),
            timestampMs = timestampMs,
            excludeFromBudget = excluded,
            isGenericGatewayMerchant = CategoryClassifier.isGenericGatewayMerchant(merchant),
            mentionsThirdPartyGateway = true
        )
    }

    private fun parseBankAppNotification(
        packageName: String,
        title: String,
        fullText: String,
        timestampMs: Long
    ): ParsedBillEvent? {
        val hasExpense = fullText.contains("消费") ||
            fullText.contains("支出") ||
            fullText.contains("扣款") ||
            fullText.contains("付款") ||
            fullText.contains("支付") ||
            fullText.contains("转出")
        val hasIncome = fullText.contains("入账") ||
            fullText.contains("收入") ||
            fullText.contains("转入") ||
            fullText.contains("退款") ||
            fullText.contains("退回") ||
            fullText.contains("工资")
        if (!hasExpense && !hasIncome) return null

        val amountCents = AmountExtractor.extractAmountCents(fullText) ?: return null
        val isIncome = fullText.contains("退款") ||
            fullText.contains("退回") ||
            (hasIncome && !hasExpense)
        val type = if (isIncome) TransactionType.INCOME else TransactionType.EXPENSE

        val bankName = bankAppPackages[packageName]
            ?: if (packageName == PKG_UNIONPAY) "云闪付" else inferBankNameFromText(title, fullText)
        val tail = Regex("(?:尾号|卡号|\\*{2,})\\s*(\\d{4})").find(fullText)?.groupValues?.getOrNull(1).orEmpty()
        val account = listOf(bankName, if (tail.isNotEmpty()) "尾号$tail" else "")
            .filter { it.isNotEmpty() }
            .joinToString("")

        val subMerchant = extractLabeledValue(fullText, listOf("商户", "交易商户", "收款方"))
            .ifEmpty {
                when {
                    fullText.contains("财付通") -> "财付通"
                    fullText.contains("微信") -> "微信支付"
                    fullText.contains("支付宝") -> "支付宝"
                    else -> ""
                }
            }

        val mentionsGateway = CategoryClassifier.mentionsThirdPartyGateway(fullText)
        val isGenericGateway = subMerchant.isEmpty() || CategoryClassifier.isGenericGatewayMerchant(subMerchant)
        val displayMerchant = subMerchant.ifEmpty {
            if (account.isNotEmpty()) "${account}消费" else "银行卡通知"
        }
        val category = if (type == TransactionType.INCOME) {
            CategoryClassifier.classifyIncome("$displayMerchant $fullText")
        } else {
            CategoryClassifier.classifyExpense("$displayMerchant $fullText")
        }
        val excluded = CategoryClassifier.isBudgetExcluded(type, fullText)

        return ParsedBillEvent(
            type = type,
            amountCents = amountCents,
            merchant = displayMerchant,
            categoryName = category,
            source = CaptureSource.BANK_NOTIFICATION,
            paymentAccount = account,
            rawSnippet = fullText.take(180),
            timestampMs = timestampMs,
            excludeFromBudget = excluded,
            isGenericGatewayMerchant = isGenericGateway,
            mentionsThirdPartyGateway = mentionsGateway
        )
    }

    private fun inferBankNameFromText(title: String, fullText: String): String {
        val m = Regex("([\\u4e00-\\u9fa5]{2,8}银行)").find("$title $fullText")
        return m?.groupValues?.getOrNull(1).orEmpty()
    }

    private fun extractLabeledValue(text: String, labels: List<String>): String {
        for (label in labels) {
            val m = Regex("$label[：:为]?\\s*([^\\n\\r，。]{2,26})").find(text)
            if (m != null) {
                val candidate = m.groupValues[1].trim()
                if (AmountExtractor.extractExactStandaloneAmountCents(candidate) == null) {
                    return candidate
                }
            }
        }
        return ""
    }
}

package com.jianji.ledger.capture.ai

import com.jianji.ledger.capture.parser.AmountExtractor
import com.jianji.ledger.capture.parser.CategoryClassifier
import com.jianji.ledger.data.CsvCodec
import com.jianji.ledger.model.TransactionType

data class LocalAiBillVerdict(
    val isBill: Boolean,
    val type: TransactionType,
    val amountCents: Long,
    val merchant: String,
    val categoryName: String,
    val paymentAccount: String,
    val excludeFromBudget: Boolean
)

/**
 * Pure Kotlin prompt builder and strict JSON verdict validator for the on-device small model.
 * Uses no Android JSON dependencies so all edge cases are testable directly in JVM unit tests.
 */
object LocalAiBillParser {

    val EXPENSE_CATEGORIES = setOf(
        "餐饮", "交通", "购物", "娱乐", "住房", "通讯", "医疗", "学习", "旅行",
        "人情社交", "红包", "转账", "消费"
    )

    val INCOME_CATEGORIES = setOf(
        "工资", "奖金", "退款", "红包", "转账", "理财", "其他"
    )

    private val invalidMerchantMarkers = setOf(
        "未知", "未知商户", "暂无", "无", "null", "none", "unknown", "n/a"
    )

    fun buildPrompt(
        channelLabel: String,
        rawText: String,
        heroAmountHintCents: Long? = null
    ): String {
        val compactRaw = rawText
            .replace('\r', ' ')
            .lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .joinToString(" | ")
            .take(420)

        val heroHint = heroAmountHintCents
            ?.takeIf { it > 0L }
            ?.let { "\n屏幕最大字号金额提示: ${CsvCodec.formatCentsPlain(it)}" }
            .orEmpty()

        val systemPrompt =
            "你是手机本地记账解析器。请严格判断输入文本是否为一笔已完成的真实支付/转账/收款账单。" +
                "如果是营销广告、话费券/优惠券、折叠消息条数（如2条支付消息）、验证码、普通聊天、未付款确认页或账单汇总，一律返回 {\"is_bill\":false}。" +
                "只输出一行合法JSON，不要Markdown或解释。\n" +
                "是真实账单时格式: " +
                "{\"is_bill\":true,\"type\":\"expense|income|other\",\"amount\":\"数字\",\"merchant\":\"商户或对方\",\"category\":\"分类\",\"account\":\"账户\"}\n" +
                "支出category仅限: 餐饮,交通,购物,娱乐,住房,通讯,医疗,学习,旅行,人情社交,红包,转账,消费；" +
                "收入category仅限: 工资,奖金,退款,红包,转账,理财,其他。"

        val userPrompt = "来源: $channelLabel$heroHint\n原文: $compactRaw"

        return buildString {
            append("<|im_start|>system\n")
            append(systemPrompt)
            append("<|im_end|>\n<|im_start|>user\n")
            append(userPrompt)
            append("<|im_end|>\n<|im_start|>assistant\n")
        }
    }

    fun extractJsonFields(rawOutput: String): Map<String, String> {
        val start = rawOutput.indexOf('{')
        if (start < 0) return emptyMap()

        var inStr = false
        var escaped = false
        var depth = 0
        var end = -1
        for (i in start until rawOutput.length) {
            val c = rawOutput[i]
            if (escaped) {
                escaped = false
                continue
            }
            if (inStr) {
                if (c == '\\') {
                    escaped = true
                } else if (c == '"') {
                    inStr = false
                }
                continue
            }
            when (c) {
                '"' -> inStr = true
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) {
                        end = i
                        break
                    }
                }
            }
        }
        if (end <= start) return emptyMap()
        val body = rawOutput.substring(start + 1, end)

        val result = LinkedHashMap<String, String>()
        var idx = 0
        while (idx < body.length) {
            while (idx < body.length && (body[idx].isWhitespace() || body[idx] == ',')) idx++
            if (idx >= body.length || body[idx] != '"') {
                idx++
                continue
            }
            val (key, afterKey) = readJsonString(body, idx) ?: break
            idx = afterKey
            while (idx < body.length && body[idx].isWhitespace()) idx++
            if (idx >= body.length || body[idx] != ':') continue
            idx++
            while (idx < body.length && body[idx].isWhitespace()) idx++
            if (idx >= body.length) break

            if (body[idx] == '"') {
                val (value, afterVal) = readJsonString(body, idx) ?: break
                result[key] = value
                idx = afterVal
            } else {
                val valStart = idx
                while (idx < body.length && body[idx] != ',' && body[idx] != '}') idx++
                val token = body.substring(valStart, idx).trim()
                result[key] = token
            }
        }
        return result
    }

    private fun readJsonString(src: String, startQuoteIdx: Int): Pair<String, Int>? {
        if (startQuoteIdx >= src.length || src[startQuoteIdx] != '"') return null
        val sb = StringBuilder()
        var i = startQuoteIdx + 1
        var escaped = false
        while (i < src.length) {
            val c = src[i]
            if (escaped) {
                when (c) {
                    '"', '\\', '/' -> sb.append(c)
                    'n' -> sb.append('\n')
                    'r' -> sb.append('\r')
                    't' -> sb.append('\t')
                    else -> sb.append(c)
                }
                escaped = false
            } else if (c == '\\') {
                escaped = true
            } else if (c == '"') {
                return sb.toString() to (i + 1)
            } else {
                sb.append(c)
            }
            i++
        }
        return null
    }

    fun isCategoryValidForType(category: String, type: TransactionType): Boolean {
        val clean = category.trim()
        return when (type) {
            TransactionType.EXPENSE -> clean in EXPENSE_CATEGORIES
            TransactionType.INCOME -> clean in INCOME_CATEGORIES
            TransactionType.OTHER -> clean == "其他"
        }
    }

    fun parseAndValidateVerdict(
        llmOutput: String,
        rawText: String,
        heroAmountHintCents: Long? = null,
        requireUnambiguousAmount: Boolean = true
    ): LocalAiBillVerdict? {
        val fields = extractJsonFields(llmOutput)
        val isBillRaw = fields["is_bill"]?.trim()?.lowercase() ?: return null
        val isBill = when (isBillRaw) {
            "true" -> true
            "false" -> false
            else -> return null
        }

        if (!isBill) {
            return LocalAiBillVerdict(
                isBill = false,
                type = TransactionType.EXPENSE,
                amountCents = 0L,
                merchant = "",
                categoryName = "",
                paymentAccount = "",
                excludeFromBudget = false
            )
        }

        val amountRaw = fields["amount"]?.trim() ?: return null
        val cleanedAmount = amountRaw
            .removePrefix("¥")
            .removePrefix("￥")
            .removePrefix("RMB")
            .removePrefix("CNY")
            .trim()
        val amountCents = AmountExtractor.parseCents(cleanedAmount) ?: return null

        // Hard anti-hallucination check: AI cannot invent an amount absent from the source text/hero OCR box.
        val textAmounts = AmountExtractor.extractAllCandidateAmountsCents(rawText)
            .filter { it > 0L }
            .toSet()
        val heroAmount = heroAmountHintCents?.takeIf { it > 0L }

        if (heroAmount != null) {
            if (amountCents != heroAmount) return null
        } else {
            if (amountCents !in textAmounts) return null
            // Refuse ambiguous multi-amount AI fallback instead of guessing between original price/discount/paid.
            if (requireUnambiguousAmount && textAmounts.size != 1) return null
        }

        val type = when (fields["type"]?.trim()?.lowercase()) {
            "income", "收入" -> TransactionType.INCOME
            "other", "其他" -> TransactionType.OTHER
            else -> TransactionType.EXPENSE
        }

        val rawMerchant = fields["merchant"].orEmpty().trim()
        val merchant = if (
            rawMerchant.isBlank() ||
            rawMerchant.lowercase() in invalidMerchantMarkers
        ) {
            ""
        } else {
            rawMerchant.take(36)
        }

        val rawCategory = fields["category"].orEmpty().trim()
        val category = when (type) {
            TransactionType.INCOME -> {
                if (rawCategory in INCOME_CATEGORIES) rawCategory
                else CategoryClassifier.classifyIncome("$merchant $rawText")
            }
            TransactionType.OTHER -> "其他"
            TransactionType.EXPENSE -> {
                if (rawCategory in EXPENSE_CATEGORIES && rawCategory != "消费") rawCategory
                else {
                    val classified = CategoryClassifier.classifyExpense("$merchant $rawText")
                    if (rawCategory in EXPENSE_CATEGORIES && classified == "消费") rawCategory else classified
                }
            }
        }

        val rawAccount = fields["account"].orEmpty().trim()
        val account = if (rawAccount.lowercase() in invalidMerchantMarkers) "" else rawAccount.take(32)
        val excluded = CategoryClassifier.isBudgetExcluded(type, "$merchant $rawText")

        return LocalAiBillVerdict(
            isBill = true,
            type = type,
            amountCents = amountCents,
            merchant = merchant,
            categoryName = category,
            paymentAccount = account,
            excludeFromBudget = excluded
        )
    }
}

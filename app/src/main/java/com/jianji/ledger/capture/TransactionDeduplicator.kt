package com.jianji.ledger.capture

import com.jianji.ledger.capture.parser.CategoryClassifier
import com.jianji.ledger.model.CaptureSource
import com.jianji.ledger.model.ParsedBillEvent
import com.jianji.ledger.model.RecordStatus
import com.jianji.ledger.model.TransactionRecord
import kotlin.math.abs

data class DedupeCandidate(
    val id: Long,
    val isPending: Boolean,
    val record: TransactionRecord,
    val mentionsThirdPartyGateway: Boolean
)

sealed class DedupeDecision {
    data object DropDuplicate : DedupeDecision()
    data class MergeInto(
        val targetId: Long,
        val targetIsPending: Boolean,
        val mergedRecord: TransactionRecord,
        val upgradedMerchant: Boolean
    ) : DedupeDecision()

    data class CreateNew(val record: TransactionRecord) : DedupeDecision()
}

/**
 * Resolves cross-channel duplicates (WeChat / Alipay + Bank App notification + Bank SMS)
 * while preventing false merges across different merchants, brand sub-services, or bank cards.
 */
object TransactionDeduplicator {

    const val SAME_SOURCE_DEBOUNCE_MS = 8_000L
    const val CROSS_CHANNEL_WINDOW_MS = 90_000L
    const val GATEWAY_CROSS_CHANNEL_WINDOW_MS = 180_000L
    const val MAX_LOOKBACK_MS = GATEWAY_CROSS_CHANNEL_WINDOW_MS

    // Explicit card tail patterns guarded against 5-digit bank hotlines (e.g. 95555, 95588).
    private val cardTailPatterns = listOf(
        Regex("(?:尾号|末四位|卡号[^\\d]{0,6}|[*＊Xx]{2,})\\s*(?<!\\d)(\\d{4})(?!\\d)"),
        Regex("(?:储蓄卡|信用卡|借记卡|贷记卡|银行卡|银行)[^\\d]{0,6}[（(](?<!\\d)(\\d{4})(?!\\d)[）)]"),
        Regex("[（(](?<!\\d)(\\d{4})(?!\\d)[）)]")
    )

    private val bankNameRegex = Regex("([\\u4e00-\\u9fa5]{2,8}银行)")

    private val genericPlaceholders = setOf(
        "财付通", "微信支付", "微信", "微信收款", "微信转账", "微信红包", "微信收红包", "微信收转账",
        "支付宝", "支付宝消费", "支付宝付款", "支付宝转账", "支付宝收款",
        "银行卡支出", "银行卡通知", "银行入账", "快捷支付", "条码支付", "网上支付",
        "银联", "云闪付", "第三方支付", "消费", "支出", "收款"
    )

    private val branchSuffixRegex = Regex("(?:[（(][^）)]*(?:店|分店|专柜|餐厅|广场|中心)[）)]|[-－—][^\\s]{1,12}店)$")
    private val stripCharsRegex = Regex("[\\s·\\-_()（）\\[\\]【】.,，。'\"`]")

    private val merchantAliases = mapOf(
        "luckincoffee" to "瑞幸咖啡",
        "luckin" to "瑞幸咖啡",
        "starbucks" to "星巴克",
        "星巴克咖啡" to "星巴克",
        "mcdonalds" to "麦当劳",
        "kfc" to "肯德基",
        "didi" to "滴滴出行",
        "滴滴打车" to "滴滴出行",
        "meituanwaimai" to "美团外卖"
    )

    fun evaluate(
        incoming: ParsedBillEvent,
        candidates: List<DedupeCandidate>
    ): DedupeDecision {
        val matching = candidates
            .filter {
                it.record.type == incoming.type &&
                    it.record.amountCents == incoming.amountCents
            }
            .sortedWith(
                compareByDescending<DedupeCandidate> { cardTailsMatch(it.record.paymentAccount, incoming.paymentAccount) }
                    .thenByDescending { merchantsExplicitlyMatch(it.record.merchant, incoming.merchant) }
                    .thenBy { abs(it.record.timestampMs - incoming.timestampMs) }
            )

        for (candidate in matching) {
            val existing = candidate.record
            val deltaMs = abs(incoming.timestampMs - existing.timestampMs)
            val existingSources = existing.mergedSources.ifEmpty { listOf(existing.source) }

            // 1. Account conflict check: different card tails or different explicit bank names -> distinct transactions.
            if (hasAccountConflict(existing.paymentAccount, incoming.paymentAccount)) {
                continue
            }

            // 2. Concrete merchant conflict check: exact normalized identity only (no loose substring contains).
            if (hasConcreteMerchantConflict(existing.merchant, incoming.merchant)) {
                continue
            }

            // 3. Same exact capture channel within short debounce window -> duplicate UI/broadcast event.
            if (incoming.source in existingSources) {
                if (deltaMs <= SAME_SOURCE_DEBOUNCE_MS) {
                    return DedupeDecision.DropDuplicate
                }
                continue
            }

            // 4. Different channels: wallet <-> bank or bank notif <-> bank sms.
            val isWalletAndBankPair =
                (incoming.source.isThirdPartyWallet() && existingSources.any { it.isBankChannel() }) ||
                    (incoming.source.isBankChannel() && existingSources.any { it.isThirdPartyWallet() })

            val hasGatewayHint = incoming.mentionsThirdPartyGateway ||
                candidate.mentionsThirdPartyGateway ||
                existing.mentionsThirdPartyGateway

            if (isWalletAndBankPair) {
                val bankSide = if (incoming.source.isBankChannel()) incoming.merchant else existing.merchant
                val allowWalletBankMerge = hasGatewayHint ||
                    !isConcreteMerchant(bankSide) ||
                    merchantsExplicitlyMatch(existing.merchant, incoming.merchant)
                if (!allowWalletBankMerge) {
                    continue
                }
            }

            val windowMs = if (isWalletAndBankPair || hasGatewayHint) {
                GATEWAY_CROSS_CHANNEL_WINDOW_MS
            } else {
                CROSS_CHANNEL_WINDOW_MS
            }

            if (deltaMs <= windowMs) {
                if (existing.status == RecordStatus.CANCELLED) {
                    return DedupeDecision.DropDuplicate
                }
                val merged = mergeRecords(existing, incoming)
                val upgradedMerchant = merged.merchant != existing.merchant
                return DedupeDecision.MergeInto(
                    targetId = candidate.id,
                    targetIsPending = candidate.isPending,
                    mergedRecord = merged,
                    upgradedMerchant = upgradedMerchant
                )
            }
        }

        return DedupeDecision.CreateNew(
            TransactionRecord(
                type = incoming.type,
                amountCents = incoming.amountCents,
                categoryName = incoming.categoryName,
                merchant = incoming.merchant,
                source = incoming.source,
                mergedSources = listOf(incoming.source),
                paymentAccount = incoming.paymentAccount,
                timestampMs = incoming.timestampMs,
                excludeFromBudget = incoming.excludeFromBudget,
                rawSnippet = incoming.rawSnippet,
                mentionsThirdPartyGateway = incoming.mentionsThirdPartyGateway
            )
        )
    }

    fun isConcreteMerchant(merchant: String): Boolean {
        val clean = merchant.trim()
        if (clean.isEmpty()) return false
        if (genericPlaceholders.any { clean.equals(it, ignoreCase = true) }) return false
        if (CategoryClassifier.isGenericGatewayMerchant(clean)) return false
        if (clean.matches(Regex("^[\\u4e00-\\u9fa5]{2,8}银行(?:尾号\\d{4})?(?:消费|支出|入账)$"))) {
            return false
        }
        return true
    }

    fun normalizeMerchantName(raw: String): String {
        val trimmed = raw.trim().lowercase()
        if (trimmed.isEmpty()) return ""
        val withoutBranch = branchSuffixRegex.replace(trimmed, "")
        val compact = stripCharsRegex.replace(withoutBranch, "")
        return merchantAliases[compact] ?: compact
    }

    fun extractCardTail(account: String): String {
        for (pattern in cardTailPatterns) {
            val match = pattern.find(account)
            if (match != null) {
                return match.groupValues[1]
            }
        }
        return ""
    }

    internal fun hasConcreteMerchantConflict(m1: String, m2: String): Boolean {
        if (!isConcreteMerchant(m1) || !isConcreteMerchant(m2)) return false
        return !merchantsExplicitlyMatch(m1, m2)
    }

    private fun merchantsExplicitlyMatch(m1: String, m2: String): Boolean {
        if (!isConcreteMerchant(m1) || !isConcreteMerchant(m2)) return false
        val normA = normalizeMerchantName(m1)
        val normB = normalizeMerchantName(m2)
        return normA.isNotEmpty() && normA == normB
    }

    private fun hasAccountConflict(acc1: String, acc2: String): Boolean {
        val tail1 = extractCardTail(acc1)
        val tail2 = extractCardTail(acc2)
        if (tail1.isNotEmpty() && tail2.isNotEmpty() && tail1 != tail2) {
            return true
        }
        val bank1 = extractBankName(acc1)
        val bank2 = extractBankName(acc2)
        if (bank1.isNotEmpty() && bank2.isNotEmpty() && bank1 != bank2) {
            return true
        }
        return false
    }

    private fun cardTailsMatch(acc1: String, acc2: String): Boolean {
        val t1 = extractCardTail(acc1)
        val t2 = extractCardTail(acc2)
        return t1.isNotEmpty() && t1 == t2
    }

    private fun extractBankName(account: String): String =
        bankNameRegex.find(account)?.groupValues?.getOrNull(1).orEmpty()

    private fun mergeRecords(
        existing: TransactionRecord,
        incoming: ParsedBillEvent
    ): TransactionRecord {
        val existingGeneric = !isConcreteMerchant(existing.merchant)
        val incomingGeneric = incoming.isGenericGatewayMerchant || !isConcreteMerchant(incoming.merchant)

        val pickIncomingDetails = when {
            existingGeneric && !incomingGeneric -> true
            !existingGeneric && incomingGeneric -> false
            else -> incoming.source.priority > existing.source.priority
        }

        val chosenPrimarySource: CaptureSource =
            if (incoming.source.priority > existing.source.priority) incoming.source else existing.source

        val chosenMerchant = if (pickIncomingDetails && incoming.merchant.isNotBlank()) {
            incoming.merchant
        } else {
            existing.merchant.ifBlank { incoming.merchant }
        }

        val chosenCategory = if (pickIncomingDetails && incoming.categoryName != "消费") {
            incoming.categoryName
        } else if (existing.categoryName == "消费" && incoming.categoryName != "消费") {
            incoming.categoryName
        } else {
            existing.categoryName
        }

        val chosenAccount = when {
            existing.paymentAccount.isBlank() -> incoming.paymentAccount
            incoming.source.isBankChannel() &&
                extractCardTail(incoming.paymentAccount).isNotEmpty() &&
                extractCardTail(existing.paymentAccount).isEmpty() -> incoming.paymentAccount
            incoming.source.isBankChannel() &&
                incoming.paymentAccount.contains("尾号") &&
                !existing.paymentAccount.contains("尾号") -> incoming.paymentAccount
            incoming.paymentAccount.length > existing.paymentAccount.length -> incoming.paymentAccount
            else -> existing.paymentAccount
        }

        val mergedSources = (existing.mergedSources + existing.source + incoming.source).distinct()
        val combinedSnippet = listOf(existing.rawSnippet, incoming.rawSnippet)
            .filter { it.isNotBlank() }
            .distinct()
            .joinToString("\n---\n")
            .take(400)

        return existing.copy(
            categoryName = chosenCategory,
            merchant = chosenMerchant,
            source = chosenPrimarySource,
            mergedSources = mergedSources,
            paymentAccount = chosenAccount,
            excludeFromBudget = existing.excludeFromBudget || incoming.excludeFromBudget,
            rawSnippet = combinedSnippet,
            mentionsThirdPartyGateway = existing.mentionsThirdPartyGateway || incoming.mentionsThirdPartyGateway
        )
    }
}

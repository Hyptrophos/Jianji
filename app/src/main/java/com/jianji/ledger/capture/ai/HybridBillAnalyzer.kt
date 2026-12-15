package com.jianji.ledger.capture.ai

import android.content.Context
import com.jianji.ledger.capture.parser.AmountExtractor
import com.jianji.ledger.capture.parser.CategoryClassifier
import com.jianji.ledger.model.CaptureSource
import com.jianji.ledger.model.ParsedBillEvent

/**
 * Combines deterministic rule parsers with the optional offline small model:
 * - Rules remain the fast baseline and safe fallback.
 * - When enabled & imported, AI can veto false-positive promo/noise notifications,
 *   rescue unstructured bills missed by rules, and refine merchant + category.
 * - Hard amount guardrails forbid AI from inventing amounts not present in the source text.
 */
object HybridBillAnalyzer {

    data class HybridResult(
        val event: ParsedBillEvent?,
        val usedAi: Boolean,
        val aiNote: String,
        val elapsedMs: Long
    )

    fun refineOrFallbackBlocking(
        context: Context,
        channelLabel: String,
        source: CaptureSource,
        rawText: String,
        ruleEvent: ParsedBillEvent?,
        heroAmountHintCents: Long? = null,
        timestampMs: Long = System.currentTimeMillis(),
        allowFallbackWhenRuleNull: Boolean = true
    ): HybridResult {
        if (!LocalLlmEngine.isReady(context)) {
            return HybridResult(ruleEvent, usedAi = false, aiNote = "disabled", elapsedMs = 0L)
        }

        if (ruleEvent == null) {
            if (!allowFallbackWhenRuleNull) {
                return HybridResult(null, usedAi = false, aiNote = "fallback_disabled", elapsedMs = 0L)
            }
            val hasCandidateAmount = heroAmountHintCents != null ||
                AmountExtractor.extractAllCandidateAmountsCents(rawText).isNotEmpty()
            if (!hasCandidateAmount) {
                return HybridResult(null, usedAi = false, aiNote = "no_candidate_amount", elapsedMs = 0L)
            }
        }

        val startMs = System.currentTimeMillis()
        val prompt = LocalAiBillParser.buildPrompt(channelLabel, rawText, heroAmountHintCents)
        val (reply, err) = LocalLlmEngine.inferRawBlocking(context, prompt)
        val elapsed = (System.currentTimeMillis() - startMs).coerceAtLeast(0L)

        if (reply.isNullOrBlank()) {
            return HybridResult(ruleEvent, usedAi = false, aiNote = "ai_err:${err ?: "empty"}", elapsedMs = elapsed)
        }

        val verdict = LocalAiBillParser.parseAndValidateVerdict(
            llmOutput = reply,
            rawText = rawText,
            // For a rule-backed event, the deterministic parser anchors amount/type.
            // For AI-only fallback, require exact hero OCR match or single unambiguous amount.
            heroAmountHintCents = if (ruleEvent == null) heroAmountHintCents else null,
            requireUnambiguousAmount = ruleEvent == null
        ) ?: return HybridResult(ruleEvent, usedAi = true, aiNote = "ai_invalid_fallback", elapsedMs = elapsed)

        if (!verdict.isBill) {
            // Never let a probabilistic model veto a bill already accepted by strict rules.
            return if (ruleEvent != null) {
                HybridResult(ruleEvent, usedAi = true, aiNote = "ai_veto_ignored_rule_hit", elapsedMs = elapsed)
            } else {
                HybridResult(null, usedAi = true, aiNote = "ai_veto_non_bill", elapsedMs = elapsed)
            }
        }

        val merged = if (ruleEvent != null) {
            val finalMerchant = verdict.merchant.ifBlank { ruleEvent.merchant }
            val finalAccount = ruleEvent.paymentAccount.ifBlank { verdict.paymentAccount }
            val keepRuleGenericFlag = ruleEvent.isGenericGatewayMerchant &&
                CategoryClassifier.isGenericGatewayMerchant(finalMerchant)
            val safeCategory = verdict.categoryName.takeIf {
                it.isNotBlank() && LocalAiBillParser.isCategoryValidForType(it, ruleEvent.type)
            } ?: ruleEvent.categoryName
            ruleEvent.copy(
                // Keep deterministic parser's type, amount, and budget exclusion unchanged.
                merchant = finalMerchant,
                categoryName = safeCategory,
                paymentAccount = finalAccount,
                excludeFromBudget = ruleEvent.excludeFromBudget,
                isGenericGatewayMerchant = keepRuleGenericFlag
            )
        } else {
            val fallbackMerchant = verdict.merchant.ifBlank {
                when (source) {
                    CaptureSource.WECHAT_ACCESSIBILITY, CaptureSource.WECHAT_NOTIFICATION -> "微信账单"
                    CaptureSource.ALIPAY_ACCESSIBILITY, CaptureSource.ALIPAY_NOTIFICATION -> "支付宝账单"
                    else -> "银行动账"
                }
            }
            val mentionsGateway = source.isThirdPartyWallet() ||
                CategoryClassifier.mentionsThirdPartyGateway(rawText)
            ParsedBillEvent(
                type = verdict.type,
                amountCents = verdict.amountCents,
                merchant = fallbackMerchant,
                categoryName = verdict.categoryName,
                source = source,
                paymentAccount = verdict.paymentAccount,
                rawSnippet = rawText.replace('\n', ' ').trim().take(160),
                timestampMs = timestampMs,
                excludeFromBudget = verdict.excludeFromBudget,
                isGenericGatewayMerchant = CategoryClassifier.isGenericGatewayMerchant(fallbackMerchant),
                mentionsThirdPartyGateway = mentionsGateway
            )
        }

        return HybridResult(merged, usedAi = true, aiNote = "ai_ok", elapsedMs = elapsed)
    }
}

package com.jianji.ledger

import com.jianji.ledger.capture.ai.LocalAiBillParser
import com.jianji.ledger.model.TransactionType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalAiBillParserTest {

    @Test
    fun parsesValidJsonInsideMarkdownFenceAndValidatesAmountAgainstRawText() {
        val rawText = "淘宝闪购极速版 付款成功 ¥27.46 招商银行储蓄卡(3219)"
        val llmReply = """
            ```json
            {"is_bill":true,"type":"expense","amount":"27.46","merchant":"淘宝闪购极速版","category":"购物","account":"招商银行储蓄卡(3219)"}
            ```
        """.trimIndent()

        val verdict = LocalAiBillParser.parseAndValidateVerdict(llmReply, rawText)
        assertNotNull(verdict)
        assertTrue(verdict!!.isBill)
        assertEquals(TransactionType.EXPENSE, verdict.type)
        assertEquals(2746L, verdict.amountCents)
        assertEquals("淘宝闪购极速版", verdict.merchant)
        assertEquals("购物", verdict.categoryName)
        assertEquals("招商银行储蓄卡(3219)", verdict.paymentAccount)
    }

    @Test
    fun parsesNonBillRejectionVerdict() {
        val verdict = LocalAiBillParser.parseAndValidateVerdict(
            llmOutput = """{"is_bill": false}""",
            rawText = "支付宝：付款成功，送你6元话费券，点击领取"
        )
        assertNotNull(verdict)
        assertFalse(verdict!!.isBill)
    }

    @Test
    fun rejectsHallucinatedAmountAbsentFromSourceText() {
        val rawText = "淘宝闪购极速版 付款成功 ¥5.60"
        val hallucinated = """{"is_bill":true,"type":"expense","amount":"99.99","merchant":"淘宝闪购","category":"购物"}"""
        assertNull(LocalAiBillParser.parseAndValidateVerdict(hallucinated, rawText))
    }

    @Test
    fun rejectsAmbiguousMultiAmountAiFallback() {
        val rawText = "Original price ¥40.00 Discount ¥5.00 Paid ¥35.00"
        val reply = """{"is_bill":true,"type":"expense","amount":"35.00","merchant":"Shop","category":"购物"}"""
        assertNull(LocalAiBillParser.parseAndValidateVerdict(reply, rawText))
    }

    @Test
    fun heroOcrAmountMustMatchAiAmountExactly() {
        val rawText = "Original price ¥40.00 Discount ¥5.00 Paid ¥35.00"
        val wrong = """{"is_bill":true,"type":"expense","amount":"40.00","merchant":"Shop","category":"购物"}"""
        val correct = """{"is_bill":true,"type":"expense","amount":"35.00","merchant":"Shop","category":"购物"}"""
        assertNull(LocalAiBillParser.parseAndValidateVerdict(wrong, rawText, heroAmountHintCents = 3500L))
        assertEquals(
            3500L,
            LocalAiBillParser.parseAndValidateVerdict(
                correct, rawText, heroAmountHintCents = 3500L
            )?.amountCents
        )
    }

    @Test
    fun isCategoryValidForTypePreventsCrossTypeCategoryLeak() {
        assertTrue(LocalAiBillParser.isCategoryValidForType("餐饮", TransactionType.EXPENSE))
        assertFalse(LocalAiBillParser.isCategoryValidForType("工资", TransactionType.EXPENSE))
        assertTrue(LocalAiBillParser.isCategoryValidForType("工资", TransactionType.INCOME))
        assertFalse(LocalAiBillParser.isCategoryValidForType("餐饮", TransactionType.INCOME))
        assertTrue(LocalAiBillParser.isCategoryValidForType("其他", TransactionType.OTHER))
    }

    @Test
    fun rejectsInvalidOrIncompleteJsonOutputSafely() {
        assertNull(LocalAiBillParser.parseAndValidateVerdict("这不是JSON内容", "付款成功 ¥10.00"))
        assertNull(LocalAiBillParser.parseAndValidateVerdict("""{"type":"expense"}""", "付款成功 ¥10.00"))
    }
}

package com.jianji.ledger

import com.jianji.ledger.capture.parser.OcrLineBox
import com.jianji.ledger.capture.parser.WeChatAccessibilityParser
import com.jianji.ledger.capture.parser.WeChatOcrPolicy
import com.jianji.ledger.model.TransactionType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WeChatOcrPolicyTest {

    @Test
    fun restrictsOcrToPaymentAndResultWindowsOnly() {
        assertTrue(WeChatOcrPolicy.isOcrCandidateWindow("com.tencent.mm.framework.app.UIPageFragmentActivity"))
        assertTrue(WeChatOcrPolicy.isOcrCandidateWindow("com.tencent.mm.plugin.wallet_core.ui.WalletOrderInfoNewUI"))
        assertTrue(WeChatOcrPolicy.isOcrCandidateWindow("com.tencent.mm.plugin.remittance.ui.RemittanceResultUI"))
        assertTrue(WeChatOcrPolicy.isOcrCandidateWindow("com.tencent.mm.plugin.remittance.ui.RemittanceUI"))

        assertFalse(WeChatOcrPolicy.isOcrCandidateWindow(""))
        assertFalse(WeChatOcrPolicy.isOcrCandidateWindow("com.tencent.mm.ui.LauncherUI"))
        assertFalse(WeChatOcrPolicy.isOcrCandidateWindow("com.tencent.mm.ui.chatting.ChattingUI"))
        assertFalse(WeChatOcrPolicy.isOcrCandidateWindow("com.tencent.mm.plugin.sns.ui.SnsTimeLineUI"))
        assertFalse(WeChatOcrPolicy.isOcrCandidateWindow("com.tencent.mm.plugin.wallet.balance.ui.WalletBalanceDetailUI"))
        assertFalse(WeChatOcrPolicy.isOcrCandidateWindow("com.tencent.mm.plugin.wallet.ui.BillUI"))
        assertFalse(WeChatOcrPolicy.isOcrCandidateWindow("k2"))
    }

    @Test
    fun sortsSplitOcrBoxesInReadingOrderAndParsesPayment() {
        val boxes = listOf(
            OcrLineBox("完成", top = 1600, left = 420, height = 44),
            OcrLineBox("35.00", top = 425, left = 480, height = 60),
            OcrLineBox("¥", top = 430, left = 430, height = 40),
            OcrLineBox("支付成功", top = 210, left = 400, height = 44),
            OcrLineBox("瑞幸咖啡", top = 320, left = 410, height = 42),
            OcrLineBox("招商银行储蓄卡(1234)", top = 620, left = 410, height = 36)
        )

        val ordered = WeChatOcrPolicy.sortOcrLinesInReadingOrder(boxes)
        assertEquals(
            listOf("支付成功", "瑞幸咖啡", "¥", "35.00", "招商银行储蓄卡(1234)", "完成"),
            ordered
        )

        val parsed = WeChatAccessibilityParser.parse(
            "com.tencent.mm.framework.app.UIPageFragmentActivity",
            ordered
        )
        assertNotNull(parsed)
        assertEquals(TransactionType.EXPENSE, parsed!!.type)
        assertEquals(3500L, parsed.amountCents)
        assertEquals("瑞幸咖啡", parsed.merchant)
        assertEquals("招商银行储蓄卡(1234)", parsed.paymentAccount)
    }

    @Test
    fun pickHeroAmountCentsPrefersTallPaymentAmountOverSmallPromoText() {
        val boxes = listOf(
            OcrLineBox("17:32", top = 40, left = 60, height = 28),
            OcrLineBox("支付成功", top = 210, left = 400, height = 40),
            OcrLineBox("淘宝闪购", top = 300, left = 400, height = 42),
            OcrLineBox("优惠立减 ¥2.00", top = 360, left = 380, height = 30),
            OcrLineBox("¥6.00", top = 900, left = 200, height = 30),
            OcrLineBox("¥", top = 440, left = 390, height = 56),
            OcrLineBox("27.46", top = 430, left = 440, height = 96),
            OcrLineBox("¥192.52", top = 1400, left = 420, height = 32)
        )
        val hero = WeChatOcrPolicy.pickHeroAmountCents(boxes, imageHeight = 1600)
        assertEquals(2746L, hero)
    }
}

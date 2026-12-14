package com.jianji.ledger

import com.jianji.ledger.capture.parser.AlipayAccessibilityParser
import com.jianji.ledger.model.CaptureSource
import com.jianji.ledger.model.TransactionType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class AlipayAccessibilityParserTest {

    @Test
    fun parsesAlipayPaymentSuccessScreen() {
        val texts = listOf(
            "支付成功",
            "滴滴出行",
            "¥26.80",
            "付款方式",
            "花呗",
            "完成"
        )
        val parsed = AlipayAccessibilityParser.parse("com.alipay.mobile.PayResultActivity", texts)
        assertNotNull(parsed)
        assertEquals(TransactionType.EXPENSE, parsed!!.type)
        assertEquals(2680L, parsed.amountCents)
        assertEquals("滴滴出行", parsed.merchant)
        assertEquals("交通", parsed.categoryName)
        assertEquals(CaptureSource.ALIPAY_ACCESSIBILITY, parsed.source)
    }

    @Test
    fun rejectsAlipayBillHistoryScreen() {
        val texts = listOf("全部账单", "月度账单", "支付成功", "¥26.80")
        assertNull(AlipayAccessibilityParser.parse("com.alipay.mobile.bill.BillListActivity", texts))
    }

    @Test
    fun rejectsPrePaymentConfirmationScreenShowingPayToLabel() {
        val texts = listOf("付款给 楼下牛肉面", "¥18.00", "花呗", "确认付款")
        assertNull(AlipayAccessibilityParser.parse("com.alipay.mobile.PayConfirmActivity", texts))
    }

    @Test
    fun rejectsAlipayPaymentMessageFeedScreen() {
        val texts = listOf(
            "服务消息",
            "支付消息",
            "12月统计支出",
            "本月支出 ¥ 192.52",
            "淘宝闪购极速版",
            "付款成功",
            "¥ 5.60",
            "查看详情 >"
        )
        assertNull(AlipayAccessibilityParser.parse("com.alipay.mobile.MsgBoxActivity", texts))
    }

    @Test
    fun parsesSplitCurrencyAndSkipsDiscountNoise() {
        val texts = listOf(
            "付款成功",
            "立减 2.00 元",
            "淘宝闪购极速版",
            "¥",
            "27.46",
            "招商银行储蓄卡(3219)",
            "完成"
        )
        val parsed = AlipayAccessibilityParser.parse("com.alipay.mobile.PayResultActivity", texts)
        assertNotNull(parsed)
        assertEquals(2746L, parsed!!.amountCents)
        assertEquals("淘宝闪购极速版", parsed.merchant)
    }
}

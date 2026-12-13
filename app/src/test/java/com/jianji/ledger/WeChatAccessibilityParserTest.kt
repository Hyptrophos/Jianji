package com.jianji.ledger

import com.jianji.ledger.capture.parser.WeChatAccessibilityParser
import com.jianji.ledger.model.CaptureSource
import com.jianji.ledger.model.TransactionType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class WeChatAccessibilityParserTest {

    @Test
    fun parsesMerchantPaymentSuccessPage() {
        val texts = listOf(
            "支付成功",
            "瑞幸咖啡",
            "¥18.50",
            "付款方式",
            "招商银行储蓄卡(1234)",
            "完成"
        )
        val parsed = WeChatAccessibilityParser.parse(
            "com.tencent.mm.plugin.wallet_core.ui.WalletPayUI",
            texts,
            1_700_000_000_000L
        )
        assertNotNull(parsed)
        assertEquals(TransactionType.EXPENSE, parsed!!.type)
        assertEquals(1850L, parsed.amountCents)
        assertEquals("瑞幸咖啡", parsed.merchant)
        assertEquals("餐饮", parsed.categoryName)
        assertEquals("招商银行储蓄卡(1234)", parsed.paymentAccount)
        assertEquals(CaptureSource.WECHAT_ACCESSIBILITY, parsed.source)
    }

    @Test
    fun parsesIncomeTransferReceivedPage() {
        val texts = listOf(
            "已收款",
            "¥200.00",
            "已存入零钱",
            "转账时间",
            "2026-12-13 10:30"
        )
        val parsed = WeChatAccessibilityParser.parse(
            "com.tencent.mm.plugin.remittance.ui.RemittanceDetailUI",
            texts
        )
        assertNotNull(parsed)
        assertEquals(TransactionType.INCOME, parsed!!.type)
        assertEquals(20000L, parsed.amountCents)
    }

    @Test
    fun ignoresChatWindowHistoryListAndBillOrRefundDetails() {
        val chatTexts = listOf("张三", "按住 说话", "今天吃饭花了 ¥35.00", "发送")
        assertNull(WeChatAccessibilityParser.parse("com.tencent.mm.ui.chatting.ChattingUI", chatTexts))

        val billHistory = listOf("全部账单", "支付成功", "瑞幸咖啡", "¥18.50")
        assertNull(WeChatAccessibilityParser.parse("com.tencent.mm.plugin.wallet.ui.BillUI", billHistory))

        val billDetail = listOf("支付成功", "瑞幸咖啡", "-18.50", "交易单号", "4200002199999", "商户单号", "20261213001")
        assertNull(WeChatAccessibilityParser.parse("com.tencent.mm.plugin.remittance.ui.DetailUI", billDetail))

        val refundDetail = listOf("支付成功", "退款详情", "已退回招商银行", "¥18.50")
        assertNull(WeChatAccessibilityParser.parse("com.tencent.mm.plugin.wallet.ui.RefundUI", refundDetail))
    }

    @Test
    fun ignoresPrePaymentConfirmationAndRedPacketPrepareScreens() {
        val confirmPay = listOf("确认付款", "瑞幸咖啡", "¥18.50", "招商银行储蓄卡(1234)", "立即支付")
        assertNull(
            WeChatAccessibilityParser.parse(
                "com.tencent.mm.plugin.wallet_core.ui.WalletPayUI",
                confirmPay
            )
        )

        val prepareRedPacket = listOf("发红包", "单个金额", "¥50.00", "塞钱进红包")
        assertNull(
            WeChatAccessibilityParser.parse(
                "com.tencent.mm.plugin.luckymoney.ui.LuckyMoneyPrepareUI",
                prepareRedPacket
            )
        )
    }
}

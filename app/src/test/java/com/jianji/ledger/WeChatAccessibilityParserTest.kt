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

    @Test
    fun parsesSplitCurrencyLinesAndIntegerAmount() {
        val decimalTexts = listOf(
            "支付成功",
            "美团外卖",
            "¥",
            "35.00",
            "零钱",
            "完成"
        )
        val p1 = WeChatAccessibilityParser.parse("WalletOrderInfoNewUI", decimalTexts)
        assertNotNull(p1)
        assertEquals(3500L, p1!!.amountCents)
        assertEquals("美团外卖", p1.merchant)

        val intTexts = listOf(
            "支付成功",
            "楼下早餐店",
            "￥",
            "12",
            "完成"
        )
        val p2 = WeChatAccessibilityParser.parse("WalletOrderInfoNewUI", intTexts)
        assertNotNull(p2)
        assertEquals(1200L, p2!!.amountCents)
        assertEquals("楼下早餐店", p2.merchant)
    }

    @Test
    fun allowsSuccessScreenWithWeChatLedgerStatsAndSharePromo() {
        val texts = listOf(
            "支付成功",
            "瑞幸咖啡",
            "¥",
            "18.50",
            "微信记账本",
            "本周支出统计 ¥135.00",
            "发送给朋友",
            "完成"
        )
        val parsed = WeChatAccessibilityParser.parse("WalletOrderInfoNewUI", texts)
        assertNotNull(parsed)
        assertEquals(TransactionType.EXPENSE, parsed!!.type)
        assertEquals(1850L, parsed.amountCents)
        assertEquals("瑞幸咖啡", parsed.merchant)
    }

    @Test
    fun ignoresDiscountAmountBeforeActualPaidAmount() {
        val texts = listOf(
            "支付成功",
            "立减2.00元",
            "全家便利店",
            "¥",
            "35.00",
            "招商银行信用卡(5678)",
            "完成"
        )
        val parsed = WeChatAccessibilityParser.parse("WalletOrderInfoNewUI", texts)
        assertNotNull(parsed)
        assertEquals(3500L, parsed!!.amountCents)
        assertEquals("全家便利店", parsed.merchant)
    }

    @Test
    fun parsesTerminalTransferWaitAndPayCompletePhrasesAsExpense() {
        val waitConfirm = listOf(
            "待张三确认收款",
            "¥",
            "88.00",
            "转账",
            "完成"
        )
        val p1 = WeChatAccessibilityParser.parse("RemittanceResultUI", waitConfirm)
        assertNotNull(p1)
        assertEquals(TransactionType.EXPENSE, p1!!.type)
        assertEquals(8800L, p1.amountCents)

        val payDone = listOf(
            "支付完成",
            "星巴克",
            "¥42.00",
            "完成"
        )
        val p2 = WeChatAccessibilityParser.parse("WalletPaidOrderUI", payDone)
        assertNotNull(p2)
        assertEquals(TransactionType.EXPENSE, p2!!.type)
        assertEquals(4200L, p2.amountCents)
        assertEquals("星巴克", p2.merchant)
    }

    @Test
    fun parsesShortWaitConfirmOtherPartyReceivedAndSkipsOriginalPrice() {
        val waitReceive = listOf(
            "待张三收款",
            "¥10.00",
            "完成"
        )
        val p1 = WeChatAccessibilityParser.parse("UIPageFragmentActivity", waitReceive)
        assertNotNull(p1)
        assertEquals(TransactionType.EXPENSE, p1!!.type)
        assertEquals(1000L, p1.amountCents)

        val receivedByOther = listOf(
            "对方已收款",
            "¥66.00",
            "完成"
        )
        val p2 = WeChatAccessibilityParser.parse("UIPageFragmentActivity", receivedByOther)
        assertNotNull(p2)
        assertEquals(TransactionType.EXPENSE, p2!!.type)
        assertEquals(6600L, p2.amountCents)

        val withOriginalPrice = listOf(
            "支付成功",
            "原价 ¥40.00",
            "麦当劳",
            "¥35.00",
            "完成"
        )
        val p3 = WeChatAccessibilityParser.parse("WalletOrderInfoNewUI", withOriginalPrice)
        assertNotNull(p3)
        assertEquals(3500L, p3!!.amountCents)
        assertEquals("麦当劳", p3.merchant)
    }

    @Test
    fun parsesEnglishWeChatTransferMerchantPaymentAndIncomeAndRejectsWalletOrConfirm() {
        // Exact OCR sequence captured from user's Xiaomi 17 Max English WeChat
        val realDeviceTransfer = listOf(
            "13:00 )",
            "元谋人",
            "12:44",
            "¥0.01",
            "You've made a trans.",
            "Payment success"
        )
        val t1 = WeChatAccessibilityParser.parse("UIPageFragmentActivity", realDeviceTransfer)
        assertNotNull(t1)
        assertEquals(TransactionType.EXPENSE, t1!!.type)
        assertEquals(1L, t1.amountCents)
        assertEquals("元谋人", t1.merchant)
        assertEquals("转账", t1.categoryName)

        // English merchant payment
        val merchantPay = listOf(
            "Payment successful",
            "Luckin Coffee",
            "¥18.50",
            "Payment Method",
            "CMB Debit Card(1234)",
            "Done"
        )
        val t2 = WeChatAccessibilityParser.parse("UIPageFragmentActivity", merchantPay)
        assertNotNull(t2)
        assertEquals(TransactionType.EXPENSE, t2!!.type)
        assertEquals(1850L, t2.amountCents)
        assertEquals("Luckin Coffee", t2.merchant)
        assertEquals("餐饮", t2.categoryName)
        assertEquals("CMB Debit Card(1234)", t2.paymentAccount)

        // English Wallet & Pre-payment transfer screen MUST return null
        val walletLines = listOf("13:00", "Wallet", "Balance", "¥27", "Bank Cards", "Relative Cards")
        assertNull(WeChatAccessibilityParser.parse("UIPageFragmentActivity", walletLines))

        val preTransferLines = listOf("13:00", "Transfer to 元谋人(*源)", "Weixin ID: KEV2846579", "Transfer amount", "¥0.01")
        assertNull(WeChatAccessibilityParser.parse("UIPageFragmentActivity", preTransferLines))

        // English income
        val incomeLines = listOf("Money received", "¥50.00", "Deposited to Balance")
        val t3 = WeChatAccessibilityParser.parse("UIPageFragmentActivity", incomeLines)
        assertNotNull(t3)
        assertEquals(TransactionType.INCOME, t3!!.type)
        assertEquals(5000L, t3.amountCents)
    }

    @Test
    fun extractsRecipientAndTransferCategoryFromEnglishAwaitingScreen() {
        val lines = listOf(
            "Payment successful",
            "¥0.01",
            "Awaiting 元谋人 to accept",
            "Payment Method",
            "Balance",
            "Done"
        )
        val parsed = WeChatAccessibilityParser.parse("UIPageFragmentActivity", lines)
        assertNotNull(parsed)
        assertEquals(TransactionType.EXPENSE, parsed!!.type)
        assertEquals(1L, parsed.amountCents)
        assertEquals("元谋人", parsed.merchant)
        assertEquals("转账", parsed.categoryName)
    }
}

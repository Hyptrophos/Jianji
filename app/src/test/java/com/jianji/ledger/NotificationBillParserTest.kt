package com.jianji.ledger

import com.jianji.ledger.capture.parser.NotificationBillParser
import com.jianji.ledger.model.CaptureSource
import com.jianji.ledger.model.TransactionType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationBillParserTest {

    @Test
    fun parsesWeChatPayNotification() {
        val parsed = NotificationBillParser.parse(
            packageName = "com.tencent.mm",
            title = "微信支付",
            text = "微信支付：付款金额35.00元，收款方：美团外卖",
            bigText = null
        )
        assertNotNull(parsed)
        assertEquals(TransactionType.EXPENSE, parsed!!.type)
        assertEquals(3500L, parsed.amountCents)
        assertEquals("美团外卖", parsed.merchant)
        assertEquals("餐饮", parsed.categoryName)
        assertEquals(CaptureSource.WECHAT_NOTIFICATION, parsed.source)
    }

    @Test
    fun parsesBankAppNotificationWithThirdPartyGateway() {
        val parsed = NotificationBillParser.parse(
            packageName = "com.cmbchina.pb",
            title = "招商银行动账通知",
            text = "您尾号1234的卡片通过财付通消费人民币35.00元，可用余额965.00元",
            bigText = null
        )
        assertNotNull(parsed)
        assertEquals(3500L, parsed!!.amountCents)
        assertEquals("招商银行尾号1234", parsed.paymentAccount)
        assertEquals(CaptureSource.BANK_NOTIFICATION, parsed.source)
        assertTrue(parsed.mentionsThirdPartyGateway)
    }

    @Test
    fun parsesXiaomiMmsFallbackNotification() {
        val parsed = NotificationBillParser.parse(
            packageName = "com.android.mms",
            title = "95555",
            text = "【招商银行】您尾号1234卡12月13日消费人民币42.50元，余额1000.00元。",
            bigText = null
        )
        assertNotNull(parsed)
        assertEquals(4250L, parsed!!.amountCents)
        assertEquals(CaptureSource.BANK_SMS, parsed.source)
    }

    @Test
    fun ignoresChatMessageFromWeChat() {
        val parsed = NotificationBillParser.parse(
            packageName = "com.tencent.mm",
            title = "张三",
            text = "我转了50元给你",
            bigText = null
        )
        assertNull(parsed)
    }

    @Test
    fun rejectsSpoofedBankNotificationFromNonWhitelistedApp() {
        val spoofedFromQq = NotificationBillParser.parse(
            packageName = "com.tencent.mobileqq",
            title = "招商银行动账通知",
            text = "【招商银行】您尾号1234卡消费人民币50.00元，可用余额1000.00元。",
            bigText = null
        )
        assertNull(spoofedFromQq)

        val spoofedFromTelegram = NotificationBillParser.parse(
            packageName = "org.telegram.messenger",
            title = "银行提醒",
            text = "您尾号8888卡消费RMB 120.00元",
            bigText = null
        )
        assertNull(spoofedFromTelegram)
    }

    @Test
    fun creditCardExpenseNotificationMentioningFuturePostingStaysExpense() {
        val parsed = NotificationBillParser.parse(
            packageName = "com.cmbchina.pb",
            title = "招商银行动账通知",
            text = "您尾号1234信用卡消费人民币35.00元，预计明日入账",
            bigText = null
        )
        assertNotNull(parsed)
        assertEquals(TransactionType.EXPENSE, parsed!!.type)
        assertEquals(3500L, parsed.amountCents)
    }

    @Test
    fun parsesWeChatAutoDeductAndServiceNotificationVoucher() {
        val autoDeduct = NotificationBillParser.parse(
            packageName = "com.tencent.mm",
            title = "微信支付",
            text = "扣费成功，扣费金额12.00元，扣费商家：高德打车",
            bigText = null
        )
        assertNotNull(autoDeduct)
        assertEquals(TransactionType.EXPENSE, autoDeduct!!.type)
        assertEquals(1200L, autoDeduct.amountCents)
        assertEquals("高德打车", autoDeduct.merchant)

        val serviceNotice = NotificationBillParser.parse(
            packageName = "com.tencent.mm",
            title = "服务通知",
            text = "微信支付凭证：向瑞幸咖啡支付人民币29.00元",
            bigText = null
        )
        assertNotNull(serviceNotice)
        assertEquals(TransactionType.EXPENSE, serviceNotice!!.type)
        assertEquals(2900L, serviceNotice.amountCents)
    }

    @Test
    fun rejectsAlipayPromoBareIntegersAndFoldedMessageCounts() {
        assertNull(
            NotificationBillParser.parse(
                packageName = "com.eg.android.AlipayGphone",
                title = "支付宝",
                text = "付款成功，送你6元话费券，点击领取",
                bigText = null
            )
        )
        assertNull(
            NotificationBillParser.parse(
                packageName = "com.eg.android.AlipayGphone",
                title = "支付宝",
                text = "2条支付消息",
                bigText = null
            )
        )
        assertNull(
            NotificationBillParser.parse(
                packageName = "com.eg.android.AlipayGphone",
                title = "支付宝",
                text = "付款成功，获得6个积分奖励",
                bigText = null
            )
        )
        assertNull(
            NotificationBillParser.parse(
                packageName = "com.eg.android.AlipayGphone",
                title = "支付宝",
                text = "付款方式：招商银行(3219)",
                bigText = null
            )
        )
    }

    @Test
    fun parsesRealAlipayNotificationUsingMerchantTitle() {
        val parsed = NotificationBillParser.parse(
            packageName = "com.eg.android.AlipayGphone",
            title = "淘宝闪购极速版",
            text = "付款成功 ¥5.60",
            bigText = null
        )
        assertNotNull(parsed)
        assertEquals(TransactionType.EXPENSE, parsed!!.type)
        assertEquals(560L, parsed.amountCents)
        assertEquals("淘宝闪购极速版", parsed.merchant)
        assertEquals("购物", parsed.categoryName)
    }

    @Test
    fun identifiesCommonAiFallbackNoiseWithoutBlockingSingleAlipayPayTitle() {
        assertTrue(NotificationBillParser.isAiFallbackNoise("微信支付 2条支付消息"))
        assertTrue(NotificationBillParser.isAiFallbackNoise("支付宝：送你6元话费券，点击领取"))
        assertTrue(NotificationBillParser.isAiFallbackNoise("Monthly statement available"))
        assertFalse(NotificationBillParser.isAiFallbackNoise("支付消息\n淘宝闪购极速版 付款成功 ¥5.60"))
        assertFalse(NotificationBillParser.isAiFallbackNoise("微信支付 付款成功 ¥18.50 商户：咖啡店"))
    }
}

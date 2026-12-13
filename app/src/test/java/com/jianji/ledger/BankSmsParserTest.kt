package com.jianji.ledger

import com.jianji.ledger.capture.parser.BankSmsParser
import com.jianji.ledger.model.TransactionType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BankSmsParserTest {

    @Test
    fun extractsExpenseAndIgnoresAccountBalance() {
        val sms = "【招商银行】您尾号1234的储蓄卡12月13日10:36快捷支付（财付通-瑞幸咖啡）支出人民币35.00元，可用余额1,280.50元。"
        val parsed = BankSmsParser.parse("95555", sms)
        assertNotNull(parsed)
        assertEquals(TransactionType.EXPENSE, parsed!!.type)
        assertEquals(3500L, parsed.amountCents)
        assertEquals("招商银行尾号1234", parsed.paymentAccount)
        assertEquals("瑞幸咖啡", parsed.merchant)
        assertEquals("餐饮", parsed.categoryName)
        assertTrue(parsed.mentionsThirdPartyGateway)
    }

    @Test
    fun extractsCreditCardExpenseWithGenericGateway() {
        val sms = "【中国建设银行】您尾号8899的龙卡信用卡12月13日消费人民币128.80元（微信支付），当前可用额度20000.00元。"
        val parsed = BankSmsParser.parse("95533", sms)
        assertNotNull(parsed)
        assertEquals(TransactionType.EXPENSE, parsed!!.type)
        assertEquals(12880L, parsed.amountCents)
        assertEquals("建设银行尾号8899", parsed.paymentAccount)
        assertTrue(parsed.mentionsThirdPartyGateway)
    }

    @Test
    fun extractsSalaryIncomeSms() {
        val sms = "【工商银行】您尾号4321卡12月13日09:00工资收入人民币8,500.00元，余额15,200.00元。"
        val parsed = BankSmsParser.parse("95588", sms)
        assertNotNull(parsed)
        assertEquals(TransactionType.INCOME, parsed!!.type)
        assertEquals(850000L, parsed.amountCents)
        assertEquals("工资", parsed.categoryName)
    }

    @Test
    fun ignoresVerificationCodeMarketingAndStatementSummaries() {
        val otp = "【招商银行】您的验证码是482910，切勿泄露给他人，涉及消费100元请核实。"
        assertNull(BankSmsParser.parse("95555", otp))

        val promo = "【广发银行】信用卡消费分期邀请：额度提升至50000元！"
        assertNull(BankSmsParser.parse("95508", promo))

        val billSummary = "【招商银行】您尾号1234信用卡本期账单已出，账单金额人民币3280.00元，最低还款328.00元，请按时还款。"
        assertNull(BankSmsParser.parse("95555", billSummary))

        val repaymentReminder = "【交通银行】提醒：您尾号6688信用卡最后还款日即将到期，本期应还款人民币1500.00元。"
        assertNull(BankSmsParser.parse("95559", repaymentReminder))
    }
}

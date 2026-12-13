package com.jianji.ledger

import com.jianji.ledger.data.CsvCodec
import com.jianji.ledger.model.CaptureSource
import com.jianji.ledger.model.TransactionRecord
import com.jianji.ledger.model.TransactionType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CsvCodecTest {

    @Test
    fun roundTripsEscapedMerchantAndNotes() {
        val original = listOf(
            TransactionRecord(
                id = 1L,
                type = TransactionType.EXPENSE,
                amountCents = 3590L,
                categoryName = "餐饮",
                merchant = "咖啡,小馆 \"A\"",
                note = "拿铁",
                source = CaptureSource.WECHAT_ACCESSIBILITY,
                paymentAccount = "招商银行尾号1234",
                timestampMs = 1_765_600_000_000L,
                excludeFromBudget = false
            )
        )
        val csv = CsvCodec.encode(original)
        assertTrue(csv.startsWith("\uFEFF"))
        val decoded = CsvCodec.decode(csv)
        assertEquals(1, decoded.size)
        assertEquals(3590L, decoded[0].amountCents)
        assertEquals("餐饮", decoded[0].categoryName)
        assertEquals("咖啡,小馆 \"A\"", decoded[0].merchant)
        assertEquals("招商银行尾号1234", decoded[0].paymentAccount)
    }
}

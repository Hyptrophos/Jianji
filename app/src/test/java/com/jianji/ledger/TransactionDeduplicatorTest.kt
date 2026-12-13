package com.jianji.ledger

import com.jianji.ledger.capture.DedupeCandidate
import com.jianji.ledger.capture.DedupeDecision
import com.jianji.ledger.capture.TransactionDeduplicator
import com.jianji.ledger.model.CaptureSource
import com.jianji.ledger.model.ParsedBillEvent
import com.jianji.ledger.model.RecordStatus
import com.jianji.ledger.model.TransactionRecord
import com.jianji.ledger.model.TransactionType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TransactionDeduplicatorTest {

    private fun makeWeChatEvent(t: Long) = ParsedBillEvent(
        type = TransactionType.EXPENSE,
        amountCents = 3500L,
        merchant = "瑞幸咖啡",
        categoryName = "餐饮",
        source = CaptureSource.WECHAT_ACCESSIBILITY,
        paymentAccount = "招商银行(1234)",
        timestampMs = t,
        mentionsThirdPartyGateway = true
    )

    private fun makeBankNotifEvent(t: Long) = ParsedBillEvent(
        type = TransactionType.EXPENSE,
        amountCents = 3500L,
        merchant = "财付通",
        categoryName = "消费",
        source = CaptureSource.BANK_NOTIFICATION,
        paymentAccount = "招商银行尾号1234",
        timestampMs = t,
        isGenericGatewayMerchant = true,
        mentionsThirdPartyGateway = true
    )

    private fun makeBankSmsEvent(t: Long) = ParsedBillEvent(
        type = TransactionType.EXPENSE,
        amountCents = 3500L,
        merchant = "财付通",
        categoryName = "消费",
        source = CaptureSource.BANK_SMS,
        paymentAccount = "招商银行 95555 尾号1234",
        timestampMs = t,
        isGenericGatewayMerchant = true,
        mentionsThirdPartyGateway = true
    )

    @Test
    fun allSixArrivalPermutationsMergeIntoSingleRichRecord() {
        val t0 = 1_700_000_000_000L
        val events = listOf(
            makeWeChatEvent(t0),
            makeBankNotifEvent(t0 + 4_000L),
            makeBankSmsEvent(t0 + 95_000L)
        )
        val permutations = listOf(
            listOf(0, 1, 2),
            listOf(0, 2, 1),
            listOf(1, 0, 2),
            listOf(1, 2, 0),
            listOf(2, 0, 1),
            listOf(2, 1, 0)
        )

        for (perm in permutations) {
            val records = mutableListOf<TransactionRecord>()
            for (idx in perm) {
                val ev = events[idx]
                val candidates = records.mapIndexed { i, r ->
                    DedupeCandidate((i + 1).toLong(), isPending = true, record = r, mentionsThirdPartyGateway = r.mentionsThirdPartyGateway)
                }
                when (val d = TransactionDeduplicator.evaluate(ev, candidates)) {
                    is DedupeDecision.CreateNew -> records.add(d.record.copy(id = (records.size + 1).toLong()))
                    is DedupeDecision.MergeInto -> {
                        val pos = d.targetId.toInt() - 1
                        records[pos] = d.mergedRecord.copy(id = d.targetId)
                    }
                    is DedupeDecision.DropDuplicate -> Unit
                }
            }
            assertEquals("Permutation $perm should produce 1 record", 1, records.size)
            assertEquals("瑞幸咖啡", records[0].merchant)
            assertEquals("餐饮", records[0].categoryName)
            assertTrue(records[0].paymentAccount.contains("1234"))
            assertEquals(3, records[0].mergedSources.distinct().size)
        }
    }

    @Test
    fun cardTailExtractorIgnores5DigitBankHotline() {
        assertEquals("1234", TransactionDeduplicator.extractCardTail("招商银行 95555 尾号1234"))
        assertEquals("1234", TransactionDeduplicator.extractCardTail("招商银行储蓄卡(1234)"))
        assertEquals("8899", TransactionDeduplicator.extractCardTail("卡号****8899"))
        assertEquals("", TransactionDeduplicator.extractCardTail("招商银行 95555"))
    }

    @Test
    fun sameTailDifferentBankDoesNotMergeWhileMissingTailMerges() {
        val t0 = 1_700_000_000_000L
        val cmb = TransactionRecord(
            id = 1L,
            type = TransactionType.EXPENSE,
            amountCents = 5000L,
            categoryName = "消费",
            merchant = "财付通",
            source = CaptureSource.BANK_NOTIFICATION,
            mergedSources = listOf(CaptureSource.BANK_NOTIFICATION),
            paymentAccount = "招商银行尾号1234",
            timestampMs = t0,
            mentionsThirdPartyGateway = true
        )
        val ccbSameTail = ParsedBillEvent(
            type = TransactionType.EXPENSE,
            amountCents = 5000L,
            merchant = "财付通",
            categoryName = "消费",
            source = CaptureSource.BANK_SMS,
            paymentAccount = "建设银行尾号1234",
            timestampMs = t0 + 3_000L,
            isGenericGatewayMerchant = true,
            mentionsThirdPartyGateway = true
        )
        assertTrue(
            TransactionDeduplicator.evaluate(
                ccbSameTail,
                listOf(DedupeCandidate(1L, isPending = false, record = cmb, mentionsThirdPartyGateway = true))
            ) is DedupeDecision.CreateNew
        )

        val wechatNoTail = ParsedBillEvent(
            type = TransactionType.EXPENSE,
            amountCents = 5000L,
            merchant = "星巴克",
            categoryName = "餐饮",
            source = CaptureSource.WECHAT_ACCESSIBILITY,
            paymentAccount = "零钱通",
            timestampMs = t0 + 2_000L,
            mentionsThirdPartyGateway = true
        )
        assertTrue(
            TransactionDeduplicator.evaluate(
                wechatNoTail,
                listOf(DedupeCandidate(1L, isPending = false, record = cmb, mentionsThirdPartyGateway = true))
            ) is DedupeDecision.MergeInto
        )
    }

    @Test
    fun tightMerchantNormalizationPreventsSubstringFalseMergeAndAllowsBranchAlias() {
        val t0 = 1_700_000_000_000L

        // "京东" vs "京东金融" must NOT merge
        val jd = TransactionRecord(
            id = 10L,
            type = TransactionType.EXPENSE,
            amountCents = 9900L,
            categoryName = "购物",
            merchant = "京东",
            source = CaptureSource.WECHAT_ACCESSIBILITY,
            mergedSources = listOf(CaptureSource.WECHAT_ACCESSIBILITY),
            timestampMs = t0,
            mentionsThirdPartyGateway = true
        )
        val jdFinance = ParsedBillEvent(
            type = TransactionType.EXPENSE,
            amountCents = 9900L,
            merchant = "京东金融",
            categoryName = "理财",
            source = CaptureSource.ALIPAY_ACCESSIBILITY,
            timestampMs = t0 + 10_000L,
            mentionsThirdPartyGateway = true
        )
        assertTrue(
            TransactionDeduplicator.evaluate(
                jdFinance,
                listOf(DedupeCandidate(10L, isPending = false, record = jd, mentionsThirdPartyGateway = true))
            ) is DedupeDecision.CreateNew
        )

        // "美团" vs "美团买菜" must NOT merge
        val meituan = jd.copy(id = 11L, merchant = "美团", categoryName = "餐饮")
        val meituanMaicai = jdFinance.copy(merchant = "美团买菜", categoryName = "购物")
        assertTrue(
            TransactionDeduplicator.evaluate(
                meituanMaicai,
                listOf(DedupeCandidate(11L, isPending = false, record = meituan, mentionsThirdPartyGateway = true))
            ) is DedupeDecision.CreateNew
        )

        // "瑞幸咖啡" vs "瑞幸咖啡(中关村店)" SHOULD merge
        val luckin = jd.copy(id = 12L, merchant = "瑞幸咖啡", categoryName = "餐饮")
        val luckinBranch = ParsedBillEvent(
            type = TransactionType.EXPENSE,
            amountCents = 9900L,
            merchant = "瑞幸咖啡(中关村店)",
            categoryName = "餐饮",
            source = CaptureSource.BANK_NOTIFICATION,
            timestampMs = t0 + 5_000L,
            mentionsThirdPartyGateway = true
        )
        assertTrue(
            TransactionDeduplicator.evaluate(
                luckinBranch,
                listOf(DedupeCandidate(12L, isPending = false, record = luckin, mentionsThirdPartyGateway = true))
            ) is DedupeDecision.MergeInto
        )
    }

    @Test
    fun sameAmountDifferentConcreteMerchantsDoNotMerge() {
        val t0 = 1_700_000_000_000L
        val coffee = TransactionRecord(
            id = 1L,
            type = TransactionType.EXPENSE,
            amountCents = 3500L,
            categoryName = "餐饮",
            merchant = "瑞幸咖啡",
            source = CaptureSource.WECHAT_ACCESSIBILITY,
            mergedSources = listOf(CaptureSource.WECHAT_ACCESSIBILITY),
            timestampMs = t0,
            mentionsThirdPartyGateway = true
        )
        val convenienceStore = ParsedBillEvent(
            type = TransactionType.EXPENSE,
            amountCents = 3500L,
            merchant = "全家便利店",
            categoryName = "餐饮",
            source = CaptureSource.ALIPAY_ACCESSIBILITY,
            timestampMs = t0 + 25_000L,
            mentionsThirdPartyGateway = true
        )
        val decision = TransactionDeduplicator.evaluate(
            convenienceStore,
            listOf(DedupeCandidate(1L, isPending = false, record = coffee, mentionsThirdPartyGateway = true))
        )
        assertTrue("Different concrete merchants must NOT merge", decision is DedupeDecision.CreateNew)
    }

    @Test
    fun dropsTrailingSmsWhenUserAlreadyCancelledWeChatRecord() {
        val t0 = 1_700_000_000_000L
        val cancelledWeChat = TransactionRecord(
            id = 3L,
            type = TransactionType.EXPENSE,
            amountCents = 3500L,
            categoryName = "餐饮",
            merchant = "瑞幸咖啡",
            source = CaptureSource.WECHAT_ACCESSIBILITY,
            mergedSources = listOf(CaptureSource.WECHAT_ACCESSIBILITY),
            paymentAccount = "招商银行(1234)",
            timestampMs = t0,
            status = RecordStatus.CANCELLED,
            mentionsThirdPartyGateway = true
        )
        val trailingSms = makeBankSmsEvent(t0 + 20_000L)
        val decision = TransactionDeduplicator.evaluate(
            trailingSms,
            listOf(DedupeCandidate(3L, isPending = false, record = cancelledWeChat, mentionsThirdPartyGateway = true))
        )
        assertTrue("Trailing SMS for a cancelled bill must be dropped", decision is DedupeDecision.DropDuplicate)
    }

    @Test
    fun dropsSameSourceDuplicateWithin8sButAllowsSecondPurchase30sLater() {
        val t0 = 1_700_000_000_000L
        val existing = TransactionRecord(
            id = 9L,
            type = TransactionType.EXPENSE,
            amountCents = 500L,
            categoryName = "交通",
            merchant = "北京地铁",
            source = CaptureSource.WECHAT_ACCESSIBILITY,
            mergedSources = listOf(CaptureSource.WECHAT_ACCESSIBILITY),
            timestampMs = t0,
            mentionsThirdPartyGateway = true
        )
        val duplicateSameSource = ParsedBillEvent(
            type = TransactionType.EXPENSE,
            amountCents = 500L,
            merchant = "北京地铁",
            categoryName = "交通",
            source = CaptureSource.WECHAT_ACCESSIBILITY,
            timestampMs = t0 + 3_000L,
            mentionsThirdPartyGateway = true
        )
        val dDup = TransactionDeduplicator.evaluate(
            duplicateSameSource,
            listOf(DedupeCandidate(9L, isPending = false, record = existing, mentionsThirdPartyGateway = true))
        )
        assertTrue(dDup is DedupeDecision.DropDuplicate)

        val secondRide = duplicateSameSource.copy(timestampMs = t0 + 30_000L)
        val dSecond = TransactionDeduplicator.evaluate(
            secondRide,
            listOf(DedupeCandidate(9L, isPending = false, record = existing, mentionsThirdPartyGateway = true))
        )
        assertTrue(dSecond is DedupeDecision.CreateNew)
    }
}

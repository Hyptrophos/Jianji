package com.jianji.ledger

import com.jianji.ledger.capture.PendingCommitManager
import com.jianji.ledger.capture.PendingCommitStore
import com.jianji.ledger.capture.SubmitOutcome
import com.jianji.ledger.capture.TimerRegistry
import com.jianji.ledger.model.CaptureSource
import com.jianji.ledger.model.ParsedBillEvent
import com.jianji.ledger.model.RecordStatus
import com.jianji.ledger.model.TransactionRecord
import com.jianji.ledger.model.TransactionType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

class PendingCommitStateMachineTest {

    private class InMemoryPendingStore : PendingCommitStore {
        private var seq = 1L
        private val rows = linkedMapOf<Long, TransactionRecord>()

        @Synchronized
        override fun getRecentForDedupe(sinceMs: Long): List<TransactionRecord> =
            rows.values.filter { it.timestampMs >= sinceMs }

        @Synchronized
        override fun getPendingRecords(): List<TransactionRecord> =
            rows.values.filter { it.status == RecordStatus.PENDING }

        @Synchronized
        override fun getRecordById(id: Long): TransactionRecord? = rows[id]

        @Synchronized
        override fun insertRecord(record: TransactionRecord): Long {
            val id = seq++
            rows[id] = record.copy(id = id)
            return id
        }

        @Synchronized
        override fun updateRecord(record: TransactionRecord): Boolean {
            val cur = rows[record.id] ?: return false
            if (cur.status == RecordStatus.CANCELLED) return false
            rows[record.id] = record
            return true
        }

        @Synchronized
        override fun commitPendingAtomically(id: Long): TransactionRecord? {
            val cur = rows[id] ?: return null
            if (cur.status != RecordStatus.PENDING) return null
            val updated = cur.copy(status = RecordStatus.COMMITTED)
            rows[id] = updated
            return updated
        }

        @Synchronized
        override fun cancelOrUndoAtomically(id: Long): TransactionRecord? {
            val cur = rows[id] ?: return null
            if (cur.status == RecordStatus.CANCELLED) return null
            rows[id] = cur.copy(status = RecordStatus.CANCELLED)
            return cur
        }

        @Synchronized
        override fun updateAndCommitAtomically(record: TransactionRecord): Boolean {
            val cur = rows[record.id] ?: return false
            if (cur.status == RecordStatus.CANCELLED) return false
            rows[record.id] = record.copy(status = RecordStatus.COMMITTED)
            return true
        }

        @Synchronized
        override fun pruneOldCancelled(olderThanMs: Long) {
            val toRemove = rows.values
                .filter { it.status == RecordStatus.CANCELLED && it.timestampMs < olderThanMs }
                .map { it.id }
            toRemove.forEach { rows.remove(it) }
        }

        @Synchronized
        fun committedCount(): Int = rows.values.count { it.status == RecordStatus.COMMITTED }
    }

    @Test
    fun concurrentCancelAndCommitWithSideEffectsIsConsistent() {
        val pool = Executors.newFixedThreadPool(2)
        try {
            repeat(60) { round ->
                val store = InMemoryPendingStore()
                val mgr = PendingCommitManager(store)
                val t0 = 1_700_000_000_000L + round * 1000L
                val created = mgr.submit(
                    ParsedBillEvent(
                        type = TransactionType.EXPENSE,
                        amountCents = 2500L,
                        merchant = "麦当劳",
                        categoryName = "餐饮",
                        source = CaptureSource.WECHAT_ACCESSIBILITY,
                        timestampMs = t0,
                        mentionsThirdPartyGateway = true
                    ),
                    delaySeconds = 3,
                    notificationId = 2001,
                    nowMs = t0
                ) as SubmitOutcome.CreatedPending

                val commitSideEffects = AtomicInteger(0)
                val cancelSideEffects = AtomicInteger(0)
                val eventLog = mutableListOf<String>()
                val startLatch = CountDownLatch(1)
                val doneLatch = CountDownLatch(2)

                pool.submit {
                    startLatch.await()
                    mgr.commitIfPendingWithSideEffects(created.record.id) {
                        synchronized(eventLog) { eventLog.add("COMMIT") }
                        commitSideEffects.incrementAndGet()
                    }
                    doneLatch.countDown()
                }
                pool.submit {
                    startLatch.await()
                    mgr.cancelOrUndoWithSideEffects(created.record.id) {
                        synchronized(eventLog) { eventLog.add("CANCEL") }
                        cancelSideEffects.incrementAndGet()
                    }
                    doneLatch.countDown()
                }
                startLatch.countDown()
                doneLatch.await()

                val finalRow = store.getRecordById(created.record.id)!!
                assertEquals(RecordStatus.CANCELLED, finalRow.status)
                assertEquals(0, store.committedCount())
                assertEquals(1, cancelSideEffects.get())
                // If commit side effects fired at all, they MUST strictly precede cancel side effect.
                if (commitSideEffects.get() > 0) {
                    assertEquals(listOf("COMMIT", "CANCEL"), eventLog)
                } else {
                    assertEquals(listOf("CANCEL"), eventLog)
                }
            }
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun timerRegistryNeverRemovesNewerReplacementTimer() {
        val registry = TimerRegistry<Long, Any>()
        val oldTimer = Any()
        val newTimer = Any()

        registry.putReplacing(42L, oldTimer)
        // Old timer is replaced by newTimer before oldTimer's finally runs
        val previous = registry.putReplacing(42L, newTimer)
        assertSame(oldTimer, previous)

        // Old timer's finally tries to clean up -> MUST return false and keep newTimer intact
        assertFalse(registry.removeIfSame(42L, oldTimer))
        assertTrue(registry.contains(42L))
        assertSame(newTimer, registry.get(42L))

        // Recovery putIfAbsent must NOT overwrite existing active timer
        assertFalse(registry.putIfAbsent(42L, Any()))
        assertSame(newTimer, registry.get(42L))

        // New timer's own finally removes cleanly
        assertTrue(registry.removeIfSame(42L, newTimer))
        assertFalse(registry.contains(42L))
    }

    @Test
    fun crossChannelEventDuringPendingOrCommittedMergesWithoutDuplicate() {
        val store = InMemoryPendingStore()
        val mgr = PendingCommitManager(store)
        val t0 = 1_700_000_000_000L

        val out1 = mgr.submit(
            ParsedBillEvent(
                type = TransactionType.EXPENSE,
                amountCents = 3500L,
                merchant = "瑞幸咖啡",
                categoryName = "餐饮",
                source = CaptureSource.WECHAT_ACCESSIBILITY,
                timestampMs = t0,
                mentionsThirdPartyGateway = true
            ),
            delaySeconds = 3,
            notificationId = 2001,
            nowMs = t0
        )
        assertTrue(out1 is SubmitOutcome.CreatedPending)
        val txId = (out1 as SubmitOutcome.CreatedPending).record.id

        val out2 = mgr.submit(
            ParsedBillEvent(
                type = TransactionType.EXPENSE,
                amountCents = 3500L,
                merchant = "财付通",
                categoryName = "消费",
                source = CaptureSource.BANK_NOTIFICATION,
                paymentAccount = "招商银行尾号1234",
                timestampMs = t0 + 1_500L,
                isGenericGatewayMerchant = true,
                mentionsThirdPartyGateway = true
            ),
            delaySeconds = 3,
            notificationId = 2002,
            nowMs = t0 + 1_500L
        )
        assertTrue(out2 is SubmitOutcome.MergedPending)

        val committed = mgr.commitIfPending(txId)
        assertNotNull(committed)

        val out3 = mgr.submit(
            ParsedBillEvent(
                type = TransactionType.EXPENSE,
                amountCents = 3500L,
                merchant = "财付通",
                categoryName = "消费",
                source = CaptureSource.BANK_SMS,
                paymentAccount = "招商银行 95555 尾号1234",
                timestampMs = t0 + 4_000L,
                isGenericGatewayMerchant = true,
                mentionsThirdPartyGateway = true
            ),
            delaySeconds = 3,
            notificationId = 2003,
            nowMs = t0 + 4_000L
        )
        assertTrue(out3 is SubmitOutcome.MergedCommitted)
        assertEquals(1, store.committedCount())
        val finalRec = store.getRecordById(txId)!!
        assertEquals("瑞幸咖啡", finalRec.merchant)
        assertEquals(3, finalRec.mergedSources.distinct().size)
    }

    @Test
    fun recoversPendingTransactionsAfterProcessDeath() {
        val store = InMemoryPendingStore()
        val t0 = 1_700_000_000_000L

        val mgr1 = PendingCommitManager(store)
        val overdue = (mgr1.submit(
            ParsedBillEvent(
                type = TransactionType.EXPENSE,
                amountCents = 1200L,
                merchant = "早餐店",
                categoryName = "餐饮",
                source = CaptureSource.WECHAT_ACCESSIBILITY,
                timestampMs = t0
            ),
            delaySeconds = 3,
            notificationId = 2010,
            nowMs = t0
        ) as SubmitOutcome.CreatedPending).record

        val fresh = (mgr1.submit(
            ParsedBillEvent(
                type = TransactionType.EXPENSE,
                amountCents = 2200L,
                merchant = "滴滴出行",
                categoryName = "交通",
                source = CaptureSource.ALIPAY_ACCESSIBILITY,
                timestampMs = t0 + 4_000L
            ),
            delaySeconds = 3,
            notificationId = 2011,
            nowMs = t0 + 4_000L
        ) as SubmitOutcome.CreatedPending).record

        val mgr2 = PendingCommitManager(store)
        val plan = mgr2.recoverPending(nowMs = t0 + 5_000L)

        assertEquals(1, plan.autoCommitted.size)
        assertEquals(overdue.id, plan.autoCommitted[0].id)
        assertEquals(1, plan.remainingPending.size)
        assertEquals(fresh.id, plan.remainingPending[0].first.id)
        assertEquals(2_000L, plan.remainingPending[0].second)

        assertNull(mgr2.commitIfPending(overdue.id))
    }
}

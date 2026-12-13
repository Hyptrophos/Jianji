package com.jianji.ledger.capture

import com.jianji.ledger.model.ParsedBillEvent
import com.jianji.ledger.model.RecordStatus
import com.jianji.ledger.model.TransactionRecord

interface PendingCommitStore {
    fun getRecentForDedupe(sinceMs: Long): List<TransactionRecord>
    fun getPendingRecords(): List<TransactionRecord>
    fun getRecordById(id: Long): TransactionRecord?
    fun insertRecord(record: TransactionRecord): Long
    fun updateRecord(record: TransactionRecord): Boolean
    fun commitPendingAtomically(id: Long): TransactionRecord?
    fun cancelOrUndoAtomically(id: Long): TransactionRecord?
    fun updateAndCommitAtomically(record: TransactionRecord): Boolean
    fun pruneOldCancelled(olderThanMs: Long)
}

sealed class SubmitOutcome {
    data object Dropped : SubmitOutcome()
    data class MergedPending(val record: TransactionRecord, val upgradedMerchant: Boolean) : SubmitOutcome()
    data class MergedCommitted(val record: TransactionRecord) : SubmitOutcome()
    data class CreatedPending(val record: TransactionRecord, val delayMs: Long) : SubmitOutcome()
    data class CreatedCommitted(val record: TransactionRecord) : SubmitOutcome()
}

data class RecoveryPlan(
    val autoCommitted: List<TransactionRecord>,
    val remainingPending: List<Pair<TransactionRecord, Long>>
)

/**
 * Identity-checked timer registry so an old cancelled timer's cleanup block
 * can never remove a newly scheduled replacement timer for the same key.
 */
class TimerRegistry<K, T : Any> {
    private val lock = Any()
    private val map = hashMapOf<K, T>()

    fun putReplacing(key: K, token: T): T? = synchronized(lock) {
        val previous = map[key]
        map[key] = token
        previous
    }

    fun putIfAbsent(key: K, token: T): Boolean = synchronized(lock) {
        if (map.containsKey(key)) return@synchronized false
        map[key] = token
        true
    }

    fun removeToken(key: K): T? = synchronized(lock) {
        map.remove(key)
    }

    fun removeIfSame(key: K, expectedToken: T): Boolean = synchronized(lock) {
        if (map[key] === expectedToken) {
            map.remove(key)
            true
        } else {
            false
        }
    }

    fun contains(key: K): Boolean = synchronized(lock) { map.containsKey(key) }

    fun get(key: K): T? = synchronized(lock) { map[key] }
}

/**
 * Pure-Kotlin state machine backed by persistent SQLite storage.
 * Serializes state transitions AND post-commit side-effect dispatch under a single lock,
 * eliminating races between auto-commit notifications/budget alerts and user undo.
 */
class PendingCommitManager(
    private val store: PendingCommitStore
) {
    private val lock = Any()

    fun submit(
        event: ParsedBillEvent,
        delaySeconds: Int,
        notificationId: Int,
        nowMs: Long = System.currentTimeMillis()
    ): SubmitOutcome = synchronized(lock) {
        val cutoff = event.timestampMs - TransactionDeduplicator.MAX_LOOKBACK_MS
        val candidates = store.getRecentForDedupe(cutoff).map { rec ->
            DedupeCandidate(
                id = rec.id,
                isPending = rec.status == RecordStatus.PENDING,
                record = rec,
                mentionsThirdPartyGateway = rec.mentionsThirdPartyGateway
            )
        }

        when (val decision = TransactionDeduplicator.evaluate(event, candidates)) {
            is DedupeDecision.DropDuplicate -> SubmitOutcome.Dropped

            is DedupeDecision.MergeInto -> {
                val merged = decision.mergedRecord.copy(id = decision.targetId)
                store.updateRecord(merged)
                if (merged.status == RecordStatus.PENDING) {
                    SubmitOutcome.MergedPending(merged, decision.upgradedMerchant)
                } else {
                    SubmitOutcome.MergedCommitted(merged)
                }
            }

            is DedupeDecision.CreateNew -> {
                if (delaySeconds <= 0) {
                    val toInsert = decision.record.copy(
                        status = RecordStatus.COMMITTED,
                        commitAtMs = nowMs,
                        notificationId = notificationId
                    )
                    val newId = store.insertRecord(toInsert)
                    if (newId <= 0L) return@synchronized SubmitOutcome.Dropped
                    SubmitOutcome.CreatedCommitted(toInsert.copy(id = newId))
                } else {
                    val delayMs = delaySeconds * 1000L
                    val toInsert = decision.record.copy(
                        status = RecordStatus.PENDING,
                        commitAtMs = nowMs + delayMs,
                        notificationId = notificationId
                    )
                    val newId = store.insertRecord(toInsert)
                    if (newId <= 0L) return@synchronized SubmitOutcome.Dropped
                    SubmitOutcome.CreatedPending(toInsert.copy(id = newId), delayMs)
                }
            }
        }
    }

    fun commitIfPending(txId: Long): TransactionRecord? =
        commitIfPendingWithSideEffects(txId) {}

    fun commitIfPendingWithSideEffects(
        txId: Long,
        onCommitted: (TransactionRecord) -> Unit
    ): TransactionRecord? = synchronized(lock) {
        val committed = store.commitPendingAtomically(txId) ?: return@synchronized null
        onCommitted(committed)
        committed
    }

    fun cancelOrUndo(txId: Long): TransactionRecord? =
        cancelOrUndoWithSideEffects(txId) {}

    fun cancelOrUndoWithSideEffects(
        txId: Long,
        onCancelled: (TransactionRecord) -> Unit
    ): TransactionRecord? = synchronized(lock) {
        val cancelled = store.cancelOrUndoAtomically(txId) ?: return@synchronized null
        onCancelled(cancelled)
        cancelled
    }

    fun updateAndCommit(record: TransactionRecord): Boolean = synchronized(lock) {
        store.updateAndCommitAtomically(record)
    }

    fun recoverPending(nowMs: Long = System.currentTimeMillis()): RecoveryPlan = synchronized(lock) {
        store.pruneOldCancelled(nowMs - CANCELLED_RETENTION_MS)
        val pending = store.getPendingRecords()
        val autoCommitted = mutableListOf<TransactionRecord>()
        val remaining = mutableListOf<Pair<TransactionRecord, Long>>()

        for (rec in pending) {
            if (rec.commitAtMs <= nowMs) {
                store.commitPendingAtomically(rec.id)?.let { autoCommitted.add(it) }
            } else {
                val remainMs = (rec.commitAtMs - nowMs).coerceAtLeast(250L)
                remaining.add(rec to remainMs)
            }
        }
        RecoveryPlan(autoCommitted = autoCommitted, remainingPending = remaining)
    }

    companion object {
        private const val CANCELLED_RETENTION_MS = 10 * 60 * 1000L
    }
}

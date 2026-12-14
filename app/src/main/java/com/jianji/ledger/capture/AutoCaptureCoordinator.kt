package com.jianji.ledger.capture

import android.content.Context
import com.jianji.ledger.budget.BudgetEngine
import com.jianji.ledger.data.AppPreferences
import com.jianji.ledger.data.LedgerRepository
import com.jianji.ledger.model.BudgetPeriodType
import com.jianji.ledger.model.ParsedBillEvent
import com.jianji.ledger.model.TransactionRecord
import com.jianji.ledger.model.TransactionType
import com.jianji.ledger.security.EncryptionException
import com.jianji.ledger.widget.LedgerWidgetProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

object AutoCaptureCoordinator {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val timers = TimerRegistry<Long, Job>()

    @Volatile
    private var manager: PendingCommitManager? = null

    private fun getManager(context: Context): PendingCommitManager {
        return manager ?: synchronized(this) {
            manager ?: PendingCommitManager(LedgerRepository.getInstance(context)).also {
                manager = it
            }
        }
    }

    fun submitCapturedEvent(context: Context, event: ParsedBillEvent) {
        submitCapturedBatchAsync(context, listOf(event)) {}
    }

    fun submitCapturedBatchAsync(
        context: Context,
        events: List<ParsedBillEvent>,
        onComplete: () -> Unit
    ) {
        val appCtx = context.applicationContext
        scope.launch {
            try {
                for (event in events) {
                    processCapturedEventOnIo(appCtx, event)
                }
            } finally {
                onComplete()
            }
        }
    }

    private fun processCapturedEventOnIo(appCtx: Context, event: ParsedBillEvent) {
        val prefs = AppPreferences(appCtx)
        val mgr = getManager(appCtx)
        val candidateNotifId = prefs.nextNotificationId()
        val delaySec = prefs.autoCommitDelaySeconds

        val outcome = try {
            mgr.submit(event, delaySec, candidateNotifId)
        } catch (_: EncryptionException) {
            return
        }

        when (outcome) {
            is SubmitOutcome.Dropped -> return

            is SubmitOutcome.MergedPending -> {
                if (prefs.notifyOnAutoCapture && outcome.upgradedMerchant && outcome.record.notificationId > 0) {
                    NotificationHelper.showPendingAutoRecord(
                        appCtx,
                        outcome.record.notificationId,
                        outcome.record,
                        delaySec
                    )
                }
            }

            is SubmitOutcome.MergedCommitted -> {
                LedgerWidgetProvider.refreshAll(appCtx)
                if (prefs.notifyOnAutoCapture && outcome.record.notificationId > 0) {
                    NotificationHelper.showCommittedAutoRecord(
                        appCtx,
                        outcome.record.notificationId,
                        outcome.record,
                        silentUpdate = true
                    )
                }
            }

            is SubmitOutcome.CreatedCommitted -> {
                if (prefs.notifyOnAutoCapture) {
                    NotificationHelper.showCommittedAutoRecord(
                        appCtx,
                        outcome.record.notificationId,
                        outcome.record,
                        silentUpdate = false
                    )
                }
                onTransactionCommitted(appCtx, outcome.record)
            }

            is SubmitOutcome.CreatedPending -> {
                val rec = outcome.record
                if (prefs.notifyOnAutoCapture) {
                    NotificationHelper.showPendingAutoRecord(
                        appCtx,
                        rec.notificationId,
                        rec,
                        delaySec
                    )
                }
                scheduleCommitTimer(appCtx, rec.id, outcome.delayMs, replaceExisting = true)
            }
        }
    }

    fun recoverPendingTransactions(
        context: Context,
        refreshWidgets: Boolean = false,
        onComplete: () -> Unit = {}
    ) {
        val appCtx = context.applicationContext
        val prefs = AppPreferences(appCtx)
        val repo = LedgerRepository.getInstance(appCtx)
        val mgr = getManager(appCtx)
        scope.launch {
            try {
                if (!prefs.envelopeV2Migrated) {
                    val ok = runCatching {
                        repo.migrateToEnvelopeV2()
                    }.isSuccess
                    if (ok) {
                        prefs.envelopeV2Migrated = true
                    }
                }

                val plan = mgr.recoverPending()
                for (committed in plan.autoCommitted) {
                    if (prefs.notifyOnAutoCapture && committed.notificationId > 0) {
                        NotificationHelper.showCommittedAutoRecord(
                            appCtx,
                            committed.notificationId,
                            committed,
                            silentUpdate = true
                        )
                    }
                    onTransactionCommitted(appCtx, committed)
                }
                for ((pending, remainMs) in plan.remainingPending) {
                    scheduleCommitTimer(appCtx, pending.id, remainMs, replaceExisting = false)
                }
                if (refreshWidgets) {
                    LedgerWidgetProvider.updateAllSync(appCtx)
                }
            } finally {
                onComplete()
            }
        }
    }

    fun commitEditedTransaction(context: Context, editedRecord: TransactionRecord): Boolean {
        val appCtx = context.applicationContext
        timers.removeToken(editedRecord.id)?.cancel()
        val ok = try {
            getManager(appCtx).updateAndCommit(editedRecord)
        } catch (_: EncryptionException) {
            return false
        }
        if (ok) {
            if (editedRecord.notificationId > 0) {
                NotificationHelper.cancelNotification(appCtx, editedRecord.notificationId)
            }
            scope.launch {
                onTransactionCommitted(appCtx, editedRecord)
            }
        }
        return ok
    }

    fun cancelOrUndoTransactionAsync(
        context: Context,
        txId: Long,
        fallbackNotificationId: Int,
        onComplete: () -> Unit = {}
    ) {
        val appCtx = context.applicationContext
        timers.removeToken(txId)?.cancel()
        scope.launch {
            try {
                val cancelled = getManager(appCtx).cancelOrUndoWithSideEffects(txId) { rec ->
                    val notifId = rec.notificationId.takeIf { it > 0 } ?: fallbackNotificationId
                    if (notifId > 0) {
                        NotificationHelper.cancelNotification(appCtx, notifId)
                    }
                    LedgerWidgetProvider.refreshAll(appCtx)
                }
                if (cancelled == null && fallbackNotificationId > 0) {
                    NotificationHelper.cancelNotification(appCtx, fallbackNotificationId)
                }
            } finally {
                onComplete()
            }
        }
    }

    private fun scheduleCommitTimer(
        appCtx: Context,
        txId: Long,
        delayMs: Long,
        replaceExisting: Boolean
    ) {
        lateinit var job: Job
        job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                delay(delayMs)
                getManager(appCtx).commitIfPendingWithSideEffects(txId) { committed ->
                    val prefs = AppPreferences(appCtx)
                    if (prefs.notifyOnAutoCapture && committed.notificationId > 0) {
                        NotificationHelper.showCommittedAutoRecord(
                            appCtx,
                            committed.notificationId,
                            committed,
                            silentUpdate = true
                        )
                    }
                    onTransactionCommitted(appCtx, committed)
                }
            } finally {
                timers.removeIfSame(txId, job)
            }
        }

        if (replaceExisting) {
            timers.putReplacing(txId, job)?.cancel()
            job.start()
        } else {
            if (timers.putIfAbsent(txId, job)) {
                job.start()
            } else {
                job.cancel()
            }
        }
    }

    fun onTransactionCommitted(context: Context, record: TransactionRecord) {
        val appCtx = context.applicationContext
        LedgerWidgetProvider.refreshAll(appCtx)

        if (record.type != TransactionType.EXPENSE || record.excludeFromBudget) return
        evaluateAndNotifyBudgets(appCtx, record.timestampMs)
    }

    fun evaluateAndNotifyBudgets(context: Context, nowMs: Long = System.currentTimeMillis()) {
        val appCtx = context.applicationContext
        val prefs = AppPreferences(appCtx)
        val repo = LedgerRepository.getInstance(appCtx)
        val config = prefs.getBudgetConfig()
        val spentMap = hashMapOf<BudgetPeriodType, Long>()
        for (rule in config.activeRules()) {
            val (start, end) = BudgetEngine.periodRange(rule.periodType, nowMs)
            spentMap[rule.periodType] = repo.sumEffectiveBudgetSpentInRange(start, end, config.useNetExpense)
        }
        val triggers = BudgetEngine.evaluateThresholds(
            config = config,
            spentByPeriod = spentMap,
            nowMs = nowMs,
            hasAlreadyFired = { period, key, threshold ->
                prefs.hasFiredBudgetAlert(period, key, threshold)
            }
        )
        for (trigger in triggers) {
            prefs.markBudgetAlertFired(trigger.periodType, trigger.periodKey, trigger.thresholdPercent)
            NotificationHelper.showBudgetAlert(appCtx, trigger)
        }
    }
}

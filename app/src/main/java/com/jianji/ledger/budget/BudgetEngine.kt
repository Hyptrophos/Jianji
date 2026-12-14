package com.jianji.ledger.budget

import com.jianji.ledger.model.BudgetConfig
import com.jianji.ledger.model.BudgetPeriodType
import com.jianji.ledger.model.BudgetStatus
import java.util.Calendar

data class BudgetAlertTrigger(
    val periodType: BudgetPeriodType,
    val periodKey: String,
    val thresholdPercent: Int,
    val actualPercent: Int,
    val spentCents: Long,
    val limitCents: Long,
    val useNetExpense: Boolean = false
)

object BudgetEngine {

    fun effectiveSpentCents(
        expenseCents: Long,
        incomeCents: Long,
        useNetExpense: Boolean
    ): Long = if (useNetExpense) expenseCents - incomeCents else expenseCents

    fun periodRange(periodType: BudgetPeriodType, nowMs: Long): Pair<Long, Long> {
        val cal = Calendar.getInstance().apply {
            timeInMillis = nowMs
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        return when (periodType) {
            BudgetPeriodType.DAILY -> {
                val start = cal.timeInMillis
                cal.add(Calendar.DAY_OF_MONTH, 1)
                start to cal.timeInMillis
            }
            BudgetPeriodType.WEEKLY -> {
                cal.firstDayOfWeek = Calendar.MONDAY
                cal.set(Calendar.DAY_OF_WEEK, Calendar.MONDAY)
                // If current time happened to fall earlier than Monday in unusual locale configs, rewind 7 days.
                if (cal.timeInMillis > nowMs) {
                    cal.add(Calendar.DAY_OF_MONTH, -7)
                }
                val start = cal.timeInMillis
                cal.add(Calendar.DAY_OF_MONTH, 7)
                start to cal.timeInMillis
            }
            BudgetPeriodType.MONTHLY -> {
                cal.set(Calendar.DAY_OF_MONTH, 1)
                val start = cal.timeInMillis
                cal.add(Calendar.MONTH, 1)
                start to cal.timeInMillis
            }
        }
    }

    fun periodKey(periodType: BudgetPeriodType, nowMs: Long): String {
        val (startMs, _) = periodRange(periodType, nowMs)
        val cal = Calendar.getInstance().apply { timeInMillis = startMs }
        val y = cal.get(Calendar.YEAR)
        val m = cal.get(Calendar.MONTH) + 1
        val d = cal.get(Calendar.DAY_OF_MONTH)
        return when (periodType) {
            BudgetPeriodType.DAILY -> "%04d-%02d-%02d".format(y, m, d)
            BudgetPeriodType.WEEKLY -> "W-%04d-%02d-%02d".format(y, m, d)
            BudgetPeriodType.MONTHLY -> "%04d-%02d".format(y, m)
        }
    }

    /**
     * Evaluates active budget rules against period spending and returns at most one
     * highest newly-crossed threshold alert per active period.
     */
    fun evaluateThresholds(
        config: BudgetConfig,
        spentByPeriod: Map<BudgetPeriodType, Long>,
        nowMs: Long,
        hasAlreadyFired: (BudgetPeriodType, String, Int) -> Boolean
    ): List<BudgetAlertTrigger> {
        val thresholds = config.thresholdsPercent.distinct().sorted()
        if (thresholds.isEmpty()) return emptyList()

        val triggers = mutableListOf<BudgetAlertTrigger>()
        for (rule in config.activeRules()) {
            val spent = spentByPeriod[rule.periodType] ?: 0L
            if (spent <= 0L || rule.limitCents <= 0L) continue

            val status = BudgetStatus(
                periodType = rule.periodType,
                periodKey = periodKey(rule.periodType, nowMs),
                limitCents = rule.limitCents,
                spentCents = spent
            )
            val usage = status.usagePercent
            val highestFired = thresholds
                .filter { hasAlreadyFired(rule.periodType, status.periodKey, it) }
                .maxOrNull() ?: Int.MIN_VALUE
            val highest = thresholds
                .filter { usage >= it && it > highestFired }
                .maxOrNull() ?: continue
            triggers.add(
                BudgetAlertTrigger(
                    periodType = rule.periodType,
                    periodKey = status.periodKey,
                    thresholdPercent = highest,
                    actualPercent = usage,
                    spentCents = spent,
                    limitCents = rule.limitCents,
                    useNetExpense = config.useNetExpense
                )
            )
        }
        return triggers
    }
}

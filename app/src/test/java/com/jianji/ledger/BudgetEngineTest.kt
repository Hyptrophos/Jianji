package com.jianji.ledger

import com.jianji.ledger.budget.BudgetEngine
import com.jianji.ledger.model.BudgetConfig
import com.jianji.ledger.model.BudgetPeriodType
import com.jianji.ledger.model.PeriodBudgetRule
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Calendar

class BudgetEngineTest {

    @Test
    fun evaluatesMultiplePeriodsAndPicksHighestUnfiredThreshold() {
        val config = BudgetConfig(
            daily = PeriodBudgetRule(BudgetPeriodType.DAILY, true, 100_00L),
            weekly = PeriodBudgetRule(BudgetPeriodType.WEEKLY, true, 500_00L),
            monthly = PeriodBudgetRule(BudgetPeriodType.MONTHLY, true, 2000_00L),
            thresholdsPercent = listOf(50, 80, 100)
        )
        val spent = mapOf(
            BudgetPeriodType.DAILY to 90_00L,   // 90% -> jumps over 50 and 80 -> fires 80
            BudgetPeriodType.WEEKLY to 520_00L, // 104% -> fires 100
            BudgetPeriodType.MONTHLY to 800_00L // 40% -> fires nothing
        )
        val fired = mutableSetOf<String>()
        val triggers = BudgetEngine.evaluateThresholds(
            config = config,
            spentByPeriod = spent,
            nowMs = 1_700_000_000_000L,
            hasAlreadyFired = { p, key, t -> "${p.code}:$key:$t" in fired }
        )
        assertEquals(2, triggers.size)
        assertEquals(80, triggers.first { it.periodType == BudgetPeriodType.DAILY }.thresholdPercent)
        assertEquals(100, triggers.first { it.periodType == BudgetPeriodType.WEEKLY }.thresholdPercent)
        assertEquals(false, triggers.first { it.periodType == BudgetPeriodType.DAILY }.useNetExpense)
        assertEquals(false, triggers.first { it.periodType == BudgetPeriodType.WEEKLY }.useNetExpense)

        // Marking 80 as fired should not re-fire 80 or lower 50 on next expense at 95%
        val dailyKey = BudgetEngine.periodKey(BudgetPeriodType.DAILY, 1_700_000_000_000L)
        fired.add("DAILY:$dailyKey:80")
        val weeklyKey = BudgetEngine.periodKey(BudgetPeriodType.WEEKLY, 1_700_000_000_000L)
        fired.add("WEEKLY:$weeklyKey:100")

        val secondRun = BudgetEngine.evaluateThresholds(
            config = config,
            spentByPeriod = mapOf(
                BudgetPeriodType.DAILY to 95_00L,
                BudgetPeriodType.WEEKLY to 550_00L,
                BudgetPeriodType.MONTHLY to 900_00L
            ),
            nowMs = 1_700_000_000_000L,
            hasAlreadyFired = { p, key, t -> "${p.code}:$key:$t" in fired }
        )
        assertEquals(0, secondRun.size)
    }

    @Test
    fun weeklyRangeStartsOnMondayMidnight() {
        val cal = Calendar.getInstance().apply {
            set(2026, Calendar.DECEMBER, 13, 14, 30, 0) // Sunday
        }
        val (startMs, endMs) = BudgetEngine.periodRange(BudgetPeriodType.WEEKLY, cal.timeInMillis)
        val startCal = Calendar.getInstance().apply { timeInMillis = startMs }
        assertEquals(Calendar.MONDAY, startCal.get(Calendar.DAY_OF_WEEK))
        assertEquals(7 * 24 * 60 * 60 * 1000L, endMs - startMs)
    }

    @Test
    fun netExpenseModeOffsetsIncomeForCashExchangeAndCapsUsageAtZeroWhenNegative() {
        val config = BudgetConfig(
            daily = PeriodBudgetRule(BudgetPeriodType.DAILY, true, 100_00L),
            weekly = PeriodBudgetRule(BudgetPeriodType.WEEKLY, false, 700_00L),
            monthly = PeriodBudgetRule(BudgetPeriodType.MONTHLY, true, 3000_00L),
            thresholdsPercent = listOf(80, 100),
            useNetExpense = true
        )

        // Scenario 1: Spend ¥500 + receive ¥500 cash exchange -> net ¥0, 0% usage, 0 alerts
        val netZero = BudgetEngine.effectiveSpentCents(500_00L, 500_00L, config.useNetExpense)
        assertEquals(0L, netZero)
        val triggersZero = BudgetEngine.evaluateThresholds(
            config = config,
            spentByPeriod = mapOf(
                BudgetPeriodType.DAILY to netZero,
                BudgetPeriodType.MONTHLY to netZero
            ),
            nowMs = 1_700_000_000_000L,
            hasAlreadyFired = { _, _, _ -> false }
        )
        assertEquals(0, triggersZero.size)

        // Scenario 2: Receive ¥500 before paying back -> net -¥500 -> BudgetStatus usage 0%, 0 alerts
        val netNegative = BudgetEngine.effectiveSpentCents(0L, 500_00L, config.useNetExpense)
        assertEquals(-500_00L, netNegative)
        val negStatus = com.jianji.ledger.model.BudgetStatus(
            periodType = BudgetPeriodType.MONTHLY,
            periodKey = "2026-12",
            limitCents = 3000_00L,
            spentCents = netNegative
        )
        assertEquals(0, negStatus.usagePercent)
        assertEquals(3500_00L, negStatus.remainingCents)

        // Scenario 3: Spend ¥3000 - receive ¥500 = net ¥2500 (83% of ¥3000) -> fires 80% threshold
        val netTrigger = BudgetEngine.effectiveSpentCents(3000_00L, 500_00L, config.useNetExpense)
        assertEquals(2500_00L, netTrigger)
        val triggers80 = BudgetEngine.evaluateThresholds(
            config = config,
            spentByPeriod = mapOf(
                BudgetPeriodType.DAILY to 50_00L,
                BudgetPeriodType.MONTHLY to netTrigger
            ),
            nowMs = 1_700_000_000_000L,
            hasAlreadyFired = { _, _, _ -> false }
        )
        assertEquals(1, triggers80.size)
        assertEquals(BudgetPeriodType.MONTHLY, triggers80[0].periodType)
        assertEquals(80, triggers80[0].thresholdPercent)
        assertEquals(true, triggers80[0].useNetExpense)
    }
}

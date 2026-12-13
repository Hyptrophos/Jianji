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
}

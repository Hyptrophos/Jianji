package com.jianji.ledger.ui

import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.jianji.ledger.capture.AutoCaptureCoordinator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import com.jianji.ledger.data.AppPreferences
import com.jianji.ledger.data.CsvCodec
import com.jianji.ledger.databinding.ActivityBudgetSettingsBinding
import com.jianji.ledger.model.BudgetConfig
import com.jianji.ledger.model.BudgetPeriodType
import com.jianji.ledger.model.PeriodBudgetRule
import com.jianji.ledger.model.WidgetSecondMetric
import com.jianji.ledger.widget.LedgerWidgetProvider
import java.math.BigDecimal
import java.math.RoundingMode

class BudgetSettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivityBudgetSettingsBinding
    private lateinit var prefs: AppPreferences

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityBudgetSettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        prefs = AppPreferences(this)

        binding.btnBack.setOnClickListener { finish() }

        val config = prefs.getBudgetConfig()
        binding.swNetExpenseMode.isChecked = config.useNetExpense
        binding.swDailyBudget.isChecked = config.daily.enabled
        binding.etDailyLimit.setText(CsvCodec.formatCentsPlain(config.daily.limitCents))

        binding.swWeeklyBudget.isChecked = config.weekly.enabled
        binding.etWeeklyLimit.setText(CsvCodec.formatCentsPlain(config.weekly.limitCents))

        binding.swMonthlyBudget.isChecked = config.monthly.enabled
        binding.etMonthlyLimit.setText(CsvCodec.formatCentsPlain(config.monthly.limitCents))

        updateLimitLabels(config.useNetExpense)
        binding.swNetExpenseMode.setOnCheckedChangeListener { _, isChecked ->
            updateLimitLabels(isChecked)
        }

        binding.etThresholds.setText(config.thresholdsPercent.joinToString(","))

        when (prefs.widgetSecondMetric) {
            WidgetSecondMetric.SMART_REMAINING -> binding.rbWidgetSmart.isChecked = true
            WidgetSecondMetric.MONTHLY_REMAINING -> binding.rbWidgetMonthly.isChecked = true
            WidgetSecondMetric.WEEKLY_REMAINING -> binding.rbWidgetWeekly.isChecked = true
            WidgetSecondMetric.TODAY_INCOME -> binding.rbWidgetIncome.isChecked = true
        }

        binding.btnSaveBudget.setOnClickListener { saveConfig() }
    }

    private fun saveConfig() {
        val dailyCents = parseCentsOrDefault(binding.etDailyLimit.text?.toString(), 100_00L)
        val weeklyCents = parseCentsOrDefault(binding.etWeeklyLimit.text?.toString(), 700_00L)
        val monthlyCents = parseCentsOrDefault(binding.etMonthlyLimit.text?.toString(), 3000_00L)

        val thresholds = binding.etThresholds.text?.toString().orEmpty()
            .split(',', '，', ' ')
            .mapNotNull { it.trim().toIntOrNull() }
            .filter { it in 1..500 }
            .distinct()
            .sorted()
            .ifEmpty { listOf(80, 100) }

        val oldConfig = prefs.getBudgetConfig()
        val newConfig = BudgetConfig(
            daily = PeriodBudgetRule(BudgetPeriodType.DAILY, binding.swDailyBudget.isChecked, dailyCents),
            weekly = PeriodBudgetRule(BudgetPeriodType.WEEKLY, binding.swWeeklyBudget.isChecked, weeklyCents),
            monthly = PeriodBudgetRule(BudgetPeriodType.MONTHLY, binding.swMonthlyBudget.isChecked, monthlyCents),
            thresholdsPercent = thresholds,
            useNetExpense = binding.swNetExpenseMode.isChecked
        )
        val budgetChanged = newConfig != oldConfig
        prefs.saveBudgetConfig(newConfig)
        if (budgetChanged) {
            prefs.clearFiredBudgetAlerts()
        }

        prefs.widgetSecondMetric = when {
            binding.rbWidgetMonthly.isChecked -> WidgetSecondMetric.MONTHLY_REMAINING
            binding.rbWidgetWeekly.isChecked -> WidgetSecondMetric.WEEKLY_REMAINING
            binding.rbWidgetIncome.isChecked -> WidgetSecondMetric.TODAY_INCOME
            else -> WidgetSecondMetric.SMART_REMAINING
        }

        LedgerWidgetProvider.refreshAll(this)
        if (budgetChanged) {
            lifecycleScope.launch(Dispatchers.IO) {
                AutoCaptureCoordinator.evaluateAndNotifyBudgets(this@BudgetSettingsActivity)
            }
        }
        Toast.makeText(this, "预算与小组件配置已保存", Toast.LENGTH_SHORT).show()
        finish()
    }

    private fun updateLimitLabels(useNet: Boolean) {
        if (useNet) {
            binding.tvBudgetLimitsTitle.text = "相对支出（净支出）上限设置"
            binding.swDailyBudget.text = "启用日净支出上限"
            binding.etDailyLimit.hint = "日相对支出上限（元），如 100"
            binding.swWeeklyBudget.text = "启用周净支出上限（每周一起算）"
            binding.etWeeklyLimit.hint = "周相对支出上限（元），如 700"
            binding.swMonthlyBudget.text = "启用月净支出上限（每月1号起算）"
            binding.etMonthlyLimit.hint = "月相对支出上限（元），如 3000"
        } else {
            binding.tvBudgetLimitsTitle.text = "周期预算设置（可同时开启）"
            binding.swDailyBudget.text = "启用日预算"
            binding.etDailyLimit.hint = "日预算金额（元），如 100"
            binding.swWeeklyBudget.text = "启用周预算（每周一起算）"
            binding.etWeeklyLimit.hint = "周预算金额（元），如 700"
            binding.swMonthlyBudget.text = "启用月预算（每月1号起算）"
            binding.etMonthlyLimit.hint = "月预算金额（元），如 3000"
        }
    }

    private fun parseCentsOrDefault(raw: String?, fallback: Long): Long {
        if (raw.isNullOrBlank()) return fallback
        return runCatching {
            BigDecimal(raw.trim()).movePointRight(2).setScale(0, RoundingMode.HALF_UP).toLong()
        }.getOrNull()?.takeIf { it > 0L } ?: fallback
    }
}

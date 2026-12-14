package com.jianji.ledger.ui

import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.view.View
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.jianji.ledger.R
import com.jianji.ledger.budget.BudgetEngine
import com.jianji.ledger.data.AppPreferences
import com.jianji.ledger.data.CsvCodec
import com.jianji.ledger.data.LedgerRepository
import com.jianji.ledger.databinding.ActivityMainBinding
import com.jianji.ledger.model.BudgetPeriodType
import com.jianji.ledger.model.TransactionRecord
import com.jianji.ledger.model.TransactionType
import com.jianji.ledger.widget.LedgerWidgetProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var repo: LedgerRepository
    private lateinit var prefs: AppPreferences
    private lateinit var adapter: LedgerListAdapter

    private var currentTab = 0 // 0 = Ledger, 1 = Reports
    private var reportPeriod = BudgetPeriodType.MONTHLY
    private var refreshJob: Job? = null

    private val piePalette = listOf(
        Color.parseColor("#3B71F6"),
        Color.parseColor("#F59E0B"),
        Color.parseColor("#10B981"),
        Color.parseColor("#EC4899"),
        Color.parseColor("#8B5CF6"),
        Color.parseColor("#0EA5E9"),
        Color.parseColor("#64748B")
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        repo = LedgerRepository.getInstance(this)
        prefs = AppPreferences(this)

        adapter = LedgerListAdapter { record ->
            startActivity(
                Intent(this, AddEditTransactionActivity::class.java).apply {
                    putExtra(AddEditTransactionActivity.EXTRA_TX_ID, record.id)
                }
            )
        }
        binding.rvTransactions.layoutManager = LinearLayoutManager(this)
        binding.rvTransactions.adapter = adapter

        binding.btnSettings.setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        binding.tvAutoStatusChip.setOnClickListener {
            startActivity(Intent(this, AutoTrackSettingsActivity::class.java))
        }
        binding.tvQuickBudgetPill.setOnClickListener {
            startActivity(Intent(this, BudgetSettingsActivity::class.java))
        }
        binding.btnTogglePrivacy.setOnClickListener {
            prefs.privacyMasked = !prefs.privacyMasked
            LedgerWidgetProvider.refreshAll(this)
            refreshUi()
        }
        binding.btnCenterAdd.setOnClickListener {
            startActivity(Intent(this, AddEditTransactionActivity::class.java))
        }
        binding.navLedger.setOnClickListener { switchTab(0) }
        binding.navReport.setOnClickListener { switchTab(1) }

        binding.tabReportToday.setOnClickListener {
            reportPeriod = BudgetPeriodType.DAILY
            refreshReports()
        }
        binding.tabReportWeek.setOnClickListener {
            reportPeriod = BudgetPeriodType.WEEKLY
            refreshReports()
        }
        binding.tabReportMonth.setOnClickListener {
            reportPeriod = BudgetPeriodType.MONTHLY
            refreshReports()
        }

        lifecycleScope.launch {
            repo.changes.collectLatest {
                refreshUi()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshUi()
    }

    private fun switchTab(tab: Int) {
        currentTab = tab
        if (tab == 0) {
            binding.pageLedger.visibility = View.VISIBLE
            binding.pageReports.visibility = View.GONE
            binding.tvTopTitle.text = "简记"
            binding.tvNavLedger.setTextColor(getColor(R.color.primary_blue))
            binding.tvNavReport.setTextColor(getColor(R.color.text_secondary))
        } else {
            binding.pageLedger.visibility = View.GONE
            binding.pageReports.visibility = View.VISIBLE
            binding.tvTopTitle.text = "收支报表"
            binding.tvNavLedger.setTextColor(getColor(R.color.text_secondary))
            binding.tvNavReport.setTextColor(getColor(R.color.primary_blue))
        }
        refreshUi()
    }

    private fun refreshUi() {
        refreshJob?.cancel()
        val tabSnapshot = currentTab
        val periodSnapshot = reportPeriod
        refreshJob = lifecycleScope.launch {
            val masked = prefs.privacyMasked
            val now = System.currentTimeMillis()
            val config = prefs.getBudgetConfig()

            val data = withContext(Dispatchers.IO) {
                val (dayStart, dayEnd) = BudgetEngine.periodRange(BudgetPeriodType.DAILY, now)
                val (monthStart, monthEnd) = BudgetEngine.periodRange(BudgetPeriodType.MONTHLY, now)
                val todayExpense = repo.sumEffectiveBudgetSpentInRange(dayStart, dayEnd, config.useNetExpense)
                val monthExpense = repo.sumBudgetExpenseInRange(monthStart, monthEnd)
                val monthIncome = repo.sumTotalInRange(TransactionType.INCOME, monthStart, monthEnd)

                val primaryRule = config.monthly.takeIf { it.enabled }
                    ?: config.weekly.takeIf { it.enabled }
                    ?: config.daily.takeIf { it.enabled }

                val primarySpent = if (primaryRule != null && primaryRule.limitCents > 0L) {
                    val (pStart, pEnd) = BudgetEngine.periodRange(primaryRule.periodType, now)
                    repo.sumEffectiveBudgetSpentInRange(pStart, pEnd, config.useNetExpense)
                } else {
                    0L
                }

                val all = repo.getAllTransactions(2000)

                val reportRecords = if (tabSnapshot == 1) {
                    val (rStart, rEnd) = BudgetEngine.periodRange(periodSnapshot, now)
                    repo.getTransactionsInRange(rStart, rEnd)
                } else {
                    emptyList()
                }
                val reportBudgets = if (tabSnapshot == 1) {
                    config.activeRules().map { rule ->
                        val (pStart, pEnd) = BudgetEngine.periodRange(rule.periodType, now)
                        rule to repo.sumEffectiveBudgetSpentInRange(pStart, pEnd, config.useNetExpense)
                    }
                } else {
                    emptyList()
                }

                MainUiSnapshot(
                    masked = masked,
                    useNetExpense = config.useNetExpense,
                    todayExpense = todayExpense,
                    monthExpense = monthExpense,
                    monthIncome = monthIncome,
                    primaryRule = primaryRule,
                    primarySpent = primarySpent,
                    allTransactions = all,
                    reportRecords = reportRecords,
                    reportBudgets = reportBudgets,
                    thresholdsPercent = config.thresholdsPercent
                )
            }

            renderLedgerTab(data)
            if (tabSnapshot == 1) {
                renderReports(data, periodSnapshot)
            }
        }
    }

    private fun refreshReports() {
        refreshUi()
    }

    private data class MainUiSnapshot(
        val masked: Boolean,
        val useNetExpense: Boolean,
        val todayExpense: Long,
        val monthExpense: Long,
        val monthIncome: Long,
        val primaryRule: com.jianji.ledger.model.PeriodBudgetRule?,
        val primarySpent: Long,
        val allTransactions: List<TransactionRecord>,
        val reportRecords: List<TransactionRecord>,
        val reportBudgets: List<Pair<com.jianji.ledger.model.PeriodBudgetRule, Long>>,
        val thresholdsPercent: List<Int>
    )

    private fun renderLedgerTab(data: MainUiSnapshot) {
        val masked = data.masked
        binding.btnTogglePrivacy.setImageResource(
            if (masked) R.drawable.ic_eye_closed else R.drawable.ic_eye_open
        )

        binding.tvTodayExpenseLabel.text = if (data.useNetExpense) "今日净支出 (元)" else "今日支出 (元)"
        binding.tvTodayExpense.text = if (masked) "****" else formatSignedPlain(data.todayExpense)
        binding.tvMonthExpense.text = if (masked) "****" else CsvCodec.formatCentsPlain(data.monthExpense)
        binding.tvMonthIncome.text = if (masked) "****" else CsvCodec.formatCentsPlain(data.monthIncome)

        val primaryRule = data.primaryRule
        if (primaryRule != null && primaryRule.limitCents > 0L) {
            binding.layoutHeaderBudget.visibility = View.VISIBLE
            val spent = data.primarySpent
            val remain = primaryRule.limitCents - spent
            val pct = if (spent <= 0L) 0 else ((spent * 100L) / primaryRule.limitCents).toInt()
            val label = if (remain < 0L) {
                val word = if (data.useNetExpense) "净超支" else "超支"
                "${primaryRule.periodType.label}$word ¥${if (masked) "****" else CsvCodec.formatCentsPlain(-remain)}"
            } else {
                val word = if (data.useNetExpense) "净余" else "剩余"
                "${primaryRule.periodType.label}$word ¥${if (masked) "****" else CsvCodec.formatCentsPlain(remain)}"
            }
            binding.tvHeaderBudgetLabel.text = label
            binding.tvHeaderBudgetPercent.text = "$pct%"
            binding.pbHeaderBudget.progress = pct.coerceIn(0, 100)
        } else {
            binding.layoutHeaderBudget.visibility = View.GONE
        }

        adapter.submitTransactions(data.allTransactions, masked)
        binding.layoutEmpty.visibility = if (data.allTransactions.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun formatSignedPlain(cents: Long): String {
        return if (cents < 0L) "-${CsvCodec.formatCentsPlain(-cents)}" else CsvCodec.formatCentsPlain(cents)
    }

    private fun renderReports(data: MainUiSnapshot, period: BudgetPeriodType) {
        val masked = data.masked
        updatePeriodTabStyle(binding.tabReportToday, period == BudgetPeriodType.DAILY)
        updatePeriodTabStyle(binding.tabReportWeek, period == BudgetPeriodType.WEEKLY)
        updatePeriodTabStyle(binding.tabReportMonth, period == BudgetPeriodType.MONTHLY)

        val records = data.reportRecords
        val expRecords = records.filter { it.type == TransactionType.EXPENSE && !it.excludeFromBudget }
        val totalExp = expRecords.sumOf { it.amountCents }
        val totalInc = records.filter { it.type == TransactionType.INCOME }.sumOf { it.amountCents }

        binding.tvReportExpense.text = if (masked) "¥****" else "¥${CsvCodec.formatCentsPlain(totalExp)}"
        binding.tvReportIncome.text = if (masked) "¥****" else "¥${CsvCodec.formatCentsPlain(totalInc)}"

        binding.layoutReportBudgets.removeAllViews()
        if (data.reportBudgets.isEmpty()) {
            binding.layoutReportBudgets.addView(
                TextView(this).apply {
                    text = "暂未启用预算，点击右上角「预算设置」开启日/周/月预算"
                    setTextColor(getColor(R.color.text_secondary))
                    textSize = 13f
                }
            )
        } else {
            binding.layoutReportBudgets.addView(
                TextView(this).apply {
                    text = "预算消耗进度（提醒阈值：${data.thresholdsPercent.joinToString("%, ")}%）"
                    setTextColor(getColor(R.color.text_primary))
                    textSize = 15f
                    setTypeface(typeface, android.graphics.Typeface.BOLD)
                }
            )
            for ((rule, spent) in data.reportBudgets) {
                val pct = if (spent <= 0L) 0 else ((spent * 100L) / rule.limitCents).toInt()
                val title = TextView(this).apply {
                    val spentStr = if (masked) "****" else formatSignedPlain(spent)
                    val limitStr = if (masked) "****" else CsvCodec.formatCentsPlain(rule.limitCents)
                    val usedWord = if (data.useNetExpense) "净消耗" else "已用"
                    text = "${rule.periodType.label}：$usedWord ¥$spentStr / ¥$limitStr ($pct%)"
                    setTextColor(
                        if (pct >= 100) getColor(R.color.status_red)
                        else getColor(R.color.text_secondary)
                    )
                    textSize = 13f
                    setPadding(0, 18, 0, 6)
                }
                val pb = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
                    max = 100
                    progress = pct.coerceIn(0, 100)
                }
                binding.layoutReportBudgets.addView(title)
                binding.layoutReportBudgets.addView(
                    pb,
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        14
                    )
                )
            }
        }

        // Category breakdown
        val byCategory = expRecords.groupBy { it.categoryName }
            .mapValues { (_, list) -> list.sumOf { it.amountCents } }
            .entries
            .sortedByDescending { it.value }

        val slices = byCategory.mapIndexed { idx, entry ->
            PieSlice(entry.key, entry.value, piePalette[idx % piePalette.size])
        }
        binding.pieChartView.setData(
            slices,
            if (masked) "¥****" else "¥${CsvCodec.formatCentsPlain(totalExp)}"
        )

        binding.layoutCategoryBreakdown.removeAllViews()
        if (byCategory.isEmpty()) {
            binding.layoutCategoryBreakdown.addView(
                TextView(this).apply {
                    text = "当前周期暂无支出记录"
                    setTextColor(getColor(R.color.text_hint))
                    textSize = 13f
                    setPadding(0, 12, 0, 4)
                }
            )
        } else {
            for ((idx, entry) in byCategory.withIndex()) {
                val pct = if (totalExp > 0L) (entry.value * 100.0 / totalExp) else 0.0
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    setPadding(0, 12, 0, 12)
                }
                val dot = View(this).apply {
                    setBackgroundColor(piePalette[idx % piePalette.size])
                }
                row.addView(dot, LinearLayout.LayoutParams(20, 20).apply {
                    gravity = android.view.Gravity.CENTER_VERTICAL
                    marginEnd = 16
                })
                row.addView(
                    TextView(this).apply {
                        text = "${entry.key} (${"%.1f".format(pct)}%)"
                        setTextColor(getColor(R.color.text_primary))
                        textSize = 14f
                    },
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                )
                row.addView(
                    TextView(this).apply {
                        text = if (masked) "¥****" else "¥${CsvCodec.formatCentsPlain(entry.value)}"
                        setTextColor(getColor(R.color.text_primary))
                        textSize = 14f
                        setTypeface(typeface, android.graphics.Typeface.BOLD)
                    }
                )
                binding.layoutCategoryBreakdown.addView(row)
            }
        }
    }

    private fun updatePeriodTabStyle(tv: TextView, selected: Boolean) {
        if (selected) {
            tv.setBackgroundResource(R.drawable.bg_pill_blue_soft)
            tv.setTextColor(getColor(R.color.primary_blue))
            tv.setTypeface(null, android.graphics.Typeface.BOLD)
        } else {
            tv.background = null
            tv.setTextColor(getColor(R.color.text_secondary))
            tv.setTypeface(null, android.graphics.Typeface.NORMAL)
        }
    }
}

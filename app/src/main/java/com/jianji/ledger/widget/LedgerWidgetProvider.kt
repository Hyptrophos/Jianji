package com.jianji.ledger.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.view.View
import android.widget.RemoteViews
import com.jianji.ledger.R
import com.jianji.ledger.budget.BudgetEngine
import com.jianji.ledger.data.AppPreferences
import com.jianji.ledger.data.CsvCodec
import com.jianji.ledger.data.LedgerRepository
import com.jianji.ledger.model.BudgetPeriodType
import com.jianji.ledger.model.TransactionType
import com.jianji.ledger.model.WidgetSecondMetric
import com.jianji.ledger.ui.AddEditTransactionActivity
import com.jianji.ledger.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class LedgerWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray
    ) {
        val pending = goAsync()
        val appCtx = context.applicationContext
        ioScope.launch {
            try {
                for (id in appWidgetIds) {
                    updateSingleWidget(appCtx, appWidgetManager, id)
                }
            } finally {
                pending.finish()
            }
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        val action = intent.action
        if (action == ACTION_TOGGLE_PRIVACY || action == ACTION_TOGGLE_NET_MODE) {
            val pending = goAsync()
            val appCtx = context.applicationContext
            ioScope.launch {
                try {
                    val prefs = AppPreferences(appCtx)
                    if (action == ACTION_TOGGLE_PRIVACY) {
                        prefs.privacyMasked = !prefs.privacyMasked
                    } else {
                        prefs.useNetExpense = !prefs.useNetExpense
                        prefs.clearFiredBudgetAlerts()
                    }
                    updateAllSync(appCtx)
                } finally {
                    pending.finish()
                }
            }
        }
    }

    companion object {
        private const val ACTION_TOGGLE_PRIVACY = "com.jianji.ledger.WIDGET_TOGGLE_PRIVACY"
        private const val ACTION_TOGGLE_NET_MODE = "com.jianji.ledger.WIDGET_TOGGLE_NET_MODE"
        private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        fun refreshAll(context: Context) {
            val appCtx = context.applicationContext
            ioScope.launch {
                updateAllSync(appCtx)
            }
        }

        internal fun updateAllSync(appCtx: Context) {
            val manager = AppWidgetManager.getInstance(appCtx)
            val ids = manager.getAppWidgetIds(ComponentName(appCtx, LedgerWidgetProvider::class.java))
            if (ids.isEmpty()) return
            for (id in ids) {
                updateSingleWidget(appCtx, manager, id)
            }
        }

        private fun updateSingleWidget(
            context: Context,
            manager: AppWidgetManager,
            appWidgetId: Int
        ) {
            val prefs = AppPreferences(context)
            val repo = LedgerRepository.getInstance(context)
            val now = System.currentTimeMillis()
            val masked = prefs.privacyMasked

            val budgetConfig = prefs.getBudgetConfig()
            val useNet = budgetConfig.useNetExpense
            val (todayStart, todayEnd) = BudgetEngine.periodRange(BudgetPeriodType.DAILY, now)
            val todayEffectiveExpense = repo.sumEffectiveBudgetSpentInRange(todayStart, todayEnd, useNet)
            val todayIncome = repo.sumTotalInRange(TransactionType.INCOME, todayStart, todayEnd)

            val metric = prefs.widgetSecondMetric

            val targetRule = when (metric) {
                WidgetSecondMetric.TODAY_INCOME -> null
                WidgetSecondMetric.MONTHLY_REMAINING -> budgetConfig.monthly.takeIf { it.enabled }
                WidgetSecondMetric.WEEKLY_REMAINING -> budgetConfig.weekly.takeIf { it.enabled }
                WidgetSecondMetric.SMART_REMAINING ->
                    budgetConfig.monthly.takeIf { it.enabled }
                        ?: budgetConfig.weekly.takeIf { it.enabled }
                        ?: budgetConfig.daily.takeIf { it.enabled }
            }

            val views = RemoteViews(context.packageName, R.layout.widget_ledger_2x2)
            views.setImageViewResource(
                R.id.btnWidgetEye,
                if (masked) R.drawable.ic_eye_closed else R.drawable.ic_eye_open
            )
            views.setTextViewText(
                R.id.tvWidgetPrimaryLabel,
                if (useNet) "今日净支出 ⇄" else "今日支出 ⇄"
            )
            if (masked) {
                views.setTextViewText(R.id.tvWidgetCurrencyPrefix, "¥")
                views.setTextViewText(R.id.tvWidgetPrimaryAmount, "****")
            } else if (todayEffectiveExpense < 0L) {
                views.setTextViewText(R.id.tvWidgetCurrencyPrefix, "-¥")
                views.setTextViewText(
                    R.id.tvWidgetPrimaryAmount,
                    CsvCodec.formatCentsPlain(-todayEffectiveExpense)
                )
            } else {
                views.setTextViewText(R.id.tvWidgetCurrencyPrefix, "¥")
                views.setTextViewText(
                    R.id.tvWidgetPrimaryAmount,
                    CsvCodec.formatCentsPlain(todayEffectiveExpense)
                )
            }

            if (targetRule != null && targetRule.limitCents > 0L) {
                val (pStart, pEnd) = BudgetEngine.periodRange(targetRule.periodType, now)
                val spent = repo.sumEffectiveBudgetSpentInRange(pStart, pEnd, useNet)
                val remaining = targetRule.limitCents - spent
                val labelPrefix = when (targetRule.periodType) {
                    BudgetPeriodType.DAILY -> "今日"
                    BudgetPeriodType.WEEKLY -> "本周"
                    BudgetPeriodType.MONTHLY -> "本月"
                }
                val label = if (remaining < 0L) {
                    if (useNet) "${labelPrefix}净超支" else "${labelPrefix}超支"
                } else {
                    if (useNet) "${labelPrefix}净余" else "${labelPrefix}剩余"
                }
                val displayCents = if (remaining < 0L) -remaining else remaining
                val rawPct = if (spent <= 0L) 0 else ((spent * 100L) / targetRule.limitCents).toInt()
                val clampedPct = rawPct.coerceIn(0, 100)

                views.setTextViewText(R.id.tvWidgetSecondaryLabel, label)
                views.setTextViewText(
                    R.id.tvWidgetSecondaryAmount,
                    if (masked) "¥****" else "¥${CsvCodec.formatCentsPlain(displayCents)}"
                )
                views.setViewVisibility(R.id.layoutWidgetProgress, View.VISIBLE)
                views.setViewVisibility(R.id.pbWidgetBlue, if (rawPct < 80) View.VISIBLE else View.GONE)
                views.setViewVisibility(R.id.pbWidgetAmber, if (rawPct in 80..99) View.VISIBLE else View.GONE)
                views.setViewVisibility(R.id.pbWidgetRed, if (rawPct >= 100) View.VISIBLE else View.GONE)
                views.setProgressBar(R.id.pbWidgetBlue, 100, clampedPct, false)
                views.setProgressBar(R.id.pbWidgetAmber, 100, clampedPct, false)
                views.setProgressBar(R.id.pbWidgetRed, 100, clampedPct, false)
            } else {
                views.setTextViewText(R.id.tvWidgetSecondaryLabel, "今日收入")
                views.setTextViewText(
                    R.id.tvWidgetSecondaryAmount,
                    if (masked) "¥****" else "¥${CsvCodec.formatCentsPlain(todayIncome)}"
                )
                views.setViewVisibility(R.id.layoutWidgetProgress, View.GONE)
            }

            val toggleIntent = Intent(context, LedgerWidgetProvider::class.java).apply {
                action = ACTION_TOGGLE_PRIVACY
            }
            val togglePending = PendingIntent.getBroadcast(
                context,
                1001,
                toggleIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.btnWidgetEye, togglePending)

            val openMainIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val openMainPending = PendingIntent.getActivity(
                context,
                1002,
                openMainIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.widgetRoot, openMainPending)
            views.setOnClickPendingIntent(R.id.btnWidgetViewBills, openMainPending)

            val quickAddIntent = Intent(context, AddEditTransactionActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val quickAddPending = PendingIntent.getActivity(
                context,
                1003,
                quickAddIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.btnWidgetQuickAdd, quickAddPending)

            val toggleNetIntent = Intent(context, LedgerWidgetProvider::class.java).apply {
                action = ACTION_TOGGLE_NET_MODE
            }
            val toggleNetPending = PendingIntent.getBroadcast(
                context,
                1004,
                toggleNetIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.tvWidgetPrimaryLabel, toggleNetPending)

            manager.updateAppWidget(appWidgetId, views)
        }
    }
}

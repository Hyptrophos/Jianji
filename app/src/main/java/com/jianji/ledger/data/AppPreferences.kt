package com.jianji.ledger.data

import android.content.Context
import android.content.SharedPreferences
import com.jianji.ledger.model.BudgetConfig
import com.jianji.ledger.model.BudgetPeriodType
import com.jianji.ledger.model.PeriodBudgetRule
import com.jianji.ledger.model.WidgetSecondMetric

class AppPreferences(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    var autoWeChatAccessibility: Boolean
        get() = prefs.getBoolean(KEY_AUTO_WECHAT_A11Y, true)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_WECHAT_A11Y, value).apply()

    var autoAlipayAccessibility: Boolean
        get() = prefs.getBoolean(KEY_AUTO_ALIPAY_A11Y, true)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_ALIPAY_A11Y, value).apply()

    var autoNotificationListener: Boolean
        get() = prefs.getBoolean(KEY_AUTO_NOTIFICATION, true)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_NOTIFICATION, value).apply()

    var autoSmsCapture: Boolean
        get() = prefs.getBoolean(KEY_AUTO_SMS, true)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_SMS, value).apply()

    var autoCommitDelaySeconds: Int
        get() = prefs.getInt(KEY_COMMIT_DELAY_SEC, 3).coerceIn(0, 15)
        set(value) = prefs.edit().putInt(KEY_COMMIT_DELAY_SEC, value.coerceIn(0, 15)).apply()

    var notifyOnAutoCapture: Boolean
        get() = prefs.getBoolean(KEY_NOTIFY_AUTO_CAPTURE, true)
        set(value) = prefs.edit().putBoolean(KEY_NOTIFY_AUTO_CAPTURE, value).apply()

    var privacyMasked: Boolean
        get() = prefs.getBoolean(KEY_PRIVACY_MASKED, false)
        set(value) = prefs.edit().putBoolean(KEY_PRIVACY_MASKED, value).apply()

    var widgetSecondMetric: WidgetSecondMetric
        get() = WidgetSecondMetric.fromCode(prefs.getString(KEY_WIDGET_SECOND_METRIC, null))
        set(value) = prefs.edit().putString(KEY_WIDGET_SECOND_METRIC, value.code).apply()

    var useNetExpense: Boolean
        get() = prefs.getBoolean(KEY_USE_NET_EXPENSE, false)
        set(value) = prefs.edit().putBoolean(KEY_USE_NET_EXPENSE, value).apply()

    var envelopeV2Migrated: Boolean
        get() = prefs.getBoolean(KEY_ENVELOPE_V2_MIGRATED, false)
        set(value) = prefs.edit().putBoolean(KEY_ENVELOPE_V2_MIGRATED, value).apply()

    var localAiEnabled: Boolean
        get() = prefs.getBoolean(KEY_LOCAL_AI_ENABLED, false)
        set(value) = prefs.edit().putBoolean(KEY_LOCAL_AI_ENABLED, value).apply()

    var localAiModelName: String
        get() = prefs.getString(KEY_LOCAL_AI_MODEL_NAME, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_LOCAL_AI_MODEL_NAME, value).apply()

    var localAiModelSizeBytes: Long
        get() = prefs.getLong(KEY_LOCAL_AI_MODEL_SIZE, 0L)
        set(value) = prefs.edit().putLong(KEY_LOCAL_AI_MODEL_SIZE, value).apply()

    fun nextNotificationId(): Int = synchronized(notifIdLock) {
        val current = prefs.getInt(KEY_NEXT_NOTIF_ID, 2000).coerceIn(2000, 8999)
        val next = if (current >= 8999) 2000 else current + 1
        prefs.edit().putInt(KEY_NEXT_NOTIF_ID, next).apply()
        current
    }

    fun getBudgetConfig(): BudgetConfig {
        val dailyEnabled = prefs.getBoolean(KEY_DAILY_ENABLED, false)
        val dailyLimit = prefs.getLong(KEY_DAILY_LIMIT, 100_00L)
        val weeklyEnabled = prefs.getBoolean(KEY_WEEKLY_ENABLED, false)
        val weeklyLimit = prefs.getLong(KEY_WEEKLY_LIMIT, 700_00L)
        val monthlyEnabled = prefs.getBoolean(KEY_MONTHLY_ENABLED, true)
        val monthlyLimit = prefs.getLong(KEY_MONTHLY_LIMIT, 3000_00L)
        val rawThresholds = prefs.getString(KEY_THRESHOLDS, "80,100") ?: "80,100"
        val thresholds = rawThresholds.split(",")
            .mapNotNull { it.trim().toIntOrNull() }
            .filter { it in 1..500 }
            .distinct()
            .sorted()
            .ifEmpty { listOf(80, 100) }

        return BudgetConfig(
            daily = PeriodBudgetRule(BudgetPeriodType.DAILY, dailyEnabled, dailyLimit),
            weekly = PeriodBudgetRule(BudgetPeriodType.WEEKLY, weeklyEnabled, weeklyLimit),
            monthly = PeriodBudgetRule(BudgetPeriodType.MONTHLY, monthlyEnabled, monthlyLimit),
            thresholdsPercent = thresholds,
            useNetExpense = useNetExpense
        )
    }

    fun saveBudgetConfig(config: BudgetConfig) {
        prefs.edit()
            .putBoolean(KEY_DAILY_ENABLED, config.daily.enabled)
            .putLong(KEY_DAILY_LIMIT, config.daily.limitCents)
            .putBoolean(KEY_WEEKLY_ENABLED, config.weekly.enabled)
            .putLong(KEY_WEEKLY_LIMIT, config.weekly.limitCents)
            .putBoolean(KEY_MONTHLY_ENABLED, config.monthly.enabled)
            .putLong(KEY_MONTHLY_LIMIT, config.monthly.limitCents)
            .putString(
                KEY_THRESHOLDS,
                config.thresholdsPercent.distinct().sorted().joinToString(",")
            )
            .putBoolean(KEY_USE_NET_EXPENSE, config.useNetExpense)
            .apply()
    }

    fun hasFiredBudgetAlert(periodType: BudgetPeriodType, periodKey: String, threshold: Int): Boolean {
        val key = alertKey(periodType, periodKey, threshold)
        val fired = prefs.getStringSet(KEY_FIRED_ALERTS, emptySet()) ?: emptySet()
        return fired.contains(key)
    }

    fun markBudgetAlertFired(periodType: BudgetPeriodType, periodKey: String, threshold: Int) {
        val key = alertKey(periodType, periodKey, threshold)
        val existing = prefs.getStringSet(KEY_FIRED_ALERTS, emptySet())?.toMutableSet() ?: mutableSetOf()
        // Keep only the latest 120 keys so preferences stay compact.
        if (existing.size > 120) {
            val trimmed = existing.toList().takeLast(80).toMutableSet()
            trimmed.add(key)
            prefs.edit().putStringSet(KEY_FIRED_ALERTS, trimmed).apply()
        } else {
            existing.add(key)
            prefs.edit().putStringSet(KEY_FIRED_ALERTS, existing).apply()
        }
    }

    fun clearFiredBudgetAlerts() {
        prefs.edit().remove(KEY_FIRED_ALERTS).apply()
    }

    private fun alertKey(periodType: BudgetPeriodType, periodKey: String, threshold: Int): String =
        "${periodType.code}:$periodKey:$threshold"

    companion object {
        private val notifIdLock = Any()
        private const val PREF_NAME = "jianji_prefs"
        private const val KEY_AUTO_WECHAT_A11Y = "auto_wechat_a11y"
        private const val KEY_AUTO_ALIPAY_A11Y = "auto_alipay_a11y"
        private const val KEY_AUTO_NOTIFICATION = "auto_notification"
        private const val KEY_AUTO_SMS = "auto_sms"
        private const val KEY_COMMIT_DELAY_SEC = "commit_delay_sec"
        private const val KEY_NOTIFY_AUTO_CAPTURE = "notify_auto_capture"
        private const val KEY_PRIVACY_MASKED = "privacy_masked"
        private const val KEY_WIDGET_SECOND_METRIC = "widget_second_metric"
        private const val KEY_ENVELOPE_V2_MIGRATED = "envelope_v2_migrated"
        private const val KEY_NEXT_NOTIF_ID = "next_notif_id"
        private const val KEY_DAILY_ENABLED = "budget_daily_enabled"
        private const val KEY_DAILY_LIMIT = "budget_daily_limit"
        private const val KEY_WEEKLY_ENABLED = "budget_weekly_enabled"
        private const val KEY_WEEKLY_LIMIT = "budget_weekly_limit"
        private const val KEY_MONTHLY_ENABLED = "budget_monthly_enabled"
        private const val KEY_MONTHLY_LIMIT = "budget_monthly_limit"
        private const val KEY_THRESHOLDS = "budget_thresholds"
        private const val KEY_USE_NET_EXPENSE = "budget_use_net_expense"
        private const val KEY_FIRED_ALERTS = "fired_budget_alerts"
        private const val KEY_LOCAL_AI_ENABLED = "local_ai_enabled"
        private const val KEY_LOCAL_AI_MODEL_NAME = "local_ai_model_name"
        private const val KEY_LOCAL_AI_MODEL_SIZE = "local_ai_model_size"
    }
}

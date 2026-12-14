package com.jianji.ledger.model

enum class TransactionType(val code: Int, val displayName: String) {
    EXPENSE(0, "支出"),
    INCOME(1, "收入"),
    OTHER(2, "其他");

    companion object {
        fun fromCode(code: Int): TransactionType =
            entries.firstOrNull { it.code == code } ?: EXPENSE
    }
}

enum class RecordStatus(val code: Int) {
    PENDING(0),
    COMMITTED(1),
    CANCELLED(2);

    companion object {
        fun fromCode(code: Int): RecordStatus =
            entries.firstOrNull { it.code == code } ?: COMMITTED
    }
}

/**
 * Capture sources ordered by merchant detail richness (higher priority = richer merchant info).
 */
enum class CaptureSource(
    val code: String,
    val badgeLabel: String,
    val priority: Int
) {
    MANUAL("MANUAL", "手动记账", 100),
    WECHAT_ACCESSIBILITY("WECHAT_A11Y", "微信自动记账", 90),
    ALIPAY_ACCESSIBILITY("ALIPAY_A11Y", "支付宝自动记账", 90),
    WECHAT_NOTIFICATION("WECHAT_NOTIF", "微信自动记账", 70),
    ALIPAY_NOTIFICATION("ALIPAY_NOTIF", "支付宝自动记账", 70),
    WECHAT_IMPORT("WECHAT_IMPORT", "微信账单导入", 80),
    ALIPAY_IMPORT("ALIPAY_IMPORT", "支付宝账单导入", 80),
    BANK_NOTIFICATION("BANK_NOTIF", "银行通知记账", 50),
    BANK_SMS("BANK_SMS", "短信自动记账", 30);

    fun isThirdPartyWallet(): Boolean =
        this == WECHAT_ACCESSIBILITY ||
            this == WECHAT_NOTIFICATION ||
            this == ALIPAY_ACCESSIBILITY ||
            this == ALIPAY_NOTIFICATION

    fun isImportSource(): Boolean =
        this == WECHAT_IMPORT || this == ALIPAY_IMPORT

    fun isBankChannel(): Boolean =
        this == BANK_NOTIFICATION || this == BANK_SMS

    companion object {
        fun fromCode(code: String?): CaptureSource =
            entries.firstOrNull { it.code == code } ?: MANUAL
    }
}

data class ParsedBillEvent(
    val type: TransactionType,
    val amountCents: Long,
    val merchant: String,
    val categoryName: String,
    val source: CaptureSource,
    val paymentAccount: String = "",
    val rawSnippet: String = "",
    val timestampMs: Long = System.currentTimeMillis(),
    val excludeFromBudget: Boolean = false,
    val isGenericGatewayMerchant: Boolean = false,
    val mentionsThirdPartyGateway: Boolean = false
)

data class TransactionRecord(
    val id: Long = 0L,
    val type: TransactionType,
    val amountCents: Long,
    val categoryName: String,
    val merchant: String,
    val note: String = "",
    val source: CaptureSource = CaptureSource.MANUAL,
    val mergedSources: List<CaptureSource> = listOf(source),
    val paymentAccount: String = "",
    val timestampMs: Long = System.currentTimeMillis(),
    val excludeFromBudget: Boolean = false,
    val rawSnippet: String = "",
    val status: RecordStatus = RecordStatus.COMMITTED,
    val commitAtMs: Long = 0L,
    val notificationId: Int = 0,
    val mentionsThirdPartyGateway: Boolean = false,
    val hasCorruptedFields: Boolean = false
) {
    val displayTitle: String
        get() = merchant.ifBlank { categoryName }

    fun hasMergedMultipleSources(): Boolean = mergedSources.distinct().size > 1
}

enum class BudgetPeriodType(val code: String, val label: String) {
    DAILY("DAILY", "日预算"),
    WEEKLY("WEEKLY", "周预算"),
    MONTHLY("MONTHLY", "月预算");

    companion object {
        fun fromCode(code: String?): BudgetPeriodType =
            entries.firstOrNull { it.code == code } ?: MONTHLY
    }
}

data class PeriodBudgetRule(
    val periodType: BudgetPeriodType,
    val enabled: Boolean,
    val limitCents: Long
)

data class BudgetConfig(
    val daily: PeriodBudgetRule = PeriodBudgetRule(BudgetPeriodType.DAILY, false, 100_00L),
    val weekly: PeriodBudgetRule = PeriodBudgetRule(BudgetPeriodType.WEEKLY, false, 700_00L),
    val monthly: PeriodBudgetRule = PeriodBudgetRule(BudgetPeriodType.MONTHLY, true, 3000_00L),
    val thresholdsPercent: List<Int> = listOf(80, 100),
    val useNetExpense: Boolean = false
) {
    fun activeRules(): List<PeriodBudgetRule> =
        listOf(daily, weekly, monthly).filter { it.enabled && it.limitCents > 0L }
}

data class BudgetStatus(
    val periodType: BudgetPeriodType,
    val periodKey: String,
    val limitCents: Long,
    val spentCents: Long
) {
    val remainingCents: Long
        get() = limitCents - spentCents

    val usagePercent: Int
        get() = if (limitCents <= 0L || spentCents <= 0L) 0 else ((spentCents * 100L) / limitCents).toInt()
}

data class CategoryItem(
    val id: Long = 0L,
    val type: TransactionType,
    val name: String,
    val iconKey: String,
    val colorHex: String,
    val sortOrder: Int = 0
)

enum class WidgetSecondMetric(val code: String, val label: String) {
    SMART_REMAINING("SMART_REMAINING", "智能剩余预算（优先本月，其次本周/日）"),
    MONTHLY_REMAINING("MONTHLY_REMAINING", "本月剩余预算"),
    WEEKLY_REMAINING("WEEKLY_REMAINING", "本周剩余预算"),
    TODAY_INCOME("TODAY_INCOME", "今日收入");

    companion object {
        fun fromCode(code: String?): WidgetSecondMetric =
            entries.firstOrNull { it.code == code } ?: SMART_REMAINING
    }
}

package com.jianji.ledger.capture

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.jianji.ledger.R
import com.jianji.ledger.budget.BudgetAlertTrigger
import com.jianji.ledger.data.CsvCodec
import com.jianji.ledger.model.TransactionRecord
import com.jianji.ledger.model.TransactionType
import com.jianji.ledger.ui.AddEditTransactionActivity
import com.jianji.ledger.ui.MainActivity

object NotificationHelper {

    const val CHANNEL_AUTO_RECORD = "auto_record_channel"
    const val CHANNEL_BUDGET_ALERT = "budget_alert_channel"

    fun ensureChannels(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val autoChannel = NotificationChannel(
                CHANNEL_AUTO_RECORD,
                "自动记账通知",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "识别到微信、支付宝或银行账单时提示并在数秒后自动入账"
            }
            val budgetChannel = NotificationChannel(
                CHANNEL_BUDGET_ALERT,
                "预算预警提醒",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "日/周/月预算达到设定百分比时发送提醒"
            }
            nm.createNotificationChannel(autoChannel)
            nm.createNotificationChannel(budgetChannel)
        }
    }

    fun hasNotificationPermission(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    fun showPendingAutoRecord(
        context: Context,
        notificationId: Int,
        record: TransactionRecord,
        delaySeconds: Int
    ) {
        if (!hasNotificationPermission(context)) return
        ensureChannels(context)

        val amountStr = CsvCodec.formatCentsPlain(record.amountCents)
        val typeWord = if (record.type == TransactionType.INCOME) "收入" else "支出"
        val channelName = record.source.badgeLabel.removeSuffix("自动记账").removeSuffix("记账")
        val title = "识别到${channelName}$typeWord ¥$amountStr"
        val accountPart = if (record.paymentAccount.isNotBlank()) " · ${record.paymentAccount}" else ""
        val countdownHint = if (delaySeconds > 0) "${delaySeconds}秒无操作自动入账" else "正在入账"
        val content = "${record.displayTitle} · ${record.categoryName}$accountPart｜$countdownHint"

        val editIntent = Intent(context, AddEditTransactionActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(AddEditTransactionActivity.EXTRA_TX_ID, record.id)
        }
        val editPendingIntent = PendingIntent.getActivity(
            context,
            notificationId * 10 + 1,
            editIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val cancelIntent = Intent(context, AutoRecordActionReceiver::class.java).apply {
            action = AutoRecordActionReceiver.ACTION_CANCEL_OR_UNDO
            putExtra(AutoRecordActionReceiver.EXTRA_TX_ID, record.id)
            putExtra(AutoRecordActionReceiver.EXTRA_NOTIFICATION_ID, notificationId)
        }
        val cancelPendingIntent = PendingIntent.getBroadcast(
            context,
            notificationId * 10 + 2,
            cancelIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(context, CHANNEL_AUTO_RECORD)
            .setSmallIcon(R.drawable.ic_stat_ledger)
            .setContentTitle(title)
            .setContentText(content)
            .setStyle(NotificationCompat.BigTextStyle().bigText(content))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setContentIntent(editPendingIntent)
            .addAction(0, "修改分类", editPendingIntent)
            .addAction(0, "不记这笔", cancelPendingIntent)
            .setAutoCancel(false)
            .build()

        runCatching {
            NotificationManagerCompat.from(context).notify(notificationId, notification)
        }
    }

    fun showCommittedAutoRecord(
        context: Context,
        notificationId: Int,
        record: TransactionRecord,
        silentUpdate: Boolean
    ) {
        if (!hasNotificationPermission(context)) return
        ensureChannels(context)

        val amountStr = CsvCodec.formatCentsPlain(record.amountCents)
        val sign = if (record.type == TransactionType.INCOME) "+" else "-"
        val mergeNote = if (record.hasMergedMultipleSources()) {
            "（已合并${record.mergedSources.distinct().size}条同笔通知）"
        } else {
            ""
        }
        val accountPart = if (record.paymentAccount.isNotBlank()) " · ${record.paymentAccount}" else ""
        val title = "已自动记账 $sign¥$amountStr · ${record.categoryName}"
        val content = "${record.displayTitle}$accountPart$mergeNote"

        val editIntent = Intent(context, AddEditTransactionActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(AddEditTransactionActivity.EXTRA_TX_ID, record.id)
        }
        val editPendingIntent = PendingIntent.getActivity(
            context,
            notificationId * 10 + 3,
            editIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val undoIntent = Intent(context, AutoRecordActionReceiver::class.java).apply {
            action = AutoRecordActionReceiver.ACTION_CANCEL_OR_UNDO
            putExtra(AutoRecordActionReceiver.EXTRA_TX_ID, record.id)
            putExtra(AutoRecordActionReceiver.EXTRA_NOTIFICATION_ID, notificationId)
        }
        val undoPendingIntent = PendingIntent.getBroadcast(
            context,
            notificationId * 10 + 4,
            undoIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = NotificationCompat.Builder(context, CHANNEL_AUTO_RECORD)
            .setSmallIcon(R.drawable.ic_stat_ledger)
            .setContentTitle(title)
            .setContentText(content)
            .setStyle(NotificationCompat.BigTextStyle().bigText(content))
            .setPriority(if (silentUpdate) NotificationCompat.PRIORITY_DEFAULT else NotificationCompat.PRIORITY_HIGH)
            .setSilent(silentUpdate)
            .setContentIntent(editPendingIntent)
            .addAction(0, "修改", editPendingIntent)
            .addAction(0, "撤销", undoPendingIntent)
            .setAutoCancel(true)

        runCatching {
            NotificationManagerCompat.from(context).notify(notificationId, builder.build())
        }
    }

    fun showBudgetAlert(context: Context, trigger: BudgetAlertTrigger) {
        if (!hasNotificationPermission(context)) return
        ensureChannels(context)

        val spentStr = CsvCodec.formatCentsPlain(trigger.spentCents)
        val limitStr = CsvCodec.formatCentsPlain(trigger.limitCents)
        val remainingCents = trigger.limitCents - trigger.spentCents
        val title = if (remainingCents < 0L) {
            "${trigger.periodType.label}已超支（${trigger.actualPercent}%）"
        } else {
            "${trigger.periodType.label}已用 ${trigger.actualPercent}%（触发 ${trigger.thresholdPercent}% 提醒）"
        }
        val remainDesc = if (remainingCents < 0L) {
            "超支 ¥${CsvCodec.formatCentsPlain(-remainingCents)}"
        } else {
            "剩余 ¥${CsvCodec.formatCentsPlain(remainingCents)}"
        }
        val spendingLabel = if (trigger.useNetExpense) "净支出" else "已支出"
        val content = "$spendingLabel ¥$spentStr / 预算 ¥$limitStr，$remainDesc"

        val openIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPending = PendingIntent.getActivity(
            context,
            9000 + trigger.periodType.ordinal,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(context, CHANNEL_BUDGET_ALERT)
            .setSmallIcon(R.drawable.ic_stat_ledger)
            .setContentTitle(title)
            .setContentText(content)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(openPending)
            .setAutoCancel(true)
            .build()

        runCatching {
            NotificationManagerCompat.from(context).notify(
                9000 + trigger.periodType.ordinal,
                notification
            )
        }
    }

    fun cancelNotification(context: Context, notificationId: Int) {
        runCatching {
            NotificationManagerCompat.from(context).cancel(notificationId)
        }
    }
}

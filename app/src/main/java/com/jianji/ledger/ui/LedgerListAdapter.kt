package com.jianji.ledger.ui

import android.graphics.Color
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.jianji.ledger.R
import com.jianji.ledger.data.CsvCodec
import com.jianji.ledger.model.TransactionRecord
import com.jianji.ledger.model.TransactionType
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

sealed class LedgerRow {
    data class DayHeader(
        val title: String,
        val expenseCents: Long,
        val incomeCents: Long
    ) : LedgerRow()

    data class Item(val record: TransactionRecord) : LedgerRow()
}

class LedgerListAdapter(
    private val onItemClick: (TransactionRecord) -> Unit
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    private var rows: List<LedgerRow> = emptyList()
    private var privacyMasked: Boolean = false
    private val timeFormat = SimpleDateFormat("HH:mm", Locale.CHINA)

    fun submitTransactions(records: List<TransactionRecord>, masked: Boolean) {
        privacyMasked = masked
        rows = buildGroupedRows(records)
        notifyDataSetChanged()
    }

    override fun getItemViewType(position: Int): Int = when (rows[position]) {
        is LedgerRow.DayHeader -> TYPE_HEADER
        is LedgerRow.Item -> TYPE_ITEM
    }

    override fun getItemCount(): Int = rows.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return if (viewType == TYPE_HEADER) {
            HeaderVH(inflater.inflate(R.layout.item_day_header, parent, false))
        } else {
            ItemVH(inflater.inflate(R.layout.item_transaction, parent, false))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val row = rows[position]) {
            is LedgerRow.DayHeader -> (holder as HeaderVH).bind(row, privacyMasked)
            is LedgerRow.Item -> (holder as ItemVH).bind(row.record, privacyMasked, timeFormat, onItemClick)
        }
    }

    private fun buildGroupedRows(records: List<TransactionRecord>): List<LedgerRow> {
        if (records.isEmpty()) return emptyList()
        val cal = Calendar.getInstance()
        val dayFmt = SimpleDateFormat("yyyy.MM.dd EEEE", Locale.CHINA)
        val grouped = linkedMapOf<String, MutableList<TransactionRecord>>()
        for (rec in records) {
            cal.timeInMillis = rec.timestampMs
            val key = dayFmt.format(Date(rec.timestampMs))
            grouped.getOrPut(key) { mutableListOf() }.add(rec)
        }
        val out = ArrayList<LedgerRow>(records.size + grouped.size)
        for ((dayTitle, list) in grouped) {
            val exp = list.filter { it.type == TransactionType.EXPENSE && !it.excludeFromBudget }
                .sumOf { it.amountCents }
            val inc = list.filter { it.type == TransactionType.INCOME }
                .sumOf { it.amountCents }
            out.add(LedgerRow.DayHeader(dayTitle, exp, inc))
            for (item in list) {
                out.add(LedgerRow.Item(item))
            }
        }
        return out
    }

    private class HeaderVH(view: View) : RecyclerView.ViewHolder(view) {
        private val tvDayTitle: TextView = view.findViewById(R.id.tvDayTitle)
        private val tvDayTotals: TextView = view.findViewById(R.id.tvDayTotals)

        fun bind(row: LedgerRow.DayHeader, masked: Boolean) {
            tvDayTitle.text = row.title
            tvDayTotals.text = if (masked) {
                "支**** 收****"
            } else {
                "支${CsvCodec.formatCentsPlain(row.expenseCents)} 收${CsvCodec.formatCentsPlain(row.incomeCents)}"
            }
        }
    }

    private class ItemVH(view: View) : RecyclerView.ViewHolder(view) {
        private val tvBadge: TextView = view.findViewById(R.id.tvCategoryBadge)
        private val tvTitle: TextView = view.findViewById(R.id.tvMerchantTitle)
        private val tvSourceTag: TextView = view.findViewById(R.id.tvSourceTag)
        private val tvSubInfo: TextView = view.findViewById(R.id.tvSubInfo)
        private val tvAmount: TextView = view.findViewById(R.id.tvAmount)

        fun bind(
            record: TransactionRecord,
            masked: Boolean,
            timeFormat: SimpleDateFormat,
            onClick: (TransactionRecord) -> Unit
        ) {
            tvBadge.text = record.categoryName.take(1).ifEmpty { "记" }
            tvTitle.text = record.displayTitle

            val mergeSuffix = if (record.hasMergedMultipleSources()) {
                " · 已去重"
            } else {
                ""
            }
            tvSourceTag.text = "${record.source.badgeLabel}$mergeSuffix"

            val timePart = synchronized(timeFormat) { timeFormat.format(Date(record.timestampMs)) }
            val accountPart = if (record.paymentAccount.isNotBlank()) " · ${record.paymentAccount}" else ""
            val excludePart = if (record.excludeFromBudget) " · 不计预算" else ""
            val notePart = if (record.note.isNotBlank()) " · ${record.note}" else ""
            tvSubInfo.text = "$timePart | ${record.categoryName}$accountPart$excludePart$notePart"

            val amountStr = if (masked) {
                "****"
            } else {
                val plain = CsvCodec.formatCentsPlain(record.amountCents)
                when (record.type) {
                    TransactionType.EXPENSE -> "-$plain"
                    TransactionType.INCOME -> "+$plain"
                    TransactionType.OTHER -> plain
                }
            }
            tvAmount.text = amountStr
            tvAmount.setTextColor(
                when (record.type) {
                    TransactionType.INCOME -> Color.parseColor("#10B981")
                    TransactionType.OTHER -> Color.parseColor("#667085")
                    TransactionType.EXPENSE -> Color.parseColor("#1D2433")
                }
            )

            itemView.setOnClickListener { onClick(record) }
        }
    }

    companion object {
        private const val TYPE_HEADER = 0
        private const val TYPE_ITEM = 1
    }
}

package com.jianji.ledger.ui

import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.graphics.Color
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.jianji.ledger.R
import com.jianji.ledger.capture.AutoCaptureCoordinator
import com.jianji.ledger.data.CsvCodec
import com.jianji.ledger.data.LedgerRepository
import com.jianji.ledger.databinding.ActivityAddEditBinding
import com.jianji.ledger.model.CaptureSource
import com.jianji.ledger.model.CategoryItem
import com.jianji.ledger.model.RecordStatus
import com.jianji.ledger.model.TransactionRecord
import com.jianji.ledger.model.TransactionType
import com.jianji.ledger.security.EncryptionException
import com.jianji.ledger.widget.LedgerWidgetProvider
import java.math.BigDecimal
import java.math.RoundingMode
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

class AddEditTransactionActivity : AppCompatActivity() {

    private lateinit var binding: ActivityAddEditBinding
    private lateinit var repo: LedgerRepository
    private lateinit var categoryAdapter: CategoryGridAdapter

    private var editTxId: Long = -1L
    private var editingRecord: TransactionRecord? = null

    private var currentType: TransactionType = TransactionType.EXPENSE
    private var selectedCategory: String = "消费"
    private var selectedTimestampMs: Long = System.currentTimeMillis()
    private val expr = StringBuilder()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityAddEditBinding.inflate(layoutInflater)
        setContentView(binding.root)

        repo = LedgerRepository.getInstance(this)
        editTxId = intent.getLongExtra(EXTRA_TX_ID, -1L)

        if (editTxId > 0L) {
            editingRecord = repo.getTransactionById(editTxId)
        }

        categoryAdapter = CategoryGridAdapter { cat ->
            selectedCategory = cat.name
            categoryAdapter.setSelected(cat.name)
        }
        binding.rvCategories.layoutManager = GridLayoutManager(this, 5)
        binding.rvCategories.adapter = categoryAdapter

        setupFromRecord(editingRecord)
        bindTabs()
        bindDatePicker()
        bindKeypad()

        binding.btnClose.setOnClickListener { finish() }
        binding.btnDelete.setOnClickListener { confirmDelete() }
    }

    private fun setupFromRecord(record: TransactionRecord?) {
        if (record == null) {
            binding.tvScreenTitle.text = "记一笔"
            binding.btnDelete.visibility = View.INVISIBLE
            binding.layoutEditMeta.visibility = View.GONE
            switchType(TransactionType.EXPENSE, keepCategory = false)
            updateDateLabel()
            updateAmountDisplay()
            return
        }

        binding.tvScreenTitle.text = if (record.status == RecordStatus.PENDING) "确认自动识别账单" else "编辑账单"
        binding.btnDelete.visibility = View.VISIBLE
        binding.layoutEditMeta.visibility = View.VISIBLE

        val mergedText = record.mergedSources.distinct().joinToString(" + ") { it.badgeLabel }
        val accountText = if (record.paymentAccount.isNotBlank()) " · ${record.paymentAccount}" else ""
        binding.tvSourceMeta.text = if (record.hasCorruptedFields) {
            "来源：$mergedText$accountText（密文异常：已锁定文本字段以防覆盖）"
        } else {
            "来源：$mergedText$accountText"
        }
        binding.cbExcludeBudget.isChecked = record.excludeFromBudget

        selectedTimestampMs = record.timestampMs
        selectedCategory = record.categoryName
        expr.clear()
        expr.append(CsvCodec.formatCentsPlain(record.amountCents))
        binding.etMerchant.setText(record.merchant)
        binding.etNote.setText(record.note)
        if (record.hasCorruptedFields) {
            binding.etMerchant.isEnabled = false
            binding.etNote.isEnabled = false
            Toast.makeText(this, "检测到加密字段异常，为保护原始数据已禁止修改文本字段", Toast.LENGTH_LONG).show()
        }

        switchType(record.type, keepCategory = true)
        updateDateLabel()
        updateAmountDisplay()
    }

    private fun bindTabs() {
        binding.tabExpense.setOnClickListener { switchType(TransactionType.EXPENSE, keepCategory = false) }
        binding.tabIncome.setOnClickListener { switchType(TransactionType.INCOME, keepCategory = false) }
        binding.tabOther.setOnClickListener { switchType(TransactionType.OTHER, keepCategory = false) }
    }

    private fun switchType(type: TransactionType, keepCategory: Boolean) {
        currentType = type
        styleTab(binding.tabExpense, type == TransactionType.EXPENSE)
        styleTab(binding.tabIncome, type == TransactionType.INCOME)
        styleTab(binding.tabOther, type == TransactionType.OTHER)

        if (type == TransactionType.OTHER) {
            binding.cbExcludeBudget.isChecked = true
        }

        val categories = repo.getCategories(type)
        if (!keepCategory || categories.none { it.name == selectedCategory }) {
            selectedCategory = categories.firstOrNull()?.name ?: "消费"
        }
        categoryAdapter.submit(categories, selectedCategory)
    }

    private fun styleTab(tv: TextView, selected: Boolean) {
        tv.setTextColor(getColor(if (selected) R.color.text_primary else R.color.text_secondary))
        tv.setTypeface(null, if (selected) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
    }

    private fun bindDatePicker() {
        binding.btnDateTime.setOnClickListener {
            val cal = Calendar.getInstance().apply { timeInMillis = selectedTimestampMs }
            DatePickerDialog(
                this,
                { _, y, m, d ->
                    cal.set(y, m, d)
                    TimePickerDialog(
                        this,
                        { _, hh, mm ->
                            cal.set(Calendar.HOUR_OF_DAY, hh)
                            cal.set(Calendar.MINUTE, mm)
                            selectedTimestampMs = cal.timeInMillis
                            updateDateLabel()
                        },
                        cal.get(Calendar.HOUR_OF_DAY),
                        cal.get(Calendar.MINUTE),
                        true
                    ).show()
                },
                cal.get(Calendar.YEAR),
                cal.get(Calendar.MONTH),
                cal.get(Calendar.DAY_OF_MONTH)
            ).show()
        }
    }

    private fun updateDateLabel() {
        val fmt = SimpleDateFormat("MM.dd HH:mm", Locale.CHINA)
        val calNow = Calendar.getInstance()
        val calSel = Calendar.getInstance().apply { timeInMillis = selectedTimestampMs }
        val isToday = calNow.get(Calendar.YEAR) == calSel.get(Calendar.YEAR) &&
            calNow.get(Calendar.DAY_OF_YEAR) == calSel.get(Calendar.DAY_OF_YEAR)
        binding.btnDateTime.text = if (isToday) {
            "今天 %02d:%02d".format(calSel.get(Calendar.HOUR_OF_DAY), calSel.get(Calendar.MINUTE))
        } else {
            fmt.format(Date(selectedTimestampMs))
        }
    }

    private fun bindKeypad() {
        val digitKeys = listOf(
            binding.key0 to "0",
            binding.key1 to "1",
            binding.key2 to "2",
            binding.key3 to "3",
            binding.key4 to "4",
            binding.key5 to "5",
            binding.key6 to "6",
            binding.key7 to "7",
            binding.key8 to "8",
            binding.key9 to "9"
        )
        for ((view, digit) in digitKeys) {
            view.setOnClickListener { appendToken(digit) }
        }
        binding.keyDot.setOnClickListener { appendDot() }
        binding.keyPlus.setOnClickListener { appendOperator('+') }
        binding.keyMinus.setOnClickListener { appendOperator('-') }
        binding.keyBackspace.setOnClickListener {
            if (expr.isNotEmpty()) {
                expr.deleteCharAt(expr.length - 1)
                updateAmountDisplay()
            }
        }
        binding.keyAgain.setOnClickListener {
            if (saveTransaction()) {
                Toast.makeText(this, "已保存，继续记下一笔", Toast.LENGTH_SHORT).show()
                editingRecord = null
                editTxId = -1L
                expr.clear()
                binding.etMerchant.setText("")
                binding.etNote.setText("")
                binding.cbExcludeBudget.isChecked = currentType == TransactionType.OTHER
                updateAmountDisplay()
            }
        }
        binding.keyDone.setOnClickListener {
            if (saveTransaction()) {
                finish()
            }
        }
    }

    private fun appendToken(digit: String) {
        val lastNumber = expr.split('+', '-').lastOrNull().orEmpty()
        val dotIdx = lastNumber.indexOf('.')
        if (dotIdx >= 0 && lastNumber.length - dotIdx - 1 >= 2) return
        if (lastNumber == "0" && digit == "0") return
        if (expr.length < 18) {
            expr.append(digit)
            updateAmountDisplay()
        }
    }

    private fun appendDot() {
        val lastNumber = expr.split('+', '-').lastOrNull().orEmpty()
        if (lastNumber.contains('.')) return
        if (lastNumber.isEmpty()) expr.append("0.") else expr.append('.')
        updateAmountDisplay()
    }

    private fun appendOperator(op: Char) {
        if (expr.isEmpty()) return
        val last = expr.last()
        if (last == '+' || last == '-') {
            expr.setCharAt(expr.length - 1, op)
        } else {
            expr.append(op)
        }
        updateAmountDisplay()
    }

    private fun updateAmountDisplay() {
        val raw = expr.toString()
        binding.tvAmountDisplay.text = if (raw.isEmpty()) "0.00" else raw
        val hasOperator = raw.drop(1).any { it == '+' || it == '-' }
        binding.keyDone.text = if (hasOperator) "=" else "完成"
    }

    private fun evaluateExpressionCents(): Long {
        val raw = expr.toString().trimEnd('+', '-', '.')
        if (raw.isEmpty()) return 0L
        var total = BigDecimal.ZERO
        var currentOp = '+'
        val token = StringBuilder()

        fun flushToken() {
            if (token.isEmpty()) return
            val value = token.toString().toBigDecimalOrNull() ?: BigDecimal.ZERO
            total = if (currentOp == '-') total.subtract(value) else total.add(value)
            token.setLength(0)
        }

        for (i in raw.indices) {
            val ch = raw[i]
            if ((ch == '+' || ch == '-') && i > 0) {
                flushToken()
                currentOp = ch
            } else {
                token.append(ch)
            }
        }
        flushToken()

        return total.movePointRight(2).setScale(0, RoundingMode.HALF_UP).toLong()
    }

    private fun saveTransaction(): Boolean {
        val raw = expr.toString()
        if (raw.drop(1).any { it == '+' || it == '-' } && binding.keyDone.text == "=") {
            val evaluated = evaluateExpressionCents()
            if (evaluated > 0L) {
                expr.clear()
                expr.append(CsvCodec.formatCentsPlain(evaluated))
                updateAmountDisplay()
            }
        }

        val amountCents = evaluateExpressionCents()
        if (amountCents <= 0L) {
            Toast.makeText(this, "请输入大于 0 的金额", Toast.LENGTH_SHORT).show()
            return false
        }

        val merchantText = binding.etMerchant.text?.toString()?.trim().orEmpty()
        val noteText = binding.etNote.text?.toString()?.trim().orEmpty()
        val base = editingRecord
        val record = if (base != null) {
            base.copy(
                type = currentType,
                amountCents = amountCents,
                categoryName = selectedCategory,
                merchant = merchantText.ifEmpty { selectedCategory },
                note = noteText,
                timestampMs = selectedTimestampMs,
                excludeFromBudget = binding.cbExcludeBudget.isChecked || currentType == TransactionType.OTHER
            )
        } else {
            TransactionRecord(
                type = currentType,
                amountCents = amountCents,
                categoryName = selectedCategory,
                merchant = merchantText.ifEmpty { selectedCategory },
                note = noteText,
                source = CaptureSource.MANUAL,
                mergedSources = listOf(CaptureSource.MANUAL),
                timestampMs = selectedTimestampMs,
                excludeFromBudget = binding.cbExcludeBudget.isChecked || currentType == TransactionType.OTHER
            )
        }

        val savedOk = if (base != null && base.id > 0L) {
            AutoCaptureCoordinator.commitEditedTransaction(this, record)
        } else {
            try {
                val newId = repo.insertTransaction(record)
                if (newId > 0L) {
                    AutoCaptureCoordinator.onTransactionCommitted(this, record.copy(id = newId))
                    true
                } else {
                    false
                }
            } catch (_: EncryptionException) {
                false
            }
        }
        if (!savedOk) {
            Toast.makeText(this, "本地加密保存失败，未写入明文数据", Toast.LENGTH_LONG).show()
            return false
        }
        LedgerWidgetProvider.refreshAll(this)
        return true
    }

    private fun confirmDelete() {
        AlertDialog.Builder(this)
            .setTitle("删除这笔账单？")
            .setMessage("删除后无法恢复。")
            .setPositiveButton("删除") { _, _ ->
                if (editTxId > 0L) {
                    AutoCaptureCoordinator.cancelOrUndoTransactionAsync(
                        this,
                        editTxId,
                        editingRecord?.notificationId ?: -1
                    )
                }
                finish()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private class CategoryGridAdapter(
        private val onClick: (CategoryItem) -> Unit
    ) : RecyclerView.Adapter<CategoryGridAdapter.VH>() {

        private var items: List<CategoryItem> = emptyList()
        private var selectedName: String = ""

        fun submit(list: List<CategoryItem>, selected: String) {
            items = list
            selectedName = selected
            notifyDataSetChanged()
        }

        fun setSelected(name: String) {
            selectedName = name
            notifyDataSetChanged()
        }

        override fun getItemCount(): Int = items.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val v = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_category_grid, parent, false)
            return VH(v)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = items[position]
            val isSelected = item.name == selectedName
            holder.tvIcon.text = item.name.take(1)
            holder.tvName.text = item.name
            if (isSelected) {
                holder.tvIcon.setBackgroundResource(R.drawable.bg_circle_blue)
                holder.tvIcon.setTextColor(Color.WHITE)
                holder.tvName.setTextColor(Color.parseColor("#3B71F6"))
                holder.tvName.setTypeface(null, android.graphics.Typeface.BOLD)
            } else {
                holder.tvIcon.setBackgroundResource(R.drawable.bg_pill_blue_soft)
                holder.tvIcon.setTextColor(Color.parseColor("#3B71F6"))
                holder.tvName.setTextColor(Color.parseColor("#667085"))
                holder.tvName.setTypeface(null, android.graphics.Typeface.NORMAL)
            }
            holder.itemView.setOnClickListener { onClick(item) }
        }

        class VH(view: View) : RecyclerView.ViewHolder(view) {
            val tvIcon: TextView = view.findViewById(R.id.tvCategoryIcon)
            val tvName: TextView = view.findViewById(R.id.tvCategoryName)
        }
    }

    companion object {
        const val EXTRA_TX_ID = "extra_tx_id"
    }
}

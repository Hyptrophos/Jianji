package com.jianji.ledger.data

import com.jianji.ledger.model.CaptureSource
import com.jianji.ledger.model.TransactionRecord
import com.jianji.ledger.model.TransactionType
import java.math.BigDecimal
import java.math.RoundingMode
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object CsvCodec {

    private const val HEADER = "时间,类型,金额(元),分类,商户/摘要,备注,来源,支付账户,不计入预算"
    private val dateFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA)

    fun encode(records: List<TransactionRecord>): String {
        val sb = StringBuilder()
        // UTF-8 BOM for Microsoft Excel & WPS compatibility on Windows/Android
        sb.append('\uFEFF')
        sb.append(HEADER).append('\n')
        for (r in records) {
            val timeStr = synchronized(dateFormat) { dateFormat.format(Date(r.timestampMs)) }
            val amountStr = formatCentsPlain(r.amountCents)
            val fields = listOf(
                timeStr,
                r.type.displayName,
                amountStr,
                r.categoryName,
                r.merchant,
                r.note,
                r.source.badgeLabel,
                r.paymentAccount,
                if (r.excludeFromBudget) "是" else "否"
            )
            sb.append(fields.joinToString(",") { escapeCsv(it) }).append('\n')
        }
        return sb.toString()
    }

    fun decode(csvText: String): List<TransactionRecord> {
        val clean = csvText.removePrefix("\uFEFF")
        val rows = parseCsvRows(clean)
        if (rows.isEmpty()) return emptyList()
        return runCatching {
            BillImportParser.parseTable(rows).records
        }.getOrDefault(emptyList())
    }

    fun formatCentsPlain(cents: Long): String {
        val abs = BigDecimal.valueOf(cents, 2)
        return abs.setScale(2, RoundingMode.HALF_UP).toPlainString()
    }

    internal fun parseCents(raw: String): Long? {
        val normalized = raw
            .replace("¥", "")
            .replace("￥", "")
            .replace(",", "")
            .replace("元", "")
            .replace("+", "")
            .replace("-", "")
            .replace("\t", "")
            .replace(" ", "")
            .trim()
        if (normalized.isEmpty()) return null
        return runCatching {
            BigDecimal(normalized).abs().movePointRight(2).setScale(0, RoundingMode.HALF_UP).toLong()
        }.getOrNull()
    }

    internal fun parseTime(raw: String): Long? {
        val cleaned = raw.replace('\u00A0', ' ').replace("\t", "").trim()
        if (cleaned.isEmpty()) return null
        val patterns = listOf(
            "yyyy-MM-dd HH:mm:ss",
            "yyyy/MM/dd HH:mm:ss",
            "yyyy-M-d H:mm:ss",
            "yyyy/M/d H:mm:ss",
            "yyyy-MM-dd HH:mm",
            "yyyy/MM/dd HH:mm",
            "yyyy-M-d H:mm",
            "yyyy/M/d H:mm",
            "yyyy-MM-dd",
            "yyyy/MM/dd",
            "yyyy-M-d",
            "yyyy/M/d"
        )
        for (p in patterns) {
            val fmt = SimpleDateFormat(p, Locale.CHINA)
            val parsed = runCatching { fmt.parse(cleaned)?.time }.getOrNull()
            if (parsed != null) return parsed
        }
        return cleaned.toLongOrNull()
    }

    private fun escapeCsv(value: String): String {
        val needsQuote = value.contains(',') || value.contains('"') || value.contains('\n') || value.contains('\r')
        if (!needsQuote) return value
        return "\"${value.replace("\"", "\"\"")}\""
    }

    internal fun parseCsvRows(text: String): List<List<String>> {
        val rows = mutableListOf<List<String>>()
        var currentRow = mutableListOf<String>()
        val field = StringBuilder()
        var inQuotes = false
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            if (inQuotes) {
                if (ch == '"') {
                    if (i + 1 < text.length && text[i + 1] == '"') {
                        field.append('"')
                        i++
                    } else {
                        inQuotes = false
                    }
                } else {
                    field.append(ch)
                }
            } else {
                when (ch) {
                    '"' -> inQuotes = true
                    ',' -> {
                        currentRow.add(field.toString())
                        field.setLength(0)
                    }
                    '\n' -> {
                        currentRow.add(field.toString())
                        field.setLength(0)
                        if (currentRow.any { it.isNotBlank() }) rows.add(currentRow)
                        currentRow = mutableListOf()
                    }
                    '\r' -> Unit
                    else -> field.append(ch)
                }
            }
            i++
        }
        if (field.isNotEmpty() || currentRow.isNotEmpty()) {
            currentRow.add(field.toString())
            if (currentRow.any { it.isNotBlank() }) rows.add(currentRow)
        }
        return rows
    }
}

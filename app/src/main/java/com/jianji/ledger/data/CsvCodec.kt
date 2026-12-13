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

        val result = mutableListOf<TransactionRecord>()
        val startIndex = if (rows.first().firstOrNull()?.contains("时间") == true) 1 else 0
        for (i in startIndex until rows.size) {
            val cols = rows[i]
            if (cols.size < 4) continue
            val timeStr = cols[0].trim()
            val typeStr = cols[1].trim()
            val amountStr = cols[2].trim()
            val category = cols[3].trim().ifEmpty { "消费" }
            val merchant = cols.getOrNull(4)?.trim().orEmpty()
            val note = cols.getOrNull(5)?.trim().orEmpty()
            val sourceLabel = cols.getOrNull(6)?.trim().orEmpty()
            val account = cols.getOrNull(7)?.trim().orEmpty()
            val excludeStr = cols.getOrNull(8)?.trim().orEmpty()

            val timestamp = parseTime(timeStr) ?: continue
            val cents = parseCents(amountStr) ?: continue
            if (cents <= 0L) continue

            val type = when (typeStr) {
                "收入", "INCOME" -> TransactionType.INCOME
                "其他", "OTHER" -> TransactionType.OTHER
                else -> TransactionType.EXPENSE
            }
            val source = when {
                sourceLabel.contains("微信") -> CaptureSource.WECHAT_ACCESSIBILITY
                sourceLabel.contains("支付宝") -> CaptureSource.ALIPAY_ACCESSIBILITY
                sourceLabel.contains("银行通知") -> CaptureSource.BANK_NOTIFICATION
                sourceLabel.contains("短信") -> CaptureSource.BANK_SMS
                else -> CaptureSource.MANUAL
            }
            val exclude = excludeStr == "是" || excludeStr.equals("true", true) || excludeStr == "1"

            result.add(
                TransactionRecord(
                    type = type,
                    amountCents = cents,
                    categoryName = category,
                    merchant = merchant,
                    note = note,
                    source = source,
                    mergedSources = listOf(source),
                    paymentAccount = account,
                    timestampMs = timestamp,
                    excludeFromBudget = exclude
                )
            )
        }
        return result
    }

    fun formatCentsPlain(cents: Long): String {
        val abs = BigDecimal.valueOf(cents, 2)
        return abs.setScale(2, RoundingMode.HALF_UP).toPlainString()
    }

    private fun parseCents(raw: String): Long? {
        val normalized = raw.replace("¥", "").replace("￥", "").replace(",", "").trim()
        return runCatching {
            BigDecimal(normalized).movePointRight(2).setScale(0, RoundingMode.HALF_UP).toLong()
        }.getOrNull()
    }

    private fun parseTime(raw: String): Long? {
        if (raw.isEmpty()) return null
        val patterns = listOf(
            "yyyy-MM-dd HH:mm:ss",
            "yyyy/MM/dd HH:mm:ss",
            "yyyy-MM-dd HH:mm",
            "yyyy-MM-dd"
        )
        for (p in patterns) {
            val fmt = SimpleDateFormat(p, Locale.CHINA)
            val parsed = runCatching { fmt.parse(raw)?.time }.getOrNull()
            if (parsed != null) return parsed
        }
        return raw.toLongOrNull()
    }

    private fun escapeCsv(value: String): String {
        val needsQuote = value.contains(',') || value.contains('"') || value.contains('\n') || value.contains('\r')
        if (!needsQuote) return value
        return "\"${value.replace("\"", "\"\"")}\""
    }

    private fun parseCsvRows(text: String): List<List<String>> {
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

package com.jianji.ledger.data

import com.jianji.ledger.capture.TransactionDeduplicator
import com.jianji.ledger.capture.parser.CategoryClassifier
import com.jianji.ledger.model.CaptureSource
import com.jianji.ledger.model.TransactionRecord
import com.jianji.ledger.model.TransactionType
import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.util.zip.ZipEntry
import java.util.zip.ZipException
import java.util.zip.ZipInputStream
import kotlin.math.abs

enum class BillImportFormat(val displayName: String) {
    JIANJI_CSV("简记 CSV 备份"),
    WECHAT_BILL("微信支付账单"),
    ALIPAY_NEW("支付宝账单"),
    ALIPAY_CLASSIC("支付宝旧版账单")
}

data class BillImportResult(
    val format: BillImportFormat,
    val records: List<TransactionRecord>,
    val skippedInvalidStatus: Int = 0,
    val skippedMalformed: Int = 0
)

sealed class BillImportException(message: String) : Exception(message) {
    class EncryptedZip : BillImportException(
        "检测到加密的压缩包。微信/支付宝导出的 ZIP 压缩包带有 6 位数字解压密码，请先在小米「文件管理」中输入密码解压出 .xlsx 或 .csv 文件后，再返回简记导入。"
    )

    class FileTooLarge : BillImportException(
        "账单文件或压缩包超过安全解析限制（单条目 25 MB、累计解压 50 MB、最多 100 个条目），请确认选择了正确的账单文件。"
    )

    class UnsupportedFormat(val detail: String = "") : BillImportException(
        buildString {
            append("未识别到支持的账单表头。目前支持：微信支付导出的 .xlsx / .csv、支付宝导出的 .csv、未加密的包含账单的 .zip，以及简记导出的 .csv。")
            if (detail.isNotBlank()) {
                append("\n(").append(detail).append(")")
            }
        }
    )
}

data class ImportDedupeResult(
    val toInsert: List<TransactionRecord>,
    val duplicateCount: Int
)

object BillImportParser {

    private const val HEADER_SCAN_LIMIT = 60
    private const val FUZZY_LIVE_OVERLAP_MS = 120_000L

    private val invalidStatuses = setOf(
        "支付失败", "交易关闭", "已关闭", "已取消", "已撤销",
        "未支付", "等待付款", "等待买家付款", "交易失败"
    )

    fun importBytes(bytes: ByteArray, fileName: String = ""): BillImportResult {
        if (bytes.size > XlsxSheetReader.MAX_ENTRY_BYTES) {
            throw BillImportException.FileTooLarge()
        }
        if (bytes.isEmpty()) {
            throw BillImportException.UnsupportedFormat("文件内容为空")
        }

        if (XlsxSheetReader.isZipSignature(bytes)) {
            if (XlsxSheetReader.isZipEncrypted(bytes)) {
                throw BillImportException.EncryptedZip()
            }
            val isXlsx = try {
                XlsxSheetReader.isXlsxArchive(bytes)
            } catch (_: IllegalStateException) {
                throw BillImportException.FileTooLarge()
            }
            if (isXlsx) {
                val rows = try {
                    XlsxSheetReader.readFirstSheet(bytes)
                } catch (_: IllegalStateException) {
                    throw BillImportException.FileTooLarge()
                } catch (err: Exception) {
                    throw BillImportException.UnsupportedFormat("XLSX 解析失败：${err.message}")
                }
                return parseTable(rows)
            }
            return importPlainZip(bytes)
        }

        return decodeTextAndParse(bytes, fileName)
    }

    private fun importPlainZip(zipBytes: ByteArray): BillImportResult {
        val parsedResults = mutableListOf<BillImportResult>()
        try {
            ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
                var entry: ZipEntry? = zis.nextEntry
                var entryCount = 0
                var totalUncompressed = 0
                while (entry != null) {
                    entryCount++
                    if (entryCount > XlsxSheetReader.MAX_ARCHIVE_ENTRIES) {
                        throw IllegalStateException("ZIP 条目数量超过限制")
                    }
                    val remaining = XlsxSheetReader.MAX_ARCHIVE_UNCOMPRESSED_BYTES - totalUncompressed
                    if (remaining < 0) throw IllegalStateException("ZIP 解压总量超过限制")
                    val limit = minOf(XlsxSheetReader.MAX_ENTRY_BYTES, remaining)

                    val name = entry.name.replace('\\', '/')
                    val baseName = name.substringAfterLast('/')
                    val skipEntry = entry.isDirectory ||
                        name.startsWith("__MACOSX/", ignoreCase = true) ||
                        baseName.startsWith(".")
                    val lower = baseName.lowercase()
                    if (!skipEntry && (lower.endsWith(".xlsx") || lower.endsWith(".csv"))) {
                        val entryBytes = XlsxSheetReader.readEntryBounded(zis, limit)
                        totalUncompressed += entryBytes.size
                        if (lower.endsWith(".xlsx")) {
                            val rows = XlsxSheetReader.readFirstSheet(entryBytes)
                            parsedResults.add(parseTable(rows))
                        } else {
                            parsedResults.add(decodeTextAndParse(entryBytes, baseName))
                        }
                    } else {
                        totalUncompressed += XlsxSheetReader.skipEntryBounded(zis, limit)
                    }
                    zis.closeEntry()
                    entry = zis.nextEntry
                }
            }
        } catch (e: BillImportException) {
            throw e
        } catch (e: ZipException) {
            val msg = e.message.orEmpty()
            if (msg.contains("encrypt", ignoreCase = true) || msg.contains("password", ignoreCase = true)) {
                throw BillImportException.EncryptedZip()
            }
            throw BillImportException.UnsupportedFormat("ZIP 读取失败：$msg")
        } catch (e: IllegalStateException) {
            throw BillImportException.FileTooLarge()
        }

        if (parsedResults.isEmpty()) {
            throw BillImportException.UnsupportedFormat("压缩包内未找到 .xlsx 或 .csv 账单文件")
        }

        val combined = parsedResults.flatMap { it.records }
        return BillImportResult(
            format = parsedResults.first().format,
            records = combined,
            skippedInvalidStatus = parsedResults.sumOf { it.skippedInvalidStatus },
            skippedMalformed = parsedResults.sumOf { it.skippedMalformed }
        )
    }

    private fun decodeTextAndParse(bytes: ByteArray, fileName: String): BillImportResult {
        // Explicit BOM handling first
        if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()) {
            val text = String(bytes, 3, bytes.size - 3, Charsets.UTF_8)
            return parseTable(CsvCodec.parseCsvRows(text))
        }
        if (bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) {
            val text = String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE)
            return parseTable(CsvCodec.parseCsvRows(text))
        }
        if (bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) {
            val text = String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE)
            return parseTable(CsvCodec.parseCsvRows(text))
        }

        val strictUtf8 = decodeStrict(bytes, Charsets.UTF_8)
        if (strictUtf8 != null) {
            return try {
                parseTable(CsvCodec.parseCsvRows(strictUtf8))
            } catch (utfErr: BillImportException.UnsupportedFormat) {
                val gbText = String(bytes, Charset.forName("GB18030"))
                runCatching { parseTable(CsvCodec.parseCsvRows(gbText)) }.getOrElse {
                    val hint = if (fileName.isNotBlank()) "文件：$fileName" else utfErr.detail
                    throw BillImportException.UnsupportedFormat(hint)
                }
            }
        }

        val gbText = String(bytes, Charset.forName("GB18030"))
        return parseTable(CsvCodec.parseCsvRows(gbText))
    }

    private fun decodeStrict(bytes: ByteArray, charset: Charset): String? {
        return try {
            val decoder = charset.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            decoder.decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: CharacterCodingException) {
            null
        }
    }

    fun parseTable(rows: List<List<String>>): BillImportResult {
        if (rows.isEmpty()) {
            throw BillImportException.UnsupportedFormat("表格无数据行")
        }

        val scanEnd = minOf(rows.size, HEADER_SCAN_LIMIT)
        for (idx in 0 until scanEnd) {
            val headerMap = buildHeaderMap(rows[idx])
            val format = detectFormat(headerMap) ?: continue
            return when (format) {
                BillImportFormat.JIANJI_CSV -> parseJianJiRows(rows, idx, headerMap)
                BillImportFormat.ALIPAY_NEW -> parseAlipayNewRows(rows, idx, headerMap)
                BillImportFormat.ALIPAY_CLASSIC -> parseAlipayClassicRows(rows, idx, headerMap)
                BillImportFormat.WECHAT_BILL -> parseWeChatRows(rows, idx, headerMap)
            }
        }
        throw BillImportException.UnsupportedFormat("前 $scanEnd 行未找到已知表头")
    }

    private fun buildHeaderMap(row: List<String>): Map<String, Int> {
        val map = LinkedHashMap<String, Int>(row.size)
        for ((index, cell) in row.withIndex()) {
            val normalized = normalizeHeader(cell)
            if (normalized.isNotEmpty() && !map.containsKey(normalized)) {
                map[normalized] = index
            }
        }
        return map
    }

    private fun normalizeHeader(raw: String): String {
        return raw.removePrefix("\uFEFF")
            .replace('\u00A0', ' ')
            .trim()
            .replace('（', '(')
            .replace('）', ')')
    }

    private fun detectFormat(headers: Map<String, Int>): BillImportFormat? {
        val keys = headers.keys
        if ("时间" in keys && "类型" in keys && ("金额(元)" in keys || "金额" in keys) && "分类" in keys && "交易时间" !in keys) {
            return BillImportFormat.JIANJI_CSV
        }
        if ("交易时间" in keys && "交易对方" in keys &&
            ("交易分类" in keys || "商品说明" in keys || "收/付款方式" in keys || "交易订单号" in keys)
        ) {
            return BillImportFormat.ALIPAY_NEW
        }
        if ("交易对方" in keys && ("付款时间" in keys || "交易创建时间" in keys || "商品名称" in keys)) {
            return BillImportFormat.ALIPAY_CLASSIC
        }
        if ("交易时间" in keys && "交易对方" in keys && "收/支" in keys &&
            ("商品" in keys || "交易类型" in keys || "当前状态" in keys || "支付方式" in keys)
        ) {
            return BillImportFormat.WECHAT_BILL
        }
        return null
    }

    private fun parseJianJiRows(
        rows: List<List<String>>,
        headerIdx: Int,
        headers: Map<String, Int>
    ): BillImportResult {
        val timeCol = headers["时间"] ?: 0
        val typeCol = headers["类型"] ?: 1
        val amountCol = headers["金额(元)"] ?: headers["金额"] ?: 2
        val categoryCol = headers["分类"] ?: 3
        val merchantCol = headers["商户/摘要"] ?: 4
        val noteCol = headers["备注"] ?: 5
        val sourceCol = headers["来源"] ?: 6
        val accountCol = headers["支付账户"] ?: 7
        val excludeCol = headers["不计入预算"] ?: 8

        val records = mutableListOf<TransactionRecord>()
        var skippedMalformed = 0

        for (i in (headerIdx + 1) until rows.size) {
            val cols = rows[i]
            if (cols.size < 4) continue
            val timeStr = col(cols, timeCol)
            val timestamp = CsvCodec.parseTime(timeStr)
            val cents = CsvCodec.parseCents(col(cols, amountCol))
            if (timestamp == null || cents == null || cents <= 0L) {
                skippedMalformed++
                continue
            }

            val typeStr = col(cols, typeCol)
            val type = when (typeStr) {
                "收入", "INCOME" -> TransactionType.INCOME
                "其他", "OTHER" -> TransactionType.OTHER
                else -> TransactionType.EXPENSE
            }
            val category = col(cols, categoryCol).ifEmpty { "消费" }
            val merchant = col(cols, merchantCol)
            val note = col(cols, noteCol)
            val sourceLabel = col(cols, sourceCol)
            val account = col(cols, accountCol)
            val excludeStr = col(cols, excludeCol)

            val source = when {
                sourceLabel.contains("微信账单导入") -> CaptureSource.WECHAT_IMPORT
                sourceLabel.contains("支付宝账单导入") -> CaptureSource.ALIPAY_IMPORT
                sourceLabel.contains("微信") -> CaptureSource.WECHAT_ACCESSIBILITY
                sourceLabel.contains("支付宝") -> CaptureSource.ALIPAY_ACCESSIBILITY
                sourceLabel.contains("银行通知") -> CaptureSource.BANK_NOTIFICATION
                sourceLabel.contains("短信") -> CaptureSource.BANK_SMS
                else -> CaptureSource.MANUAL
            }
            val exclude = excludeStr == "是" || excludeStr.equals("true", true) || excludeStr == "1"

            records.add(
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
        return BillImportResult(
            format = BillImportFormat.JIANJI_CSV,
            records = records,
            skippedMalformed = skippedMalformed
        )
    }

    private fun parseWeChatRows(
        rows: List<List<String>>,
        headerIdx: Int,
        headers: Map<String, Int>
    ): BillImportResult {
        val timeCol = headers["交易时间"]
        val txTypeCol = headers["交易类型"]
        val partyCol = headers["交易对方"]
        val productCol = headers["商品"]
        val dirCol = headers["收/支"]
        val amountCol = headers["金额(元)"] ?: headers["金额"]
        val payMethodCol = headers["支付方式"]
        val statusCol = headers["当前状态"]
        val orderCol = headers["交易单号"]
        val noteCol = headers["备注"]

        val records = mutableListOf<TransactionRecord>()
        var skippedInvalid = 0
        var skippedMalformed = 0

        for (i in (headerIdx + 1) until rows.size) {
            val cols = rows[i]
            if (isFooterOrSeparatorRow(cols)) continue

            val status = cleanPlaceholder(colOpt(cols, statusCol))
            if (isInvalidStatus(status)) {
                skippedInvalid++
                continue
            }

            val timestamp = CsvCodec.parseTime(colOpt(cols, timeCol))
            val cents = CsvCodec.parseCents(colOpt(cols, amountCol))
            if (timestamp == null || cents == null || cents <= 0L) {
                skippedMalformed++
                continue
            }

            val txType = cleanPlaceholder(colOpt(cols, txTypeCol))
            val counterparty = cleanPlaceholder(colOpt(cols, partyCol))
            val product = cleanPlaceholder(colOpt(cols, productCol))
            val dir = cleanPlaceholder(colOpt(cols, dirCol))
            val payMethod = cleanPlaceholder(colOpt(cols, payMethodCol))
            val orderId = cleanPlaceholder(colOpt(cols, orderCol))
            val noteRaw = cleanPlaceholder(colOpt(cols, noteCol))

            val type = mapDirection(dir)
            val merchant = counterparty.ifBlank { product }.ifBlank { txType }.ifBlank { "微信账单" }
            val note = buildNote(merchant, product, noteRaw)
            val combinedText = "$txType $counterparty $product"

            val category = when (type) {
                TransactionType.EXPENSE -> {
                    if (txType.contains("群收款")) {
                        "人情社交"
                    } else {
                        CategoryClassifier.classifyExpense(combinedText)
                    }
                }
                TransactionType.INCOME -> CategoryClassifier.classifyIncome(combinedText)
                TransactionType.OTHER -> classifyOtherTransaction(combinedText)
            }
            val excludeFromBudget = type == TransactionType.OTHER ||
                CategoryClassifier.isBudgetExcluded(type, combinedText)

            records.add(
                TransactionRecord(
                    type = type,
                    amountCents = cents,
                    categoryName = category,
                    merchant = merchant,
                    note = note,
                    source = CaptureSource.WECHAT_IMPORT,
                    mergedSources = listOf(CaptureSource.WECHAT_IMPORT),
                    paymentAccount = payMethod,
                    timestampMs = timestamp,
                    excludeFromBudget = excludeFromBudget,
                    rawSnippet = if (orderId.isNotEmpty()) "WX:$orderId" else "",
                    mentionsThirdPartyGateway = true
                )
            )
        }

        return BillImportResult(
            format = BillImportFormat.WECHAT_BILL,
            records = records,
            skippedInvalidStatus = skippedInvalid,
            skippedMalformed = skippedMalformed
        )
    }

    private fun parseAlipayNewRows(
        rows: List<List<String>>,
        headerIdx: Int,
        headers: Map<String, Int>
    ): BillImportResult {
        val timeCol = headers["交易时间"]
        val alipayCatCol = headers["交易分类"]
        val partyCol = headers["交易对方"]
        val productCol = headers["商品说明"] ?: headers["商品名称"]
        val dirCol = headers["收/支"]
        val amountCol = headers["金额"] ?: headers["金额(元)"]
        val payMethodCol = headers["收/付款方式"]
        val statusCol = headers["交易状态"]
        val orderCol = headers["交易订单号"] ?: headers["交易号"]
        val noteCol = headers["备注"]

        val records = mutableListOf<TransactionRecord>()
        var skippedInvalid = 0
        var skippedMalformed = 0

        for (i in (headerIdx + 1) until rows.size) {
            val cols = rows[i]
            if (isFooterOrSeparatorRow(cols)) continue

            val status = cleanPlaceholder(colOpt(cols, statusCol))
            if (isInvalidStatus(status)) {
                skippedInvalid++
                continue
            }

            val timestamp = CsvCodec.parseTime(colOpt(cols, timeCol))
            val cents = CsvCodec.parseCents(colOpt(cols, amountCol))
            if (timestamp == null || cents == null || cents <= 0L) {
                skippedMalformed++
                continue
            }

            val alipayCat = cleanPlaceholder(colOpt(cols, alipayCatCol))
            val counterparty = cleanPlaceholder(colOpt(cols, partyCol))
            val product = cleanPlaceholder(colOpt(cols, productCol))
            val dir = cleanPlaceholder(colOpt(cols, dirCol))
            val payMethod = cleanPlaceholder(colOpt(cols, payMethodCol))
            val orderId = cleanPlaceholder(colOpt(cols, orderCol))
            val noteRaw = cleanPlaceholder(colOpt(cols, noteCol))

            val type = mapDirection(dir)
            val merchant = counterparty.ifBlank { product }.ifBlank { alipayCat }.ifBlank { "支付宝账单" }
            val note = buildNote(merchant, product, noteRaw)
            val combinedText = "$alipayCat $counterparty $product"

            val category = when (type) {
                TransactionType.EXPENSE -> mapAlipayExpenseCategory(alipayCat, "$counterparty $product")
                TransactionType.INCOME -> CategoryClassifier.classifyIncome(combinedText)
                TransactionType.OTHER -> classifyOtherTransaction(combinedText)
            }
            val excludeFromBudget = type == TransactionType.OTHER ||
                CategoryClassifier.isBudgetExcluded(type, combinedText)

            records.add(
                TransactionRecord(
                    type = type,
                    amountCents = cents,
                    categoryName = category,
                    merchant = merchant,
                    note = note,
                    source = CaptureSource.ALIPAY_IMPORT,
                    mergedSources = listOf(CaptureSource.ALIPAY_IMPORT),
                    paymentAccount = payMethod,
                    timestampMs = timestamp,
                    excludeFromBudget = excludeFromBudget,
                    rawSnippet = if (orderId.isNotEmpty()) "ALI:$orderId" else "",
                    mentionsThirdPartyGateway = true
                )
            )
        }

        return BillImportResult(
            format = BillImportFormat.ALIPAY_NEW,
            records = records,
            skippedInvalidStatus = skippedInvalid,
            skippedMalformed = skippedMalformed
        )
    }

    private fun parseAlipayClassicRows(
        rows: List<List<String>>,
        headerIdx: Int,
        headers: Map<String, Int>
    ): BillImportResult {
        val payTimeCol = headers["付款时间"]
        val createTimeCol = headers["交易创建时间"]
        val modTimeCol = headers["最近修改时间"]
        val partyCol = headers["交易对方"]
        val productCol = headers["商品名称"] ?: headers["商品说明"]
        val dirCol = headers["收/支"]
        val amountCol = headers["金额(元)"] ?: headers["金额"]
        val statusCol = headers["交易状态"] ?: headers["资金状态"]
        val orderCol = headers["交易号"]
        val noteCol = headers["备注"]

        val records = mutableListOf<TransactionRecord>()
        var skippedInvalid = 0
        var skippedMalformed = 0

        for (i in (headerIdx + 1) until rows.size) {
            val cols = rows[i]
            if (isFooterOrSeparatorRow(cols)) continue

            val status = cleanPlaceholder(colOpt(cols, statusCol))
            if (isInvalidStatus(status)) {
                skippedInvalid++
                continue
            }

            val timestamp = CsvCodec.parseTime(cleanPlaceholder(colOpt(cols, payTimeCol)))
                ?: CsvCodec.parseTime(cleanPlaceholder(colOpt(cols, createTimeCol)))
                ?: CsvCodec.parseTime(cleanPlaceholder(colOpt(cols, modTimeCol)))
            val cents = CsvCodec.parseCents(colOpt(cols, amountCol))
            if (timestamp == null || cents == null || cents <= 0L) {
                skippedMalformed++
                continue
            }

            val counterparty = cleanPlaceholder(colOpt(cols, partyCol))
            val product = cleanPlaceholder(colOpt(cols, productCol))
            val dir = cleanPlaceholder(colOpt(cols, dirCol))
            val orderId = cleanPlaceholder(colOpt(cols, orderCol))
            val noteRaw = cleanPlaceholder(colOpt(cols, noteCol))

            val type = mapDirection(dir)
            val merchant = counterparty.ifBlank { product }.ifBlank { "支付宝账单" }
            val note = buildNote(merchant, product, noteRaw)
            val combinedText = "$counterparty $product"

            val category = when (type) {
                TransactionType.EXPENSE -> CategoryClassifier.classifyExpense(combinedText)
                TransactionType.INCOME -> CategoryClassifier.classifyIncome(combinedText)
                TransactionType.OTHER -> classifyOtherTransaction(combinedText)
            }
            val excludeFromBudget = type == TransactionType.OTHER ||
                CategoryClassifier.isBudgetExcluded(type, combinedText)

            records.add(
                TransactionRecord(
                    type = type,
                    amountCents = cents,
                    categoryName = category,
                    merchant = merchant,
                    note = note,
                    source = CaptureSource.ALIPAY_IMPORT,
                    mergedSources = listOf(CaptureSource.ALIPAY_IMPORT),
                    paymentAccount = "",
                    timestampMs = timestamp,
                    excludeFromBudget = excludeFromBudget,
                    rawSnippet = if (orderId.isNotEmpty()) "ALI:$orderId" else "",
                    mentionsThirdPartyGateway = true
                )
            )
        }

        return BillImportResult(
            format = BillImportFormat.ALIPAY_CLASSIC,
            records = records,
            skippedInvalidStatus = skippedInvalid,
            skippedMalformed = skippedMalformed
        )
    }

    /**
     * Filters out records that already exist in DB:
     * 1. Exact order ID match (`WX:<id>` / `ALI:<id>`) across existing records or within the same batch.
     * 2. Exact timestamp + type + amount + same merchant; category is only a fallback
     *    when at least one side has a generic/blank merchant. Distinct concrete merchants
     *    are never merged solely because their categories match.
     * 3. Fuzzy overlap (±120s) ONLY against pre-existing non-import (live captured) records with
     *    matching type + amount and no concrete merchant conflict, consumed 1-to-1 so rapid same-amount
     *    purchases in a bill export are never collapsed against each other.
     */
    fun filterNewRecords(
        incoming: List<TransactionRecord>,
        existingInRange: List<TransactionRecord>
    ): ImportDedupeResult {
        if (incoming.isEmpty()) return ImportDedupeResult(emptyList(), 0)

        val existingOrderIds = HashSet<String>()
        for (ex in existingInRange) {
            extractOrderTag(ex.rawSnippet)?.let { existingOrderIds.add(it) }
        }

        val seenBatchOrderIds = HashSet<String>()
        val consumedExistingIndices = HashSet<Int>()
        val toInsert = ArrayList<TransactionRecord>(incoming.size)
        var dupCount = 0

        for (inc in incoming) {
            val incOrder = extractOrderTag(inc.rawSnippet)
            if (incOrder != null) {
                if (incOrder in existingOrderIds || !seenBatchOrderIds.add(incOrder)) {
                    dupCount++
                    continue
                }
            }

            // Pass 1: exact timestamp + type + amount. Prefer explicit merchant identity.
            // Category can only bridge a generic/blank merchant; two different concrete
            // merchants (e.g. Starbucks vs McDonald's) are separate purchases.
            var matchedIdx = -1
            for (i in existingInRange.indices) {
                if (i in consumedExistingIndices) continue
                val ex = existingInRange[i]
                if (ex.timestampMs != inc.timestampMs ||
                    ex.type != inc.type ||
                    ex.amountCents != inc.amountCents
                ) continue

                val sameMerchant = sameNormalizedMerchant(ex.merchant, inc.merchant)
                val concreteMerchantConflict = TransactionDeduplicator.hasConcreteMerchantConflict(
                    ex.merchant, inc.merchant
                )
                val categoryFallback = ex.categoryName == inc.categoryName &&
                    (!TransactionDeduplicator.isConcreteMerchant(ex.merchant) ||
                        !TransactionDeduplicator.isConcreteMerchant(inc.merchant))

                if (!concreteMerchantConflict && (sameMerchant || categoryFallback)) {
                    matchedIdx = i
                    break
                }
            }

            // Pass 2: fuzzy ±120s match ONLY against live (non-import) records
            if (matchedIdx < 0) {
                var bestDelta = Long.MAX_VALUE
                for (i in existingInRange.indices) {
                    if (i in consumedExistingIndices) continue
                    val ex = existingInRange[i]
                    if (ex.source.isImportSource()) continue
                    if (ex.type != inc.type || ex.amountCents != inc.amountCents) continue
                    val delta = abs(ex.timestampMs - inc.timestampMs)
                    if (delta <= FUZZY_LIVE_OVERLAP_MS &&
                        !TransactionDeduplicator.hasConcreteMerchantConflict(ex.merchant, inc.merchant) &&
                        delta < bestDelta
                    ) {
                        bestDelta = delta
                        matchedIdx = i
                    }
                }
            }

            if (matchedIdx >= 0) {
                consumedExistingIndices.add(matchedIdx)
                dupCount++
                continue
            }

            toInsert.add(inc)
        }

        return ImportDedupeResult(toInsert = toInsert, duplicateCount = dupCount)
    }

    private fun extractOrderTag(rawSnippet: String): String? {
        if (rawSnippet.isBlank()) return null
        for (line in rawSnippet.split('\n')) {
            val trimmed = line.trim()
            if ((trimmed.startsWith("WX:") && trimmed.length > 3) ||
                (trimmed.startsWith("ALI:") && trimmed.length > 4)
            ) {
                return trimmed
            }
        }
        return null
    }

    private fun sameNormalizedMerchant(m1: String, m2: String): Boolean {
        val n1 = TransactionDeduplicator.normalizeMerchantName(m1)
        val n2 = TransactionDeduplicator.normalizeMerchantName(m2)
        return n1.isNotEmpty() && n1 == n2
    }

    private fun mapDirection(dir: String): TransactionType = when {
        dir.contains("支出") -> TransactionType.EXPENSE
        dir.contains("收入") -> TransactionType.INCOME
        else -> TransactionType.OTHER
    }

    private fun mapAlipayExpenseCategory(alipayCat: String, fallbackText: String): String {
        return when (alipayCat) {
            "餐饮美食" -> "餐饮"
            "交通出行", "爱车养车" -> "交通"
            "日用百货", "服饰装扮", "数码电器", "家居家装", "母婴亲子", "美容美发", "宠物" -> "购物"
            "文化休闲", "运动户外" -> "娱乐"
            "住房物业" -> "住房"
            "医疗健康" -> "医疗"
            "教育培训" -> "学习"
            "旅行住宿", "酒店旅游" -> "旅行"
            "亲友代付" -> "人情社交"
            "投资理财", "保险" -> "理财"
            "转账红包" -> if (fallbackText.contains("红包")) "红包" else "转账"
            "通讯物流" -> {
                val isTelco = listOf("移动", "联通", "电信", "话费", "流量", "充值", "宽带", "广电")
                    .any { fallbackText.contains(it, ignoreCase = true) }
                if (isTelco) "通讯" else CategoryClassifier.classifyExpense(fallbackText)
            }
            else -> CategoryClassifier.classifyExpense("$fallbackText $alipayCat")
        }
    }

    private fun classifyOtherTransaction(text: String): String {
        return when {
            text.contains("还款") -> "还款"
            text.contains("提现") || text.contains("零钱通") || text.contains("余额宝") ||
                text.contains("余利宝") || text.contains("基金") || text.contains("互转") ||
                text.contains("转入") -> "卡内互转"
            text.contains("报销") -> "垫付报销"
            else -> "其他"
        }
    }

    private fun buildNote(merchant: String, product: String, noteRaw: String): String {
        val parts = ArrayList<String>(2)
        if (product.isNotBlank() && product != merchant) {
            parts.add(product)
        }
        if (noteRaw.isNotBlank() && noteRaw != merchant && noteRaw != product) {
            parts.add(noteRaw)
        }
        return parts.joinToString(" · ")
    }

    private fun isInvalidStatus(status: String): Boolean {
        if (status.isEmpty()) return false
        return status in invalidStatuses || invalidStatuses.any { status.contains(it) }
    }

    private fun isFooterOrSeparatorRow(cols: List<String>): Boolean {
        if (cols.isEmpty() || cols.all { it.isBlank() }) return true
        val first = cols[0].trim()
        if (first.startsWith("---") || first.startsWith("===") || first.startsWith("#")) return true
        if (cols.size <= 3 && (first.startsWith("共") || first.startsWith("已收入") || first.startsWith("已支出") || first.startsWith("导出"))) {
            return true
        }
        return false
    }

    private fun cleanPlaceholder(raw: String): String {
        val t = raw.replace('\u00A0', ' ').replace("\t", "").trim()
        return if (t == "/" || t == "--" || t == "-") "" else t
    }

    private fun col(cols: List<String>, index: Int): String =
        cols.getOrNull(index)?.replace('\u00A0', ' ')?.trim().orEmpty()

    private fun colOpt(cols: List<String>, index: Int?): String =
        if (index != null) cols.getOrNull(index)?.replace('\u00A0', ' ')?.trim().orEmpty() else ""
}

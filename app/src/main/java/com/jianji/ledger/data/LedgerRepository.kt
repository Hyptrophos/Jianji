package com.jianji.ledger.data

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import com.jianji.ledger.budget.BudgetEngine
import com.jianji.ledger.capture.PendingCommitStore
import com.jianji.ledger.data.LedgerDbHelper.Companion.COL_AMOUNT_CENTS
import com.jianji.ledger.data.LedgerDbHelper.Companion.COL_CATEGORY
import com.jianji.ledger.data.LedgerDbHelper.Companion.COL_COLOR_HEX
import com.jianji.ledger.data.LedgerDbHelper.Companion.COL_COMMIT_AT_MS
import com.jianji.ledger.data.LedgerDbHelper.Companion.COL_EXCLUDE_BUDGET
import com.jianji.ledger.data.LedgerDbHelper.Companion.COL_ICON_KEY
import com.jianji.ledger.data.LedgerDbHelper.Companion.COL_ID
import com.jianji.ledger.data.LedgerDbHelper.Companion.COL_MENTIONS_GATEWAY
import com.jianji.ledger.data.LedgerDbHelper.Companion.COL_MERCHANT
import com.jianji.ledger.data.LedgerDbHelper.Companion.COL_MERGED_SOURCES
import com.jianji.ledger.data.LedgerDbHelper.Companion.COL_NAME
import com.jianji.ledger.data.LedgerDbHelper.Companion.COL_NOTE
import com.jianji.ledger.data.LedgerDbHelper.Companion.COL_NOTIFICATION_ID
import com.jianji.ledger.data.LedgerDbHelper.Companion.COL_PAYMENT_ACCOUNT
import com.jianji.ledger.data.LedgerDbHelper.Companion.COL_RAW_SNIPPET
import com.jianji.ledger.data.LedgerDbHelper.Companion.COL_SORT_ORDER
import com.jianji.ledger.data.LedgerDbHelper.Companion.COL_SOURCE
import com.jianji.ledger.data.LedgerDbHelper.Companion.COL_STATUS
import com.jianji.ledger.data.LedgerDbHelper.Companion.COL_TIMESTAMP_MS
import com.jianji.ledger.data.LedgerDbHelper.Companion.COL_TYPE
import com.jianji.ledger.data.LedgerDbHelper.Companion.TABLE_CATEGORIES
import com.jianji.ledger.data.LedgerDbHelper.Companion.TABLE_TRANSACTIONS
import com.jianji.ledger.model.CaptureSource
import com.jianji.ledger.model.CategoryItem
import com.jianji.ledger.model.RecordStatus
import com.jianji.ledger.model.TransactionRecord
import com.jianji.ledger.model.TransactionType
import com.jianji.ledger.security.AndroidEnvelopeCipher
import com.jianji.ledger.security.DecryptResult
import com.jianji.ledger.security.StringCipher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class LedgerRepository private constructor(
    context: Context,
    private val cipher: StringCipher = AndroidEnvelopeCipher(context.applicationContext)
) : PendingCommitStore {

    private val dbHelper = LedgerDbHelper(context.applicationContext)
    private val _changes = MutableStateFlow(System.currentTimeMillis())
    val changes: StateFlow<Long> = _changes.asStateFlow()

    @Synchronized
    override fun insertRecord(record: TransactionRecord): Long {
        val db = dbHelper.writableDatabase
        val id = db.insert(TABLE_TRANSACTIONS, null, toContentValues(record))
        if (id > 0L && record.status == RecordStatus.COMMITTED) notifyChanged()
        return id
    }

    fun insertTransaction(record: TransactionRecord): Long = insertRecord(record)

    @Synchronized
    override fun updateRecord(record: TransactionRecord): Boolean {
        if (record.id <= 0L) return false
        val db = dbHelper.writableDatabase
        val rows = db.update(
            TABLE_TRANSACTIONS,
            toContentValues(record, skipEncryptedText = record.hasCorruptedFields),
            "$COL_ID = ? AND $COL_STATUS != ?",
            arrayOf(record.id.toString(), RecordStatus.CANCELLED.code.toString())
        )
        if (rows > 0 && record.status == RecordStatus.COMMITTED) notifyChanged()
        return rows > 0
    }

    fun updateTransaction(record: TransactionRecord): Int = if (updateRecord(record)) 1 else 0

    @Synchronized
    override fun commitPendingAtomically(id: Long): TransactionRecord? {
        if (id <= 0L) return null
        val db = dbHelper.writableDatabase
        var committed: TransactionRecord? = null
        db.beginTransaction()
        try {
            val cv = ContentValues().apply { put(COL_STATUS, RecordStatus.COMMITTED.code) }
            val rows = db.update(
                TABLE_TRANSACTIONS,
                cv,
                "$COL_ID = ? AND $COL_STATUS = ?",
                arrayOf(id.toString(), RecordStatus.PENDING.code.toString())
            )
            if (rows > 0) {
                committed = getTransactionByIdInternal(id)
                db.setTransactionSuccessful()
            }
        } finally {
            db.endTransaction()
        }
        if (committed != null) notifyChanged()
        return committed
    }

    @Synchronized
    override fun cancelOrUndoAtomically(id: Long): TransactionRecord? {
        if (id <= 0L) return null
        val db = dbHelper.writableDatabase
        var before: TransactionRecord?
        db.beginTransaction()
        try {
            before = getTransactionByIdInternal(id)
            if (before != null && before.status != RecordStatus.CANCELLED) {
                val cv = ContentValues().apply { put(COL_STATUS, RecordStatus.CANCELLED.code) }
                val rows = db.update(
                    TABLE_TRANSACTIONS,
                    cv,
                    "$COL_ID = ? AND $COL_STATUS IN (?, ?)",
                    arrayOf(
                        id.toString(),
                        RecordStatus.PENDING.code.toString(),
                        RecordStatus.COMMITTED.code.toString()
                    )
                )
                if (rows > 0) {
                    db.setTransactionSuccessful()
                } else {
                    before = null
                }
            } else {
                before = null
            }
        } finally {
            db.endTransaction()
        }
        if (before != null) notifyChanged()
        return before
    }

    @Synchronized
    override fun updateAndCommitAtomically(record: TransactionRecord): Boolean {
        if (record.id <= 0L) return false
        val db = dbHelper.writableDatabase
        val updatedRecord = record.copy(status = RecordStatus.COMMITTED)
        val rows = db.update(
            TABLE_TRANSACTIONS,
            toContentValues(updatedRecord, skipEncryptedText = record.hasCorruptedFields),
            "$COL_ID = ? AND $COL_STATUS IN (?, ?)",
            arrayOf(
                record.id.toString(),
                RecordStatus.PENDING.code.toString(),
                RecordStatus.COMMITTED.code.toString()
            )
        )
        if (rows > 0) notifyChanged()
        return rows > 0
    }

    @Synchronized
    fun deleteTransaction(id: Long): Int {
        return if (cancelOrUndoAtomically(id) != null) 1 else 0
    }

    override fun getRecordById(id: Long): TransactionRecord? = getTransactionById(id)

    fun getTransactionById(id: Long): TransactionRecord? {
        val rec = getTransactionByIdInternal(id) ?: return null
        return if (rec.status == RecordStatus.CANCELLED) null else rec
    }

    private fun getTransactionByIdInternal(id: Long): TransactionRecord? {
        val db = dbHelper.readableDatabase
        db.query(
            TABLE_TRANSACTIONS,
            null,
            "$COL_ID = ?",
            arrayOf(id.toString()),
            null,
            null,
            null
        ).use { cursor ->
            return if (cursor.moveToFirst()) readTransaction(cursor) else null
        }
    }

    fun getAllTransactions(limit: Int = 1000): List<TransactionRecord> {
        val db = dbHelper.readableDatabase
        val list = mutableListOf<TransactionRecord>()
        db.query(
            TABLE_TRANSACTIONS,
            null,
            "$COL_STATUS = ?",
            arrayOf(RecordStatus.COMMITTED.code.toString()),
            null,
            null,
            "$COL_TIMESTAMP_MS DESC, $COL_ID DESC",
            limit.toString()
        ).use { cursor ->
            while (cursor.moveToNext()) {
                list.add(readTransaction(cursor))
            }
        }
        return list
    }

    fun getTransactionsInRange(startMs: Long, endMs: Long): List<TransactionRecord> {
        val db = dbHelper.readableDatabase
        val list = mutableListOf<TransactionRecord>()
        db.query(
            TABLE_TRANSACTIONS,
            null,
            "$COL_STATUS = ? AND $COL_TIMESTAMP_MS >= ? AND $COL_TIMESTAMP_MS < ?",
            arrayOf(
                RecordStatus.COMMITTED.code.toString(),
                startMs.toString(),
                endMs.toString()
            ),
            null,
            null,
            "$COL_TIMESTAMP_MS DESC, $COL_ID DESC"
        ).use { cursor ->
            while (cursor.moveToNext()) {
                list.add(readTransaction(cursor))
            }
        }
        return list
    }

    override fun getRecentForDedupe(sinceMs: Long): List<TransactionRecord> {
        val db = dbHelper.readableDatabase
        val list = mutableListOf<TransactionRecord>()
        db.query(
            TABLE_TRANSACTIONS,
            null,
            "$COL_TIMESTAMP_MS >= ?",
            arrayOf(sinceMs.toString()),
            null,
            null,
            "$COL_TIMESTAMP_MS DESC, $COL_ID DESC"
        ).use { cursor ->
            while (cursor.moveToNext()) {
                list.add(readTransaction(cursor))
            }
        }
        return list
    }

    override fun getPendingRecords(): List<TransactionRecord> {
        val db = dbHelper.readableDatabase
        val list = mutableListOf<TransactionRecord>()
        db.query(
            TABLE_TRANSACTIONS,
            null,
            "$COL_STATUS = ?",
            arrayOf(RecordStatus.PENDING.code.toString()),
            null,
            null,
            "$COL_TIMESTAMP_MS ASC, $COL_ID ASC"
        ).use { cursor ->
            while (cursor.moveToNext()) {
                list.add(readTransaction(cursor))
            }
        }
        return list
    }

    @Synchronized
    override fun pruneOldCancelled(olderThanMs: Long) {
        val db = dbHelper.writableDatabase
        db.delete(
            TABLE_TRANSACTIONS,
            "$COL_STATUS = ? AND $COL_TIMESTAMP_MS < ?",
            arrayOf(RecordStatus.CANCELLED.code.toString(), olderThanMs.toString())
        )
    }

    fun sumBudgetExpenseInRange(startMs: Long, endMs: Long): Long {
        val db = dbHelper.readableDatabase
        db.rawQuery(
            """
            SELECT COALESCE(SUM($COL_AMOUNT_CENTS), 0)
            FROM $TABLE_TRANSACTIONS
            WHERE $COL_STATUS = ?
              AND $COL_TYPE = ?
              AND $COL_EXCLUDE_BUDGET = 0
              AND $COL_TIMESTAMP_MS >= ?
              AND $COL_TIMESTAMP_MS < ?
            """.trimIndent(),
            arrayOf(
                RecordStatus.COMMITTED.code.toString(),
                TransactionType.EXPENSE.code.toString(),
                startMs.toString(),
                endMs.toString()
            )
        ).use { cursor ->
            return if (cursor.moveToFirst()) cursor.getLong(0) else 0L
        }
    }

    fun sumBudgetIncomeInRange(startMs: Long, endMs: Long): Long {
        val db = dbHelper.readableDatabase
        db.rawQuery(
            """
            SELECT COALESCE(SUM($COL_AMOUNT_CENTS), 0)
            FROM $TABLE_TRANSACTIONS
            WHERE $COL_STATUS = ?
              AND $COL_TYPE = ?
              AND $COL_EXCLUDE_BUDGET = 0
              AND $COL_TIMESTAMP_MS >= ?
              AND $COL_TIMESTAMP_MS < ?
            """.trimIndent(),
            arrayOf(
                RecordStatus.COMMITTED.code.toString(),
                TransactionType.INCOME.code.toString(),
                startMs.toString(),
                endMs.toString()
            )
        ).use { cursor ->
            return if (cursor.moveToFirst()) cursor.getLong(0) else 0L
        }
    }

    fun sumEffectiveBudgetSpentInRange(
        startMs: Long,
        endMs: Long,
        useNetExpense: Boolean
    ): Long {
        val expense = sumBudgetExpenseInRange(startMs, endMs)
        val income = if (useNetExpense) sumBudgetIncomeInRange(startMs, endMs) else 0L
        return BudgetEngine.effectiveSpentCents(expense, income, useNetExpense)
    }

    fun sumTotalInRange(type: TransactionType, startMs: Long, endMs: Long): Long {
        val db = dbHelper.readableDatabase
        db.rawQuery(
            """
            SELECT COALESCE(SUM($COL_AMOUNT_CENTS), 0)
            FROM $TABLE_TRANSACTIONS
            WHERE $COL_STATUS = ?
              AND $COL_TYPE = ?
              AND $COL_TIMESTAMP_MS >= ?
              AND $COL_TIMESTAMP_MS < ?
            """.trimIndent(),
            arrayOf(
                RecordStatus.COMMITTED.code.toString(),
                type.code.toString(),
                startMs.toString(),
                endMs.toString()
            )
        ).use { cursor ->
            return if (cursor.moveToFirst()) cursor.getLong(0) else 0L
        }
    }

    fun getCategories(type: TransactionType): List<CategoryItem> {
        val db = dbHelper.readableDatabase
        val list = mutableListOf<CategoryItem>()
        db.query(
            TABLE_CATEGORIES,
            null,
            "$COL_TYPE = ?",
            arrayOf(type.code.toString()),
            null,
            null,
            "$COL_SORT_ORDER ASC, $COL_ID ASC"
        ).use { cursor ->
            while (cursor.moveToNext()) {
                list.add(
                    CategoryItem(
                        id = cursor.getLong(cursor.getColumnIndexOrThrow(COL_ID)),
                        type = TransactionType.fromCode(cursor.getInt(cursor.getColumnIndexOrThrow(COL_TYPE))),
                        name = cursor.getString(cursor.getColumnIndexOrThrow(COL_NAME)),
                        iconKey = cursor.getString(cursor.getColumnIndexOrThrow(COL_ICON_KEY)),
                        colorHex = cursor.getString(cursor.getColumnIndexOrThrow(COL_COLOR_HEX)),
                        sortOrder = cursor.getInt(cursor.getColumnIndexOrThrow(COL_SORT_ORDER))
                    )
                )
            }
        }
        return list
    }

    fun getAllCategories(): List<CategoryItem> {
        val db = dbHelper.readableDatabase
        val list = mutableListOf<CategoryItem>()
        db.query(
            TABLE_CATEGORIES,
            null,
            null,
            null,
            null,
            null,
            "$COL_TYPE ASC, $COL_SORT_ORDER ASC, $COL_ID ASC"
        ).use { cursor ->
            while (cursor.moveToNext()) {
                list.add(
                    CategoryItem(
                        id = cursor.getLong(cursor.getColumnIndexOrThrow(COL_ID)),
                        type = TransactionType.fromCode(cursor.getInt(cursor.getColumnIndexOrThrow(COL_TYPE))),
                        name = cursor.getString(cursor.getColumnIndexOrThrow(COL_NAME)),
                        iconKey = cursor.getString(cursor.getColumnIndexOrThrow(COL_ICON_KEY)),
                        colorHex = cursor.getString(cursor.getColumnIndexOrThrow(COL_COLOR_HEX)),
                        sortOrder = cursor.getInt(cursor.getColumnIndexOrThrow(COL_SORT_ORDER))
                    )
                )
            }
        }
        return list
    }

    @Synchronized
    fun addCategory(type: TransactionType, name: String, iconKey: String, colorHex: String): Long {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return -1L
        val db = dbHelper.writableDatabase
        val nextOrder = getCategories(type).maxOfOrNull { it.sortOrder }?.plus(1) ?: 1
        val cv = ContentValues().apply {
            put(COL_TYPE, type.code)
            put(COL_NAME, trimmed)
            put(COL_ICON_KEY, iconKey)
            put(COL_COLOR_HEX, colorHex)
            put(COL_SORT_ORDER, nextOrder)
        }
        val id = db.insert(TABLE_CATEGORIES, null, cv)
        if (id > 0L) notifyChanged()
        return id
    }

    @Synchronized
    fun deleteCategory(id: Long): Int {
        val db = dbHelper.writableDatabase
        val rows = db.delete(TABLE_CATEGORIES, "$COL_ID = ?", arrayOf(id.toString()))
        if (rows > 0) notifyChanged()
        return rows
    }

    @Synchronized
    fun insertAllImported(records: List<TransactionRecord>): Int {
        if (records.isEmpty()) return 0
        val minTs = records.minOf { it.timestampMs } - 180_000L
        val maxTs = records.maxOf { it.timestampMs } + 180_000L
        val existing = getTransactionsInRange(minTs, maxTs)
        val deduped = BillImportParser.filterNewRecords(records, existing)
        if (deduped.toInsert.isEmpty()) return 0

        val db = dbHelper.writableDatabase
        var inserted = 0
        db.beginTransaction()
        try {
            for (record in deduped.toInsert) {
                db.insert(
                    TABLE_TRANSACTIONS,
                    null,
                    toContentValues(record.copy(status = RecordStatus.COMMITTED))
                )
                inserted++
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        if (inserted > 0) notifyChanged()
        return inserted
    }

    @Synchronized
    fun migrateToEnvelopeV2(): Int {
        val db = dbHelper.writableDatabase
        var migrated = 0
        db.beginTransaction()
        try {
            db.query(
                TABLE_TRANSACTIONS,
                arrayOf(COL_ID, COL_MERCHANT, COL_NOTE, COL_PAYMENT_ACCOUNT, COL_RAW_SNIPPET),
                null,
                null,
                null,
                null,
                null
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    val id = cursor.getLong(0)
                    val mRaw = cursor.getString(1)
                    val nRaw = cursor.getString(2)
                    val aRaw = cursor.getString(3)
                    val sRaw = cursor.getString(4)
                    val needsUpgrade = listOf(mRaw, nRaw, aRaw, sRaw).any {
                        it.isNotEmpty() && !it.startsWith(StringCipher.PREFIX_V2)
                    }
                    if (!needsUpgrade) continue

                    val fields = listOf(mRaw, nRaw, aRaw, sRaw).map { raw ->
                        when (val res = cipher.decryptDetailed(raw)) {
                            is DecryptResult.Ok -> if (raw.startsWith(StringCipher.PREFIX_V2)) raw else cipher.encrypt(res.value)
                            is DecryptResult.LegacyPlaintext -> cipher.encrypt(res.value)
                            is DecryptResult.Failed -> raw
                        }
                    }

                    val cv = ContentValues().apply {
                        put(COL_MERCHANT, fields[0])
                        put(COL_NOTE, fields[1])
                        put(COL_PAYMENT_ACCOUNT, fields[2])
                        put(COL_RAW_SNIPPET, fields[3])
                    }
                    db.update(TABLE_TRANSACTIONS, cv, "$COL_ID = ?", arrayOf(id.toString()))
                    migrated++
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return migrated
    }

    private fun toContentValues(
        record: TransactionRecord,
        skipEncryptedText: Boolean = false
    ): ContentValues {
        val mergedCodes = record.mergedSources
            .ifEmpty { listOf(record.source) }
            .distinct()
            .joinToString(",") { it.code }
        return ContentValues().apply {
            put(COL_TYPE, record.type.code)
            put(COL_AMOUNT_CENTS, record.amountCents)
            put(COL_CATEGORY, record.categoryName)
            if (!skipEncryptedText) {
                put(COL_MERCHANT, cipher.encrypt(record.merchant))
                put(COL_NOTE, cipher.encrypt(record.note))
                put(COL_PAYMENT_ACCOUNT, cipher.encrypt(record.paymentAccount))
                put(COL_RAW_SNIPPET, cipher.encrypt(record.rawSnippet))
            }
            put(COL_SOURCE, record.source.code)
            put(COL_MERGED_SOURCES, mergedCodes)
            put(COL_TIMESTAMP_MS, record.timestampMs)
            put(COL_EXCLUDE_BUDGET, if (record.excludeFromBudget) 1 else 0)
            put(COL_STATUS, record.status.code)
            put(COL_COMMIT_AT_MS, record.commitAtMs)
            put(COL_NOTIFICATION_ID, record.notificationId)
            put(COL_MENTIONS_GATEWAY, if (record.mentionsThirdPartyGateway) 1 else 0)
        }
    }

    private fun readTransaction(cursor: Cursor): TransactionRecord {
        val primarySource = CaptureSource.fromCode(cursor.getString(cursor.getColumnIndexOrThrow(COL_SOURCE)))
        val mergedRaw = cursor.getString(cursor.getColumnIndexOrThrow(COL_MERGED_SOURCES))
        val mergedList = mergedRaw.split(",")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .map { CaptureSource.fromCode(it) }
            .ifEmpty { listOf(primarySource) }

        val (merchant, mFailed) = cipher.decryptOrPlaceholder(
            cursor.getString(cursor.getColumnIndexOrThrow(COL_MERCHANT))
        )
        val (note, nFailed) = cipher.decryptOrPlaceholder(
            cursor.getString(cursor.getColumnIndexOrThrow(COL_NOTE))
        )
        val (account, aFailed) = cipher.decryptOrPlaceholder(
            cursor.getString(cursor.getColumnIndexOrThrow(COL_PAYMENT_ACCOUNT))
        )
        val (snippet, sFailed) = cipher.decryptOrPlaceholder(
            cursor.getString(cursor.getColumnIndexOrThrow(COL_RAW_SNIPPET))
        )

        return TransactionRecord(
            id = cursor.getLong(cursor.getColumnIndexOrThrow(COL_ID)),
            type = TransactionType.fromCode(cursor.getInt(cursor.getColumnIndexOrThrow(COL_TYPE))),
            amountCents = cursor.getLong(cursor.getColumnIndexOrThrow(COL_AMOUNT_CENTS)),
            categoryName = cursor.getString(cursor.getColumnIndexOrThrow(COL_CATEGORY)),
            merchant = merchant,
            note = note,
            source = primarySource,
            mergedSources = mergedList,
            paymentAccount = account,
            timestampMs = cursor.getLong(cursor.getColumnIndexOrThrow(COL_TIMESTAMP_MS)),
            excludeFromBudget = cursor.getInt(cursor.getColumnIndexOrThrow(COL_EXCLUDE_BUDGET)) == 1,
            rawSnippet = snippet,
            status = RecordStatus.fromCode(cursor.getInt(cursor.getColumnIndexOrThrow(COL_STATUS))),
            commitAtMs = cursor.getLong(cursor.getColumnIndexOrThrow(COL_COMMIT_AT_MS)),
            notificationId = cursor.getInt(cursor.getColumnIndexOrThrow(COL_NOTIFICATION_ID)),
            mentionsThirdPartyGateway = cursor.getInt(cursor.getColumnIndexOrThrow(COL_MENTIONS_GATEWAY)) == 1,
            hasCorruptedFields = mFailed || nFailed || aFailed || sFailed
        )
    }

    private fun notifyChanged() {
        _changes.value = System.currentTimeMillis()
    }

    companion object {
        @Volatile
        private var instance: LedgerRepository? = null

        fun getInstance(context: Context): LedgerRepository =
            instance ?: synchronized(this) {
                instance ?: LedgerRepository(context).also { instance = it }
            }
    }
}

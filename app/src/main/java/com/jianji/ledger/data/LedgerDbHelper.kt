package com.jianji.ledger.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.jianji.ledger.model.CategoryItem
import com.jianji.ledger.model.RecordStatus
import com.jianji.ledger.model.TransactionType

class LedgerDbHelper(context: Context) :
    SQLiteOpenHelper(context.applicationContext, DB_NAME, null, DB_VERSION) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE $TABLE_TRANSACTIONS (
                $COL_ID INTEGER PRIMARY KEY AUTOINCREMENT,
                $COL_TYPE INTEGER NOT NULL,
                $COL_AMOUNT_CENTS INTEGER NOT NULL,
                $COL_CATEGORY TEXT NOT NULL,
                $COL_MERCHANT TEXT NOT NULL DEFAULT '',
                $COL_NOTE TEXT NOT NULL DEFAULT '',
                $COL_SOURCE TEXT NOT NULL,
                $COL_MERGED_SOURCES TEXT NOT NULL,
                $COL_PAYMENT_ACCOUNT TEXT NOT NULL DEFAULT '',
                $COL_TIMESTAMP_MS INTEGER NOT NULL,
                $COL_EXCLUDE_BUDGET INTEGER NOT NULL DEFAULT 0,
                $COL_RAW_SNIPPET TEXT NOT NULL DEFAULT '',
                $COL_STATUS INTEGER NOT NULL DEFAULT ${RecordStatus.COMMITTED.code},
                $COL_COMMIT_AT_MS INTEGER NOT NULL DEFAULT 0,
                $COL_NOTIFICATION_ID INTEGER NOT NULL DEFAULT 0,
                $COL_MENTIONS_GATEWAY INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )
        db.execSQL(
            "CREATE INDEX idx_tx_status_ts ON $TABLE_TRANSACTIONS($COL_STATUS, $COL_TIMESTAMP_MS DESC)"
        )

        db.execSQL(
            """
            CREATE TABLE $TABLE_CATEGORIES (
                $COL_ID INTEGER PRIMARY KEY AUTOINCREMENT,
                $COL_TYPE INTEGER NOT NULL,
                $COL_NAME TEXT NOT NULL,
                $COL_ICON_KEY TEXT NOT NULL,
                $COL_COLOR_HEX TEXT NOT NULL,
                $COL_SORT_ORDER INTEGER NOT NULL DEFAULT 0,
                UNIQUE($COL_TYPE, $COL_NAME)
            )
            """.trimIndent()
        )

        seedDefaultCategories(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            db.execSQL("ALTER TABLE $TABLE_TRANSACTIONS ADD COLUMN $COL_STATUS INTEGER NOT NULL DEFAULT ${RecordStatus.COMMITTED.code}")
            db.execSQL("ALTER TABLE $TABLE_TRANSACTIONS ADD COLUMN $COL_COMMIT_AT_MS INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE $TABLE_TRANSACTIONS ADD COLUMN $COL_NOTIFICATION_ID INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE $TABLE_TRANSACTIONS ADD COLUMN $COL_MENTIONS_GATEWAY INTEGER NOT NULL DEFAULT 0")
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_tx_status_ts ON $TABLE_TRANSACTIONS($COL_STATUS, $COL_TIMESTAMP_MS DESC)")
        }
    }

    private fun seedDefaultCategories(db: SQLiteDatabase) {
        val defaults = listOf(
            CategoryItem(0, TransactionType.EXPENSE, "消费", "wallet", "#3B71F6", 1),
            CategoryItem(0, TransactionType.EXPENSE, "餐饮", "food", "#F59E0B", 2),
            CategoryItem(0, TransactionType.EXPENSE, "交通", "transport", "#38BDF8", 3),
            CategoryItem(0, TransactionType.EXPENSE, "购物", "shopping", "#EC4899", 4),
            CategoryItem(0, TransactionType.EXPENSE, "娱乐", "entertainment", "#A855F7", 5),
            CategoryItem(0, TransactionType.EXPENSE, "转账", "transfer", "#6366F1", 6),
            CategoryItem(0, TransactionType.EXPENSE, "其他", "other", "#64748B", 7),
            CategoryItem(0, TransactionType.EXPENSE, "红包", "redpacket", "#EF4444", 8),
            CategoryItem(0, TransactionType.EXPENSE, "人情社交", "social", "#FB7185", 9),
            CategoryItem(0, TransactionType.EXPENSE, "住房", "housing", "#14B8A6", 10),
            CategoryItem(0, TransactionType.EXPENSE, "通讯", "phone", "#FBBF24", 11),
            CategoryItem(0, TransactionType.EXPENSE, "学习", "study", "#2563EB", 12),
            CategoryItem(0, TransactionType.EXPENSE, "医疗", "medical", "#10B981", 13),
            CategoryItem(0, TransactionType.EXPENSE, "旅行", "travel", "#0EA5E9", 14),
            CategoryItem(0, TransactionType.EXPENSE, "理财", "finance", "#8B5CF6", 15),

            CategoryItem(0, TransactionType.INCOME, "工资", "salary", "#10B981", 1),
            CategoryItem(0, TransactionType.INCOME, "奖金", "bonus", "#F59E0B", 2),
            CategoryItem(0, TransactionType.INCOME, "转账", "transfer", "#3B71F6", 3),
            CategoryItem(0, TransactionType.INCOME, "红包", "redpacket", "#EF4444", 4),
            CategoryItem(0, TransactionType.INCOME, "退款", "refund", "#0EA5E9", 5),
            CategoryItem(0, TransactionType.INCOME, "兼职", "parttime", "#8B5CF6", 6),
            CategoryItem(0, TransactionType.INCOME, "理财", "finance", "#14B8A6", 7),
            CategoryItem(0, TransactionType.INCOME, "其他", "other", "#64748B", 8),

            CategoryItem(0, TransactionType.OTHER, "还款", "transfer", "#6366F1", 1),
            CategoryItem(0, TransactionType.OTHER, "卡内互转", "transfer", "#0EA5E9", 2),
            CategoryItem(0, TransactionType.OTHER, "垫付报销", "wallet", "#F59E0B", 3),
            CategoryItem(0, TransactionType.OTHER, "其他", "other", "#64748B", 4)
        )

        for (cat in defaults) {
            val cv = ContentValues().apply {
                put(COL_TYPE, cat.type.code)
                put(COL_NAME, cat.name)
                put(COL_ICON_KEY, cat.iconKey)
                put(COL_COLOR_HEX, cat.colorHex)
                put(COL_SORT_ORDER, cat.sortOrder)
            }
            db.insertWithOnConflict(TABLE_CATEGORIES, null, cv, SQLiteDatabase.CONFLICT_IGNORE)
        }
    }

    companion object {
        const val DB_NAME = "jianji_ledger.db"
        const val DB_VERSION = 2

        const val TABLE_TRANSACTIONS = "transactions"
        const val TABLE_CATEGORIES = "categories"

        const val COL_ID = "_id"
        const val COL_TYPE = "type"
        const val COL_AMOUNT_CENTS = "amount_cents"
        const val COL_CATEGORY = "category"
        const val COL_MERCHANT = "merchant"
        const val COL_NOTE = "note"
        const val COL_SOURCE = "source"
        const val COL_MERGED_SOURCES = "merged_sources"
        const val COL_PAYMENT_ACCOUNT = "payment_account"
        const val COL_TIMESTAMP_MS = "timestamp_ms"
        const val COL_EXCLUDE_BUDGET = "exclude_from_budget"
        const val COL_RAW_SNIPPET = "raw_snippet"
        const val COL_STATUS = "status"
        const val COL_COMMIT_AT_MS = "commit_at_ms"
        const val COL_NOTIFICATION_ID = "notification_id"
        const val COL_MENTIONS_GATEWAY = "mentions_gateway"

        const val COL_NAME = "name"
        const val COL_ICON_KEY = "icon_key"
        const val COL_COLOR_HEX = "color_hex"
        const val COL_SORT_ORDER = "sort_order"
    }
}

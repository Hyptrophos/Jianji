package com.jianji.ledger.ui

import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.jianji.ledger.data.BillImportException
import com.jianji.ledger.data.BillImportParser
import com.jianji.ledger.data.CsvCodec
import com.jianji.ledger.data.LedgerRepository
import com.jianji.ledger.data.XlsxSheetReader
import com.jianji.ledger.databinding.ActivitySettingsBinding
import com.jianji.ledger.widget.LedgerWidgetProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class SettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySettingsBinding
    private lateinit var repo: LedgerRepository

    private data class ImportSummary(
        val formatName: String,
        val totalRecognized: Int,
        val inserted: Int,
        val skippedInvalidStatus: Int
    )

    private val exportCsvLauncher =
        registerForActivityResult(ActivityResultContracts.CreateDocument("text/csv")) { uri ->
            if (uri == null) return@registerForActivityResult
            lifecycleScope.launch(Dispatchers.IO) {
                val result = runCatching {
                    val records = repo.getAllTransactions(10_000)
                    val csv = CsvCodec.encode(records)
                    contentResolver.openOutputStream(uri)?.use { out ->
                        out.write(csv.toByteArray(Charsets.UTF_8))
                    }
                    records.size
                }
                withContext(Dispatchers.Main) {
                    result.onSuccess { count ->
                        Toast.makeText(this@SettingsActivity, "已导出 $count 条账单", Toast.LENGTH_SHORT).show()
                    }.onFailure { err ->
                        Toast.makeText(this@SettingsActivity, "导出失败：${err.message}", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }

    private val importBillLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri == null) return@registerForActivityResult
            lifecycleScope.launch(Dispatchers.IO) {
                val result = runCatching {
                    val bytes = readUriBytesBounded(uri, XlsxSheetReader.MAX_ENTRY_BYTES)
                    val displayName = resolveDisplayName(uri)
                    val parsed = BillImportParser.importBytes(bytes, displayName)
                    val inserted = repo.insertAllImported(parsed.records)
                    LedgerWidgetProvider.refreshAll(this@SettingsActivity)
                    ImportSummary(
                        formatName = parsed.format.displayName,
                        totalRecognized = parsed.records.size,
                        inserted = inserted,
                        skippedInvalidStatus = parsed.skippedInvalidStatus
                    )
                }
                withContext(Dispatchers.Main) {
                    if (isFinishing || isDestroyed) return@withContext
                    result.onSuccess { summary ->
                        val duplicates = (summary.totalRecognized - summary.inserted).coerceAtLeast(0)
                        val message = buildString {
                            append("识别格式：").append(summary.formatName).append('\n')
                            append("识别有效记录：").append(summary.totalRecognized).append(" 条\n")
                            append("成功导入新账单：").append(summary.inserted).append(" 条\n")
                            append("跳过重复账单：").append(duplicates).append(" 条")
                            if (summary.skippedInvalidStatus > 0) {
                                append("\n跳过失败/已关闭交易：").append(summary.skippedInvalidStatus).append(" 条")
                            }
                        }
                        AlertDialog.Builder(this@SettingsActivity)
                            .setTitle("账单导入完成")
                            .setMessage(message)
                            .setPositiveButton("确定", null)
                            .show()
                    }.onFailure { err ->
                        val title = when (err) {
                            is BillImportException.EncryptedZip -> "压缩包需要解压密码"
                            is BillImportException.FileTooLarge -> "文件过大"
                            is BillImportException.UnsupportedFormat -> "暂不支持该文件格式"
                            else -> "导入失败"
                        }
                        val msg = when (err) {
                            is BillImportException -> err.message ?: "无法解析该文件"
                            else -> "解析账单时出现异常：${err.message ?: "未知错误"}"
                        }
                        AlertDialog.Builder(this@SettingsActivity)
                            .setTitle(title)
                            .setMessage(msg)
                            .setPositiveButton("知道了", null)
                            .show()
                    }
                }
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        repo = LedgerRepository.getInstance(this)

        val versionName = runCatching {
            packageManager.getPackageInfo(packageName, 0).versionName
        }.getOrNull().orEmpty().ifBlank { "1.0.6" }
        binding.tvAppVersion.text = "简记 v$versionName · 零网络权限 · 纯本地离线记账"

        binding.btnBack.setOnClickListener { finish() }
        binding.rowAutoTrack.setOnClickListener {
            startActivity(Intent(this, AutoTrackSettingsActivity::class.java))
        }
        binding.rowBudget.setOnClickListener {
            startActivity(Intent(this, BudgetSettingsActivity::class.java))
        }
        binding.rowCategories.setOnClickListener {
            startActivity(Intent(this, CategoryManageActivity::class.java))
        }
        binding.rowParserTest.setOnClickListener {
            startActivity(Intent(this, ParserTestActivity::class.java))
        }
        binding.rowExportCsv.setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle("导出明文 CSV 隐私提示")
                .setMessage("导出的 CSV 文件未加密，包含交易金额、商户和备注等敏感信息，请妥善保管并在使用后注意清理。")
                .setPositiveButton("继续导出") { _, _ ->
                    val stamp = SimpleDateFormat("yyyyMMdd_HHmm", Locale.CHINA).format(Date())
                    exportCsvLauncher.launch("jianji_ledger_$stamp.csv")
                }
                .setNegativeButton("取消", null)
                .show()
        }
        binding.rowImportCsv.setOnClickListener {
            importBillLauncher.launch(arrayOf("*/*"))
        }
        binding.btnAddWidget.setOnClickListener { requestPinWidget() }
    }

    private fun readUriBytesBounded(uri: Uri, maxBytes: Int): ByteArray {
        val stream = contentResolver.openInputStream(uri)
            ?: throw IllegalStateException("无法读取所选文件")
        stream.use { input ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            var total = 0
            while (true) {
                val read = input.read(buf)
                if (read <= 0) break
                total += read
                if (total > maxBytes) {
                    throw BillImportException.FileTooLarge()
                }
                out.write(buf, 0, read)
            }
            return out.toByteArray()
        }
    }

    private fun resolveDisplayName(uri: Uri): String {
        runCatching {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (idx >= 0) return cursor.getString(idx).orEmpty()
                    }
                }
        }
        return uri.lastPathSegment.orEmpty()
    }

    private fun requestPinWidget() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val awm = AppWidgetManager.getInstance(this)
            val provider = ComponentName(this, LedgerWidgetProvider::class.java)
            if (awm.isRequestPinAppWidgetSupported) {
                val ok = awm.requestPinAppWidget(provider, null, null)
                if (!ok) {
                    Toast.makeText(this, "请在桌面双指捏合 → 添加小部件 → 找到「简记」", Toast.LENGTH_LONG).show()
                }
                return
            }
        }
        Toast.makeText(this, "请在手机桌面长按空白处 → 添加小部件 → 选择「简记 2×2」", Toast.LENGTH_LONG).show()
    }
}

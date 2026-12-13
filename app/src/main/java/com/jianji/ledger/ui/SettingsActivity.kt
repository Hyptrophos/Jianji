package com.jianji.ledger.ui

import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.jianji.ledger.data.CsvCodec
import com.jianji.ledger.data.LedgerRepository
import com.jianji.ledger.databinding.ActivitySettingsBinding
import com.jianji.ledger.widget.LedgerWidgetProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class SettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySettingsBinding
    private lateinit var repo: LedgerRepository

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

    private val importCsvLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri == null) return@registerForActivityResult
            lifecycleScope.launch(Dispatchers.IO) {
                val result = runCatching {
                    val text = contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use {
                        it.readText()
                    }.orEmpty()
                    val parsed = CsvCodec.decode(text)
                    val inserted = repo.insertAllImported(parsed)
                    LedgerWidgetProvider.refreshAll(this@SettingsActivity)
                    parsed.size to inserted
                }
                withContext(Dispatchers.Main) {
                    result.onSuccess { (total, inserted) ->
                        Toast.makeText(
                            this@SettingsActivity,
                            "识别 $total 条，成功导入 $inserted 条",
                            Toast.LENGTH_LONG
                        ).show()
                    }.onFailure { err ->
                        Toast.makeText(this@SettingsActivity, "导入失败：${err.message}", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        repo = LedgerRepository.getInstance(this)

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
            importCsvLauncher.launch(arrayOf("text/*", "text/csv", "application/csv"))
        }
        binding.btnAddWidget.setOnClickListener { requestPinWidget() }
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

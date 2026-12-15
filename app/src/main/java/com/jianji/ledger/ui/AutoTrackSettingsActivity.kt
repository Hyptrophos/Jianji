package com.jianji.ledger.ui

import android.Manifest
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.OpenableColumns
import android.provider.Settings
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.jianji.ledger.R
import com.jianji.ledger.capture.NotificationHelper
import com.jianji.ledger.capture.PaymentAccessibilityService
import com.jianji.ledger.capture.ai.LocalLlmEngine
import com.jianji.ledger.data.AppPreferences
import com.jianji.ledger.databinding.ActivityAutoTrackSettingsBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

class AutoTrackSettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivityAutoTrackSettingsBinding
    private lateinit var prefs: AppPreferences

    private val requestSmsPermission =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            refreshStatusBadges()
        }

    private val requestNotifPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {
            refreshStatusBadges()
        }

    private val importLocalAiLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri == null) return@registerForActivityResult
            val displayName = resolveDisplayName(uri)
            val loadingDialog = AlertDialog.Builder(this)
                .setTitle("正在导入离线小模型")
                .setMessage("正在将「${displayName.ifBlank { "模型文件" }}」复制到简记私有目录，全程离线，请稍候…")
                .setCancelable(false)
                .create()
            loadingDialog.show()

            lifecycleScope.launch(Dispatchers.IO) {
                val res = runCatching {
                    LocalLlmEngine.importModelFromUri(this@AutoTrackSettingsActivity, uri, displayName)
                }
                withContext(Dispatchers.Main) {
                    if (!isFinishing && !isDestroyed) {
                        runCatching { loadingDialog.dismiss() }
                        res.onSuccess { bytes ->
                            val mb = String.format(Locale.US, "%.1f", bytes / (1024.0 * 1024.0))
                            refreshLocalAiSection()
                            Toast.makeText(
                                this@AutoTrackSettingsActivity,
                                "本地模型导入成功（${mb} MB），已自动启用！",
                                Toast.LENGTH_LONG
                            ).show()
                        }.onFailure { err ->
                            refreshLocalAiSection()
                            AlertDialog.Builder(this@AutoTrackSettingsActivity)
                                .setTitle("模型导入失败")
                                .setMessage(err.message ?: "无法导入该文件")
                                .setPositiveButton("知道了", null)
                                .show()
                        }
                    }
                }
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityAutoTrackSettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        prefs = AppPreferences(this)

        binding.btnBack.setOnClickListener { finish() }

        binding.swWeChatA11y.isChecked = prefs.autoWeChatAccessibility
        binding.swAlipayA11y.isChecked = prefs.autoAlipayAccessibility
        binding.swNotificationCapture.isChecked = prefs.autoNotificationListener
        binding.swSmsCapture.isChecked = prefs.autoSmsCapture
        binding.swNotifyOnAuto.isChecked = prefs.notifyOnAutoCapture

        binding.swWeChatA11y.setOnCheckedChangeListener { _, checked -> prefs.autoWeChatAccessibility = checked }
        binding.swAlipayA11y.setOnCheckedChangeListener { _, checked -> prefs.autoAlipayAccessibility = checked }
        binding.swNotificationCapture.setOnCheckedChangeListener { _, checked -> prefs.autoNotificationListener = checked }
        binding.swSmsCapture.setOnCheckedChangeListener { _, checked -> prefs.autoSmsCapture = checked }
        binding.swNotifyOnAuto.setOnCheckedChangeListener { _, checked ->
            prefs.notifyOnAutoCapture = checked
            if (checked && !NotificationHelper.hasNotificationPermission(this)) {
                Toast.makeText(
                    this,
                    "请先授予下方「发送通知权限」，否则 3 秒自动入账的撤销通知将无法显示",
                    Toast.LENGTH_LONG
                ).show()
            }
        }

        binding.btnDelay3s.setOnClickListener { setDelay(3) }
        binding.btnDelay5s.setOnClickListener { setDelay(5) }
        binding.btnDelay0s.setOnClickListener { setDelay(0) }
        refreshDelayButtons()

        binding.swLocalAi.setOnCheckedChangeListener { _, checked ->
            if (checked && !LocalLlmEngine.hasInstalledModel(this)) {
                prefs.localAiEnabled = false
                binding.swLocalAi.isChecked = false
                Toast.makeText(
                    this,
                    "请先点击下方「导入 .task 模型」导入本地 Qwen2.5-0.5B 模型文件",
                    Toast.LENGTH_LONG
                ).show()
            } else {
                prefs.localAiEnabled = checked
                if (!checked) {
                    LocalLlmEngine.releaseNow()
                }
                refreshLocalAiSection()
            }
        }
        binding.btnImportLocalAiModel.setOnClickListener {
            importLocalAiLauncher.launch(arrayOf("*/*"))
        }
        binding.btnDeleteLocalAiModel.setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle("移除本地 AI 模型")
                .setMessage("确认删除已导入的离线模型文件以释放手机空间吗？移除后仍可随时重新导入。")
                .setPositiveButton("移除") { _, _ ->
                    lifecycleScope.launch(Dispatchers.IO) {
                        val result = runCatching {
                            LocalLlmEngine.removeInstalledModel(this@AutoTrackSettingsActivity)
                        }
                        withContext(Dispatchers.Main) {
                            if (isFinishing || isDestroyed) return@withContext
                            refreshLocalAiSection()
                            result.onSuccess {
                                Toast.makeText(
                                    this@AutoTrackSettingsActivity,
                                    "已移除本地 AI 模型",
                                    Toast.LENGTH_SHORT
                                ).show()
                            }.onFailure { error ->
                                AlertDialog.Builder(this@AutoTrackSettingsActivity)
                                    .setTitle("移除失败")
                                    .setMessage(error.message ?: "模型正在使用，请稍后重试")
                                    .setPositiveButton("知道了", null)
                                    .show()
                            }
                        }
                    }
                }
                .setNegativeButton("取消", null)
                .show()
        }
        refreshLocalAiSection()

        binding.permA11yRow.setOnClickListener {
            runCatching {
                startActivity(
                    Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                        flags = Intent.FLAG_ACTIVITY_NEW_TASK
                    }
                )
            }.onFailure { openAppDetails() }
        }
        binding.permNotifListenerRow.setOnClickListener {
            runCatching { startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }
                .onFailure { openAppDetails() }
        }
        binding.permSmsRow.setOnClickListener {
            requestSmsPermission.launch(arrayOf(Manifest.permission.RECEIVE_SMS))
        }
        binding.permPostNotifRow.setOnClickListener {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                requestNotifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                openAppDetails()
            }
        }
        binding.permBatteryRow.setOnClickListener {
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            if (!pm.isIgnoringBatteryOptimizations(packageName)) {
                runCatching {
                    startActivity(
                        Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                            data = Uri.parse("package:$packageName")
                        }
                    )
                }.onFailure { openAppDetails() }
            } else {
                Toast.makeText(this, "已设为省电无限制", Toast.LENGTH_SHORT).show()
            }
        }
        binding.btnOpenAppDetails.setOnClickListener { openAppDetails() }
    }

    override fun onResume() {
        super.onResume()
        refreshStatusBadges()
        refreshLocalAiSection()
    }

    private fun refreshLocalAiSection() {
        val installed = LocalLlmEngine.hasInstalledModel(this)
        val enabled = prefs.localAiEnabled && installed
        if (binding.swLocalAi.isChecked != enabled) {
            binding.swLocalAi.isChecked = enabled
        }
        if (installed) {
            val sizeBytes = LocalLlmEngine.modelFile(this).length().coerceAtLeast(prefs.localAiModelSizeBytes)
            val mb = String.format(Locale.US, "%.1f", sizeBytes / (1024.0 * 1024.0))
            val name = prefs.localAiModelName.ifBlank { LocalLlmEngine.RECOMMENDED_MODEL_FILE }
            val stateLabel = if (enabled) "已就绪（识别后自动复核与智能分类，45秒无操作自动释放内存）" else "已导入（当前已暂停使用）"
            binding.tvLocalAiStatus.text = "当前模型：$name（$mb MB）\n状态：$stateLabel"
            binding.btnImportLocalAiModel.text = "更换 .task 模型"
            binding.btnDeleteLocalAiModel.visibility = View.VISIBLE
        } else {
            binding.tvLocalAiStatus.text =
                "尚未导入离线模型。\n推荐型号：${LocalLlmEngine.RECOMMENDED_MODEL_FILE}（约 521 MB），可帮简记拦截营销通知、识别非标准账单并准确分类；金额仍受原文数字校验，零联网权限。"
            binding.btnImportLocalAiModel.text = "导入 .task 模型"
            binding.btnDeleteLocalAiModel.visibility = View.GONE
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

    private fun setDelay(seconds: Int) {
        prefs.autoCommitDelaySeconds = seconds
        refreshDelayButtons()
    }

    private fun refreshDelayButtons() {
        val sec = prefs.autoCommitDelaySeconds
        styleDelayButton(binding.btnDelay3s, sec == 3)
        styleDelayButton(binding.btnDelay5s, sec == 5)
        styleDelayButton(binding.btnDelay0s, sec == 0)
    }

    private fun styleDelayButton(tv: TextView, selected: Boolean) {
        if (selected) {
            tv.setTextColor(getColor(R.color.primary_blue))
            tv.setTypeface(null, android.graphics.Typeface.BOLD)
        } else {
            tv.setTextColor(getColor(R.color.text_secondary))
            tv.setTypeface(null, android.graphics.Typeface.NORMAL)
        }
    }

    private fun refreshStatusBadges() {
        val a11yEnabledInSystem = isAccessibilityEnabled() ||
            PaymentAccessibilityService.isEnabledInAccessibilityManager(this)
        when {
            PaymentAccessibilityService.isServiceConnected -> {
                setBadge(binding.tvA11yStatus, true, "运行中", "去开启")
            }
            a11yEnabledInSystem -> {
                setBadge(binding.tvA11yStatus, false, "运行中", "已断开(点此重开)")
            }
            else -> {
                setBadge(binding.tvA11yStatus, false, "运行中", "去开启")
            }
        }
        setBadge(binding.tvNotifListenerStatus, isNotificationListenerEnabled(), "已开启", "去开启")
        val smsGranted = ContextCompat.checkSelfPermission(this, Manifest.permission.RECEIVE_SMS) ==
            PackageManager.PERMISSION_GRANTED
        setBadge(binding.tvSmsStatus, smsGranted, "已授权", "去授权")
        val notifOk = NotificationHelper.hasNotificationPermission(this)
        setBadge(binding.tvPostNotifStatus, notifOk, "已授权", "未授权(无法撤销)")
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        setBadge(binding.tvBatteryStatus, pm.isIgnoringBatteryOptimizations(packageName), "无限制", "去设置")
    }

    private fun setBadge(tv: TextView, ok: Boolean, okLabel: String, missingLabel: String) {
        if (ok) {
            tv.text = okLabel
            tv.setTextColor(getColor(R.color.status_green))
            tv.setBackgroundColor(getColor(R.color.status_green_bg))
        } else {
            tv.text = missingLabel
            tv.setTextColor(getColor(R.color.status_amber))
            tv.setBackgroundColor(getColor(R.color.status_amber_bg))
        }
    }

    private fun isAccessibilityEnabled(): Boolean {
        val expected = ComponentName(this, PaymentAccessibilityService::class.java).flattenToString()
        val enabled = Settings.Secure.getString(
            contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ).orEmpty()
        return enabled.split(':').any { it.equals(expected, ignoreCase = true) }
    }

    private fun isNotificationListenerEnabled(): Boolean {
        return NotificationManagerCompat.getEnabledListenerPackages(this).contains(packageName)
    }

    private fun openAppDetails() {
        startActivity(
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.parse("package:$packageName")
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            }
        )
    }
}

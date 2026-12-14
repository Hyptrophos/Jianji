package com.jianji.ledger.ui

import android.Manifest
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.jianji.ledger.R
import com.jianji.ledger.capture.NotificationHelper
import com.jianji.ledger.capture.PaymentAccessibilityService
import com.jianji.ledger.data.AppPreferences
import com.jianji.ledger.databinding.ActivityAutoTrackSettingsBinding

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

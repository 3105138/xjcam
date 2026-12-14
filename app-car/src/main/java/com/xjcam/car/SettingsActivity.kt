package com.xjcam.car

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView

class SettingsActivity : Activity() {
    private lateinit var pathText: TextView
    private lateinit var capacityText: TextView
    private lateinit var quotaText: TextView
    private lateinit var quotaSeek: SeekBar
    private lateinit var autoStatusText: TextView
    private lateinit var accessButton: Button
    private var receiverRegistered = false
    private var maxQuotaGb = 1
    private var updatingQuota = false

    private val autoStatusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            autoStatusText.text = intent?.getStringExtra(XjcamRecorderService.EXTRA_AUTO_STATUS).orEmpty()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(18), dp(22), dp(20))
            setBackgroundColor(0xFF101419.toInt())
        }
        root.addView(TextView(this).apply {
            text = "设置"
            textSize = 24f
            setTextColor(android.graphics.Color.WHITE)
        }, matchParams())

        root.addView(title("录像保存位置"))
        root.addView(button("内部存储（软件文件夹）") { selectStorage(STORAGE_INTERNAL) }, matchParams())
        root.addView(button("外部存储（U盘）") { selectStorage(STORAGE_USB) }, matchParams())
        pathText = bodyText()
        root.addView(pathText, matchParams())
        accessButton = button("授予所有文件访问权限") { requestAllFilesAccess() }
        root.addView(accessButton, matchParams())

        root.addView(title("录像分片时长"))
        val radioGroup = RadioGroup(this).apply { orientation = RadioGroup.HORIZONTAL }
        val selected = prefs.getInt(KEY_SEGMENT_MINUTES, 5)
        intArrayOf(1, 5, 10).forEach { minutes ->
            radioGroup.addView(RadioButton(this).apply {
                id = minutes
                text = "${minutes}分钟"
                textSize = 14f
                setTextColor(android.graphics.Color.WHITE)
                isChecked = minutes == selected
                setPadding(dp(8), dp(4), dp(12), dp(4))
            })
        }
        radioGroup.setOnCheckedChangeListener { _, checkedId ->
            if (checkedId == 1 || checkedId == 5 || checkedId == 10) {
                prefs.edit().putInt(KEY_SEGMENT_MINUTES, checkedId).apply()
            }
        }
        root.addView(radioGroup, matchParams())

        root.addView(title("录像空间上限"))
        capacityText = bodyText()
        root.addView(capacityText, matchParams())
        quotaText = TextView(this).apply {
            textSize = 16f
            setTextColor(android.graphics.Color.WHITE)
            setPadding(0, dp(8), 0, dp(4))
        }
        root.addView(quotaText, matchParams())
        quotaSeek = SeekBar(this)
        quotaSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val value = (progress + 1).coerceAtMost(maxQuotaGb)
                quotaText.text = "最多保留：$value GB"
                if (fromUser && !updatingQuota) prefs.edit().putInt(KEY_RECORD_QUOTA_GB, value).apply()
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
        })
        root.addView(quotaSeek, matchParams())
        root.addView(TextView(this).apply {
            text = "达到上限或剩余空间不足时，按时间从早到晚删除最旧的普通录像。锁定录像不会自动删除。"
            textSize = 12f
            setTextColor(0xFFB9C5CE.toInt())
            setPadding(0, dp(4), 0, dp(14))
        }, matchParams())

        root.addView(title("自动录像"))
        root.addView(Switch(this).apply {
            text = "开启软件自动录像"
            textSize = 16f
            setTextColor(android.graphics.Color.WHITE)
            isChecked = prefs.getBoolean(KEY_AUTO_RECORD_ENABLED, false)
            setOnCheckedChangeListener { _, checked ->
                prefs.edit().putBoolean(KEY_AUTO_RECORD_ENABLED, checked).apply()
                autoStatusText.text = if (checked) "已启用，正在检测ECARX车辆信号" else "自动录像已关闭"
            }
        }, matchParams())
        root.addView(TextView(this).apply {
            text = "车辆离开 P 挡时开始录像；主驾车门打开时停止录像。停止后等待车辆回到 P 挡，再次离开 P 挡才重新开始。"
            textSize = 12f
            setTextColor(0xFFB9C5CE.toInt())
            setPadding(0, dp(8), 0, dp(12))
        }, matchParams())

        root.addView(title("车辆信号状态"))
        autoStatusText = bodyText().apply {
            setTextColor(0xFFFFD28A.toInt())
            text = prefs.getString(KEY_AUTO_STATUS, "尚未检测车辆信号")
        }
        root.addView(autoStatusText, matchParams())
        root.addView(TextView(this).apply {
            text = "按灵视的ECARX调用顺序连接：ecarxcar_service → IECarXCar → getCarService(car_signal) → IECarXCarProperty；不再调用要求CONTROL_CAR_DOORS权限的Android车门属性接口。"
            textSize = 11f
            setTextColor(0xFF9BA7B0.toInt())
            setPadding(0, dp(4), 0, dp(18))
        }, matchParams())
        root.addView(button("返回") { finish() }, matchParams())

        setContentView(ScrollView(this).apply {
            addView(root, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        })
        renderStorage()
    }

    private fun selectStorage(mode: String) {
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit()
            .putString(KEY_RECORD_STORAGE_MODE, mode).apply()
        if (mode == STORAGE_USB && Build.VERSION.SDK_INT >= 30 && !Environment.isExternalStorageManager()) {
            requestAllFilesAccess()
        } else renderStorage()
    }

    private fun renderStorage() {
        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        val usb = prefs.getString(KEY_RECORD_STORAGE_MODE, STORAGE_INTERNAL) == STORAGE_USB
        val snapshot = RecordingStorage.inspect(this, usb, true)
        accessButton.visibility = if (usb && Build.VERSION.SDK_INT >= 30 &&
            !Environment.isExternalStorageManager()) View.VISIBLE else View.GONE
        pathText.text = if (snapshot.error == null) {
            "当前选择：${snapshot.label}\n保存目录：${snapshot.directory?.absolutePath ?: "不可用"}" +
                (snapshot.notice?.let { "\n说明：$it" } ?: "")
        } else "当前选择：${snapshot.label}\n${snapshot.error}"

        if (snapshot.total > 0L) {
            capacityText.text = "总容量：${RecordingStorage.format(snapshot.total)}    可用：${RecordingStorage.format(snapshot.free)}\n" +
                "XJCam录像占用：${RecordingStorage.format(snapshot.used)}"
            maxQuotaGb = snapshot.maxQuotaGb
            quotaSeek.isEnabled = true
        } else {
            capacityText.text = if (usb) "未检测到U盘，插入并挂载后会自动读取容量。" else "无法读取存储容量。"
            maxQuotaGb = 1
            quotaSeek.isEnabled = false
        }
        updatingQuota = true
        quotaSeek.max = (maxQuotaGb - 1).coerceAtLeast(0)
        val quota = prefs.getInt(KEY_RECORD_QUOTA_GB, minOf(32, maxQuotaGb)).coerceIn(1, maxQuotaGb)
        quotaSeek.progress = quota - 1
        quotaText.text = "最多保留：$quota GB（可设置 1–$maxQuotaGb GB）"
        prefs.edit().putInt(KEY_RECORD_QUOTA_GB, quota).apply()
        updatingQuota = false
    }

    private fun requestAllFilesAccess() {
        if (Build.VERSION.SDK_INT < 30) return
        try {
            startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
                data = Uri.parse("package:$packageName")
            })
        } catch (_: Exception) {
            runCatching { startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) }
        }
    }

    private fun title(value: String) = TextView(this).apply {
        text = value
        textSize = 17f
        setTextColor(0xFF8FC5FF.toInt())
        setPadding(0, dp(18), 0, dp(4))
    }
    private fun bodyText() = TextView(this).apply {
        textSize = 13f
        setTextColor(0xFFDCE4EA.toInt())
        setPadding(0, dp(8), 0, dp(10))
    }
    private fun button(value: String, click: () -> Unit) = Button(this).apply {
        text = value
        isAllCaps = false
        setOnClickListener { click() }
    }
    private fun matchParams() = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
    )
    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    override fun onResume() {
        super.onResume()
        if (!receiverRegistered) {
            val filter = IntentFilter(XjcamRecorderService.ACTION_AUTO_STATUS)
            if (Build.VERSION.SDK_INT >= 33) registerReceiver(autoStatusReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            else {
                @Suppress("DEPRECATION")
                registerReceiver(autoStatusReceiver, filter)
            }
            receiverRegistered = true
        }
        autoStatusText.text = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            .getString(KEY_AUTO_STATUS, "尚未检测车辆信号")
        renderStorage()
    }
    override fun onPause() {
        if (receiverRegistered) {
            runCatching { unregisterReceiver(autoStatusReceiver) }
            receiverRegistered = false
        }
        super.onPause()
    }

    companion object {
        const val PREFS_NAME = "xjcam_settings"
        const val KEY_RECORD_STORAGE_MODE = "record_storage_mode"
        const val STORAGE_INTERNAL = "internal"
        const val STORAGE_USB = "usb"
        const val KEY_USB_UUID = "usb_uuid"
        const val KEY_AUTO_RECORD_ENABLED = "auto_record_enabled"
        const val KEY_AUTO_STATUS = "auto_record_status"
        const val KEY_SEGMENT_MINUTES = "segment_minutes"
        const val KEY_RECORD_QUOTA_GB = "record_quota_gb"
    }
}

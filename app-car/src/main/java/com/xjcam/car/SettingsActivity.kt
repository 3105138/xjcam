package com.xjcam.car

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Bundle
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView

/** Car-side recording settings. Storage is selected as internal app storage or a removable USB volume. */
class SettingsActivity : Activity() {
    private lateinit var pathText: TextView
    private lateinit var autoStatusText: TextView
    private var statusReceiverRegistered = false

    private val autoStatusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            autoStatusText.text = intent?.getStringExtra(XjcamRecorderService.EXTRA_AUTO_STATUS).orEmpty()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val preferences = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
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

        root.addView(sectionTitle("录像保存位置"))
        root.addView(actionButton("内部存储（软件文件夹）") {
            selectStorage(STORAGE_INTERNAL)
        }, matchParams())
        root.addView(actionButton("外部存储（U盘）") {
            selectStorage(STORAGE_USB)
        }, matchParams())
        pathText = TextView(this).apply {
            textSize = 13f
            setTextColor(0xFFDCE4EA.toInt())
            setPadding(0, dp(10), 0, dp(12))
        }
        root.addView(pathText, matchParams())

        root.addView(sectionTitle("自动录像"))
        val autoSwitch = Switch(this).apply {
            text = "开启软件自动录像"
            textSize = 16f
            setTextColor(android.graphics.Color.WHITE)
            isChecked = preferences.getBoolean(KEY_AUTO_RECORD_ENABLED, false)
            setOnCheckedChangeListener { _, checked ->
                preferences.edit().putBoolean(KEY_AUTO_RECORD_ENABLED, checked).apply()
                autoStatusText.text = if (checked) {
                    "已启用，正在等待车机提供挡位和主驾车门状态"
                } else {
                    "自动录像已关闭"
                }
            }
        }
        root.addView(autoSwitch, matchParams())

        root.addView(TextView(this).apply {
            text = "规则：车辆离开 P 挡且主驾车门关闭时开始录像；主驾车门打开时停止录像。停止后会等待车辆回到 P 挡，再重新进入行驶状态才会再次自动录像。"
            textSize = 12f
            setTextColor(0xFFB9C5CE.toInt())
            setPadding(0, dp(8), 0, dp(12))
        }, matchParams())

        root.addView(sectionTitle("车辆信号状态"))
        autoStatusText = TextView(this).apply {
            textSize = 12f
            setTextColor(0xFFFFD28A.toInt())
            text = preferences.getString(KEY_AUTO_STATUS, "尚未检测车辆信号")
            setPadding(0, dp(6), 0, dp(16))
        }
        root.addView(autoStatusText, matchParams())

        root.addView(TextView(this).apply {
            text = "说明：自动录像依赖车机开放挡位和主驾车门信号。若车机不允许第三方应用读取，自动录像会保持待机，不会在未知状态下盲目启动。"
            textSize = 11f
            setTextColor(0xFF9BA7B0.toInt())
            setPadding(0, dp(4), 0, dp(18))
        }, matchParams())

        root.addView(actionButton("返回") { finish() }, matchParams())
        val scroll = ScrollView(this).apply {
            addView(root, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        setContentView(scroll)
        renderPath()
    }

    private fun selectStorage(mode: String) {
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            .edit().putString(KEY_RECORD_STORAGE_MODE, mode).apply()
        renderPath()
    }

    private fun renderPath() {
        val mode = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            .getString(KEY_RECORD_STORAGE_MODE, STORAGE_INTERNAL) ?: STORAGE_INTERNAL
        val directory = RecordingStorage.resolve(this, mode, create = true)
        pathText.text = when {
            directory != null -> {
                val label = if (mode == STORAGE_USB) "外部存储（U盘）" else "内部存储（软件文件夹）"
                "当前选择：$label\n录像会直接保存到：\n${directory.absolutePath}"
            }
            mode == STORAGE_USB ->
                "当前选择：外部存储（U盘）\n未检测到已挂载且可写入的U盘。插入U盘后会自动创建 XJCam 文件夹；不会改存到内部存储。"
            else ->
                "无法创建内部录像目录，请检查应用存储空间。"
        }
    }

    private fun sectionTitle(value: String) = TextView(this).apply {
        text = value
        textSize = 17f
        setTextColor(0xFF8FC5FF.toInt())
        setPadding(0, dp(18), 0, dp(4))
    }

    private fun actionButton(value: String, action: () -> Unit) = Button(this).apply {
        text = value
        isAllCaps = false
        setOnClickListener { action() }
    }

    private fun matchParams() = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
    )

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    override fun onResume() {
        super.onResume()
        if (!statusReceiverRegistered) {
            val filter = IntentFilter(XjcamRecorderService.ACTION_AUTO_STATUS)
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(autoStatusReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("DEPRECATION")
                registerReceiver(autoStatusReceiver, filter)
            }
            statusReceiverRegistered = true
        }
        autoStatusText.text = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            .getString(KEY_AUTO_STATUS, "尚未检测车辆信号")
        renderPath()
    }

    override fun onPause() {
        if (statusReceiverRegistered) {
            runCatching { unregisterReceiver(autoStatusReceiver) }
            statusReceiverRegistered = false
        }
        super.onPause()
    }

    companion object {
        const val PREFS_NAME = "xjcam_settings"
        const val KEY_RECORD_STORAGE_MODE = "record_storage_mode"
        const val STORAGE_INTERNAL = "internal"
        const val STORAGE_USB = "usb"
        const val KEY_AUTO_RECORD_ENABLED = "auto_record_enabled"
        const val KEY_AUTO_STATUS = "auto_record_status"
    }
}

package com.xjcam.car

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import androidx.documentfile.provider.DocumentFile

/** Car-side recording settings. Folder access is granted by the Android document picker. */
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

        root.addView(sectionTitle("录像保存路径"))
        pathText = TextView(this).apply {
            textSize = 13f
            setTextColor(0xFFDCE4EA.toInt())
            setPadding(0, dp(8), 0, dp(10))
        }
        root.addView(pathText, matchParams())
        root.addView(actionButton("选择保存文件夹") { chooseFolder() }, matchParams())
        root.addView(actionButton("恢复默认保存路径") {
            preferences.edit().remove(KEY_RECORD_TREE_URI).apply()
            renderPath()
        }, matchParams())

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
            text = "说明：挡位通过 Android Automotive 车辆属性读取；主驾车门状态可能需要车机系统权限。若车辆信号不可读，自动录像会保持待机，不会在未知状态下盲目开始录像。"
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

    private fun chooseFolder() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            addFlags(Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        }
        startActivityForResult(intent, REQUEST_FOLDER)
    }

    @Deprecated("Uses document-tree picker result for Android 8+ compatibility")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_FOLDER || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        val flags = (data.flags and (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION))
        runCatching { contentResolver.takePersistableUriPermission(uri, flags) }
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            .edit().putString(KEY_RECORD_TREE_URI, uri.toString()).apply()
        renderPath()
    }

    private fun renderPath() {
        val raw = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            .getString(KEY_RECORD_TREE_URI, null)
        if (raw.isNullOrBlank()) {
            pathText.text = "默认目录：Android/data/com.xjcam.car/files/Movies/XJCam"
            return
        }
        val uri = Uri.parse(raw)
        val name = runCatching { DocumentFile.fromTreeUri(this, uri)?.name }.getOrNull()
        pathText.text = "当前目录：${name ?: uri.lastPathSegment ?: "已选择的文件夹"}"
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
        const val KEY_RECORD_TREE_URI = "record_tree_uri"
        const val KEY_AUTO_RECORD_ENABLED = "auto_record_enabled"
        const val KEY_AUTO_STATUS = "auto_record_status"
        private const val REQUEST_FOLDER = 2401
    }
}

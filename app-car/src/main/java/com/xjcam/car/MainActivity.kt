package com.xjcam.car

import android.Manifest
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONObject

/**
 * Minimal car-side setup: select the four Camera2 IDs, start local MP4 recording,
 * and optionally connect this car to the owner's signaling server.
 */
class MainActivity : Activity() {

    private lateinit var statusView: TextView
    private lateinit var reportView: TextView
    private lateinit var cameraIdsInput: EditText
    private lateinit var deviceIdInput: EditText
    private lateinit var wsUrlInput: EditText
    private lateinit var tokenInput: EditText
    private var lastReport: JSONObject? = null

    private val statusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            statusView.text = intent?.getStringExtra(XjcamRecorderService.EXTRA_STATUS) ?: "运行中"
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
        registerStatusReceiver()
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            scanCameras()
        } else {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), REQUEST_CAMERA)
        }
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(22, 22, 22, 22)
        }
        root.addView(TextView(this).apply {
            text = "星舰行车记录 · 本地录像 / 远程查看"
            textSize = 21f
        })
        statusView = TextView(this).apply {
            text = "准备扫描 Camera2"
            textSize = 14f
            setPadding(0, 12, 0, 12)
        }
        cameraIdsInput = field("四路 Camera ID，例如 0,1,2,3")
        deviceIdInput = field("设备 ID，例如 xingjian7-001").apply { setText("xingjian7-001") }
        wsUrlInput = field("自建信令 WebSocket 地址，例如 wss://your-host/ws")
        tokenInput = field("车机设备 Token（与服务器 .env 相同）")
        tokenInput.inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD

        val scan = Button(this).apply {
            text = "扫描并读取 Camera2 ID"
            setOnClickListener { scanCameras() }
        }
        val copy = Button(this).apply {
            text = "复制诊断报告"
            setOnClickListener {
                val text = lastReport?.toString(2) ?: reportView.text.toString()
                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("XJCam Camera2 report", text))
                statusView.text = "诊断报告已复制"
            }
        }
        val start = Button(this).apply {
            text = "开始本地录像并连接远程服务"
            setOnClickListener { startRecorder() }
        }
        val stop = Button(this).apply {
            text = "停止录像并断开服务"
            setOnClickListener {
                startService(Intent(this@MainActivity, XjcamRecorderService::class.java).setAction(XjcamRecorderService.ACTION_STOP))
            }
        }
        reportView = TextView(this).apply {
            textSize = 12f
            setTextIsSelectable(true)
            typeface = android.graphics.Typeface.MONOSPACE
        }
        val scroll = ScrollView(this).apply {
            addView(reportView, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        root.addView(statusView)
        root.addView(cameraIdsInput)
        root.addView(scan)
        root.addView(deviceIdInput)
        root.addView(wsUrlInput)
        root.addView(tokenInput)
        root.addView(start)
        root.addView(stop)
        root.addView(copy)
        root.addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)
    }

    private fun field(hintText: String) = EditText(this).apply {
        hint = hintText
        setSingleLine(true)
        textSize = 14f
    }

    private fun scanCameras() {
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), REQUEST_CAMERA)
            return
        }
        runCatching { CameraInventory.inspect(this) }
            .onSuccess { report ->
                lastReport = report
                val ids = report.getJSONArray("cameras")
                val firstFour = (0 until minOf(ids.length(), 4)).map { ids.getJSONObject(it).getString("cameraId") }
                if (firstFour.size == 4 && cameraIdsInput.text.isNullOrBlank()) {
                    cameraIdsInput.setText(firstFour.joinToString(","))
                }
                reportView.text = report.toString(2)
                statusView.text = "系统向此 App 暴露 ${report.optInt("cameraCount")} 个 Camera2 ID；请核对四路物理摄像头映射"
            }
            .onFailure {
                statusView.text = "扫描失败：${it.javaClass.simpleName}: ${it.message}"
                reportView.text = android.util.Log.getStackTraceString(it)
            }
    }

    private fun startRecorder() {
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), REQUEST_CAMERA)
            return
        }
        val ids = cameraIdsInput.text.toString().split(",").map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (ids.size != 4) {
            statusView.text = "请先扫描 Camera2，并填写四个不同的摄像头 ID"
            return
        }
        val intent = Intent(this, XjcamRecorderService::class.java).apply {
            action = XjcamRecorderService.ACTION_START
            putExtra(XjcamRecorderService.EXTRA_CAMERA_IDS, ids.joinToString(","))
            putExtra(XjcamRecorderService.EXTRA_DEVICE_ID, deviceIdInput.text.toString().trim())
            putExtra(XjcamRecorderService.EXTRA_WS_URL, wsUrlInput.text.toString().trim())
            putExtra(XjcamRecorderService.EXTRA_DEVICE_TOKEN, tokenInput.text.toString())
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(intent) else startService(intent)
        statusView.text = "正在启动本地录像服务…"
    }

    private fun registerStatusReceiver() {
        val filter = IntentFilter(XjcamRecorderService.ACTION_STATUS)
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(statusReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        else {
            @Suppress("DEPRECATION")
            registerReceiver(statusReceiver, filter)
        }
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(statusReceiver) }
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_CAMERA && grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            scanCameras()
        } else if (requestCode == REQUEST_CAMERA) {
            statusView.text = "未授予摄像头权限，无法访问车机摄像头"
        }
    }

    companion object { private const val REQUEST_CAMERA = 1001 }
}

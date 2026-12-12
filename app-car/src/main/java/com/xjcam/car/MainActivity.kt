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
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONObject

/** Car-side screen. Live preview and recording share the same 2x2 compositor. */
class MainActivity : Activity() {
    private lateinit var statusView: TextView
    private lateinit var reportView: TextView
    private lateinit var deviceIdInput: EditText
    private lateinit var wsUrlInput: EditText
    private lateinit var tokenInput: EditText
    private var previewView: CameraStripPreviewView? = null
    private lateinit var previewContainer: FrameLayout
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
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(14), dp(18), dp(18))
        }
        content.addView(TextView(this).apply {
            text = "星舰行车记录 · 本地录像 / 远程查看"
            textSize = 21f
        })
        statusView = TextView(this).apply {
            text = "正在准备 Camera ID 1 四画面预览…"
            textSize = 14f
            setPadding(0, dp(8), 0, dp(8))
        }
        content.addView(statusView)
        content.addView(TextView(this).apply {
            text = "实时四画面预览：左前 / 右前 / 前 / 后"
            textSize = 15f
            setPadding(0, dp(4), 0, dp(6))
        })

        previewContainer = FrameLayout(this).apply {
            setBackgroundColor(android.graphics.Color.BLACK)
            addView(TextView(this@MainActivity).apply {
                text = "正在连接 Camera ID 1…"
                setTextColor(android.graphics.Color.WHITE)
                textSize = 14f
                gravity = Gravity.CENTER
            }, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            ))
        }
        // Keep the live preview compact so the controls below remain reachable.
        content.addView(previewContainer, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(300)
        ))

        content.addView(Button(this).apply {
            text = "停止预览"
            setOnClickListener { stopPreview() }
        })

        deviceIdInput = field("设备 ID，例如 xingjian7-001").apply { setText("xingjian7-001") }
        wsUrlInput = field("自建信令 WebSocket 地址，例如 wss://your-host/ws")
        tokenInput = field("车机设备 Token（与服务器 .env 相同）")
        tokenInput.inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD

        content.addView(deviceIdInput)
        content.addView(wsUrlInput)
        content.addView(tokenInput)
        content.addView(Button(this).apply {
            text = "开始本地录像并连接远程服务"
            setOnClickListener { startRecorder() }
        })
        content.addView(Button(this).apply {
            text = "停止录像并断开服务"
            setOnClickListener {
                startService(Intent(this@MainActivity, XjcamRecorderService::class.java)
                    .setAction(XjcamRecorderService.ACTION_STOP))
            }
        })
        content.addView(Button(this).apply {
            text = "重新扫描 Camera2（诊断）"
            setOnClickListener { scanCameras() }
        })
        content.addView(Button(this).apply {
            text = "复制诊断报告"
            setOnClickListener {
                val text = lastReport?.toString(2) ?: reportView.text.toString()
                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("XJCam Camera2 report", text))
                statusView.text = "诊断报告已复制"
            }
        })
        reportView = TextView(this).apply {
            textSize = 12f
            setTextIsSelectable(true)
            typeface = android.graphics.Typeface.MONOSPACE
        }
        content.addView(reportView)

        val scroll = ScrollView(this).apply {
            isFillViewport = false
            isVerticalScrollBarEnabled = true
            addView(content, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        setContentView(scroll)
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun field(hintText: String) = EditText(this).apply {
        hint = hintText
        setSingleLine(true)
        textSize = 14f
    }


    private fun openPreview(cameraId: String) {
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), REQUEST_CAMERA)
            return
        }
        stopPreview(updateStatus = false)
        statusView.text = "正在启动 Camera ID " + cameraId + " 四画面合成预览…"
        val view = CameraStripPreviewView(this, cameraId) { message ->
            runOnUiThread { statusView.text = message }
        }
        previewView = view
        previewContainer.removeAllViews()
        previewContainer.addView(view, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        ))
    }

    private fun stopPreview(updateStatus: Boolean = true) {
        previewView?.shutdown()
        previewView = null
        if (::previewContainer.isInitialized) {
            previewContainer.removeAllViews()
            previewContainer.addView(TextView(this).apply {
                text = "预览已停止"
                setTextColor(android.graphics.Color.WHITE)
                gravity = Gravity.CENTER
            }, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            ))
        }
        if (updateStatus && ::statusView.isInitialized) statusView.text = "四画面预览已停止"
    }

    private fun scanCameras() {
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), REQUEST_CAMERA)
            return
        }
        runCatching { CameraInventory.inspect(this) }
            .onSuccess { report ->
                lastReport = report
                reportView.text = report.toString(2)
                val cameras = report.optJSONArray("cameras")
                val id1Available = cameras != null && (0 until cameras.length()).any {
                    cameras.optJSONObject(it)?.optString("cameraId") == "1"
                }
                if (id1Available) {
                    if (previewView == null) openPreview("1")
                } else {
                    statusView.text = "扫描完成，但系统未向此 App 暴露 Camera ID 1；请复制诊断报告"
                }
            }
            .onFailure {
                statusView.text = "扫描失败：" + it.javaClass.simpleName + ": " + it.message
                reportView.text = android.util.Log.getStackTraceString(it)
            }
    }

    private fun startRecorder() {
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), REQUEST_CAMERA)
            return
        }
        val ids = listOf("1")
        stopPreview(updateStatus = false)
        val intent = Intent(this, XjcamRecorderService::class.java).apply {
            action = XjcamRecorderService.ACTION_START
            putExtra(XjcamRecorderService.EXTRA_CAMERA_IDS, ids.joinToString(","))
            putExtra(XjcamRecorderService.EXTRA_DEVICE_ID, deviceIdInput.text.toString().trim())
            putExtra(XjcamRecorderService.EXTRA_WS_URL, wsUrlInput.text.toString().trim())
            putExtra(XjcamRecorderService.EXTRA_DEVICE_TOKEN, tokenInput.text.toString())
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(intent) else startService(intent)
        statusView.text = "正在启动四画面合成录像服务…"
    }

    private fun registerStatusReceiver() {
        val filter = IntentFilter(XjcamRecorderService.ACTION_STATUS)
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(statusReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        else {
            @Suppress("DEPRECATION")
            registerReceiver(statusReceiver, filter)
        }
    }

    override fun onPause() {
        stopPreview(updateStatus = false)
        super.onPause()
    }

    override fun onDestroy() {
        stopPreview(updateStatus = false)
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
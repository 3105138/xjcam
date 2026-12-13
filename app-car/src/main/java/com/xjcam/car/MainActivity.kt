package com.xjcam.car

import android.Manifest
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.view.Gravity
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONObject

/**
 * Landscape car UI: left control rail and full-height right preview.
 * Camera ID 1 is started automatically and uses the same RootEncoder
 * camera/compositor pipeline as MP4 recording and RTMP publishing.
 */
class MainActivity : Activity() {
    private lateinit var statusView: TextView
    private lateinit var reportView: TextView
    private lateinit var deviceIdInput: EditText
    private lateinit var wsUrlInput: EditText
    private lateinit var tokenInput: EditText
    private lateinit var previewSurfaceView: SurfaceView
    private lateinit var previewToggleButton: Button

    private var lastReport: JSONObject? = null
    private var recorderBinder: XjcamRecorderService.LocalBinder? = null
    private var serviceBound = false
    private var previewEnabled = true
    private var surfaceReady = false

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            recorderBinder = service as? XjcamRecorderService.LocalBinder
            serviceBound = recorderBinder != null
            if (previewEnabled && surfaceReady) {
                startPreviewOnSharedPipeline()
                updatePreviewViewport(previewSurfaceView.width, previewSurfaceView.height)
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            recorderBinder = null
            serviceBound = false
            statusView.text = "录像服务连接已断开"
        }
    }

    private val statusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            statusView.text = intent?.getStringExtra(XjcamRecorderService.EXTRA_STATUS) ?: "运行中"
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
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
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(0xFF101419.toInt())
        }

        val railContent = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(12))
            setBackgroundColor(0xFF20272E.toInt())
        }
        railContent.addView(TextView(this).apply {
            text = "XJCam"
            textSize = 21f
            setTextColor(android.graphics.Color.WHITE)
        })
        statusView = TextView(this).apply {
            text = "正在连接 Camera ID 1…"
            textSize = 12f
            setTextColor(0xFFE1E7EC.toInt())
            setPadding(0, dp(8), 0, dp(8))
        }
        railContent.addView(statusView)

        previewToggleButton = railButton("停止预览") { togglePreview() }
        railContent.addView(previewToggleButton)
        railContent.addView(railButton("开始本地录像") { startRecorder() })
        railContent.addView(railButton("停止录像") { stopRecording() })

        railContent.addView(label("设备 ID"))
        deviceIdInput = field("xingjian7-001").apply { setText("xingjian7-001") }
        railContent.addView(deviceIdInput)
        railContent.addView(label("自建 WebSocket 地址"))
        wsUrlInput = field("wss://your-host/ws")
        railContent.addView(wsUrlInput)
        railContent.addView(label("车机设备 Token"))
        tokenInput = field("服务器 .env 中的设备 Token")
        tokenInput.inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        railContent.addView(tokenInput)

        railContent.addView(railButton("重新扫描摄像头") { scanCameras() })
        railContent.addView(railButton("复制诊断报告") {
            val value = lastReport?.toString(2) ?: reportView.text.toString()
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("XJCam Camera2 report", value))
            statusView.text = "诊断报告已复制"
        })
        reportView = TextView(this).apply {
            textSize = 10f
            setTextColor(0xFFC7D0D8.toInt())
            setTextIsSelectable(true)
            typeface = android.graphics.Typeface.MONOSPACE
        }
        railContent.addView(reportView)

        val leftScroll = ScrollView(this).apply {
            isFillViewport = false
            isVerticalScrollBarEnabled = true
            addView(railContent, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        root.addView(leftScroll, LinearLayout.LayoutParams(dp(232), ViewGroup.LayoutParams.MATCH_PARENT))

        val previewPanel = FrameLayout(this).apply {
            setBackgroundColor(android.graphics.Color.BLACK)
        }
        previewSurfaceView = SurfaceView(this).apply {
            setBackgroundColor(android.graphics.Color.BLACK)
        }
        previewPanel.addView(previewSurfaceView, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        ))
        root.addView(previewPanel, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        setContentView(root)

        previewSurfaceView.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                surfaceReady = holder.surface?.isValid == true
                if (previewEnabled) startPreviewOnSharedPipeline()
            }

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                surfaceReady = holder.surface?.isValid == true
                if (previewEnabled && surfaceReady) {
                    startPreviewOnSharedPipeline()
                    updatePreviewViewport(width, height)
                }
            }

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                surfaceReady = false
            }
        })
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun label(text: String) = TextView(this).apply {
        this.text = text
        textSize = 11f
        setTextColor(0xFFB9C5CE.toInt())
        setPadding(0, dp(5), 0, dp(2))
    }

    private fun railButton(text: String, action: () -> Unit) = Button(this).apply {
        this.text = text
        textSize = 12f
        isAllCaps = false
        setPadding(dp(4), dp(2), dp(4), dp(2))
        setOnClickListener { action() }
    }

    private fun field(hintText: String) = EditText(this).apply {
        hint = hintText
        setSingleLine(true)
        textSize = 12f
        setTextColor(android.graphics.Color.WHITE)
        setHintTextColor(0xFF9BA7B0.toInt())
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
                    statusView.text = "已发现 ID 1，自动启动四画面预览"
                    ensurePreviewService()
                } else {
                    statusView.text = "未发现 Camera ID 1"
                }
            }
            .onFailure {
                statusView.text = "扫描失败：" + it.javaClass.simpleName + ": " + it.message
                reportView.text = android.util.Log.getStackTraceString(it)
            }
    }

    private fun ensurePreviewService() {
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return
        val intent = serviceIntent(XjcamRecorderService.ACTION_PREVIEW_START)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(intent) else startService(intent)
        if (!serviceBound) {
            serviceBound = bindService(
                Intent(this, XjcamRecorderService::class.java),
                serviceConnection,
                Context.BIND_AUTO_CREATE
            )
        }
        if (previewEnabled && surfaceReady) startPreviewOnSharedPipeline()
    }

    private fun startPreviewOnSharedPipeline() {
        val binder = recorderBinder ?: return
        if (!previewEnabled || !surfaceReady) return
        runCatching {
            binder.startPreview(previewSurfaceView)
            updatePreviewViewport(previewSurfaceView.width, previewSurfaceView.height)
        }.onFailure {
            statusView.text = "共享视频管线启动预览失败：" + it.message
        }
    }

    private fun updatePreviewViewport(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        runCatching { recorderBinder?.setPreviewViewport(width, height) }
            .onFailure { statusView.text = "调整预览画面失败：" + it.message }
    }

    private fun togglePreview() {
        if (previewEnabled) {
            val stopped = recorderBinder?.stopPreview() ?: false
            if (stopped) {
                previewEnabled = false
                previewToggleButton.text = "开始预览"
                statusView.text = "预览已停止"
            } else {
                statusView.text = "录像或远程推流期间不能单独停止预览"
            }
        } else {
            previewEnabled = true
            previewToggleButton.text = "停止预览"
            if (recorderBinder == null) ensurePreviewService() else startPreviewOnSharedPipeline()
        }
    }

    private fun serviceIntent(action: String) = Intent(this, XjcamRecorderService::class.java).apply {
        this.action = action
        putExtra(XjcamRecorderService.EXTRA_CAMERA_IDS, "1")
        putExtra(XjcamRecorderService.EXTRA_DEVICE_ID, deviceIdInput.text.toString().trim())
        putExtra(XjcamRecorderService.EXTRA_WS_URL, wsUrlInput.text.toString().trim())
        putExtra(XjcamRecorderService.EXTRA_DEVICE_TOKEN, tokenInput.text.toString())
    }

    private fun startRecorder() {
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), REQUEST_CAMERA)
            return
        }
        val intent = serviceIntent(XjcamRecorderService.ACTION_START)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(intent) else startService(intent)
        if (!serviceBound) {
            serviceBound = bindService(
                Intent(this, XjcamRecorderService::class.java),
                serviceConnection,
                Context.BIND_AUTO_CREATE
            )
        }
        statusView.text = "正在启动四画面合成录像…"
    }

    private fun stopRecording() {
        recorderBinder?.stopRecording() ?: run {
            startService(Intent(this, XjcamRecorderService::class.java).setAction(XjcamRecorderService.ACTION_STOP))
        }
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
        runCatching { if (serviceBound) unbindService(serviceConnection) }
        runCatching { unregisterReceiver(statusReceiver) }
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_CAMERA && grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            scanCameras()
        } else if (requestCode == REQUEST_CAMERA) {
            statusView.text = "未授予摄像头权限，无法访问车机摄像头"
        }
    }

    companion object { private const val REQUEST_CAMERA = 1001 }
}
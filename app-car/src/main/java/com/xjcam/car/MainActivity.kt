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
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONObject

/** Landscape car UI: left control rail and full-height right live preview. */
class MainActivity : Activity() {
    private lateinit var statusView: TextView
    private lateinit var reportView: TextView
    private lateinit var deviceIdInput: EditText
    private lateinit var wsUrlInput: EditText
    private lateinit var tokenInput: EditText
    private lateinit var previewContainer: FrameLayout
    private lateinit var previewToggleButton: Button

    private var cameraPreview: CameraStripPreviewView? = null
    private var activityResumed = false
    private var lastReport: JSONObject? = null
    private var recorderBinder: XjcamRecorderService.LocalBinder? = null
    private var serviceBound = false
    private var previewEnabled = true
    private var recordingActive = false
    private var remoteActive = false
    private var cameraId1Available = false
    private val mainHandler = Handler(Looper.getMainLooper())

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            recorderBinder = service as? XjcamRecorderService.LocalBinder
            serviceBound = recorderBinder != null
        }
        override fun onServiceDisconnected(name: ComponentName?) {
            recorderBinder = null
            serviceBound = false
            statusView.text = "录像服务连接已断开"
        }
    }

    private val serviceReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                XjcamRecorderService.ACTION_CAMERA_TAKEOVER -> {
                    remoteActive = true
                    stopLocalPreview()
                    statusView.text = "远程查看正在使用摄像头"
                }
                XjcamRecorderService.ACTION_CAMERA_RELEASE -> {
                    remoteActive = false
                    if (previewEnabled && !recordingActive) {
                        mainHandler.postDelayed({ startLocalPreview() }, CAMERA_REOPEN_DELAY_MS)
                    }
                }
                XjcamRecorderService.ACTION_STATUS -> {
                    val message = intent.getStringExtra(XjcamRecorderService.EXTRA_STATUS) ?: "运行中"
                    statusView.text = message
                    if (recordingActive && (message.startsWith("启动视频管线失败") ||
                                message.startsWith("硬件编码器初始化失败") ||
                                message.startsWith("创建录像失败"))) {
                        recordingActive = false
                        if (previewEnabled && !remoteActive) {
                            mainHandler.postDelayed({ startLocalPreview() }, CAMERA_REOPEN_DELAY_MS)
                        }
                    }
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        buildUi()
        registerServiceReceiver()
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
            text = "正在扫描 Camera ID 1…"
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

        previewContainer = FrameLayout(this).apply {
            setBackgroundColor(android.graphics.Color.BLACK)
            addView(TextView(this@MainActivity).apply {
                text = "正在连接四路摄像头…"
                setTextColor(android.graphics.Color.WHITE)
                textSize = 14f
                gravity = android.view.Gravity.CENTER
            }, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
            ))
        }
        root.addView(previewContainer, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        setContentView(root)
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
                cameraId1Available = cameras != null && (0 until cameras.length()).any {
                    cameras.optJSONObject(it)?.optString("cameraId") == "1"
                }
                if (cameraId1Available) {
                    statusView.text = "已发现 Camera ID 1，正在启动四画面预览"
                    ensureControlService()
                    if (previewEnabled && !recordingActive && !remoteActive) startLocalPreview()
                } else {
                    statusView.text = "未发现 Camera ID 1"
                }
            }
            .onFailure {
                statusView.text = "扫描失败：" + it.javaClass.simpleName + ": " + it.message
                reportView.text = android.util.Log.getStackTraceString(it)
            }
    }

    private fun ensureControlService() {
        val intent = serviceIntent(XjcamRecorderService.ACTION_PREVIEW_START)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(intent) else startService(intent)
        bindRecorderService()
    }

    private fun startLocalPreview() {
        if (!previewEnabled || recordingActive || remoteActive || !cameraId1Available ||
            cameraPreview != null || checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return
        previewContainer.removeAllViews()
        statusView.text = "正在打开 Camera ID 1…"
        val view = CameraStripPreviewView(this, "1") { message ->
            runOnUiThread { statusView.text = message }
        }
        cameraPreview = view
        previewContainer.addView(view, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
        ))
        // GLSurfaceView does not follow Activity lifecycle automatically.
        // It must be explicitly resumed after it has been attached to the view tree.
        if (activityResumed) {
            view.onResume()
            statusView.text = "OpenGL 预览线程已启动，正在等待 Camera ID 1 画面…"
        }
        previewToggleButton.text = "停止预览"
    }

    private fun stopLocalPreview() {
        val view = cameraPreview ?: return
        cameraPreview = null
        previewContainer.removeView(view)
        view.shutdown()
    }

    private fun togglePreview() {
        if (recordingActive || remoteActive) {
            statusView.text = "录像或远程查看使用摄像头期间不能切换预览"
            return
        }
        if (previewEnabled) {
            previewEnabled = false
            stopLocalPreview()
            previewToggleButton.text = "开始预览"
            statusView.text = "预览已停止"
        } else {
            previewEnabled = true
            previewToggleButton.text = "停止预览"
            startLocalPreview()
        }
    }

    private fun serviceIntent(action: String) = Intent(this, XjcamRecorderService::class.java).apply {
        this.action = action
        putExtra(XjcamRecorderService.EXTRA_CAMERA_IDS, "1")
        putExtra(XjcamRecorderService.EXTRA_DEVICE_ID, deviceIdInput.text.toString().trim())
        putExtra(XjcamRecorderService.EXTRA_WS_URL, wsUrlInput.text.toString().trim())
        putExtra(XjcamRecorderService.EXTRA_DEVICE_TOKEN, tokenInput.text.toString())
    }

    private fun bindRecorderService() {
        if (!serviceBound) {
            serviceBound = bindService(
                Intent(this, XjcamRecorderService::class.java), serviceConnection, Context.BIND_AUTO_CREATE
            )
        }
    }

    private fun startRecorder() {
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), REQUEST_CAMERA)
            return
        }
        if (!cameraId1Available) {
            statusView.text = "尚未确认 Camera ID 1，请先扫描摄像头"
            return
        }
        recordingActive = true
        stopLocalPreview()
        statusView.text = "正在切换摄像头到录像管线…"
        mainHandler.postDelayed({
            val intent = serviceIntent(XjcamRecorderService.ACTION_START)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(intent) else startService(intent)
            bindRecorderService()
            statusView.text = "正在启动四画面合成录像…"
        }, CAMERA_REOPEN_DELAY_MS)
    }

    private fun stopRecording() {
        if (!recordingActive) {
            statusView.text = "当前没有本地录像"
            return
        }
        if (recorderBinder != null) {
            recorderBinder?.stopRecording()
        } else {
            startService(Intent(this, XjcamRecorderService::class.java).setAction(XjcamRecorderService.ACTION_STOP))
        }
        statusView.text = "正在停止录像并恢复预览…"
        mainHandler.postDelayed({
            recordingActive = false
            if (previewEnabled && !remoteActive) startLocalPreview()
        }, CAMERA_REOPEN_DELAY_MS)
    }

    private fun registerServiceReceiver() {
        val filter = IntentFilter().apply {
            addAction(XjcamRecorderService.ACTION_STATUS)
            addAction(XjcamRecorderService.ACTION_CAMERA_TAKEOVER)
            addAction(XjcamRecorderService.ACTION_CAMERA_RELEASE)
        }
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(serviceReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        else {
            @Suppress("DEPRECATION")
            registerReceiver(serviceReceiver, filter)
        }
    }

    override fun onPause() {
        activityResumed = false
        stopLocalPreview()
        super.onPause()
    }
    override fun onResume() {
        super.onResume()
        activityResumed = true
        if (!previewEnabled || recordingActive || remoteActive || !cameraId1Available) return

        // If the view was created during onCreate, resume its GL thread now.
        // If it was destroyed onPause, recreate it after the Activity is visible.
        val existingPreview = cameraPreview
        if (existingPreview != null) {
            existingPreview.onResume()
            statusView.text = "正在恢复 OpenGL 预览线程…"
        } else {
            mainHandler.postDelayed({ startLocalPreview() }, 250)
        }
    }
    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        stopLocalPreview()
        runCatching { if (serviceBound) unbindService(serviceConnection) }
        runCatching { unregisterReceiver(serviceReceiver) }
        super.onDestroy()
    }
    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_CAMERA && grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            scanCameras()
        } else if (requestCode == REQUEST_CAMERA) {
            statusView.text = "未授予摄像头权限，无法访问车机摄像头"
        }
    }

    companion object {
        private const val REQUEST_CAMERA = 1001
        private const val CAMERA_REOPEN_DELAY_MS = 700L
    }
}
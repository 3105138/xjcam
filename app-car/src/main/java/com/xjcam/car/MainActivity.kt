package com.xjcam.car

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.graphics.Bitmap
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
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONObject
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.MultiFormatWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel

/** Landscape car UI. Live preview and recording share one CameraStripVideoSource pipeline. */
class MainActivity : Activity() {
    private lateinit var statusView: TextView
    private lateinit var reportView: TextView
    private lateinit var deviceIdInput: EditText
    private lateinit var wsUrlInput: EditText
    private lateinit var tokenInput: EditText
    private lateinit var previewContainer: FrameLayout
    private lateinit var previewToggleButton: Button
    private lateinit var recordToggleButton: Button

    private var previewSurfaceView: SurfaceView? = null
    private var previewSurface: Surface? = null
    private var previewSurfaceWidth = 0
    private var previewSurfaceHeight = 0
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
            startSharedPreviewIfReady()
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
                    stopSharedPreview()
                    statusView.text = "远程查看正在使用摄像头"
                }
                XjcamRecorderService.ACTION_RECORDING_STATE -> {
                    recordingActive = intent.getBooleanExtra(XjcamRecorderService.EXTRA_RECORDING_ACTIVE, false)
                    recordToggleButton.text = if (recordingActive) "停止录像" else "开始录像"
                }
                XjcamRecorderService.ACTION_CAMERA_RELEASE -> {
                    remoteActive = false
                    if (previewEnabled && !recordingActive) {
                        mainHandler.postDelayed({ startSharedPreviewIfReady() }, CAMERA_REOPEN_DELAY_MS)
                    }
                }
                XjcamRecorderService.ACTION_PAIRING_QR -> {
                    val payload = intent.getStringExtra(XjcamRecorderService.EXTRA_PAIRING_PAYLOAD).orEmpty()
                    if (payload.isNotBlank()) showPhonePairingQr(payload)
                    else statusView.text = "服务器没有返回绑定二维码，请检查连接"
                }
                XjcamRecorderService.ACTION_STATUS -> {
                    val message = intent.getStringExtra(XjcamRecorderService.EXTRA_STATUS) ?: "运行中"
                    statusView.text = message
                    if (recordingActive && (
                        message.startsWith("启动视频管线失败") ||
                        message.startsWith("硬件编码器初始化失败") ||
                        message.startsWith("创建录像失败")
                    )) {
                        recordingActive = false
                        recordToggleButton.text = "开始录像"
                        if (previewEnabled && !remoteActive) {
                            mainHandler.postDelayed({ startSharedPreviewIfReady() }, CAMERA_REOPEN_DELAY_MS)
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
        recordToggleButton = railButton("开始录像") { toggleRecording() }
        railContent.addView(recordToggleButton)
        railContent.addView(railButton("设置") {
            startActivity(Intent(this, SettingsActivity::class.java))
        })
        railContent.addView(railButton("显示手机绑定二维码") { requestPhonePairingQr() })

        railContent.addView(label("设备 ID"))
        val connectionPrefs = getSharedPreferences("xjcam_connection", MODE_PRIVATE)
        deviceIdInput = field("xingjian7-001").apply {
            setText(connectionPrefs.getString("device_id", "xingjian7-001"))
        }
        railContent.addView(deviceIdInput)
        railContent.addView(label("自建 WebSocket 地址"))
        wsUrlInput = field("wss://193.112.171.83/ws").apply {
            setText(connectionPrefs.getString("ws_url", "wss://193.112.171.83/ws"))
        }
        railContent.addView(wsUrlInput)
        railContent.addView(label("车机设备 Token（首次配置）"))
        tokenInput = field("粘贴服务器设备 Token").apply {
            setText(connectionPrefs.getString("device_token", ""))
        }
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

    /** Direction labels correspond to the four independently cropped views. */
    private fun addDirectionLabels() {
        previewContainer.post {
            val halfWidth = previewContainer.width / 2
            val halfHeight = previewContainer.height / 2
            if (halfWidth <= 0 || halfHeight <= 0) return@post
            addDirectionLabel("左", dp(12), dp(12))
            addDirectionLabel("右", halfWidth + dp(12), dp(12))
            addDirectionLabel("前", dp(12), halfHeight + dp(12))
            addDirectionLabel("后", halfWidth + dp(12), halfHeight + dp(12))
        }
    }

    private fun addDirectionLabel(text: String, left: Int, top: Int) {
        val label = TextView(this).apply {
            this.text = text
            textSize = 17f
            gravity = android.view.Gravity.CENTER
            setTextColor(android.graphics.Color.WHITE)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(0xB8000000.toInt())
                cornerRadius = dp(7).toFloat()
                setStroke(dp(1), 0x66FFFFFF)
            }
            elevation = dp(4).toFloat()
        }
        previewContainer.addView(label, FrameLayout.LayoutParams(dp(42), dp(34)).apply {
            leftMargin = left
            topMargin = top
        })
    }

    private fun requestPhonePairingQr() {
        val binder = recorderBinder
        if (!serviceBound || binder == null) {
            statusView.text = "请先完成摄像头扫描，并等待车机显示设备已上线"
            return
        }
        binder.requestPairingQr()
        statusView.text = "正在生成手机绑定二维码…"
    }

    private fun showPhonePairingQr(payload: String) {
        try {
            val hints = mapOf(
                EncodeHintType.MARGIN to 1,
                EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M
            )
            val matrix = MultiFormatWriter().encode(payload, BarcodeFormat.QR_CODE, 640, 640, hints)
            val width = matrix.width
            val height = matrix.height
            val pixels = IntArray(width * height) { index ->
                if (matrix[index % width, index / width]) android.graphics.Color.BLACK
                else android.graphics.Color.WHITE
            }
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            bitmap.setPixels(pixels, 0, width, 0, 0, width, height)

            val content = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(18), dp(12), dp(18), dp(8))
                addView(TextView(this@MainActivity).apply {
                    text = "使用手机 XJCam 扫描此二维码即可绑定。二维码 3 分钟有效，只能使用一次。"
                    textSize = 14f
                    setTextColor(android.graphics.Color.DKGRAY)
                })
                addView(ImageView(this@MainActivity).apply {
                    setImageBitmap(bitmap)
                    adjustViewBounds = true
                    scaleType = ImageView.ScaleType.FIT_CENTER
                }, LinearLayout.LayoutParams(dp(280), dp(280)).apply {
                    gravity = android.view.Gravity.CENTER
                    topMargin = dp(8)
                })
            }
            AlertDialog.Builder(this)
                .setTitle("手机扫码绑定")
                .setView(content)
                .setPositiveButton("关闭", null)
                .show()
            statusView.text = "绑定二维码已生成，请使用手机 XJCam 扫码"
        } catch (error: Exception) {
            statusView.text = "生成绑定二维码失败：${error.message}"
        }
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
                    statusView.text = "已发现 Camera ID 1，正在准备共享视频管线"
                    ensureControlService()
                    ensurePreviewSurface()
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

    /** Create a display Surface only; the Service's shared VideoSource owns Camera2 and OpenGL. */
    private fun ensurePreviewSurface() {
        if (!previewEnabled || recordingActive || remoteActive || !cameraId1Available) return
        val existing = previewSurfaceView
        if (existing != null) {
            startSharedPreviewIfReady()
            return
        }
        previewContainer.removeAllViews()
        statusView.text = "正在创建录像合成预览窗口…"
        val view = SurfaceView(this)
        previewSurfaceView = view
        view.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                previewSurface = holder.surface
                view.post {
                    previewSurfaceWidth = view.width.coerceAtLeast(1)
                    previewSurfaceHeight = view.height.coerceAtLeast(1)
                    startSharedPreviewIfReady()
                }
            }

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                previewSurface = holder.surface
                previewSurfaceWidth = width.coerceAtLeast(1)
                previewSurfaceHeight = height.coerceAtLeast(1)
                recorderBinder?.stopPreview()
                startSharedPreviewIfReady()
            }

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                stopSharedPreview()
                previewSurface = null
                previewSurfaceWidth = 0
                previewSurfaceHeight = 0
            }
        })
        previewContainer.addView(view, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
        ))
        addDirectionLabels()
        previewToggleButton.text = "停止预览"
    }

    /** Start RootEncoder's preview target. It uses the exact same CameraStripVideoSource
     * and GL compositor that startRecord()/startStream() use. */
    private fun startSharedPreviewIfReady() {
        if (!activityResumed || !previewEnabled || recordingActive || remoteActive) return
        val surface = previewSurface ?: return
        if (!surface.isValid || previewSurfaceWidth <= 0 || previewSurfaceHeight <= 0) return
        val binder = recorderBinder ?: return
        runCatching {
            binder.startPreview(surface, previewSurfaceWidth, previewSurfaceHeight)
            statusView.text = "实时预览已接入录像合成管线"
        }.onFailure {
            statusView.text = "启动共享预览失败：${it.javaClass.simpleName}: ${it.message}"
        }
    }

    private fun stopSharedPreview() {
        runCatching { recorderBinder?.stopPreview() }
    }

    private fun togglePreview() {
        if (recordingActive || remoteActive) {
            statusView.text = "录像或远程查看使用摄像头期间不能切换预览"
            return
        }
        if (previewEnabled) {
            previewEnabled = false
            stopSharedPreview()
            previewToggleButton.text = "开始预览"
            statusView.text = "预览已停止"
        } else {
            previewEnabled = true
            previewToggleButton.text = "停止预览"
            ensurePreviewSurface()
            startSharedPreviewIfReady()
        }
    }

    private fun toggleRecording() {
        if (recordingActive) stopRecording() else startRecorder()
    }

    private fun serviceIntent(action: String): Intent {
        val deviceId = deviceIdInput.text.toString().trim()
        val wsUrl = wsUrlInput.text.toString().trim()
        val token = tokenInput.text.toString()
        getSharedPreferences("xjcam_connection", MODE_PRIVATE).edit()
            .putString("device_id", deviceId)
            .putString("ws_url", wsUrl)
            .putString("device_token", token)
            .apply()
        return Intent(this, XjcamRecorderService::class.java).apply {
            this.action = action
            putExtra(XjcamRecorderService.EXTRA_CAMERA_IDS, "1")
            putExtra(XjcamRecorderService.EXTRA_DEVICE_ID, deviceId)
            putExtra(XjcamRecorderService.EXTRA_WS_URL, wsUrl)
            putExtra(XjcamRecorderService.EXTRA_DEVICE_TOKEN, token)
        }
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
        // Keep RootEncoder's preview attached. startRecord() adds the encoder output
        // to the already-running GL pipeline, so the display and MP4 receive the same frames.
        recordingActive = true
        statusView.text = "正在保持实时预览并启动录像…"
        val intent = serviceIntent(XjcamRecorderService.ACTION_START)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(intent) else startService(intent)
        bindRecorderService()
        statusView.text = "正在启动四画面合成录像（实时预览保持开启）"
    }

    private fun stopRecording() {
        if (!recordingActive) {
            statusView.text = "当前没有本地录像"
            return
        }
        recorderBinder?.stopRecording()
            ?: run {
                startService(Intent(this, XjcamRecorderService::class.java).setAction(XjcamRecorderService.ACTION_STOP))
            }
        statusView.text = "正在停止录像并恢复共享预览…"
        mainHandler.postDelayed({
            recordingActive = false
            if (previewEnabled && !remoteActive) startSharedPreviewIfReady()
        }, CAMERA_REOPEN_DELAY_MS)
    }

    private fun registerServiceReceiver() {
        val filter = IntentFilter().apply {
            addAction(XjcamRecorderService.ACTION_STATUS)
            addAction(XjcamRecorderService.ACTION_RECORDING_STATE)
            addAction(XjcamRecorderService.ACTION_CAMERA_TAKEOVER)
            addAction(XjcamRecorderService.ACTION_CAMERA_RELEASE)
            addAction(XjcamRecorderService.ACTION_PAIRING_QR)
        }
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(serviceReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        else {
            @Suppress("DEPRECATION")
            registerReceiver(serviceReceiver, filter)
        }
    }

    override fun onPause() {
        activityResumed = false
        stopSharedPreview()
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        activityResumed = true
        if (previewEnabled && !recordingActive && !remoteActive && cameraId1Available) {
            ensurePreviewSurface()
            startSharedPreviewIfReady()
        }
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        stopSharedPreview()
        previewSurfaceView?.holder?.removeCallback(previewHolderCallbackNoop)
        previewSurfaceView = null
        previewSurface = null
        runCatching { if (serviceBound) unbindService(serviceConnection) }
        runCatching { unregisterReceiver(serviceReceiver) }
        super.onDestroy()
    }

    private val previewHolderCallbackNoop = object : SurfaceHolder.Callback {
        override fun surfaceCreated(holder: SurfaceHolder) = Unit
        override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit
        override fun surfaceDestroyed(holder: SurfaceHolder) = Unit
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

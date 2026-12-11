package com.xjcam.car

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.view.Surface
import android.view.TextureView
import android.widget.FrameLayout
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONObject

/**
 * Car-side diagnostic UI. Camera IDs can be previewed one at a time so the
 * actual camera output can be identified before attempting multi-camera work.
 */
class MainActivity : Activity() {

    private lateinit var statusView: TextView
    private lateinit var reportView: TextView
    private lateinit var cameraIdsInput: EditText
    private lateinit var deviceIdInput: EditText
    private lateinit var wsUrlInput: EditText
    private lateinit var tokenInput: EditText
    private var previewView: TextureView? = null
    private lateinit var previewContainer: FrameLayout
    private lateinit var previewButtons: LinearLayout
    private var lastReport: JSONObject? = null

    private var pendingPreviewCameraId: String? = null
    private var activePreviewCameraId: String? = null
    private var previewCamera: CameraDevice? = null
    private var previewSession: CameraCaptureSession? = null
    private var previewSurface: Surface? = null
    private var previewBufferWidth = 0
    private var previewBufferHeight = 0
    private val mainHandler by lazy { Handler(mainLooper) }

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
        root.addView(statusView)

        root.addView(TextView(this).apply {
            text = "单路摄像头预览（一次只打开一个 ID）"
            textSize = 16f
            setPadding(0, 8, 0, 6)
        })
        // Keep the startup screen lightweight. TextureView is created only
        // after the user explicitly chooses a camera preview button.
        previewContainer = FrameLayout(this).apply {
            setBackgroundColor(android.graphics.Color.BLACK)
            addView(TextView(this@MainActivity).apply {
                text = "预览区域（选择下方摄像头按钮后显示）"
                setTextColor(android.graphics.Color.WHITE)
                textSize = 13f
                gravity = android.view.Gravity.CENTER
            }, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            ))
        }
        root.addView(
            previewContainer,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(210))
        )

        previewButtons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        root.addView(previewButtons)
        root.addView(Button(this).apply {
            text = "停止单路预览"
            setOnClickListener { stopPreview() }
        })

        cameraIdsInput = field("四路合成视频源 Camera ID（已确认：1）").apply { setText("1") }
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

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun field(hintText: String) = EditText(this).apply {
        hint = hintText
        setSingleLine(true)
        textSize = 14f
    }

    private fun renderPreviewButtons(report: JSONObject) {
        previewButtons.removeAllViews()
        val cameras = report.optJSONArray("cameras") ?: return
        for (index in 0 until cameras.length()) {
            val cameraId = cameras.optJSONObject(index)?.optString("cameraId") ?: continue
            previewButtons.addView(Button(this).apply {
                text = "预览 ID " + cameraId
                setOnClickListener { openPreview(cameraId) }
            })
        }
    }

    private fun openPreview(cameraId: String) {
        ensurePreviewView()
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            pendingPreviewCameraId = cameraId
            requestPermissions(arrayOf(Manifest.permission.CAMERA), REQUEST_CAMERA)
            return
        }
        stopPreview(updateStatus = false)
        pendingPreviewCameraId = cameraId
        statusView.text = "正在打开 Camera ID " + cameraId + " …"
        if (previewView?.isAvailable == true) openPreviewCamera(cameraId)
    }

    private fun ensurePreviewView() {
        if (previewView != null) return
        val view = TextureView(this).apply {
            surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
                    pendingPreviewCameraId?.let { openPreviewCamera(it) }
                }

                override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
                    updatePreviewTransform()
                }

                override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                    stopPreview()
                    return true
                }

                override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
            }
        }
        previewView = view
        previewContainer.removeAllViews()
        previewContainer.addView(view, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        ))
    }

    @SuppressLint("MissingPermission")
    private fun openPreviewCamera(cameraId: String) {
        val preview = previewView ?: return
        if (pendingPreviewCameraId != cameraId || !preview.isAvailable) return
        val manager = getSystemService(Context.CAMERA_SERVICE) as CameraManager
        try {
            manager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    if (pendingPreviewCameraId != cameraId || isFinishing) {
                        camera.close()
                        return
                    }
                    previewCamera = camera
                    try {
                        val chars = manager.getCameraCharacteristics(cameraId)
                        val sizes = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                            ?.getOutputSizes(SurfaceTexture::class.java)
                            .orEmpty()
                        val size = sizes.maxByOrNull { it.width.toLong() * it.height }
                            ?: throw IllegalStateException("没有可用的 SurfaceTexture 输出尺寸")
                        val texture = preview.surfaceTexture
                            ?: throw IllegalStateException("预览 SurfaceTexture 不可用")
                        texture.setDefaultBufferSize(size.width, size.height)
                        previewBufferWidth = size.width
                        previewBufferHeight = size.height
                        updatePreviewTransform()
                        val surface = Surface(texture)
                        previewSurface = surface
                        val request = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
                        request.addTarget(surface)
                        request.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                        val fpsRanges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
                        fpsRanges?.firstOrNull { it.lower == 15 && it.upper == 15 }?.let {
                            request.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it)
                        }
                        camera.createCaptureSession(listOf(surface), object : CameraCaptureSession.StateCallback() {
                            override fun onConfigured(session: CameraCaptureSession) {
                                if (pendingPreviewCameraId != cameraId || previewCamera !== camera) {
                                    session.close()
                                    return
                                }
                                previewSession = session
                                try {
                                    session.setRepeatingRequest(request.build(), null, mainHandler)
                                    activePreviewCameraId = cameraId
                                    statusView.text = "正在预览 Camera ID " + cameraId +
                                        "（输出 " + size.width + "×" + size.height + "）"
                                } catch (e: Exception) {
                                    statusView.text = "Camera ID " + cameraId + " 启动预览失败：" + e.message
                                }
                            }

                            override fun onConfigureFailed(session: CameraCaptureSession) {
                                session.close()
                                statusView.text = "Camera ID " + cameraId + " 预览会话配置失败"
                            }
                        }, mainHandler)
                    } catch (e: Exception) {
                        camera.close()
                        if (previewCamera === camera) previewCamera = null
                        statusView.text = "Camera ID " + cameraId + " 创建预览失败：" + e.message
                    }
                }

                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    if (previewCamera === camera) previewCamera = null
                    activePreviewCameraId = null
                    statusView.text = "Camera ID " + cameraId + " 已断开"
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    if (previewCamera === camera) previewCamera = null
                    activePreviewCameraId = null
                    statusView.text = "Camera ID " + cameraId + " 打开失败，错误码 " + error
                }
            }, mainHandler)
        } catch (e: Exception) {
            statusView.text = "无法打开 Camera ID " + cameraId + "：" + e.message
        }
    }

    private fun updatePreviewTransform() {
        val preview = previewView ?: return
        if (preview.width == 0 || preview.height == 0) return
        if (previewBufferWidth <= 0 || previewBufferHeight <= 0) return
        val source = RectF(0f, 0f, previewBufferWidth.toFloat(), previewBufferHeight.toFloat())
        val destination = RectF(0f, 0f, preview.width.toFloat(), preview.height.toFloat())
        val matrix = Matrix()
        matrix.setRectToRect(source, destination, Matrix.ScaleToFit.CENTER)
        preview.setTransform(matrix)
    }

    private fun stopPreview(updateStatus: Boolean = true) {
        pendingPreviewCameraId = null
        activePreviewCameraId = null
        runCatching { previewSession?.stopRepeating() }
        runCatching { previewSession?.abortCaptures() }
        runCatching { previewSession?.close() }
        previewSession = null
        runCatching { previewCamera?.close() }
        previewCamera = null
        runCatching { previewSurface?.release() }
        previewSurface = null
        if (updateStatus && ::statusView.isInitialized) statusView.text = "单路预览已停止"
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
                if (cameraIdsInput.text.isNullOrBlank()) {
                    val available = (0 until ids.length()).map { ids.getJSONObject(it).getString("cameraId") }
                    cameraIdsInput.setText(if ("1" in available) "1" else available.firstOrNull().orEmpty())
                }
                reportView.text = report.toString(2)
                renderPreviewButtons(report)
                statusView.text = "系统向此 App 暴露 " + report.optInt("cameraCount") +
                    " 个 Camera2 ID；可逐个预览确认实际画面"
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
        val ids = cameraIdsInput.text.toString().split(",").map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (ids.size != 1) {
            statusView.text = "请输入一个可用的合成视频源 Camera ID；当前车机已确认使用 ID 1"
            return
        }
        stopPreview(updateStatus = false)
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
        stopPreview(updateStatus = false)
        runCatching { unregisterReceiver(statusReceiver) }
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_CAMERA && grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            scanCameras()
            pendingPreviewCameraId?.let { openPreviewCamera(it) }
        } else if (requestCode == REQUEST_CAMERA) {
            pendingPreviewCameraId = null
            statusView.text = "未授予摄像头权限，无法访问车机摄像头"
        }
    }

    companion object { private const val REQUEST_CAMERA = 1001 }
}
package com.xjcam.phone

import android.app.Activity
import android.content.pm.ActivityInfo
import android.content.Intent
import android.graphics.Matrix
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.exoplayer.ExoPlayer
import com.google.zxing.integration.android.IntentIntegrator
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.min

/** Phone-side QR pairing, remote live view and four-tile viewer. */
class MainActivity : Activity() {
    private val httpClient = OkHttpClient.Builder()
        .pingInterval(25, TimeUnit.SECONDS)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()
    private val preferences by lazy { getSharedPreferences(PREFS_NAME, MODE_PRIVATE) }
    private val handler = Handler(Looper.getMainLooper())
    private var socket: WebSocket? = null
    private val players = mutableListOf<ExoPlayer>()
    private lateinit var videoView: TextureView
    private lateinit var videoSpinner: ProgressBar
    private lateinit var videoArea: FrameLayout
    private lateinit var fullScreenButton: Button
    private lateinit var fullScreenExitButton: Button
    private var isFullScreen = false
    private var previousOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
    private var videoWidth = 0
    private var videoHeight = 0
    private var zoom = 1f
    private var panX = 0f
    private var panY = 0f
    private lateinit var status: TextView
    private lateinit var boundDevice: TextView
    private lateinit var timeView: TextView
    private lateinit var videoGrid: ViewGroup
    private lateinit var bottomBar: LinearLayout
    private lateinit var watchButton: Button
    private lateinit var playButton: Button
    private var currentHlsUrl: String? = null
    private var currentDeviceId = ""
    private var currentServerUrl = ""
    private var pendingPairingCode: String? = null
    private var serverAuthenticated = false
    private var playbackPaused = false
    private var userStopped = false
    private val clock = object : Runnable {
        override fun run() {
            if (::timeView.isInitialized) {
                timeView.text = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date())
                handler.postDelayed(this, 1000)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
        restoreExistingBinding()
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(8), dp(10), dp(8))
            setBackgroundColor(0xff101418.toInt())
        }
        status = TextView(this).apply {
            text = "请扫描车机屏幕上的绑定二维码"
            textSize = 13f
            setTextColor(0xffd8e0e8.toInt())
            setPadding(dp(3), dp(3), dp(3), dp(5))
        }
        boundDevice = TextView(this).apply {
            text = "尚未绑定车机"
            textSize = 12f
            setTextColor(0xff9eabb8.toInt())
            setPadding(dp(3), 0, dp(3), dp(7))
        }
        videoArea = FrameLayout(this).apply {
            setBackgroundColor(0xff050709.toInt())
        }
        videoGrid = FrameLayout(this)
        videoArea.addView(videoGrid, FrameLayout.LayoutParams(-1, -1))
        videoView = TextureView(this).apply {
            isClickable = false
            isFocusable = false
        }
        videoGrid.addView(videoView, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
        videoSpinner = ProgressBar(this).apply {
            isIndeterminate = true
            visibility = View.GONE
        }
        videoArea.addView(videoSpinner, FrameLayout.LayoutParams(dp(48), dp(48), Gravity.CENTER))
        fullScreenExitButton = makeButton("退出全屏") { leaveFullScreen() }.apply { visibility = View.GONE }
        // Keep the exit control at the bottom-right; the clock remains top-right.
        videoArea.addView(fullScreenExitButton, FrameLayout.LayoutParams(
            -2, dp(46), Gravity.BOTTOM or Gravity.END
        ).apply { setMargins(0, 0, dp(16), dp(16)) })
        installZoom()
        timeView = TextView(this).apply {
            textSize = 12f
            setTextColor(0xffffffff.toInt())
            setBackgroundColor(0x99000000.toInt())
            setPadding(dp(8), dp(5), dp(8), dp(5))
            elevation = dp(8).toFloat()
        }
        videoArea.addView(timeView, FrameLayout.LayoutParams(
            -2, -2, Gravity.TOP or Gravity.END
        ).apply { setMargins(0, dp(7), dp(7), 0) })
        root.addView(status)
        root.addView(boundDevice)
        root.addView(videoArea, LinearLayout.LayoutParams(-1, dp(220)))

        bottomBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(8), 0, 0)
        }
        val primary = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        watchButton = makeButton("查看") { requestWatch() }
        playButton = makeButton("暂停") { togglePlayback() }
        val stop = makeButton("停止") {
            send(JSONObject().put("type", "watch_stop"))
            stopPlayback()
            status.text = "正在结束远程查看…"
        }
        primary.addView(watchButton, weightedButton())
        primary.addView(playButton, weightedButton())
        primary.addView(stop, weightedButton())
        val secondary = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        secondary.addView(makeButton("扫码绑定") { startQrScan() }, weightedButton())
        secondary.addView(makeButton("全屏") { toggleFullScreen() }.also { fullScreenButton = it }, weightedButton())
        secondary.addView(makeButton("解除绑定") { clearBinding() }, weightedButton())
        bottomBar.addView(primary)
        bottomBar.addView(secondary)
        root.addView(bottomBar)
        setContentView(root)
        handler.post(clock)
    }

    /** Keep the source aspect ratio; never stretch or crop the live picture. */
    private fun fitVideoLayout(width: Int, height: Int) {
        if (width <= 0 || height <= 0 || !::videoGrid.isInitialized) return
        videoWidth = width
        videoHeight = height
        videoGrid.post {
            val availableW = videoGrid.width
            val availableH = videoGrid.height
            if (availableW <= 0 || availableH <= 0) return@post
            val ratio = width.toFloat() / height.toFloat()
            val containerRatio = availableW.toFloat() / availableH.toFloat()
            // Normal preview: fit the complete image. Fullscreen: fill the screen
            // and crop only the excess edges, like a video player in immersive mode.
            val fillScreen = isFullScreen
            val targetW: Int
            val targetH: Int
            if (fillScreen) {
                if (ratio >= containerRatio) {
                    targetH = availableH
                    targetW = (targetH * ratio).toInt()
                } else {
                    targetW = availableW
                    targetH = (targetW / ratio).toInt()
                }
            } else {
                if (ratio >= containerRatio) {
                    targetW = availableW
                    targetH = (targetW / ratio).toInt()
                } else {
                    targetH = availableH
                    targetW = (targetH * ratio).toInt()
                }
            }
            val lp = FrameLayout.LayoutParams(targetW, targetH, Gravity.CENTER)
            videoView.layoutParams = lp
            applyZoomTransform()
        }
    }

    private fun installZoom() {
        var lastX = 0f
        var lastY = 0f
        var dragging = false
        val detector = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                zoom = (zoom * detector.scaleFactor).coerceIn(1f, 5f)
                if (zoom == 1f) { panX = 0f; panY = 0f }
                applyZoomTransform()
                return true
            }
        })
        videoView.setOnTouchListener { _, event ->
            detector.onTouchEvent(event)
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    lastX = event.x
                    lastY = event.y
                    dragging = true
                }
                MotionEvent.ACTION_MOVE -> if (dragging && !detector.isInProgress && zoom > 1f) {
                    panX += event.x - lastX
                    panY += event.y - lastY
                    applyZoomTransform()
                    lastX = event.x
                    lastY = event.y
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> dragging = false
            }
            true
        }
    }

    private fun applyZoomTransform() {
        if (!::videoView.isInitialized) return
        videoView.post {
            val w = videoView.width.toFloat()
            val h = videoView.height.toFloat()
            if (w <= 0f || h <= 0f) return@post
            val matrix = Matrix()
            matrix.setScale(zoom, zoom, w / 2f, h / 2f)
            matrix.postTranslate(panX, panY)
            videoView.setTransform(matrix)
        }
    }

    private fun toggleFullScreen() {
        if (!isFullScreen) {
            previousOrientation = requestedOrientation
            isFullScreen = true
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            window.decorView.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_FULLSCREEN or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
            )
            fullScreenButton.text = "退出全屏"
            status.visibility = View.GONE
            boundDevice.visibility = View.GONE
            bottomBar.visibility = View.GONE
            videoArea.layoutParams = LinearLayout.LayoutParams(-1, 0, 1f)
            fullScreenExitButton.visibility = View.VISIBLE
            videoArea.requestLayout()
            videoGrid.post {
                if (videoWidth > 0 && videoHeight > 0) fitVideoLayout(videoWidth, videoHeight)
            }
        } else {
            leaveFullScreen()
        }
    }

    private fun leaveFullScreen() {
        if (!isFullScreen) return
        isFullScreen = false
        requestedOrientation = previousOrientation
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_VISIBLE
        if (::fullScreenButton.isInitialized) fullScreenButton.text = "全屏"
        if (::status.isInitialized) status.visibility = View.VISIBLE
        if (::boundDevice.isInitialized) boundDevice.visibility = View.VISIBLE
        if (::bottomBar.isInitialized) bottomBar.visibility = View.VISIBLE
        if (::videoArea.isInitialized) {
            videoArea.layoutParams = LinearLayout.LayoutParams(-1, dp(220))
            videoArea.requestLayout()
            videoGrid.post {
                if (videoWidth > 0 && videoHeight > 0) fitVideoLayout(videoWidth, videoHeight)
            }
        }
        if (::fullScreenExitButton.isInitialized) fullScreenExitButton.visibility = View.GONE
    }

    override fun onBackPressed() {
        if (isFullScreen) {
            leaveFullScreen()
        } else {
            super.onBackPressed()
        }
    }

    private fun makeButton(label: String, action: () -> Unit) = Button(this).apply {
        text = label
        textSize = 13f
        isAllCaps = false
        setOnClickListener { action() }
    }
    private fun weightedButton() = LinearLayout.LayoutParams(0, dp(46), 1f).apply {
        setMargins(dp(3), dp(2), dp(3), dp(2))
    }
    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    private fun startQrScan() {
        IntentIntegrator(this).setDesiredBarcodeFormats(IntentIntegrator.QR_CODE)
            .setPrompt("扫描车机 XJCam 屏幕上的绑定二维码")
            .setBeepEnabled(false).setOrientationLocked(false).initiateScan()
    }

    @Deprecated("ZXing embedded scanner returns results through onActivityResult")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        val result = IntentIntegrator.parseActivityResult(requestCode, resultCode, data)
        if (result != null) {
            val scanned = result.contents
            if (scanned.isNullOrBlank()) status.text = "已取消扫码" else acceptPairingQr(scanned)
            return
        }
        super.onActivityResult(requestCode, resultCode, data)
    }

    private fun acceptPairingQr(raw: String) {
        try {
            val qr = JSONObject(raw)
            if (qr.optString("app") != "xjcam" || qr.optInt("version") != 1) {
                status.text = "这不是有效的 XJCam 绑定二维码"; return
            }
            val url = qr.optString("wsUrl")
            val deviceId = qr.optString("deviceId")
            val code = qr.optString("pairingCode")
            if (!url.startsWith("wss://") || deviceId.isBlank() || code.isBlank()) {
                status.text = "二维码内容不完整，请在车机重新生成"; return
            }
            if (qr.optLong("expiresAt", 0L) <= System.currentTimeMillis()) {
                status.text = "二维码已过期，请在车机重新生成"; return
            }
            currentDeviceId = deviceId; currentServerUrl = url; pendingPairingCode = code
            boundDevice.text = "正在绑定：$deviceId"
            connectServer(url, deviceId, code, null, true)
        } catch (error: Exception) {
            status.text = "无法识别绑定二维码：${error.message}"
        }
    }

    private fun restoreExistingBinding() {
        val url = preferences.getString(KEY_SERVER_URL, "").orEmpty()
        val deviceId = preferences.getString(KEY_DEVICE_ID, "").orEmpty()
        val token = preferences.getString(KEY_PHONE_TOKEN, "").orEmpty()
        if (url.isNotBlank() && deviceId.isNotBlank() && token.isNotBlank()) {
            currentDeviceId = deviceId; currentServerUrl = url
            boundDevice.text = "已绑定车机：$deviceId"
            connectServer(url, deviceId, null, token, false)
        }
    }

    private fun connectServer(url: String, deviceId: String, pairingCode: String?, phoneToken: String?, autoWatch: Boolean) {
        socket?.close(1000, "reconnect"); socket = null; serverAuthenticated = false
        val request = runCatching { Request.Builder().url(url).build() }.getOrElse {
            status.text = "服务器地址无效：${it.message}"; return
        }
        status.text = "正在连接服务器…"
        socket = httpClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val hello = JSONObject().put("type", "hello").put("role", "phone")
                if (!phoneToken.isNullOrBlank()) hello.put("token", phoneToken)
                else if (!pairingCode.isNullOrBlank()) hello.put("pairingCode", pairingCode)
                else { runOnUiThread { status.text = "没有有效绑定凭据，请重新扫码" }; webSocket.close(1008, "missing_pairing_credential"); return }
                webSocket.send(hello.toString())
                runOnUiThread { status.text = "已连接服务器，正在验证绑定…" }
            }
            override fun onMessage(webSocket: WebSocket, text: String) {
                val message = runCatching { JSONObject(text) }.getOrNull() ?: return
                when (message.optString("type")) {
                    "welcome" -> {
                        serverAuthenticated = true
                        val issuedToken = message.optString("phoneToken")
                        if (issuedToken.isNotBlank()) {
                            preferences.edit().putString(KEY_SERVER_URL, url)
                                .putString(KEY_DEVICE_ID, message.optString("deviceId", deviceId))
                                .putString(KEY_PHONE_TOKEN, issuedToken).apply()
                            pendingPairingCode = null
                        }
                        runOnUiThread {
                            boundDevice.text = "已绑定车机：${message.optString("deviceId", deviceId)}"
                            status.text = "绑定成功，手机已连接"
                        }
                        if (autoWatch) {
                            webSocket.send(JSONObject().put("type", "watch_start").put("deviceId", deviceId).toString())
                            runOnUiThread { status.text = "绑定成功，正在请求车机视频…" }
                        }
                    }
                    "watch_pending" -> runOnUiThread { status.text = "等待车机视频推流…" }
                    "watch_ready" -> {
                        val hls = message.optString("hlsUrl")
                        if (hls.startsWith("https://")) {
                            currentHlsUrl = hls
                            runOnUiThread { playUrl(hls) }
                        } else runOnUiThread { status.text = "服务器没有返回有效的 HTTPS 视频地址" }
                    }
                    "watch_error" -> runOnUiThread {
                        status.text = when (message.optString("code")) {
                            "device_busy" -> "车机正在被另一部手机远程查看，请稍后再试"
                            "device_offline" -> "车机当前不在线，请确认车机已启动 XJCam"
                            else -> "远程查看失败：" + message.optString("code")
                        }
                    }
                    "watch_stopped" -> runOnUiThread { stopPlayback(); status.text = "远程查看已停止" }
                    "error" -> runOnUiThread {
                        status.text = if (message.optString("code") == "pairing_code_invalid_or_expired")
                            "二维码已过期或达到绑定次数上限，请在车机重新生成"
                        else "服务器错误：${message.optString("code")}"
                    }
                }
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                serverAuthenticated = false
                runOnUiThread { status.text = "连接服务器失败：${t.message}" }
                if (socket === webSocket) socket = null
            }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                serverAuthenticated = false
                runOnUiThread { status.text = "服务器连接已关闭：$reason" }
                if (socket === webSocket) socket = null
            }
        })
    }

    private fun requestWatch() {
        if (currentDeviceId.isBlank()) {
            val u = preferences.getString(KEY_SERVER_URL, "").orEmpty()
            val d = preferences.getString(KEY_DEVICE_ID, "").orEmpty()
            val t = preferences.getString(KEY_PHONE_TOKEN, "").orEmpty()
            if (u.isBlank() || d.isBlank() || t.isBlank()) { status.text = "尚未绑定车机，请先扫码绑定一次"; return }
            currentServerUrl = u; currentDeviceId = d
        }
        if (socket == null || !serverAuthenticated) {
            val u = preferences.getString(KEY_SERVER_URL, currentServerUrl).orEmpty()
            val t = preferences.getString(KEY_PHONE_TOKEN, "").orEmpty()
            if (u.isBlank() || t.isBlank()) { status.text = "绑定凭证不存在，请扫码绑定一次"; return }
            connectServer(u, currentDeviceId, null, t, true); return
        }
        send(JSONObject().put("type", "watch_start").put("deviceId", currentDeviceId))
        status.text = "已请求车机开始推流…"
    }

    private fun playUrl(url: String) {
        runCatching {
            userStopped = false
            playbackPaused = false
            players.forEach { player ->
                player.clearVideoTextureView(videoView)
                player.release()
            }
            players.clear()
            zoom = 1f; panX = 0f; panY = 0f
            val exo = ExoPlayer.Builder(this).build()
            players.add(exo)
            exo.setVideoTextureView(videoView)
            exo.addListener(object : Player.Listener {
                override fun onPlaybackStateChanged(state: Int) {
                    videoSpinner.visibility = if (state == Player.STATE_BUFFERING) View.VISIBLE else View.GONE
                    if (state == Player.STATE_READY) status.text = "远程视频已连接"
                    else if (state == Player.STATE_BUFFERING) status.text = "正在缓冲远程视频…"
                }
                override fun onPlayerError(error: PlaybackException) {
                    videoSpinner.visibility = View.GONE
                    status.text = "视频播放失败：${error.errorCodeName}"
                }
                override fun onVideoSizeChanged(videoSize: VideoSize) {
                    fitVideoLayout(videoSize.width, videoSize.height)
                }
            })
            exo.setMediaItem(MediaItem.fromUri(url))
            exo.prepare()
            exo.playWhenReady = true
            watchButton.text = "重新查看"
            playButton.text = "暂停"
            status.text = "正在打开远程视频…"
        }.onFailure { status.text = "播放器启动失败：${it.message}" }
    }

    private fun togglePlayback() {
        if (players.isEmpty()) { requestWatch(); return }
        playbackPaused = !playbackPaused
        players.forEach { it.playWhenReady = !playbackPaused }
        playButton.text = if (playbackPaused) "播放" else "暂停"
        status.text = if (playbackPaused) "视频已暂停" else "正在恢复视频…"
        if (!playbackPaused && players.firstOrNull()?.playbackState == Player.STATE_BUFFERING) {
            videoSpinner.visibility = View.VISIBLE
        }
    }

    private fun stopPlayback() {
        userStopped = true
        players.forEach { player ->
            player.stop()
            player.clearVideoTextureView(videoView)
            player.release()
        }
        players.clear()
        if (::videoSpinner.isInitialized) videoSpinner.visibility = View.GONE
        currentHlsUrl = null
        playbackPaused = false
        playButton.text = "播放"
        status.text = "远程视频已停止"
    }

    private fun clearBinding() {
        socket?.send(JSONObject().put("type", "phone_unbind").toString())
        socket?.close(1000, "phone_unbound"); socket = null
        stopPlayback()
        preferences.edit().clear().apply()
        currentDeviceId = ""; currentServerUrl = ""; pendingPairingCode = null
        boundDevice.text = "尚未绑定车机"
        status.text = "手机绑定已解除，请重新扫码"
    }
    private fun send(message: JSONObject) { socket?.send(message.toString()) }

    override fun onStart() {
        super.onStart()
        currentHlsUrl?.let { url ->
            if (players.isEmpty()) playUrl(url) else if (!playbackPaused) players.forEach { it.playWhenReady = true }
        }
    }
    override fun onStop() {
        super.onStop()
        players.forEach { it.pause() }
    }
    override fun onDestroy() {
        handler.removeCallbacks(clock)
        leaveFullScreen()
        socket?.close(1000, "activity_destroyed"); socket = null
        players.forEach { player ->
            player.clearVideoTextureView(videoView)
            player.release()
        }
        players.clear()
        httpClient.dispatcher.executorService.shutdown()
        super.onDestroy()
    }
    companion object {
        private const val PREFS_NAME = "xjcam_phone_binding"
        private const val KEY_SERVER_URL = "server_url"
        private const val KEY_DEVICE_ID = "device_id"
        private const val KEY_PHONE_TOKEN = "phone_token"
    }
}

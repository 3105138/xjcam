package com.xjcam.phone

import android.app.Activity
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
    private val tileViews = mutableListOf<TextureView>()
    private val tileFrames = mutableListOf<FrameLayout>()
    private val tileSpinners = mutableListOf<ProgressBar>()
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
    private var selectedTile = -1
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
        val videoArea = FrameLayout(this).apply {
            setBackgroundColor(0xff050709.toInt())
        }
        videoGrid = FrameLayout(this)
        videoArea.addView(videoGrid, FrameLayout.LayoutParams(-1, -1))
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
        root.addView(videoArea, LinearLayout.LayoutParams(-1, 0, 1f))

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
        secondary.addView(makeButton("解除绑定") { clearBinding() }, weightedButton())
        secondary.addView(makeButton("退出单路") {
            selectedTile = -1
            updateTileLayout()
        }, weightedButton())
        bottomBar.addView(primary)
        bottomBar.addView(secondary)
        root.addView(bottomBar)
        setContentView(root)
        repeat(4) { index -> createTile(index) }
        updateTileLayout()
        handler.post(clock)
    }

    private fun createTile(index: Int) {
        val frame = FrameLayout(this).apply {
            setBackgroundColor(0xff080b0e.toInt())
            setOnClickListener {
                selectedTile = if (selectedTile == index) -1 else index
                updateTileLayout()
            }
        }
        val pv = TextureView(this).apply {
            isClickable = false
            isFocusable = false
        }
        val label = TextView(this).apply {
            text = listOf("左", "右", "前", "后")[index]
            textSize = 12f
            setTextColor(0xffffffff.toInt())
            setBackgroundColor(0xaa000000.toInt())
            setPadding(dp(7), dp(3), dp(7), dp(3))
            elevation = dp(5).toFloat()
        }
        val spinner = ProgressBar(this).apply {
            isIndeterminate = true
            visibility = View.GONE
        }
        frame.addView(pv, FrameLayout.LayoutParams(-1, -1))
        frame.addView(label, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START))
        frame.addView(spinner, FrameLayout.LayoutParams(dp(42), dp(42), Gravity.CENTER))
        videoGrid.addView(frame)
        tileFrames.add(frame)
        tileViews.add(pv)
        tileSpinners.add(spinner)
        installZoom(pv, index)
    }

    private fun installZoom(view: TextureView, index: Int) {
        var zoom = 1f
        var panX = 0f
        var panY = 0f
        var lastX = 0f
        var lastY = 0f
        var dragging = false
        val detector = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                zoom = (zoom * detector.scaleFactor).coerceIn(1f, 4f)
                applyTileTransform(index, zoom, panX, panY)
                return true
            }
        })
        view.setOnTouchListener { v, event ->
            detector.onTouchEvent(event)
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    lastX = event.x; lastY = event.y; dragging = true
                }
                MotionEvent.ACTION_MOVE -> if (dragging && !detector.isInProgress && zoom > 1f) {
                    panX += event.x - lastX
                    panY += event.y - lastY
                    applyTileTransform(index, zoom, panX, panY)
                    lastX = event.x; lastY = event.y
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> dragging = false
            }
            false
        }
    }

    private fun applyTileTransform(index: Int, zoom: Float, panX: Float, panY: Float) {
        val texture = tileViews.getOrNull(index) ?: return
        texture.post {
            val w = texture.width.toFloat()
            val h = texture.height.toFloat()
            if (w <= 0f || h <= 0f) return@post
            // Crop the corresponding quadrant from the car's composited 2x2 stream.
            val matrix = Matrix()
            matrix.setScale(2f * zoom, 2f * zoom)
            val col = index % 2
            val row = index / 2
            matrix.postTranslate(-col * w * zoom + panX, -row * h * zoom + panY)
            texture.setTransform(matrix)
        }
    }

    private fun updateTileLayout() {
        if (!::videoGrid.isInitialized) return
        val single = selectedTile >= 0
        for (i in 0..3) {
            val frame = tileFrames[i]
            frame.visibility = if (single && i != selectedTile) View.GONE else View.VISIBLE
            val lp = FrameLayout.LayoutParams(
                if (single) -1 else 0,
                if (single) -1 else 0
            )
            if (!single) {
                lp.width = videoGrid.width / 2
                lp.height = videoGrid.height / 2
                lp.leftMargin = (i % 2) * lp.width
                lp.topMargin = (i / 2) * lp.height
            }
            frame.layoutParams = lp
            frame.setOnClickListener {
                selectedTile = if (selectedTile == i) -1 else i
                updateTileLayout()
            }
            frame.findViewWithTag<View>("unused")
        }
        videoGrid.post {
            if (selectedTile < 0) {
                for (i in 0..3) {
                    val frame = tileFrames[i]
                    val lp = FrameLayout.LayoutParams(videoGrid.width / 2, videoGrid.height / 2)
                    lp.leftMargin = (i % 2) * lp.width
                    lp.topMargin = (i / 2) * lp.height
                    frame.layoutParams = lp
                }
            }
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
            players.forEachIndexed { index, player ->
                tileViews.getOrNull(index)?.let { player.clearVideoTextureView(it) }
                player.release()
            }
            players.clear()
            repeat(4) { index ->
                val exo = ExoPlayer.Builder(this).build()
                players.add(exo)
                exo.setVideoTextureView(tileViews[index])
                exo.addListener(object : Player.Listener {
                    override fun onPlaybackStateChanged(state: Int) {
                        tileSpinners[index].visibility = if (state == Player.STATE_BUFFERING) View.VISIBLE else View.GONE
                        if (index == 0) {
                            if (state == Player.STATE_READY) status.text = "远程视频已连接"
                            else if (state == Player.STATE_BUFFERING) status.text = "正在缓冲远程视频…"
                        }
                    }
                    override fun onPlayerError(error: PlaybackException) {
                        tileSpinners[index].visibility = View.GONE
                        if (index == 0) status.text = "视频播放失败：${error.errorCodeName}"
                    }
                    override fun onVideoSizeChanged(videoSize: VideoSize) {
                        applyTileTransform(index, 1f, 0f, 0f)
                    }
                })
                exo.setMediaItem(MediaItem.fromUri(url))
                exo.prepare()
                exo.playWhenReady = true
            }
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
        if (!playbackPaused) players.forEachIndexed { i, p ->
            if (p.playbackState == Player.STATE_BUFFERING) tileSpinners[i].visibility = View.VISIBLE
        }
    }

    private fun stopPlayback() {
        userStopped = true
        players.forEachIndexed { index, player ->
            player.stop()
            tileViews.getOrNull(index)?.let { player.clearVideoTextureView(it) }
            player.release()
        }
        players.clear()
        tileSpinners.forEach { it.visibility = View.GONE }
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
        socket?.close(1000, "activity_destroyed"); socket = null
        players.forEachIndexed { index, player ->
            tileViews.getOrNull(index)?.let { player.clearVideoTextureView(it) }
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

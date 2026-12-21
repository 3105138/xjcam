package com.xjcam.phone

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import com.google.zxing.integration.android.IntentIntegrator
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/** Phone-side QR pairing, WebSocket control client and HLS viewer. */
class MainActivity : Activity() {

    private val httpClient = OkHttpClient.Builder()
        .pingInterval(25, TimeUnit.SECONDS)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    private val preferences by lazy { getSharedPreferences(PREFS_NAME, MODE_PRIVATE) }
    private var socket: WebSocket? = null
    private var player: ExoPlayer? = null
    private lateinit var playerView: PlayerView
    private lateinit var status: TextView
    private lateinit var boundDevice: TextView
    private var currentHlsUrl: String? = null
    private var currentDeviceId: String = ""
    private var currentServerUrl: String = ""
    private var pendingPairingCode: String? = null
    private var serverAuthenticated = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
        restoreExistingBinding()
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(16, 16, 16, 16)
        }
        status = TextView(this).apply {
            text = "请扫描车机屏幕上的绑定二维码"
            textSize = 16f
            setPadding(0, 0, 0, 10)
        }
        boundDevice = TextView(this).apply {
            text = "尚未绑定车机"
            textSize = 14f
            setPadding(0, 0, 0, 12)
        }

        val scan = Button(this).apply {
            text = "扫码绑定车机"
            setOnClickListener { startQrScan() }
        }
        val watch = Button(this).apply {
            text = "远程查看"
            setOnClickListener { requestWatch() }
        }
        val stop = Button(this).apply {
            text = "停止远程查看"
            setOnClickListener {
                send(JSONObject().put("type", "watch_stop"))
                stopPlayback()
                status.text = "正在结束远程查看…"
            }
        }
        val unbind = Button(this).apply {
            text = "解除手机绑定"
            setOnClickListener { clearBinding() }
        }

        playerView = PlayerView(this).apply { useController = true }
        root.addView(status)
        root.addView(boundDevice)
        root.addView(scan)
        root.addView(watch)
        root.addView(stop)
        root.addView(unbind)
        root.addView(playerView, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
        ))
        setContentView(root)
    }

    private fun startQrScan() {
        IntentIntegrator(this)
            .setDesiredBarcodeFormats(IntentIntegrator.QR_CODE)
            .setPrompt("扫描车机 XJCam 屏幕上的绑定二维码")
            .setBeepEnabled(false)
            .setOrientationLocked(false)
            .initiateScan()
    }

    @Deprecated("ZXing embedded scanner returns results through onActivityResult")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        val result = IntentIntegrator.parseActivityResult(requestCode, resultCode, data)
        if (result != null) {
            val scanned = result.contents
            if (scanned.isNullOrBlank()) {
                status.text = "已取消扫码"
            } else {
                acceptPairingQr(scanned)
            }
            return
        }
        super.onActivityResult(requestCode, resultCode, data)
    }

    private fun acceptPairingQr(raw: String) {
        try {
            val qr = JSONObject(raw)
            if (qr.optString("app") != "xjcam" || qr.optInt("version") != 1) {
                status.text = "这不是有效的 XJCam 绑定二维码"
                return
            }
            val url = qr.optString("wsUrl")
            val deviceId = qr.optString("deviceId")
            val code = qr.optString("pairingCode")
            val expiresAt = qr.optLong("expiresAt", 0L)
            if (!url.startsWith("wss://") || deviceId.isBlank() || code.isBlank()) {
                status.text = "二维码内容不完整，请在车机重新生成"
                return
            }
            if (expiresAt <= System.currentTimeMillis()) {
                status.text = "二维码已过期，请在车机重新生成"
                return
            }
            currentDeviceId = deviceId
            currentServerUrl = url
            pendingPairingCode = code
            boundDevice.text = "正在绑定：$deviceId"
            connectServer(url, deviceId, pairingCode = code, phoneToken = null, autoWatch = true)
        } catch (error: Exception) {
            status.text = "无法识别绑定二维码：${error.message}"
        }
    }

    private fun restoreExistingBinding() {
        val url = preferences.getString(KEY_SERVER_URL, "").orEmpty()
        val deviceId = preferences.getString(KEY_DEVICE_ID, "").orEmpty()
        val token = preferences.getString(KEY_PHONE_TOKEN, "").orEmpty()
        if (url.isNotBlank() && deviceId.isNotBlank() && token.isNotBlank()) {
            currentDeviceId = deviceId
            currentServerUrl = url
            boundDevice.text = "已绑定车机：$deviceId"
            connectServer(url, deviceId, pairingCode = null, phoneToken = token, autoWatch = false)
        }
    }

    private fun connectServer(
        url: String,
        deviceId: String,
        pairingCode: String?,
        phoneToken: String?,
        autoWatch: Boolean
    ) {
        socket?.close(1000, "reconnect")
        socket = null
        serverAuthenticated = false
        val request = runCatching { Request.Builder().url(url).build() }.getOrElse {
            status.text = "服务器地址无效：${it.message}"
            return
        }

        status.text = "正在连接服务器…"
        socket = httpClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val hello = JSONObject().put("type", "hello").put("role", "phone")
                if (!phoneToken.isNullOrBlank()) hello.put("token", phoneToken)
                else if (!pairingCode.isNullOrBlank()) hello.put("pairingCode", pairingCode)
                else {
                    runOnUiThread { status.text = "没有有效绑定凭据，请重新扫码" }
                    webSocket.close(1008, "missing_pairing_credential")
                    return
                }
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
                            preferences.edit()
                                .putString(KEY_SERVER_URL, url)
                                .putString(KEY_DEVICE_ID, message.optString("deviceId", deviceId))
                                .putString(KEY_PHONE_TOKEN, issuedToken)
                                .apply()
                            pendingPairingCode = null
                        }
                        runOnUiThread {
                            boundDevice.text = "已绑定车机：${message.optString("deviceId", deviceId)}"
                            status.text = "绑定成功，手机已连接"
                        }
                        if (autoWatch) {
                            webSocket.send(JSONObject()
                                .put("type", "watch_start")
                                .put("deviceId", deviceId).toString())
                            runOnUiThread { status.text = "绑定成功，正在请求车机视频…" }
                        }
                    }
                    "watch_pending" -> runOnUiThread { status.text = "等待车机视频推流…" }
                    "watch_ready" -> {
                        val urlValue = message.optString("hlsUrl")
                        if (urlValue.startsWith("https://")) {
                            currentHlsUrl = urlValue
                            runOnUiThread { playUrl(urlValue) }
                        } else {
                            runOnUiThread { status.text = "服务器没有返回有效的 HTTPS 视频地址" }
                        }
                    }
                    "watch_error" -> runOnUiThread {
                        status.text = when (message.optString("code")) {
                            "device_busy" -> "车机正在被另一部手机远程查看，请稍后再试"
                            "device_offline" -> "车机当前不在线，请确认车机已启动 XJCam"
                            else -> "远程查看失败：" + message.optString("code")
                        }
                    }
                    "watch_stopped" -> runOnUiThread {
                        stopPlayback()
                        val reason = message.optString("reason")
                        status.text = if (reason.isNotBlank()) {
                            "远程视频已停止：$reason"
                        } else {
                            "远程查看已停止"
                        }
                    }
                    "error" -> runOnUiThread {
                        status.text = when (message.optString("code")) {
                            "pairing_code_invalid_or_expired" -> "二维码已过期或达到绑定次数上限，请在车机重新生成"
                            else -> "服务器错误：${message.optString("code")}"
                        }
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
            val savedUrl = preferences.getString(KEY_SERVER_URL, "").orEmpty()
            val savedDeviceId = preferences.getString(KEY_DEVICE_ID, "").orEmpty()
            val savedToken = preferences.getString(KEY_PHONE_TOKEN, "").orEmpty()
            if (savedUrl.isBlank() || savedDeviceId.isBlank() || savedToken.isBlank()) {
                status.text = "尚未绑定车机，请先扫码绑定一次"
                return
            }
            currentServerUrl = savedUrl
            currentDeviceId = savedDeviceId
        }

        if (socket == null || !serverAuthenticated) {
            val savedUrl = preferences.getString(KEY_SERVER_URL, currentServerUrl).orEmpty()
            val savedToken = preferences.getString(KEY_PHONE_TOKEN, "").orEmpty()
            if (savedUrl.isBlank() || savedToken.isBlank()) {
                status.text = "绑定凭证不存在，请扫码绑定一次"
                return
            }
            status.text = "正在恢复已保存的绑定并连接服务器…"
            connectServer(savedUrl, currentDeviceId, pairingCode = null,
                phoneToken = savedToken, autoWatch = true)
            return
        }

        send(JSONObject().put("type", "watch_start").put("deviceId", currentDeviceId))
        status.text = "已请求车机开始推流…"
    }

    private fun clearBinding() {
        socket?.send(JSONObject().put("type", "phone_unbind").toString())
        socket?.close(1000, "phone_unbound")
        socket = null
        stopPlayback()
        preferences.edit().clear().apply()
        currentDeviceId = ""
        currentServerUrl = ""
        pendingPairingCode = null
        boundDevice.text = "尚未绑定车机"
        status.text = "手机绑定已解除，请重新扫码"
    }

    private fun send(message: JSONObject) {
        socket?.send(message.toString())
    }

    private fun playUrl(url: String) {
        runCatching {
            val exo = player ?: ExoPlayer.Builder(this).build().also {
                player = it
                playerView.player = it
                it.addListener(object : Player.Listener {
                    override fun onPlaybackStateChanged(playbackState: Int) {
                        status.text = when (playbackState) {
                            Player.STATE_BUFFERING -> "正在缓冲远程视频…"
                            Player.STATE_READY -> "远程视频已连接"
                            Player.STATE_ENDED -> "视频流结束"
                            else -> "等待视频流"
                        }
                    }

                    override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                        status.text = "视频播放失败：${error.errorCodeName}"
                    }
                })
            }
            exo.setMediaItem(MediaItem.fromUri(url))
            exo.prepare()
            exo.playWhenReady = true
            status.text = "正在打开远程视频…"
        }.onFailure { status.text = "播放器启动失败：${it.message}" }
    }

    private fun stopPlayback() {
        player?.stop()
        currentHlsUrl = null
    }

    override fun onStart() {
        super.onStart()
        val url = currentHlsUrl
        if (!url.isNullOrBlank()) {
            val exo = player
            if (exo == null || exo.playbackState == Player.STATE_IDLE) {
                playUrl(url)
            } else {
                exo.playWhenReady = true
            }
        }
    }

    override fun onStop() {
        super.onStop()
        player?.pause()
    }

    override fun onDestroy() {
        socket?.close(1000, "activity_destroyed")
        socket = null
        playerView.player = null
        player?.release()
        player = null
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

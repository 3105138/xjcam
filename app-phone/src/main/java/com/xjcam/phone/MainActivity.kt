package com.xjcam.phone

import android.app.Activity
import android.os.Bundle
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/** Phone-side WebSocket control client and HLS viewer for the self-hosted XJCam server. */
class MainActivity : Activity() {

    private val httpClient = OkHttpClient.Builder()
        .pingInterval(25, TimeUnit.SECONDS)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    private var socket: WebSocket? = null
    private var player: ExoPlayer? = null
    private lateinit var playerView: PlayerView
    private lateinit var wsUrlInput: EditText
    private lateinit var deviceIdInput: EditText
    private lateinit var tokenInput: EditText
    private lateinit var status: TextView
    private var currentHlsUrl: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(16, 16, 16, 16)
        }
        status = TextView(this).apply { text = "填写自建服务器信息，连接车机" }
        wsUrlInput = field("wss://your-host/ws")
        deviceIdInput = field("设备 ID，例如 xingjian7-001").apply { setText("xingjian7-001") }
        tokenInput = field("手机端 Token")
        tokenInput.inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD

        val connect = Button(this).apply {
            text = "连接服务器"
            setOnClickListener { connectServer() }
        }
        val watch = Button(this).apply {
            text = "远程查看"
            setOnClickListener {
                if (socket == null) {
                    status.text = "请先连接服务器"
                } else {
                    send(JSONObject().put("type", "watch_start").put("deviceId", deviceIdInput.text.toString().trim()))
                    status.text = "已请求车机开始推流…"
                }
            }
        }
        val stop = Button(this).apply {
            text = "停止远程查看"
            setOnClickListener {
                send(JSONObject().put("type", "watch_stop"))
                stopPlayback()
                status.text = "正在结束远程查看…"
            }
        }

        playerView = PlayerView(this).apply { useController = true }
        root.addView(status)
        root.addView(wsUrlInput)
        root.addView(deviceIdInput)
        root.addView(tokenInput)
        root.addView(connect)
        root.addView(watch)
        root.addView(stop)
        root.addView(playerView, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)
    }

    private fun field(hintText: String) = EditText(this).apply {
        hint = hintText
        setSingleLine(true)
        textSize = 14f
    }

    private fun connectServer() {
        socket?.close(1000, "reconnect")
        socket = null
        val url = wsUrlInput.text.toString().trim()
        val token = tokenInput.text.toString()
        if (!(url.startsWith("wss://") || url.startsWith("ws://")) || token.isBlank()) {
            status.text = "请填写有效的 ws:// 或 wss:// 地址及手机 Token"
            return
        }
        val request = runCatching { Request.Builder().url(url).build() }.getOrElse {
            status.text = "服务器地址无效：${it.message}"
            return
        }
        socket = httpClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                send(JSONObject().put("type", "hello").put("role", "phone").put("token", token))
                runOnUiThread { status.text = "已连接服务器，正在认证…" }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val message = runCatching { JSONObject(text) }.getOrNull() ?: return
                when (message.optString("type")) {
                    "welcome" -> runOnUiThread { status.text = "手机已认证，可请求远程查看" }
                    "watch_pending" -> runOnUiThread { status.text = "等待车机视频推流…" }
                    "watch_ready" -> {
                        val urlValue = message.optString("hlsUrl")
                        if (urlValue.startsWith("http://") || urlValue.startsWith("https://")) {
                            currentHlsUrl = urlValue
                            runOnUiThread { playUrl(urlValue) }
                        } else {
                            runOnUiThread { status.text = "服务器未返回有效的视频播放地址" }
                        }
                    }
                    "watch_error" -> runOnUiThread { status.text = "远程查看失败：${message.optString("code")}" }
                    "watch_stopped" -> runOnUiThread {
                        stopPlayback()
                        status.text = "远程查看已停止"
                    }
                    "error" -> runOnUiThread { status.text = "服务器错误：${message.optString("code")}" }
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                runOnUiThread { status.text = "信令连接失败：${t.message}" }
                if (socket === webSocket) socket = null
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                runOnUiThread { status.text = "信令连接已关闭：$reason" }
                if (socket === webSocket) socket = null
            }
        })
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
}

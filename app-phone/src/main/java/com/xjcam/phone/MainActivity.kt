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

/** HLS playback shell. The next milestone connects this screen to the signaling API. */
class MainActivity : Activity() {
    private var player: ExoPlayer? = null
    private lateinit var playerView: PlayerView
    private lateinit var urlInput: EditText
    private lateinit var status: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(16, 16, 16, 16)
        }
        status = TextView(this).apply { text = "输入自建 MediaMTX 的 HLS 播放地址" }
        urlInput = EditText(this).apply {
            hint = "https://your-host/path/index.m3u8"
            singleLine = true
            setText(intent.getStringExtra(EXTRA_HLS_URL).orEmpty())
        }
        val play = Button(this).apply {
            text = "连接并播放"
            setOnClickListener { playUrl(urlInput.text.toString().trim()) }
        }
        playerView = PlayerView(this).apply { useController = true }
        root.addView(status)
        root.addView(urlInput)
        root.addView(play)
        root.addView(playerView, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)
    }

    private fun playUrl(url: String) {
        if (!(url.startsWith("https://") || url.startsWith("http://"))) {
            status.text = "请输入有效的 HTTP(S) HLS 地址"
            return
        }
        runCatching {
            val exo = player ?: ExoPlayer.Builder(this).build().also {
                player = it
                playerView.player = it
                it.addListener(object : Player.Listener {
                    override fun onPlaybackStateChanged(playbackState: Int) {
                        status.text = when (playbackState) {
                            Player.STATE_BUFFERING -> "正在缓冲…"
                            Player.STATE_READY -> "视频已连接"
                            Player.STATE_ENDED -> "播放结束"
                            else -> "等待视频"
                        }
                    }
                    override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                        status.text = "播放失败：${error.errorCodeName}"
                    }
                })
            }
            exo.setMediaItem(MediaItem.fromUri(url))
            exo.prepare()
            exo.playWhenReady = true
            status.text = "正在连接视频流…"
        }.onFailure { status.text = "启动播放器失败：${it.message}" }
    }

    override fun onStop() {
        super.onStop()
        player?.pause()
    }

    override fun onDestroy() {
        playerView.player = null
        player?.release()
        player = null
        super.onDestroy()
    }

    companion object { const val EXTRA_HLS_URL = "com.xjcam.phone.extra.HLS_URL" }
}

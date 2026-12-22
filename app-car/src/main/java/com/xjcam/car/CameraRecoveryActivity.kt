package com.xjcam.car

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Temporary recovery page modeled after LingShi's CameraRecoveryActivity.
 * It is requested only after Android explicitly rejects camera-FGS promotion.
 */
class CameraRecoveryActivity : Activity() {
    private val handler = Handler(Looper.getMainLooper())
    private var remainingSeconds = 8
    private lateinit var status: TextView

    private val countdown = object : Runnable {
        override fun run() {
            if (isFinishing || isDestroyed) return
            if (remainingSeconds <= 0) {
                finishAndRemoveTask()
                return
            }
            status.text = "正在恢复摄像头权限，请稍候…\n页面将在 " +
                remainingSeconds + " 秒后自动关闭"
            remainingSeconds--
            handler.postDelayed(this, 1_000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        remainingSeconds = intent.getIntExtra(EXTRA_SECONDS, 8).coerceIn(3, 30)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(32, 32, 32, 32)
        }
        status = TextView(this).apply {
            textSize = 20f
            gravity = Gravity.CENTER
            text = "正在恢复摄像头权限…"
        }
        root.addView(
            status,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )
        val back = Button(this).apply {
            text = "立即返回"
            setOnClickListener { finishAndRemoveTask() }
        }
        root.addView(back)
        setContentView(root)
        Log.i(TAG, "Camera recovery activity created")
    }

    override fun onResume() {
        super.onResume()
        handler.removeCallbacks(countdown)
        handler.post(countdown)
    }

    override fun onPause() {
        handler.removeCallbacks(countdown)
        super.onPause()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        Log.i(TAG, "Camera recovery activity finished")
        super.onDestroy()
    }

    companion object {
        const val EXTRA_SECONDS = "seconds"
        private const val TAG = "XjcamCameraRecovery"
        @Volatile private var lastLaunchElapsed = 0L

        fun request(context: Context, seconds: Int = 8): Boolean {
            val now = SystemClock.elapsedRealtime()
            synchronized(this) {
                if (now >= lastLaunchElapsed && now - lastLaunchElapsed < 5_000L) {
                    return false
                }
                lastLaunchElapsed = now
            }
            return try {
                val intent = Intent(context, CameraRecoveryActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    putExtra(EXTRA_SECONDS, seconds.coerceIn(3, 30))
                }
                context.startActivity(intent)
                Log.i(TAG, "Requested temporary camera recovery activity")
                true
            } catch (error: Exception) {
                Log.e(TAG, "System refused camera recovery activity", error)
                false
            }
        }
    }
}

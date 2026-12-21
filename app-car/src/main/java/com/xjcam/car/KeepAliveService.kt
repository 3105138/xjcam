package com.xjcam.car

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log

/**
 * Lightweight companion process inspired by LingShi's separate keep-alive process.
 * It does not open the camera while the vehicle sleeps. It watches for Android's
 * interactive/wake broadcasts and asks the camera service to restore its session.
 */
class KeepAliveService : Service() {
    private var wakeReceiver: BroadcastReceiver? = null
    private var lastRecoveryAt = 0L

    override fun onCreate() {
        super.onCreate()
        startAsForeground()
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
            addAction(Intent.ACTION_POWER_CONNECTED)
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                val now = System.currentTimeMillis()
                if (now - lastRecoveryAt < 5_000L) return
                lastRecoveryAt = now
                Log.i(TAG, "Vehicle/head unit became interactive: ${intent.action}")
                recoverCameraService()
            }
        }
        wakeReceiver = receiver
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(receiver, filter)
        }
    }

    private fun startAsForeground() {
        val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "XJCam 后台连接", NotificationManager.IMPORTANCE_MIN)
            )
        }
        val notification = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }.setContentTitle("XJCam 后台连接")
            .setContentText("等待车机唤醒并恢复远程连接")
            .setSmallIcon(android.R.drawable.presence_online)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun recoverCameraService() {
        val power = getSystemService(POWER_SERVICE) as PowerManager
        val lock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "XJCam:WakeRecovery")
        try {
            lock.acquire(12_000L)
            val intent = Intent(this, XjcamRecorderService::class.java).apply {
                action = XjcamRecorderService.ACTION_WAKE_RECOVER
                putExtra(XjcamRecorderService.EXTRA_CAMERA_IDS, "1")
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(intent)
            } else {
                startService(intent)
            }
        } catch (error: Exception) {
            Log.e(TAG, "Unable to request camera service recovery", error)
        } finally {
            if (lock.isHeld) runCatching { lock.release() }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onDestroy() {
        wakeReceiver?.let { runCatching { unregisterReceiver(it) } }
        wakeReceiver = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val TAG = "XJCamKeepAlive"
        private const val CHANNEL_ID = "xjcam_keep_alive"
        private const val NOTIFICATION_ID = 7312
    }
}

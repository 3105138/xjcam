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
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log

/**
 * LingShi-style companion process:
 * - lives in :core, independent from the UI process;
 * - is a foreground service with camera + connected-device service types;
 * - survives task removal and listens for wake/unlock events;
 * - asks the recorder/signaling service to reconnect after the head unit wakes.
 */
class KeepAliveService : Service() {
    private val handler = Handler(Looper.getMainLooper())
    private var wakeReceiver: BroadcastReceiver? = null
    private var lastRecoveryAt = 0L
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onCreate() {
        super.onCreate()
        if (!startAsForeground()) {
            Log.e(TAG, "Foreground keep-alive startup was rejected; stopping this instance")
            stopSelf()
            return
        }

        ensureRecorderControlService("keepalive-onCreate")

        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
            addAction(Intent.ACTION_USER_UNLOCKED)
            addAction(Intent.ACTION_POWER_CONNECTED)
            addAction(Intent.ACTION_POWER_DISCONNECTED)
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                val action = intent.action ?: return
                Log.i(TAG, "Dynamic system event received: " + action)
                if (action == Intent.ACTION_SCREEN_OFF ||
                    action == Intent.ACTION_POWER_DISCONNECTED) return
                requestCameraRecovery(action)
            }
        }
        wakeReceiver = receiver
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("DEPRECATION")
                registerReceiver(receiver, filter)
            }
            Log.i(TAG, "LingShi-style dynamic wake receiver registered")
        } catch (error: Exception) {
            Log.e(TAG, "Unable to register dynamic wake receiver", error)
        }
    }

    private fun startAsForeground(): Boolean {
        return try {
            val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                manager.createNotificationChannel(
                    NotificationChannel(CHANNEL_ID, "XJCam 后台连接", NotificationManager.IMPORTANCE_LOW)
                )
            }
            val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Notification.Builder(this, CHANNEL_ID)
            } else {
                @Suppress("DEPRECATION")
                Notification.Builder(this)
            }
            val notification = builder
                .setContentTitle("XJCam 后台连接")
                .setContentText("车机唤醒后自动恢复远程连接")
                .setSmallIcon(android.R.drawable.presence_online)
                .setOngoing(true)
                .build()

            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            true
        } catch (error: Exception) {
            Log.e(TAG, "startForeground failed: " + error.javaClass.simpleName + ": " + error.message, error)
            false
        }
    }

    private fun requestCameraRecovery(reason: String) {
        val now = System.currentTimeMillis()
        if (now - lastRecoveryAt < RECOVERY_COOLDOWN_MS) return
        lastRecoveryAt = now

        runCatching {
            val power = getSystemService(POWER_SERVICE) as PowerManager
            val lock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "XJCam:WakeRecovery")
            lock.setReferenceCounted(false)
            lock.acquire(WAKE_LOCK_HOLD_MS)
            wakeLock?.let { old -> if (old.isHeld) old.release() }
            wakeLock = lock
            handler.postDelayed({
                runCatching {
                    if (wakeLock === lock && lock.isHeld) lock.release()
                    if (wakeLock === lock) wakeLock = null
                }
            }, WAKE_LOCK_HOLD_MS - 500L)
        }.onFailure {
            Log.w(TAG, "Could not acquire short wake lock: " + it.message)
        }

        Log.i(TAG, "Requesting recorder/signaling recovery after: " + reason)
        KeepAliveScheduler.requestRecorderRecovery(
            this,
            XjcamRecorderService.ACTION_WAKE_RECOVER,
            reason
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val reason = intent?.getStringExtra(EXTRA_REASON) ?: "keepalive-onStartCommand"
        ensureRecorderControlService(reason)
        if (intent?.action == ACTION_WAKE_RECOVER) {
            requestCameraRecovery(reason)
        }
        return START_STICKY
    }

    private fun ensureRecorderControlService(reason: String) {
        val serviceIntent = Intent(this, XjcamRecorderService::class.java).apply {
            action = XjcamRecorderService.ACTION_BOOT_START
            putExtra(XjcamRecorderService.EXTRA_CAMERA_IDS, "1")
            putExtra(EXTRA_REASON, reason)
        }
        try {
            startService(serviceIntent)
            Log.i(TAG, "Started :core recorder/control service; reason=" + reason)
        } catch (error: Exception) {
            Log.e(TAG, "Unable to start :core recorder/control service", error)
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // WorkManager's unique periodic request is the recovery safety net.
        KeepAliveScheduler.ensureWatchdogScheduled(applicationContext)
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        wakeReceiver?.let { runCatching { unregisterReceiver(it) } }
        wakeReceiver = null
        handler.removeCallbacksAndMessages(null)
        wakeLock?.let { lock -> runCatching { if (lock.isHeld) lock.release() } }
        wakeLock = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_WAKE_RECOVER = "com.xjcam.car.KEEPALIVE_WAKE_RECOVER"
        const val EXTRA_REASON = "wake_reason"

        private const val TAG = "XJCamKeepAlive"
        private const val CHANNEL_ID = "xjcam_keep_alive"
        private const val NOTIFICATION_ID = 7312
        private const val RECOVERY_COOLDOWN_MS = 5_000L
        private const val WAKE_LOCK_HOLD_MS = 8_000L
    }
}

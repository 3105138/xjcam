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
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log

/** Separate :core foreground service mirroring LingShi's KeepAliveService. */
class KeepAliveService : Service() {
    private val handler = Handler(Looper.getMainLooper())
    private var wakeReceiver: BroadcastReceiver? = null
    private var lastRecoveryAt = 0L
    private var wakeLock: PowerManager.WakeLock? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var foregroundStarted = false

    override fun onCreate() {
        super.onCreate()
        foregroundStarted = startAsForeground()
        if (!foregroundStarted) {
            Log.e(TAG, "System rejected foreground keep-alive service; stopping instance")
            KeepAliveScheduler.recordDiagnostic(
                this,
                "KeepAliveService 创建失败: 无法进入前台服务"
            )
            stopSelf()
            return
        }
        KeepAliveScheduler.recordDiagnostic(this, "KeepAliveService 已进入前台服务")
        registerDynamicWakeReceiver()
        Log.i(TAG, "Background vehicle signal service is running")
    }

    private fun startAsForeground(): Boolean {
        return try {
            val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                manager.createNotificationChannel(
                    NotificationChannel(
                        CHANNEL_ID,
                        "XJCam 后台连接",
                        NotificationManager.IMPORTANCE_LOW
                    ).apply {
                        description = "保持 XJCam 车辆信号和远程连接"
                        setShowBadge(false)
                    }
                )
            }

            val notification = buildNotification()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val lingzhiTypes =
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA or
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                try {
                    startForeground(NOTIFICATION_ID, notification, lingzhiTypes)
                    Log.i(TAG, "KeepAliveService promoted with camera|connectedDevice")
                } catch (cameraTypeError: Exception) {
                    // Android may reject camera type while the app is backgrounded.
                    // Preserve the connected-device foreground service for signaling.
                    Log.w(
                        TAG,
                        "Combined LingShi foreground types rejected; retrying connectedDevice",
                        cameraTypeError
                    )
                    KeepAliveScheduler.recordDiagnostic(
                        this,
                        "camera|connectedDevice 前台类型被系统拒绝，改用 connectedDevice: " +
                            cameraTypeError.javaClass.simpleName
                    )
                    startForeground(
                        NOTIFICATION_ID,
                        notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                    )
                }
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            true
        } catch (error: Exception) {
            Log.e(
                TAG,
                "startForeground failed: " + error.javaClass.simpleName + ": " + error.message,
                error
            )
            KeepAliveScheduler.recordDiagnostic(
                this,
                "KeepAliveService startForeground 最终失败: " +
                    error.javaClass.simpleName + ": " + error.message
            )
            false
        }
    }

    private fun buildNotification(): Notification {
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setContentTitle("XJCam")
            .setContentText("车辆信号服务运行中 · 等待手机远程查看")
            .setSmallIcon(android.R.drawable.presence_video_online)
            .setOngoing(true)
            .build()
    }

    private fun registerDynamicWakeReceiver() {
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
            addAction(Intent.ACTION_USER_UNLOCKED)
            addAction(Intent.ACTION_POWER_CONNECTED)
            addAction(Intent.ACTION_POWER_DISCONNECTED)
            addAction(Intent.ACTION_AIRPLANE_MODE_CHANGED)
            addAction("android.net.conn.CONNECTIVITY_CHANGE")
            addAction("android.net.wifi.STATE_CHANGE")
        }

        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                val action = intent.action ?: return
                Log.i(TAG, "Dynamic system event received: " + action)
                if (action == Intent.ACTION_SCREEN_OFF ||
                    action == Intent.ACTION_POWER_DISCONNECTED
                ) return
                if (!KeepAliveScheduler.isInteractive(context)) return
                requestControlRecovery(action)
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
            Log.i(TAG, "Dynamic screen/network receiver registered")
        } catch (error: Exception) {
            Log.e(TAG, "Unable to register dynamic wake receiver", error)
        }
        try {
            if (Build.VERSION.SDK_INT >= 24) {
                val manager = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
                val callback = object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        Log.i(TAG, "Default network became available: " + network)
                        KeepAliveScheduler.recordDiagnostic(
                            applicationContext,
                            "NetworkCallback: 默认网络已恢复"
                        )
                        // Delay briefly so DNS/routes are installed before reconnecting TLS.
                        handler.postDelayed({
                            requestControlRecovery("network-callback-available")
                        }, NETWORK_RECOVERY_DELAY_MS)
                    }

                    override fun onLost(network: Network) {
                        Log.w(TAG, "Default network lost: " + network)
                        KeepAliveScheduler.recordDiagnostic(
                            applicationContext,
                            "NetworkCallback: 默认网络断开"
                        )
                    }
                }
                manager.registerDefaultNetworkCallback(callback)
                networkCallback = callback
                Log.i(TAG, "Default NetworkCallback registered")
            }
        } catch (error: Exception) {
            Log.e(TAG, "Unable to register NetworkCallback", error)
            KeepAliveScheduler.recordDiagnostic(
                applicationContext,
                "NetworkCallback 注册失败: " + error.javaClass.simpleName
            )
        }

    }

    private fun requestControlRecovery(reason: String) {
        val now = System.currentTimeMillis()
        if (now - lastRecoveryAt < RECOVERY_COOLDOWN_MS) return
        lastRecoveryAt = now

        try {
            val power = getSystemService(POWER_SERVICE) as PowerManager
            val lock = power.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "XJCam:WakeRecovery"
            )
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
        } catch (error: Exception) {
            Log.w(TAG, "Could not acquire short wake lock", error)
        }

        Log.i(TAG, "Requesting control-session recovery after: " + reason)
        KeepAliveScheduler.recordDiagnostic(this, "控制连接恢复触发: " + reason)
        KeepAliveScheduler.requestRecorderRecovery(
            this,
            XjcamRecorderService.ACTION_WAKE_RECOVER,
            reason
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!foregroundStarted) return START_NOT_STICKY

        val reason = intent?.getStringExtra(EXTRA_REASON) ?: "keepalive-onStartCommand"
        if (intent?.action == ACTION_WAKE_RECOVER) {
            // Share the same recovery throttle as the dynamic receiver so one
            // screen/wake broadcast cannot reset the WebSocket twice.
            requestControlRecovery(reason)
        } else {
            KeepAliveScheduler.requestRecorderRecovery(
                this,
                XjcamRecorderService.ACTION_BOOT_START,
                reason
            )
        }
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        KeepAliveScheduler.ensureWatchdogScheduled(applicationContext)
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        wakeReceiver?.let { runCatching { unregisterReceiver(it) } }
        wakeReceiver = null
        networkCallback?.let { callback ->
            runCatching {
                val manager = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
                manager.unregisterNetworkCallback(callback)
            }
        }
        networkCallback = null
        handler.removeCallbacksAndMessages(null)
        wakeLock?.let { lock -> runCatching { if (lock.isHeld) lock.release() } }
        wakeLock = null
        Log.w(TAG, "Background vehicle signal service destroyed")
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_WAKE_RECOVER = "com.xjcam.car.KEEPALIVE_WAKE_RECOVER"
        const val EXTRA_REASON = "wake_reason"
        const val EXTRA_RESTORE_STATUS_ICON = "restore_status_icon"

        private const val TAG = "XJCamKeepAlive"
        private const val CHANNEL_ID = "xjcam_keep_alive"
        private const val NOTIFICATION_ID = 7312
        private const val RECOVERY_COOLDOWN_MS = 5_000L
        private const val WAKE_LOCK_HOLD_MS = 8_000L
        private const val NETWORK_RECOVERY_DELAY_MS = 2_000L
    }
}

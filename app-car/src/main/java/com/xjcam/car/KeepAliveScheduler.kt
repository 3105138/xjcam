package com.xjcam.car

import android.app.AlarmManager
import android.app.Application
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequest
import androidx.work.WorkManager
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Multi-path keep-alive controller.
 * OEM wake broadcasts are allowed to attempt startup while the display is off.
 * AlarmManager and WorkManager are independent recovery fallbacks.
 */
object KeepAliveScheduler {
    const val WORK_NAME = "smartcam_keep_alive"

    private const val PREFS_NAME = "xjcam_keep_alive"
    private const val KEY_USER_EXITED = "user_exited"
    private const val KEY_LAST_START_ELAPSED = "last_start_elapsed"
    private const val KEY_DIAGNOSTICS = "wake_diagnostics"
    private const val WATCHDOG_INTERVAL_MINUTES = 15L
    private const val BACKOFF_DELAY_MINUTES = 10L
    private const val DUPLICATE_START_WINDOW_MS = 1_800L

    fun isInteractive(context: Context): Boolean {
        return try {
            val power = context.getSystemService(Context.POWER_SERVICE) as PowerManager
            if (Build.VERSION.SDK_INT >= 20) power.isInteractive else {
                @Suppress("DEPRECATION")
                power.isScreenOn
            }
        } catch (error: Exception) {
            Log.w(TAG, "Unable to query interactive state", error)
            false
        }
    }

    fun recordDiagnostic(context: Context, message: String) {
        try {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val stamp = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(Date())
            val previous = prefs.getString(KEY_DIAGNOSTICS, "").orEmpty()
            val lines = (previous.split("\n").filter { it.isNotBlank() } + (stamp + " " + message))
                .takeLast(30)
            prefs.edit().putString(KEY_DIAGNOSTICS, lines.joinToString("\n")).apply()
        } catch (error: Exception) {
            Log.w(TAG, "Unable to persist wake diagnostic", error)
        }
    }

    fun readDiagnostics(context: Context): String =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_DIAGNOSTICS, "暂无唤醒事件记录")
            .orEmpty()
            .ifBlank { "暂无唤醒事件记录" }

    fun isUserExited(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_USER_EXITED, false)

    fun setUserExited(context: Context, exited: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_USER_EXITED, exited).apply()
    }

    fun ensureBootReceiverEnabled(context: Context) {
        try {
            val component = ComponentName(context, BootStartupReceiver::class.java)
            context.packageManager.setComponentEnabledSetting(
                component,
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                PackageManager.DONT_KILL_APP
            )
            Log.i(TAG, "BootStartupReceiver explicitly enabled")
        } catch (error: Exception) {
            Log.e(TAG, "Unable to enable boot receiver", error)
            recordDiagnostic(context, "启用 BootStartupReceiver 失败: " + error.javaClass.simpleName)
        }
    }

    fun ensureWatchdogScheduled(context: Context) {
        if (Build.VERSION.SDK_INT >= 28 && Application.getProcessName().endsWith(":core")) return

        // Independent wakeup alarm survives process death; it is not dependent on WorkManager.
        WakeAlarmScheduler.schedule(context.applicationContext)
        recordDiagnostic(context, "已安排 AlarmManager + WorkManager 双看门狗")

        try {
            val request = PeriodicWorkRequest.Builder(
                KeepAliveWorker::class.java,
                WATCHDOG_INTERVAL_MINUTES,
                TimeUnit.MINUTES
            )
                .setBackoffCriteria(
                    BackoffPolicy.EXPONENTIAL,
                    BACKOFF_DELAY_MINUTES,
                    TimeUnit.MINUTES
                )
                .build()

            WorkManager.getInstance(context.applicationContext)
                .enqueueUniquePeriodicWork(
                    WORK_NAME,
                    ExistingPeriodicWorkPolicy.KEEP,
                    request
                )
            Log.i(TAG, "15-minute unique keep-alive watchdog ensured")
        } catch (error: Exception) {
            Log.e(TAG, "Unable to schedule WorkManager watchdog", error)
            recordDiagnostic(context, "WorkManager 看门狗注册失败: " + error.javaClass.simpleName)
        }
    }

    fun startKeepAliveService(
        context: Context,
        reason: String,
        recoverControlSession: Boolean = false,
        force: Boolean = false,
        allowNonInteractive: Boolean = false
    ): Boolean {
        val app = context.applicationContext

        if (isUserExited(app)) {
            recordDiagnostic(app, "拒绝启动: 用户主动退出, reason=" + reason)
            Log.i(TAG, "Keep-alive start ignored because user_exited=true; reason=" + reason)
            return false
        }

        val interactive = isInteractive(app)
        if (!interactive && !allowNonInteractive) {
            recordDiagnostic(app, "拒绝启动: isInteractive=false, reason=" + reason)
            Log.i(TAG, "Keep-alive start deferred while non-interactive; reason=" + reason)
            return false
        }

        val now = SystemClock.elapsedRealtime()
        val prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val previous = prefs.getLong(KEY_LAST_START_ELAPSED, 0L)
        if (!force && previous > 0L && now >= previous &&
            now - previous < DUPLICATE_START_WINDOW_MS
        ) {
            recordDiagnostic(app, "合并重复启动请求: " + reason)
            return true
        }
        prefs.edit().putLong(KEY_LAST_START_ELAPSED, now).apply()

        ensureBootReceiverEnabled(app)
        val serviceIntent = Intent(app, KeepAliveService::class.java).apply {
            if (recoverControlSession) action = KeepAliveService.ACTION_WAKE_RECOVER
            putExtra(KeepAliveService.EXTRA_REASON, reason)
            putExtra(KeepAliveService.EXTRA_RESTORE_STATUS_ICON, true)
        }

        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                app.startForegroundService(serviceIntent)
            } else {
                app.startService(serviceIntent)
            }
            recordDiagnostic(app, "已提交前台服务启动: reason=" + reason +
                ", interactive=" + interactive + ", force=" + force)
            Log.i(TAG, "KeepAliveService requested; reason=" + reason +
                " recover=" + recoverControlSession + " interactive=" + interactive)
            true
        } catch (error: Exception) {
            recordDiagnostic(app, "前台服务启动失败: reason=" + reason + ", " +
                error.javaClass.simpleName + ": " + error.message)
            Log.e(TAG, "KeepAliveService start rejected; reason=" + reason, error)

            // OEM auto-start whitelists sometimes permit a regular service even
            // when Android denies an FGS start. Try it as a separate fallback.
            try {
                app.startService(serviceIntent)
                recordDiagnostic(app, "普通 Service 备用启动已提交: reason=" + reason)
                true
            } catch (fallbackError: Exception) {
                recordDiagnostic(app, "普通 Service 备用启动失败: " +
                    fallbackError.javaClass.simpleName + ": " + fallbackError.message)
                Log.e(TAG, "Regular-service fallback also rejected", fallbackError)
                false
            }
        }
    }

    fun requestRecorderRecovery(context: Context, serviceAction: String, reason: String): Boolean {
        val intent = Intent(context, XjcamRecorderService::class.java).apply {
            action = serviceAction
            putExtra(XjcamRecorderService.EXTRA_CAMERA_IDS, "1")
            putExtra(KeepAliveService.EXTRA_REASON, reason)
        }
        return try {
            context.startService(intent)
            recordDiagnostic(context, "Recorder 控制服务已请求启动: " + reason)
            Log.i(TAG, "Recorder/control recovery requested; action=" + serviceAction + " reason=" + reason)
            true
        } catch (error: Exception) {
            recordDiagnostic(context, "Recorder 控制服务启动失败: " +
                error.javaClass.simpleName + ": " + error.message)
            Log.e(TAG, "Recorder/control recovery rejected", error)
            false
        }
    }

    fun scheduleBluetoothRecovery(context: Context, reason: String, delayMs: Long = 1_800L) {
        val app = context.applicationContext
        Handler(Looper.getMainLooper()).postDelayed({
            startKeepAliveService(
                app,
                "bluetooth-ready:" + reason,
                recoverControlSession = true,
                force = true,
                allowNonInteractive = true
            )
        }, delayMs)
    }

    fun onCameraPermissionGranted(context: Context) {
        setUserExited(context, false)
        ensureBootReceiverEnabled(context)
        ensureWatchdogScheduled(context)
        startKeepAliveService(context, "camera-permission-granted", force = true)
    }

    private const val TAG = "XJCamKeepAlive"
}

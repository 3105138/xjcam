package com.xjcam.car

import android.app.Application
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
import java.util.concurrent.TimeUnit

/**
 * Single entry point for LingShi-style process recovery:
 * interactive-state gate, receiver re-enable, 15-minute watchdog, :core
 * foreground service, and recorder/control-session recovery after wake.
 */
object KeepAliveScheduler {
    const val WORK_NAME = "smartcam_keep_alive"

    private const val PREFS_NAME = "xjcam_keep_alive"
    private const val KEY_USER_EXITED = "user_exited"
    private const val KEY_LAST_START_ELAPSED = "last_start_elapsed"
    private const val WATCHDOG_INTERVAL_MINUTES = 15L
    private const val BACKOFF_DELAY_MINUTES = 10L
    private const val DUPLICATE_START_WINDOW_MS = 1_800L

    fun isInteractive(context: Context): Boolean {
        return try {
            val power = context.getSystemService(Context.POWER_SERVICE) as PowerManager
            if (Build.VERSION.SDK_INT >= 20) {
                power.isInteractive
            } else {
                @Suppress("DEPRECATION")
                power.isScreenOn
            }
        } catch (error: Exception) {
            Log.w(TAG, "Unable to query interactive state", error)
            false
        }
    }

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
        }
    }

    fun ensureWatchdogScheduled(context: Context) {
        if (Build.VERSION.SDK_INT >= 28 && Application.getProcessName().endsWith(":core")) return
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
            Log.e(TAG, "Unable to schedule keep-alive watchdog", error)
        }
    }

    fun startKeepAliveService(
        context: Context,
        reason: String,
        recoverControlSession: Boolean = false,
        force: Boolean = false
    ): Boolean {
        val app = context.applicationContext

        if (isUserExited(app)) {
            Log.i(TAG, "Keep-alive start ignored because user_exited=true; reason=$reason")
            return false
        }
        if (!isInteractive(app)) {
            Log.i(TAG, "Keep-alive start deferred while non-interactive; reason=$reason")
            return false
        }

        val now = SystemClock.elapsedRealtime()
        val prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val previous = prefs.getLong(KEY_LAST_START_ELAPSED, 0L)
        if (!force && previous > 0L && now >= previous &&
            now - previous < DUPLICATE_START_WINDOW_MS
        ) {
            Log.i(TAG, "Duplicate keep-alive start coalesced; reason=$reason")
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
            Log.i(TAG, "KeepAliveService requested; reason=$reason recover=$recoverControlSession")
            true
        } catch (error: Exception) {
            Log.e(
                TAG,
                "KeepAliveService start rejected; reason=$reason; " +
                    error.javaClass.simpleName + ": " + error.message,
                error
            )
            false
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
            Log.i(TAG, "Recorder/control recovery requested; action=$serviceAction reason=$reason")
            true
        } catch (error: Exception) {
            Log.e(TAG, "Recorder/control recovery rejected", error)
            false
        }
    }

    fun scheduleBluetoothRecovery(context: Context, reason: String, delayMs: Long = 1_800L) {
        val app = context.applicationContext
        Handler(Looper.getMainLooper()).postDelayed({
            if (isInteractive(app)) {
                startKeepAliveService(
                    app,
                    "bluetooth-ready:$reason",
                    recoverControlSession = true,
                    force = true
                )
            } else {
                Log.i(TAG, "Bluetooth ready but head unit is non-interactive; recovery deferred")
            }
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

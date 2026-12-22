package com.xjcam.car

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequest
import androidx.work.WorkManager
import java.util.concurrent.TimeUnit

/**
 * Mirrors LingShi's keep-alive helper:
 * - explicitly re-enables BootReceiver;
 * - enqueues unique periodic WorkManager watchdog in the main process;
 * - starts the persistent :core KeepAliveService.
 */
object KeepAliveScheduler {
    const val WORK_NAME = "smartcam_keep_alive"

    fun ensureBootReceiverEnabled(context: Context) {
        try {
            val component = ComponentName(context, BootStartupReceiver::class.java)
            context.packageManager.setComponentEnabledSetting(
                component,
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                PackageManager.DONT_KILL_APP
            )
            Log.i(TAG, "BootStartupReceiver enabled")
        } catch (error: Exception) {
            Log.e(TAG, "Unable to enable boot receiver", error)
        }
    }

    fun ensureWatchdogScheduled(context: Context) {
        // WorkManager's default initializer must be used from the default process only.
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
            Log.i(TAG, "Unique WorkManager watchdog enqueued: " + WORK_NAME)
        } catch (error: Exception) {
            Log.e(TAG, "Unable to enqueue WorkManager watchdog", error)
        }
    }

    fun startKeepAliveService(
        context: Context,
        reason: String,
        recoverControlSession: Boolean = false
    ): Boolean {
        ensureBootReceiverEnabled(context)
        val intent = Intent(context, KeepAliveService::class.java).apply {
            if (recoverControlSession) action = KeepAliveService.ACTION_WAKE_RECOVER
            putExtra(KeepAliveService.EXTRA_REASON, reason)
        }
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
            Log.i(TAG, "Requested :core KeepAliveService start; reason=" + reason)
            true
        } catch (error: Exception) {
            Log.e(
                TAG,
                "KeepAliveService start rejected; reason=" + reason +
                    ", error=" + error.javaClass.simpleName + ": " + error.message,
                error
            )
            false
        }
    }

    /**
     * Called only by KeepAliveService from the already-running :core process.
     * The recorder service is a sibling, not a new background camera FGS.
     */
    fun requestRecorderRecovery(context: Context, serviceAction: String, reason: String): Boolean {
        val intent = Intent(context, XjcamRecorderService::class.java).apply {
            action = serviceAction
            putExtra(XjcamRecorderService.EXTRA_CAMERA_IDS, "1")
            putExtra(KeepAliveService.EXTRA_REASON, reason)
        }
        return try {
            context.startService(intent)
            Log.i(TAG, "Requested core signaling recovery; action=" + serviceAction + ", reason=" + reason)
            true
        } catch (error: Exception) {
            Log.e(TAG, "Core signaling recovery rejected: " + error.javaClass.simpleName + ": " + error.message, error)
            false
        }
    }

    fun onCameraPermissionGranted(context: Context) {
        ensureBootReceiverEnabled(context)
        ensureWatchdogScheduled(context)
        startKeepAliveService(context, "camera-permission-granted")
    }

    private const val TAG = "XJCamKeepAlive"
    private const val WATCHDOG_INTERVAL_MINUTES = 15L
    private const val BACKOFF_DELAY_MINUTES = 10L
}

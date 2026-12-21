package com.xjcam.car

import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequest
import androidx.work.WorkManager
import java.util.concurrent.TimeUnit

/**
 * Owns the unique WorkManager watchdog, following LingShi's smartcam_keep_alive
 * pattern. WorkManager automatically manages its RescheduleReceiver; do not
 * declare or enable that receiver manually.
 */
object KeepAliveScheduler {
    const val WORK_NAME = "smartcam_keep_alive"

    fun ensureWatchdogScheduled(context: Context) {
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
            Log.i(TAG, "Unique WorkManager watchdog is enqueued: " + WORK_NAME)
        } catch (error: Exception) {
            Log.e(TAG, "Unable to enqueue WorkManager watchdog", error)
        }
    }

    fun startKeepAliveService(context: Context, reason: String): Boolean {
        val intent = Intent(context, KeepAliveService::class.java)
            .putExtra(KeepAliveService.EXTRA_REASON, reason)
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

    fun requestRecorderRecovery(context: Context, serviceAction: String, reason: String): Boolean {
        val intent = Intent(context, XjcamRecorderService::class.java).apply {
            action = serviceAction
            putExtra(XjcamRecorderService.EXTRA_CAMERA_IDS, "1")
            putExtra(KeepAliveService.EXTRA_REASON, reason)
        }
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
            Log.i(TAG, "Requested recorder/signaling recovery; action=" + serviceAction + ", reason=" + reason)
            true
        } catch (error: Exception) {
            Log.e(
                TAG,
                "Recorder/signaling recovery start rejected; reason=" + reason +
                    ", error=" + error.javaClass.simpleName + ": " + error.message,
                error
            )
            false
        }
    }

    fun onCameraPermissionGranted(context: Context) {
        ensureWatchdogScheduled(context)
        startKeepAliveService(context, "camera-permission-granted")
    }

    private const val TAG = "XJCamKeepAlive"
    private const val WATCHDOG_INTERVAL_MINUTES = 15L
    private const val BACKOFF_DELAY_MINUTES = 10L
}

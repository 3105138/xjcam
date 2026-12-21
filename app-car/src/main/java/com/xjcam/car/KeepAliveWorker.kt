package com.xjcam.car

import android.content.Context
import android.util.Log
import androidx.work.Worker
import androidx.work.WorkerParameters

/**
 * Periodic safety-net worker, equivalent to LingShi's KeepAliveWorker.
 * It restarts only the lightweight :core service; camera recovery is driven
 * by the actual vehicle/screen wake events to avoid opening cameras while asleep.
 */
class KeepAliveWorker(
    appContext: Context,
    workerParams: WorkerParameters
) : Worker(appContext, workerParams) {

    override fun doWork(): Result {
        Log.i(TAG, "KeepAliveWorker execution; attempt=" + runAttemptCount)
        val started = KeepAliveScheduler.startKeepAliveService(
            applicationContext,
            "work-manager-watchdog"
        )
        return if (started) {
            Result.success()
        } else {
            Log.w(TAG, "KeepAliveService could not be started; WorkManager will retry")
            Result.retry()
        }
    }

    companion object {
        private const val TAG = "XJCamKeepAliveWorker"
    }
}

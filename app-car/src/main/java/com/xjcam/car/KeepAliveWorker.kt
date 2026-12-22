package com.xjcam.car

import android.content.Context
import android.util.Log
import androidx.work.Worker
import androidx.work.WorkerParameters

/** 15-minute fallback watchdog; non-interactive periods defer to a real wake event. */
class KeepAliveWorker(
    appContext: Context,
    workerParams: WorkerParameters
) : Worker(appContext, workerParams) {

    override fun doWork(): Result {
        Log.i(TAG, "KeepAliveWorker execution; attempt=$runAttemptCount")
        if (KeepAliveScheduler.isUserExited(applicationContext)) {
            Log.i(TAG, "User explicitly exited background connection; watchdog skipped")
            return Result.success()
        }
        if (!KeepAliveScheduler.isInteractive(applicationContext)) {
            Log.i(TAG, "Head unit is non-interactive; watchdog defers to next wake event")
            return Result.success()
        }

        val started = KeepAliveScheduler.startKeepAliveService(
            applicationContext,
            "work-manager-watchdog",
            force = true
        )
        return if (started) Result.success() else Result.retry()
    }

    companion object {
        private const val TAG = "XJCamKeepAliveWorker"
    }
}

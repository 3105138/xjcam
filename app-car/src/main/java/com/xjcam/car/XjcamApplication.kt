package com.xjcam.car

import android.app.ActivityManager
import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Process
import android.util.Log

/** Process-level lifecycle entry, modeled after LingShi's Application bootstrap. */
class XjcamApplication : Application() {
    private var wakeReceiver: BroadcastReceiver? = null

    override fun onCreate() {
        super.onCreate()
        val process = currentProcessName()
        Log.i(TAG, "Process created: process=" + process + " pid=" + Process.myPid())

        // Keep :core lightweight; its services initialize themselves.
        if (process != packageName) {
            Log.i(TAG, "Non-main process initialized: " + process)
            return
        }

        KeepAliveScheduler.ensureBootReceiverEnabled(this)
        KeepAliveScheduler.ensureWatchdogScheduled(this)
        registerApplicationWakeReceiver()

        if (KeepAliveScheduler.isInteractive(this)) {
            KeepAliveScheduler.startKeepAliveService(
                this,
                "application-onCreate",
                recoverControlSession = true
            )
        } else {
            Log.i(TAG, "Non-interactive at process creation; waiting for wake event")
        }
    }

    private fun registerApplicationWakeReceiver() {
        if (wakeReceiver != null) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                val action = intent.action ?: return
                Log.i(TAG, "Application-level event: " + action)
                if (action == Intent.ACTION_SCREEN_ON || action == Intent.ACTION_USER_PRESENT) {
                    KeepAliveScheduler.startKeepAliveService(
                        applicationContext,
                        "application-event:" + action,
                        recoverControlSession = true
                    )
                }
            }
        }
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("DEPRECATION")
                registerReceiver(receiver, filter)
            }
            wakeReceiver = receiver
            Log.i(TAG, "Application-level screen receiver registered")
        } catch (error: Exception) {
            Log.e(TAG, "Could not register application-level screen receiver", error)
        }
    }

    private fun currentProcessName(): String {
        if (Build.VERSION.SDK_INT >= 28) return Application.getProcessName()
        val manager = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        return manager.runningAppProcesses
            ?.firstOrNull { it.pid == Process.myPid() }
            ?.processName ?: packageName
    }

    companion object {
        private const val TAG = "XJCamApplication"
    }
}

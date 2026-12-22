package com.xjcam.car

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/** Process-independent timed recovery entry. */
class WakeAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != WakeAlarmScheduler.ACTION_WAKE_ALARM) return

        KeepAliveScheduler.recordDiagnostic(
            context,
            "AlarmManager 唤醒触发, interactive=" +
                KeepAliveScheduler.isInteractive(context)
        )
        // Re-arm first: the next interval survives even if service startup fails.
        WakeAlarmScheduler.schedule(context)

        // Do not forcibly reset an already-open socket on every watchdog tick.
        // ACTION_BOOT_START reconnects when the recorder service has no socket.
        val started = KeepAliveScheduler.startKeepAliveService(
            context,
            "alarm-manager-watchdog",
            recoverControlSession = false,
            force = true,
            allowNonInteractive = true
        )
        Log.i(TAG, "AlarmManager recovery submitted=" + started)
    }

    companion object {
        private const val TAG = "XJCamWakeAlarm"
    }
}

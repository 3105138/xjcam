package com.xjcam.car

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log

/**
 * RTC_WAKEUP alarm fallback.
 * setAndAllowWhileIdle does not require the exact-alarm special permission.
 * Android may defer it in idle mode, so this supplements rather than replaces
 * OEM wake broadcasts and the foreground service.
 */
object WakeAlarmScheduler {
    const val ACTION_WAKE_ALARM = "com.xjcam.car.action.WAKE_ALARM"
    private const val REQUEST_CODE = 8237
    private const val INTERVAL_MS = 15L * 60L * 1000L

    fun schedule(context: Context) {
        try {
            val manager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val intent = Intent(context, WakeAlarmReceiver::class.java).apply {
                action = ACTION_WAKE_ALARM
            }
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0
            val pending = PendingIntent.getBroadcast(context, REQUEST_CODE, intent, flags)
            val triggerAt = System.currentTimeMillis() + INTERVAL_MS
            if (Build.VERSION.SDK_INT >= 23) {
                manager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pending)
            } else {
                @Suppress("DEPRECATION")
                manager.set(AlarmManager.RTC_WAKEUP, triggerAt, pending)
            }
            Log.i("XJCamWakeAlarm", "15-minute RTC_WAKEUP fallback scheduled")
        } catch (error: Exception) {
            Log.e("XJCamWakeAlarm", "Unable to schedule RTC_WAKEUP fallback", error)
            KeepAliveScheduler.recordDiagnostic(
                context,
                "AlarmManager 看门狗注册失败: " + error.javaClass.simpleName
            )
        }
    }
}

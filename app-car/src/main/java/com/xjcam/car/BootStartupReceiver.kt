package com.xjcam.car

import android.bluetooth.BluetoothAdapter
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * Main OEM event entry. Known wake/resume actions bypass the screen-interactive
 * gate and attempt service startup even when the display remains black.
 */
class BootStartupReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action !in HANDLED_ACTIONS) return

        val interactive = KeepAliveScheduler.isInteractive(context)
        val wakeAction = action in NON_INTERACTIVE_WAKE_ACTIONS
        KeepAliveScheduler.recordDiagnostic(
            context,
            "收到广播: " + action + ", interactive=" + interactive
        )
        Log.i(TAG, "System event received: " + action + " interactive=" + interactive)

        KeepAliveScheduler.ensureBootReceiverEnabled(context)
        KeepAliveScheduler.ensureWatchdogScheduled(context)

        if (action !in NON_RECOVERY_ACTIONS) {
            val started = KeepAliveScheduler.startKeepAliveService(
                context,
                "broadcast:" + action,
                recoverControlSession = action in RECOVERY_ACTIONS,
                force = wakeAction,
                allowNonInteractive = wakeAction || action in BOOT_ACTIONS
            )
            KeepAliveScheduler.recordDiagnostic(
                context,
                "广播启动请求结果: " + action + " -> " + started
            )
        }

        if (action == ACTION_BLUETOOTH_STATE_CHANGED) {
            val state = intent.getIntExtra(
                BluetoothAdapter.EXTRA_STATE,
                BluetoothAdapter.ERROR
            )
            if (state == BluetoothAdapter.STATE_ON) {
                KeepAliveScheduler.scheduleBluetoothRecovery(context, action)
            }
        }
    }

    companion object {
        private const val TAG = "XJCamBoot"

        private val BOOT_ACTIONS = setOf(
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            ACTION_QUICKBOOT_POWERON
        )

        private val NON_INTERACTIVE_WAKE_ACTIONS = setOf(
            ACTION_ECARX_SYSTEM_READY,
            ACTION_ECARX_SYSTEM_UI_READY,
            ACTION_ECARX_STR_RESUME,
            ACTION_ECARX_WAKEUP,
            ACTION_ECARX_POWER_ON,
            ACTION_ECARX_ACC_ON,
            ACTION_ECARX_IGN_ON,
            ACTION_ECARX_DISPLAY_ON,
            ACTION_GEELY_SYSTEM_READY,
            ACTION_GEELY_WAKEUP,
            ACTION_LYNKCO_SYSTEM_READY,
            ACTION_LYNKCO_STR_RESUME,
            ACTION_LYNKCO_WAKEUP
        )

        private val RECOVERY_ACTIONS = NON_INTERACTIVE_WAKE_ACTIONS + setOf(
            Intent.ACTION_SCREEN_ON,
            Intent.ACTION_USER_PRESENT,
            Intent.ACTION_USER_UNLOCKED,
            Intent.ACTION_DREAMING_STOPPED,
            Intent.ACTION_POWER_CONNECTED,
            ACTION_CONNECTIVITY_CHANGED,
            ACTION_WIFI_STATE_CHANGED,
            ACTION_BLUETOOTH_CONNECTION_CHANGED,
            ACTION_BLUETOOTH_ACL_CONNECTED
        )

        private val NON_RECOVERY_ACTIONS = setOf(
            Intent.ACTION_SCREEN_OFF,
            Intent.ACTION_POWER_DISCONNECTED,
            Intent.ACTION_BATTERY_LOW,
            Intent.ACTION_BATTERY_OKAY,
            ACTION_BLUETOOTH_ACL_DISCONNECTED,
            Intent.ACTION_TIMEZONE_CHANGED,
            Intent.ACTION_TIME_CHANGED,
            Intent.ACTION_DATE_CHANGED,
            Intent.ACTION_LOCALE_CHANGED,
            Intent.ACTION_AIRPLANE_MODE_CHANGED
        )

        private val HANDLED_ACTIONS = RECOVERY_ACTIONS + BOOT_ACTIONS +
            NON_RECOVERY_ACTIONS + setOf(ACTION_BLUETOOTH_STATE_CHANGED)

        private const val ACTION_QUICKBOOT_POWERON = "android.intent.action.QUICKBOOT_POWERON"
        private const val ACTION_ECARX_SYSTEM_READY = "com.ecarx.intent.action.SYSTEM_READY"
        private const val ACTION_ECARX_SYSTEM_UI_READY = "com.ecarx.systemui.SYSTEM_UI_READY"
        private const val ACTION_ECARX_STR_RESUME = "com.ecarx.intent.action.STR_RESUME"
        private const val ACTION_ECARX_WAKEUP = "com.ecarx.intent.action.WAKEUP"
        private const val ACTION_ECARX_POWER_ON = "com.ecarx.intent.action.POWER_ON"
        private const val ACTION_ECARX_ACC_ON = "com.ecarx.intent.action.ACC_ON"
        private const val ACTION_ECARX_IGN_ON = "com.ecarx.intent.action.IGN_ON"
        private const val ACTION_ECARX_DISPLAY_ON = "ecarx.intent.action.DISPLAY_ON"
        private const val ACTION_GEELY_SYSTEM_READY = "com.geely.intent.action.SYSTEM_READY"
        private const val ACTION_GEELY_WAKEUP = "com.geely.intent.action.WAKEUP"
        private const val ACTION_LYNKCO_SYSTEM_READY = "com.lynkco.intent.action.SYSTEM_READY"
        private const val ACTION_LYNKCO_STR_RESUME = "com.lynkco.intent.action.STR_RESUME"
        private const val ACTION_LYNKCO_WAKEUP = "com.lynkco.intent.action.WAKEUP"
        private const val ACTION_CONNECTIVITY_CHANGED = "android.net.conn.CONNECTIVITY_CHANGE"
        private const val ACTION_WIFI_STATE_CHANGED = "android.net.wifi.STATE_CHANGE"
        private const val ACTION_BLUETOOTH_STATE_CHANGED = BluetoothAdapter.ACTION_STATE_CHANGED
        private const val ACTION_BLUETOOTH_CONNECTION_CHANGED =
            BluetoothAdapter.ACTION_CONNECTION_STATE_CHANGED
        private const val ACTION_BLUETOOTH_ACL_CONNECTED =
            "android.bluetooth.device.action.ACL_CONNECTED"
        private const val ACTION_BLUETOOTH_ACL_DISCONNECTED =
            "android.bluetooth.device.action.ACL_DISCONNECTED"
    }
}

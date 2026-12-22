package com.xjcam.car

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/** External recovery hook corresponding to LingShi's ExternalCommandReceiver. */
class ExternalCommandReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != ACTION_EXTERNAL_COMMAND && action != ACTION_LINGSHI_COMPAT) return

        val command = intent.getStringExtra(EXTRA_COMMAND).orEmpty()
        if (command != COMMAND_START_BACKGROUND_SERVICE) {
            Log.w(TAG, "Ignoring unsupported external command: $command")
            return
        }

        Log.i(TAG, "External command requested background service startup")
        KeepAliveScheduler.ensureBootReceiverEnabled(context)
        KeepAliveScheduler.ensureWatchdogScheduled(context)
        KeepAliveScheduler.startKeepAliveService(
            context,
            "external-command:$command",
            recoverControlSession = true,
            force = true,
            allowNonInteractive = true
        )
    }

    companion object {
        const val ACTION_EXTERNAL_COMMAND = "com.xjcam.car.action.EXTERNAL_COMMAND"
        const val ACTION_LINGSHI_COMPAT = "com.yuan.smartcam.action.EXTERNAL_COMMAND"
        const val EXTRA_COMMAND = "command"
        const val COMMAND_START_BACKGROUND_SERVICE = "start_background_service"

        private const val TAG = "XjcamExternalCommand"
    }
}

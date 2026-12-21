package com.xjcam.car

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log

/**
 * Starts the persistent car-side service after Android has completed boot.
 * The receiver never opens an Activity; the service runs in the background.
 */
class BootStartupReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED &&
            intent?.action != Intent.ACTION_MY_PACKAGE_REPLACED) return

        // Start a lightweight companion process first. It dynamically listens for
        // SCREEN_ON/USER_PRESENT because Android forbids manifest receivers for them.
        val keepAliveIntent = Intent(context, KeepAliveService::class.java)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(keepAliveIntent)
            } else {
                context.startService(keepAliveIntent)
            }
        } catch (error: Exception) {
            Log.e("XJCamBoot", "Keep-alive process startup was blocked: ${error.message}", error)
        }

        val serviceIntent = Intent(context, XjcamRecorderService::class.java).apply {
            action = XjcamRecorderService.ACTION_BOOT_START
            putExtra(XjcamRecorderService.EXTRA_CAMERA_IDS, "1")
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(serviceIntent)
            } else {
                context.startService(serviceIntent)
            }
            Log.i("XJCamBoot", "Requested background service startup after boot")
        } catch (error: Exception) {
            // Some Android 14+ builds prohibit starting a camera foreground service
            // directly from BOOT_COMPLETED. The vehicle's OEM autostart policy may
            // need to allow this package; never crash the system boot receiver.
            Log.e("XJCamBoot", "Background startup was blocked: ${error.message}", error)
        }
    }
}

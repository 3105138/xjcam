package com.xjcam.car

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent
import android.util.Log

/**
 * Optional LingShi-style keep-alive assist.
 *
 * This service does not inspect window contents, perform gestures, or click UI.
 * Android requires the user to explicitly enable it in Accessibility Settings.
 * When the system binds it, it asks the lightweight :core service to reconnect.
 */
class KeepAliveAccessibilityService : AccessibilityService() {
    override fun onServiceConnected() {
        super.onServiceConnected()
        Log.i(TAG, "Accessibility keep-alive service connected")
        KeepAliveScheduler.ensureWatchdogScheduled(applicationContext)
        KeepAliveScheduler.startKeepAliveService(
            applicationContext,
            "accessibility-service-connected"
        )
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Intentionally empty. No screen text, hierarchy, or user interaction is read.
    }

    override fun onInterrupt() = Unit

    companion object {
        private const val TAG = "XJCamAccessibility"
    }
}

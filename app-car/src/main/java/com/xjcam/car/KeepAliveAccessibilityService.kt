package com.xjcam.car

import android.accessibilityservice.AccessibilityService
import android.util.Log
import android.view.accessibility.AccessibilityEvent

/** LingShi-style accessibility bind hook; accessibility events are not inspected. */
class KeepAliveAccessibilityService : AccessibilityService() {
    override fun onServiceConnected() {
        super.onServiceConnected()
        Log.i(TAG, "Accessibility keep-alive service connected")
        KeepAliveScheduler.ensureBootReceiverEnabled(applicationContext)
        KeepAliveScheduler.ensureWatchdogScheduled(applicationContext)
        KeepAliveScheduler.startKeepAliveService(
            applicationContext,
            "accessibility-service-connected",
            recoverControlSession = true,
            force = true,
            allowNonInteractive = true
        )
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit
    override fun onInterrupt() = Unit

    companion object {
        private const val TAG = "XJCamAccessibility"
    }
}

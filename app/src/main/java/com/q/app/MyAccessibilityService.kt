package com.q.app

import android.accessibilityservice.AccessibilityService
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import com.q.app.fastvoice.CommandRegistry
import com.q.app.fastvoice.FastAccessibilityActuator
import com.q.app.fastvoice.FastVoiceService
import com.q.app.fastvoice.TeachOverlayController

class MyAccessibilityService : AccessibilityService() {

    companion object {
        private const val TAG = "Q"
        @Volatile var instance: MyAccessibilityService? = null
        @Volatile var isRunning: Boolean = false
        @Volatile var lastPackage: String = "(none)"
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        isRunning = true
        val warmCtx = applicationContext
        Thread({ CommandRegistry.init(warmCtx) }, "QWarm").start()
        TeachOverlayController.attach(this)
        Log.i(TAG, "AccessibilityService connected -> starting unified voice + always-visible overlay")
        FastVoiceService.startSafely(this)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val pkg = event?.packageName?.toString()
        if (!pkg.isNullOrBlank()) lastPackage = pkg
        // Suppress background DOM Binder scrapes during live batch replay to prevent IPC contention
        if (!FastAccessibilityActuator.isBatchRunning) {
            FastAccessibilityActuator.warmHotDomAsync(force = false)
        }
    }

    override fun onInterrupt() {
        Log.w(TAG, "AccessibilityService interrupted")
    }

    override fun onDestroy() {
        super.onDestroy()
        TeachOverlayController.onAccessibilityDisconnected()
        if (instance === this) instance = null
        isRunning = false
    }
}
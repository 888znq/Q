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
        private const val TAG = "QUnifiedA11y"
        @Volatile var instance: MyAccessibilityService? = null
        @Volatile var isRunning: Boolean = false
        @Volatile var lastPackage: String = "(none)"
        @Volatile var lastEventEpochMs: Long = 0L
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        isRunning = true
        lastEventEpochMs = System.currentTimeMillis()
        Log.i(TAG, "Unified AccessibilityService connected (Hawkeye + Bare-Metal FastVoice)")

        val warmCtx = applicationContext
        Thread({ CommandRegistry.init(warmCtx) }, "QWarm").start()
        TeachOverlayController.attach(this)
        if (!MainActivity.isIdeModeActive) {
            FastVoiceService.startSafely(this)
        }

        HawkeyeEngine.ensureRunning(warmCtx)
        HawkeyeEngine.ingestLocal("OK", "L1", "P04", "E05", "S1", null, "Unified AccessibilityService online (Hot-DOM + FastVoice armed)")
        HawkeyeDomCache.warmHotDomAsync(force = true)
        if (HawkeyeEngine.isHudEnabled(warmCtx)) {
            HawkeyeOverlay.showDot(warmCtx)
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val pkg = event.packageName?.toString()
        if (!pkg.isNullOrBlank()) lastPackage = pkg
        lastEventEpochMs = System.currentTimeMillis()

        // Suppress background DOM Binder scrapes during live macro batch replay to prevent IPC contention
        if (!FastAccessibilityActuator.isBatchRunning) {
            FastAccessibilityActuator.warmHotDomAsync(force = false)
            HawkeyeDomCache.warmHotDomAsync(force = false)
        }

        val txt = event.text.joinToString(" ") { it?.toString().orEmpty() }.orEmpty().trim()
        if (txt.isNotBlank()) {
            val low = txt.lowercase()
            if (low.contains("keeps stopping") || low.contains("isn't responding") || low.contains("has stopped")) {
                HawkeyeEngine.reportFrontendFault(
                    "OS_CRASH",
                    "OS Crash / ANR Dialog ($pkg)",
                    txt.take(160),
                    HawkeyeDomCache.lastDomSnapshot?.neuralDump?.take(800).orEmpty()
                )
            }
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
        HawkeyeOverlay.hideDomBoxes()
        HawkeyeEngine.ingestLocal("DRIFT", "L1", "P04", "E05", "S1", null, "AccessibilityService disconnected")
    }
}
package com.q.app.fastvoice

import android.content.Context
import android.content.Intent
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Bare-Metal Hardware & App Intent Pre-Warmer (0% TFLite, 0% CNN, 0% disk I/O).
 * Keeps CameraManager, torchCameraId, torchState and launcher Intents hot in RAM for 1-4ms execution.
 */
object CommandRegistry {

    private const val TAG = "HotCache"
    private val writeLock = Any()
    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile private var initialized = false

    @Volatile var cameraManager: CameraManager? = null
        private set
    @Volatile var torchCameraId: String? = null
        private set
    @Volatile var torchState: Boolean = false
    val preWarmedAppIntents = ConcurrentHashMap<String, Intent>()
    val installedAppLabels = ConcurrentHashMap<String, String>() // labelLower -> packageName

    fun init(context: Context) {
        val c = context.applicationContext
        if (initialized) return
        synchronized(writeLock) {
            if (initialized) return
            warmHardwareAndApps(c)
            initialized = true
        }
    }

    fun warmHardwareAndApps(ctx: Context) {
        runCatching {
            val cm = ctx.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
            cameraManager = cm
            if (cm != null) {
                var picked: String? = null
                for (id in cm.cameraIdList) {
                    val chars = cm.getCameraCharacteristics(id)
                    val hasFlash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                    val lens = chars.get(CameraCharacteristics.LENS_FACING)
                    if (hasFlash && lens == CameraCharacteristics.LENS_FACING_BACK) {
                        picked = id
                        break
                    }
                    if (hasFlash && picked == null) picked = id
                }
                torchCameraId = picked
                cm.registerTorchCallback(object : CameraManager.TorchCallback() {
                    override fun onTorchModeChanged(cameraId: String, enabled: Boolean) {
                        if (cameraId == torchCameraId) torchState = enabled
                    }
                }, mainHandler)
            }
        }.onFailure { Log.w(TAG, "Torch pre-warm warning: ${it.message}") }

        refreshPreWarmedApps(ctx)
    }

    fun refreshPreWarmedApps(ctx: Context) {
        runCatching {
            val pm = ctx.packageManager
            val query = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val resolved = pm.queryIntentActivities(query, 0)
            val nextIntents = HashMap<String, Intent>(resolved.size * 2)
            val nextLabels = HashMap<String, String>(resolved.size * 2)
            for (ri in resolved) {
                val ai = ri.activityInfo ?: continue
                val pkg = ai.packageName ?: continue
                val label = ri.loadLabel(pm)?.toString()?.trim().orEmpty()
                val launch = Intent(Intent.ACTION_MAIN)
                    .addCategory(Intent.CATEGORY_LAUNCHER)
                    .setClassName(pkg, ai.name)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
                nextIntents.putIfAbsent(pkg.lowercase(Locale.US), launch)
                if (label.isNotEmpty()) {
                    val low = label.lowercase(Locale.US)
                    nextIntents[low] = launch
                    nextLabels[low] = pkg
                }
            }
            preWarmedAppIntents.keys.retainAll(nextIntents.keys)
            preWarmedAppIntents.putAll(nextIntents)
            installedAppLabels.keys.retainAll(nextLabels.keys)
            installedAppLabels.putAll(nextLabels)
            Log.i(TAG, "Pre-warmed ${installedAppLabels.size} launcher intents + torchId=$torchCameraId")
        }.onFailure { Log.w(TAG, "App intent pre-warm warning: ${it.message}") }
    }

    fun resolvePreWarmedIntent(query: String): Intent? {
        val q = query.trim().lowercase(Locale.US)
        if (q.isEmpty()) return null
        preWarmedAppIntents[q]?.let { return Intent(it) }
        val hitKey = installedAppLabels.keys.firstOrNull { it.startsWith(q) || it.contains(q) }
        if (hitKey != null) preWarmedAppIntents[hitKey]?.let { return Intent(it) }
        return null
    }
}
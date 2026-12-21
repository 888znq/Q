package com.q.app.projectq

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import com.q.app.fastvoice.ShizukuShell
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

object QAutoUpdater {

    private const val TAG = "QAutoUpdater"
    private const val PREFS_NAME = "q_auto_ota"
    private const val KEY_ENABLED = "auto_ota_enabled"
    private const val KEY_LAST_VER = "last_attempted_ver"
    private const val KEY_LAST_AT = "last_attempted_at"
    private const val POLL_INTERVAL_MS = 5_000L
    private const val RETRY_COOLDOWN_MS = 90_000L

    private val started = AtomicBoolean(false)
    private val busy = AtomicBoolean(false)
    @Volatile private var appCtx: Context? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .callTimeout(15, TimeUnit.SECONDS)
        .build()

    fun isEnabled(context: Context): Boolean =
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_ENABLED, true)

    fun setEnabled(context: Context, enabled: Boolean) {
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_ENABLED, enabled)
            .apply()
    }

    fun start(context: Context) {
        appCtx = context.applicationContext
        if (!started.compareAndSet(false, true)) return
        val t = Thread({
            Log.i(TAG, "Auto-OTA watcher started (5s Firebase beacon poll)")
            // Brief startup grace so Shizuku binder warms up cleanly
            runCatching { Thread.sleep(2500L) }
            while (started.get()) {
                val ctx = appCtx
                if (ctx != null && isEnabled(ctx)) {
                    runCatching { pollOnce(ctx) }
                        .onFailure { Log.w(TAG, "Poll error: ${it.message}") }
                }
                runCatching { Thread.sleep(POLL_INTERVAL_MS) }
            }
        }, "QAutoUpdater").apply { isDaemon = true }
        t.start()
    }

    fun kickNow(context: Context) {
        appCtx = context.applicationContext
        if (!started.get()) {
            start(context)
            return
        }
        Thread({
            val ctx = appCtx ?: return@Thread
            if (isEnabled(ctx)) {
                runCatching { pollOnce(ctx) }
            }
        }, "QAutoUpdaterKick").apply { isDaemon = true; start() }
    }

    fun notifyReopened(context: Context) {
        val (code, name) = getInstalledVersion(context)
        mainHandler.post {
            Toast.makeText(
                context.applicationContext,
                "Q updated to v$name (#$code)",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun getInstalledVersion(context: Context): Pair<Long, String> {
        return runCatching {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            val code = if (Build.VERSION.SDK_INT >= 28) {
                info.longVersionCode
            } else {
                @Suppress("DEPRECATION")
                info.versionCode.toLong()
            }
            code to (info.versionName ?: "")
        }.getOrDefault(0L to "")
    }

    private fun pollOnce(context: Context) {
        if (!busy.compareAndSet(false, true)) return
        try {
            val (instCode, instName) = getInstalledVersion(context)
            val url = "${QConst.FIREBASE_FALLBACK_URL}/q_ota/latest.json?t=${System.currentTimeMillis()}"
            val req = Request.Builder()
                .url(url)
                .header("Cache-Control", "no-cache")
                .header("User-Agent", QConst.USER_AGENT)
                .get()
                .build()

            val body = httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return
                resp.body?.string().orEmpty().trim()
            }
            if (body.isEmpty() || body == "null") return

            val json = JSONObject(body)
            val remoteCode = json.optLong("versionCode", 0L)
            val remoteName = json.optString("versionName", "")
            val apkUrl = json.optString("apkUrl", "")
            val size = json.optLong("size", -1L)

            if (remoteCode <= instCode || apkUrl.isBlank()) return

            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val lastAttemptVer = prefs.getLong(KEY_LAST_VER, 0L)
            val lastAttemptAt = prefs.getLong(KEY_LAST_AT, 0L)
            val now = System.currentTimeMillis()
            if (lastAttemptVer == remoteCode && (now - lastAttemptAt) < RETRY_COOLDOWN_MS) {
                return
            }

            if (!ShizukuShell.isReady()) {
                Log.w(TAG, "Update v$remoteName (#$remoteCode) ready, waiting for Shizuku permission")
                return
            }

            prefs.edit()
                .putLong(KEY_LAST_VER, remoteCode)
                .putLong(KEY_LAST_AT, now)
                .apply()

            Log.i(TAG, "New build detected: #$instCode -> #$remoteCode ($remoteName). Downloading...")
            mainHandler.post {
                Toast.makeText(
                    context.applicationContext,
                    "Q v$remoteName ready — updating silently...",
                    Toast.LENGTH_SHORT
                ).show()
            }

            val rel = QReleaseInfo(
                ok = true,
                installedVerCode = instCode,
                installedVerName = instName,
                latestVerCode = remoteCode,
                latestVerName = remoteName,
                downloadUrl = apkUrl,
                assetSize = size,
                error = ""
            )
            val result = QNet.downloadAndInstallViaShizuku(context, rel)
            Log.i(TAG, "Silent install dispatch result: $result")
            if (result != "INSTALLING_DETACHED") {
                mainHandler.post {
                    Toast.makeText(
                        context.applicationContext,
                        "Q Auto-Update failed: $result",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        } finally {
            busy.set(false)
        }
    }
}
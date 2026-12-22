package com.q.app.projectq

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import com.q.app.fastvoice.ShizukuShell
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

object QAutoUpdater {

    private const val TAG = "QAutoUpdater"
    private const val PREFS_NAME = "q_auto_ota"
    private const val KEY_ENABLED = "auto_ota_enabled"
    private const val KEY_LAST_VER = "last_attempted_ver"
    private const val KEY_LAST_AT = "last_attempted_at"
    private const val KEY_HOT_THEME_REV = "hot_theme_rev"
    private const val KEY_HOT_UI_REV = "hot_ui_rev"
    private const val HOT_POLL_MS = 1_500L
    private const val OTA_EVERY_TICKS = 4
    private const val RETRY_COOLDOWN_MS = 90_000L

    private val started = AtomicBoolean(false)
    private val busyOta = AtomicBoolean(false)
    private val busyHot = AtomicBoolean(false)
    @Volatile private var appCtx: Context? = null
    @Volatile private var lastShizukuWarnAt = 0L

    private val mainHandler = Handler(Looper.getMainLooper())
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .callTimeout(12, TimeUnit.SECONDS)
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
        QHotTheme.init(context.applicationContext)
        if (!started.compareAndSet(false, true)) return
        val t = Thread({
            Log.i(TAG, "Auto-OTA (6s) + Hot-Cache (1.5s) watcher started")
            runCatching { Thread.sleep(1500L) }
            var tick = 0
            while (started.get()) {
                val ctx = appCtx
                if (ctx != null && isEnabled(ctx)) {
                    runCatching { pollHotCacheOnce(ctx) }
                        .onFailure { Log.w(TAG, "Hot-cache poll error: ${it.message}") }
                    if (tick % OTA_EVERY_TICKS == 0) {
                        runCatching { pollFullApkOnce(ctx) }
                            .onFailure { Log.w(TAG, "OTA poll error: ${it.message}") }
                    }
                    tick++
                }
                runCatching { Thread.sleep(HOT_POLL_MS) }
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
                runCatching { pollHotCacheOnce(ctx) }
                runCatching { pollFullApkOnce(ctx) }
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

    private fun fetchJsonText(path: String): String? {
        val url = "${QConst.FIREBASE_FALLBACK_URL}/$path?t=${System.currentTimeMillis()}"
        val req = Request.Builder()
            .url(url)
            .header("Cache-Control", "no-cache")
            .header("User-Agent", QConst.USER_AGENT)
            .get()
            .build()
        return httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return null
            val body = resp.body?.string().orEmpty().trim()
            if (body.isEmpty() || body == "null") null else body
        }
    }

    private fun pollHotCacheOnce(context: Context) {
        if (!busyHot.compareAndSet(false, true)) return
        try {
            val rawMeta = fetchJsonText("q_hot/meta.json") ?: return
            val meta = JSONObject(rawMeta)
            runCatching { QHotUi.pull(context, meta.optString("cfg")) }
            val remoteThemeRev = meta.optLong("themeRev", 0L)
            val remoteUiRev = meta.optLong("uiRev", 0L)
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

            if (remoteThemeRev > prefs.getLong(KEY_HOT_THEME_REV, 0L)) {
                val rawTheme = fetchJsonText("q_hot/theme.json")
                if (!rawTheme.isNullOrBlank() && QHotTheme.saveAndApply(context, rawTheme)) {
                    prefs.edit().putLong(KEY_HOT_THEME_REV, remoteThemeRev).apply()
                    Log.i(TAG, "Applied hot-cache theme rev=$remoteThemeRev")
                    mainHandler.post {
                        Toast.makeText(
                            context.applicationContext,
                            "Q Hot-Theme applied!",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            }

            if (remoteUiRev > prefs.getLong(KEY_HOT_UI_REV, 0L)) {
                val rawUi = fetchJsonText("q_hot/ui.json")
                if (!rawUi.isNullOrBlank()) {
                    val obj = runCatching { JSONObject(rawUi) }.getOrNull()
                    if (obj != null) {
                        val uiDir = File(context.applicationContext.filesDir, "q_hot/ui")
                        uiDir.mkdirs()
                        val keys = obj.keys()
                        while (keys.hasNext()) {
                            val k = keys.next()
                            val cleanName = k.replace("__SLASH__", "/").replace("__DOT__", ".").replace("..", "").trimStart('/')
                            val content = obj.optString(k, "")
                            if (cleanName.isNotEmpty() && content.isNotEmpty()) {
                                val outFile = File(uiDir, cleanName)
                                outFile.parentFile?.mkdirs()
                                outFile.writeText(content, Charsets.UTF_8)
                            }
                        }
                        prefs.edit().putLong(KEY_HOT_UI_REV, remoteUiRev).apply()
                        Log.i(TAG, "Cached hot-UI assets rev=$remoteUiRev")
                    }
                }
            }
        } finally {
            busyHot.set(false)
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

    private fun pollFullApkOnce(context: Context) {
        if (!busyOta.compareAndSet(false, true)) return
        try {
            val (instCode, instName) = getInstalledVersion(context)
            val body = fetchJsonText("q_ota/latest.json") ?: return
            val json = JSONObject(body)
            val remoteCode = json.optLong("versionCode", 0L)
            val remoteName = json.optString("versionName", "")
            val apkUrl = json.optString("apkUrl", "")
            val size = json.optLong("size", -1L)

            if (remoteCode <= instCode || apkUrl.isBlank()) return
            // Install only APKs from this repo's releases, whatever the database says.
            val trusted = "https://github.com/888znq/Q/releases/download/"
            if (apkUrl.toHttpUrlOrNull()?.toString()?.startsWith(trusted) != true) return

            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val lastAttemptVer = prefs.getLong(KEY_LAST_VER, 0L)
            val lastAttemptAt = prefs.getLong(KEY_LAST_AT, 0L)
            val now = System.currentTimeMillis()
            if (lastAttemptVer == remoteCode && (now - lastAttemptAt) < RETRY_COOLDOWN_MS) {
                return
            }
            if (!ShizukuShell.isReady()) {
                Log.w(TAG, "Update v$remoteName (#$remoteCode) ready, waiting for Shizuku permission")
                if (now - lastShizukuWarnAt > 300_000L) {
                    lastShizukuWarnAt = now
                    mainHandler.post {
                        Toast.makeText(
                            context.applicationContext,
                            "Q v$remoteName ready - start Shizuku to auto-install",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
                return
            }

            prefs.edit()
                .putLong(KEY_LAST_VER, remoteCode)
                .putLong(KEY_LAST_AT, now)
                .apply()

            Log.i(TAG, "New APK build detected: #$instCode -> #$remoteCode ($remoteName). Downloading...")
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
            busyOta.set(false)
        }
    }
}
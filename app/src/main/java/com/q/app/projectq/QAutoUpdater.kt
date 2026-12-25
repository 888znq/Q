package com.q.app.projectq

import android.content.Context
import android.content.pm.PackageManager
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
import java.io.FileOutputStream
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

object QAutoUpdater {

    private const val TAG = "QAutoUpdater"
    private const val FIREBASE_URL = "https://system-data-bf026-default-rtdb.asia-southeast1.firebasedatabase.app"
    private const val TRUSTED_APK_PREFIX = "https://github.com/888znq/Q/releases/download/"
    private const val USER_AGENT = "QQ/1"
    private const val PREFS_NAME = "q_auto_ota"
    private const val KEY_ENABLED = "auto_ota_enabled"
    private const val KEY_LAST_VER = "last_attempted_ver"
    private const val KEY_LAST_AT = "last_attempted_at"
    private const val KEY_HOT_THEME_REV = "hot_theme_rev"
    private const val HOT_POLL_MS = 1_500L
    private const val OTA_EVERY_TICKS = 4
    private const val RETRY_COOLDOWN_MS = 60_000L

    private val started = AtomicBoolean(false)
    private val busyOta = AtomicBoolean(false)
    private val busyHot = AtomicBoolean(false)
    @Volatile private var appCtx: Context? = null
    @Volatile private var lastShizukuWarnAt = 0L

    private val mainHandler = Handler(Looper.getMainLooper())
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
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
        QHotTheme.init(context.applicationContext)
        if (!started.compareAndSet(false, true)) return
        Thread({
            Log.i(TAG, "Auto-OTA (6s) + Hot-Cache (1.5s) watcher started")
            runCatching { Thread.sleep(1200L) }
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
        }, "QAutoUpdater").apply { isDaemon = true; start() }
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
                    .onFailure { Log.w(TAG, "Kick hot error: ${it.message}") }
                runCatching { pollFullApkOnce(ctx) }
                    .onFailure { Log.w(TAG, "Kick OTA error: ${it.message}") }
            }
        }, "QAutoUpdaterKick").apply { isDaemon = true; start() }
    }

    fun notifyReopened(context: Context) {
        val (code, name) = getInstalledVersion(context)
        Log.i(TAG, "OTA_REOPENED v$name (#$code)")
        com.q.app.DevHubClient.emitThirdEyeAsync("OK", "L5", "P24", "E10", "S6", null, "Shizuku OTA updated Q to v$name (#$code)")
        mainHandler.post {
            Toast.makeText(
                context.applicationContext,
                "Q updated to v$name (#$code)",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    @Suppress("DEPRECATION")
    fun getInstalledVersion(context: Context): Pair<Long, String> {
        return runCatching {
            val pm = context.packageManager
            val info = if (Build.VERSION.SDK_INT >= 33) {
                pm.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(0L))
            } else {
                pm.getPackageInfo(context.packageName, 0)
            }
            val code = if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()
            code to (info.versionName ?: "")
        }.getOrDefault(0L to "")
    }

    private fun fetchJsonText(path: String): String? {
        val url = "$FIREBASE_URL/$path?t=${System.currentTimeMillis()}"
        val req = Request.Builder()
            .url(url)
            .header("Cache-Control", "no-cache")
            .header("User-Agent", USER_AGENT)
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
                .onFailure { Log.w(TAG, "QHotUi pull error: ${it.message}") }

            val remoteThemeRev = meta.optLong("themeRev", 0L)
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            if (remoteThemeRev > prefs.getLong(KEY_HOT_THEME_REV, 0L)) {
                val rawTheme = fetchJsonText("q_hot/theme.json")
                if (!rawTheme.isNullOrBlank() && QHotTheme.saveAndApply(context, rawTheme)) {
                    prefs.edit().putLong(KEY_HOT_THEME_REV, remoteThemeRev).apply()
                    Log.i(TAG, "Applied hot-cache theme rev=$remoteThemeRev bg=${QHotTheme.bgHex()}")
                    mainHandler.post {
                        Toast.makeText(
                            context.applicationContext,
                            "Q Hot-Theme applied!",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            }
        } finally {
            busyHot.set(false)
        }
    }

    private fun pollFullApkOnce(context: Context) {
        if (!busyOta.compareAndSet(false, true)) return
        try {
            val (instCode, _) = getInstalledVersion(context)
            val body = fetchJsonText("q_ota/latest.json") ?: return
            val json = JSONObject(body)
            val remoteCode = json.optLong("versionCode", 0L)
            val remoteName = json.optString("versionName", "")
            val apkUrl = json.optString("apkUrl", "")
            val size = json.optLong("size", -1L)

            if (remoteCode <= instCode || apkUrl.isBlank()) return
            if (apkUrl.toHttpUrlOrNull()?.toString()?.startsWith(TRUSTED_APK_PREFIX) != true) return

            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val lastAttemptVer = prefs.getLong(KEY_LAST_VER, 0L)
            val lastAttemptAt = prefs.getLong(KEY_LAST_AT, 0L)
            val now = System.currentTimeMillis()
            if (lastAttemptVer == remoteCode && (now - lastAttemptAt) < RETRY_COOLDOWN_MS) return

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
                    "Q v$remoteName (#$remoteCode) ready - silent updating...",
                    Toast.LENGTH_SHORT
                ).show()
            }

            val result = downloadAndInstallViaShizuku(context, apkUrl, size)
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

    fun downloadAndInstallViaShizuku(context: Context, apkUrl: String, expectedSize: Long): String {
        if (!ShizukuShell.isReady()) return "SHIZUKU NOT READY"
        val updatesDir = File(context.cacheDir, "updates").apply { mkdirs() }
        val apkFile = File(updatesDir, "app-release.apk")
        val dlClient = httpClient.newBuilder()
            .callTimeout(180, TimeUnit.SECONDS)
            .readTimeout(180, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
        val req = Request.Builder()
            .url(apkUrl)
            .header("User-Agent", USER_AGENT)
            .get()
            .build()
        val dlError = runCatching {
            dlClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return "Download failed (HTTP ${resp.code})"
                val stream = resp.body?.byteStream() ?: return "Empty download body"
                FileOutputStream(apkFile).use { out ->
                    val buf = ByteArray(16384)
                    while (true) {
                        val r = stream.read(buf)
                        if (r <= 0) break
                        out.write(buf, 0, r)
                    }
                }
            }
            ""
        }.getOrElse { it.message ?: "Download IO error" }
        if (dlError.isNotEmpty()) return dlError

        if (expectedSize > 0L && apkFile.length() != expectedSize) {
            return String.format(Locale.US, "Download size mismatch (%d != %d)", apkFile.length(), expectedSize)
        }
        Log.i(TAG, "Downloaded APK (${apkFile.length()} bytes). Staging to /data/local/tmp...")

        val tmpApk = "/data/local/tmp/q-update.apk"
        val tmpScript = "/data/local/tmp/q-ota.sh"
        val (staged, stageErr) = ShizukuShell.streamFileToPath(apkFile, tmpApk, "644")
        runCatching { apkFile.delete() }
        if (!staged) return "Stage failed: $stageErr"

        val pkg = context.packageName
        val launcher = "$pkg/.MainActivity"
        val script = """
            #!/system/bin/sh
            trap '' HUP TERM INT
            LOG=/data/local/tmp/q-ota.log
            echo "=== Q OTA $(date) ===" > "${'$'}LOG"
            sleep 1
            SZ=$(wc -c < $tmpApk | tr -dc '0-9')
            if cmd package install -r -g -i com.android.shell -S "${'$'}SZ" < $tmpApk >> "${'$'}LOG" 2>&1 \
               || pm install -r -g $tmpApk </dev/null >> "${'$'}LOG" 2>&1 \
               || pm install -r $tmpApk </dev/null >> "${'$'}LOG" 2>&1; then
              echo "INSTALL_OK" >> "${'$'}LOG"
              sleep 1
              am start --user 0 -W -n $launcher -f 0x10008000 --ez ota_reopened true >> "${'$'}LOG" 2>&1 \
                || (sleep 2 && am start --user 0 -n $launcher -f 0x10008000 --ez ota_reopened true >> "${'$'}LOG" 2>&1) \
                || monkey -p $pkg -c android.intent.category.LAUNCHER 1 >> "${'$'}LOG" 2>&1
            else
              echo "INSTALL_FAIL" >> "${'$'}LOG"
            fi
            rm -f $tmpApk $tmpScript
        """.trimIndent() + "\n"

        val (wroteScript, scriptErr) = ShizukuShell.writeBytesToPath(
            script.toByteArray(Charsets.UTF_8),
            tmpScript,
            "755"
        )
        if (!wroteScript) return "Script stage failed: $scriptErr"

        return if (ShizukuShell.launchDetachedScript(tmpScript)) {
            "INSTALLING_DETACHED"
        } else {
            "DETACH LAUNCH FAILED"
        }
    }
}
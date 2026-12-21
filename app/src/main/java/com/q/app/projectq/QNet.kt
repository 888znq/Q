package com.q.app.projectq

import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.os.Build
import android.util.Log
import com.q.app.fastvoice.ShizukuShell
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.concurrent.TimeUnit

data class QSyncReport(
    val ok: Boolean,
    val sent: Int,
    val failed: Int,
    val denied: Boolean,
    val lastError: String
)

data class QReleaseInfo(
    val ok: Boolean,
    val installedVerCode: Long,
    val installedVerName: String,
    val latestVerCode: Long,
    val latestVerName: String,
    val downloadUrl: String,
    val assetSize: Long,
    val error: String
) {
    val updateAvailable: Boolean get() = ok && latestVerCode > installedVerCode && downloadUrl.isNotBlank()
}

object QNet {
    private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
        private val DB_URL_REGEX = Regex("databaseURL:\\s*\"([^\"]+)\"")

    private val VER_CODE_REGEX = Regex("""versionCode:(\d+)""")
    private val VER_NAME_REGEX = Regex("""versionName:(\S+)""")
    private val BACKOFF_MS = longArrayOf(1000L, 3000L, 7000L)

    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    @Volatile
    private var cachedBaseUrl: String? = null

    fun cancelAll() {
        runCatching { client.dispatcher.cancelAll() }
    }

    fun isNetworkAvailable(context: Context): Boolean = runCatching {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false
        cm.activeNetwork != null
    }.getOrDefault(false)

    private fun resolveFirebaseBaseUrl(context: Context): String {
        cachedBaseUrl?.let { return it }
        val extracted = runCatching {
            val js = context.assets.open("ui/firebase-config.js")
                .bufferedReader(Charsets.UTF_8).use { it.readText() }
            DB_URL_REGEX.find(js)?.groupValues?.get(1)
        }.getOrNull()
        val url = (extracted ?: QConst.FIREBASE_FALLBACK_URL).trimEnd('/')
        cachedBaseUrl = url
        return url
    }

    private data class PutOutcome(val ok: Boolean, val denied: Boolean, val error: String)

    private fun putJsonWithRetry(url: String, jsonBody: String): PutOutcome {
        var lastErr = ""
        for (attempt in 0 until 3) {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", QConst.USER_AGENT)
                .put(jsonBody.toRequestBody(JSON_MEDIA))
                .build()
            val outcome = runCatching {
                client.newCall(req).execute().use { resp ->
                    val code = resp.code
                    when {
                        code in 200..299 -> PutOutcome(true, false, "")
                        code == 401 || code == 403 -> PutOutcome(
                            false,
                            true,
                            "FIREBASE DENIED — database rules block project_q_builder"
                        )
                        code == 429 || code in 500..599 -> PutOutcome(false, false, "HTTP $code")
                        else -> PutOutcome(false, false, "NO_RETRY:HTTP $code")
                    }
                }
            }.getOrElse { err ->
                PutOutcome(false, false, err.message ?: "IO error")
            }
            if (outcome.ok || outcome.denied) return outcome
            if (outcome.error.startsWith("NO_RETRY:")) {
                return PutOutcome(false, false, outcome.error.removePrefix("NO_RETRY:"))
            }
            lastErr = outcome.error
            if (attempt < 2) {
                try {
                    Thread.sleep(BACKOFF_MS[attempt])
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return PutOutcome(false, false, "cancelled")
                }
            }
        }
        return PutOutcome(false, false, lastErr.ifBlank { "sync failed" })
    }

    fun sync(
        context: Context,
        state: QState,
        masterInfo: QMasterInfo?,
        forceAllDone: Boolean
    ): QSyncReport {
        val base = "${resolveFirebaseBaseUrl(context)}/${QConst.FIREBASE_ROOT_NODE}"
        val idsToSend = LinkedHashSet<String>()
        idsToSend.addAll(state.dirtySync)
        if (forceAllDone) {
            for (p in state.plan) {
                if (state.slices[p.id]?.status == QSliceStatus.DONE) {
                    idsToSend.add(p.id)
                }
            }
        }

        var sent = 0
        var failed = 0
        var denied = false
        var lastError = ""

        // 1. Upload slices/<id> first
        for (id in idsToSend) {
            val rec = state.slices[id] ?: continue
            val body = QStore.readSliceBody(context, id)
            val safeKey = QCatalog.sanitizeFirebaseKey(id)
            val sliceJson = JSONObject().apply {
                put("status", rec.status.name)
                put("rev", rec.rev)
                put("lines", rec.lines)
                put("bytes", rec.bytes)
                put("sha256", rec.sha256)
                put("summary", rec.summary)
                put("defines", JSONArray(rec.defines))
                put("acceptedAt", rec.acceptedAt)
                put("override", rec.overrideUsed)
                put("body", body)
            }
            val out = putJsonWithRetry("$base/slices/$safeKey.json", sliceJson.toString())
            if (out.ok) {
                sent++
                state.slices[id] = rec.copy(syncedAt = System.currentTimeMillis())
                state.dirtySync.remove(id)
            } else {
                failed++
                lastError = out.error
                if (out.denied) {
                    denied = true
                    break
                }
            }
        }

        QStore.saveState(context, state)
        if (denied) {
            return QSyncReport(false, sent, failed, true, lastError)
        }

        // 2. Upload plan.json
        val planObj = JSONObject()
        for (p in state.plan) {
            val safeKey = QCatalog.sanitizeFirebaseKey(p.id)
            planObj.put(safeKey, JSONObject().apply {
                put("order", p.order)
                put("title", p.title)
                put("srcStart", p.srcStart)
                put("srcEnd", p.srcEnd)
                put("srcSha", p.srcSha)
            })
        }
        val planOut = putJsonWithRetry("$base/plan.json", planObj.toString())
        if (planOut.ok) sent++ else {
            failed++
            lastError = planOut.error
            if (planOut.denied) return QSyncReport(false, sent, failed, true, lastError)
        }

        // 3. Upload meta.json
        val agg = QStore.aggregates(state)
        val (_, appVerName) = getInstalledVersion(context)
        val metaObj = JSONObject().apply {
            put("schema", 1)
            put("constSha", state.constSha)
            put("total", agg.total)
            put("done", agg.done)
            put("percent", agg.percent)
            put("lines", agg.lines)
            put("bytes", agg.bytes)
            put("nextSliceId", agg.nextSliceId ?: "")
            put("updatedAt", System.currentTimeMillis())
            put("device", "${Build.MANUFACTURER} ${Build.MODEL}")
            put("appVersion", appVerName)
        }
        val metaOut = putJsonWithRetry("$base/meta.json", metaObj.toString())
        if (metaOut.ok) sent++ else {
            failed++
            lastError = metaOut.error
            if (metaOut.denied) return QSyncReport(false, sent, failed, true, lastError)
        }

        // 4. Upload master.json (metadata only)
        if (masterInfo != null) {
            val masterObj = JSONObject().apply {
                put("sha256", masterInfo.sha256)
                put("lines", masterInfo.lines)
                put("bytes", masterInfo.bytes)
                put("updatedAt", System.currentTimeMillis())
            }
            val mOut = putJsonWithRetry("$base/master.json", masterObj.toString())
            if (mOut.ok) sent++ else {
                failed++
                lastError = mOut.error
                if (mOut.denied) return QSyncReport(false, sent, failed, true, lastError)
            }
        }

        return QSyncReport(failed == 0, sent, failed, false, lastError)
    }

    fun logEventBestEffort(context: Context, event: String, sliceId: String, codes: List<String>) {
        runCatching {
            val ts = System.currentTimeMillis()
            val base = "${resolveFirebaseBaseUrl(context)}/${QConst.FIREBASE_ROOT_NODE}"
            val payload = JSONObject().apply {
                put("event", event)
                put("sliceId", sliceId)
                put("codes", JSONArray(codes))
                put("ts", ts)
            }
            val req = Request.Builder()
                .url("$base/log/$ts.json")
                .header("User-Agent", QConst.USER_AGENT)
                .put(payload.toString().toRequestBody(JSON_MEDIA))
                .build()
            client.newCall(req).execute().close()
        }.onFailure {
            Log.w(QConst.TAG, "Best-effort log failed: ${it.message}")
        }
    }

    @Suppress("DEPRECATION")
    fun getInstalledVersion(context: Context): Pair<Long, String> {
        return runCatching {
            val pm = context.packageManager
            val pi = if (Build.VERSION.SDK_INT >= 33) {
                pm.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(0L))
            } else {
                pm.getPackageInfo(context.packageName, 0)
            }
            val code = if (Build.VERSION.SDK_INT >= 28) pi.longVersionCode else pi.versionCode.toLong()
            code to (pi.versionName ?: "")
        }.getOrDefault(0L to "")
    }

    fun checkLatestRelease(context: Context): QReleaseInfo {
        val (instCode, instName) = getInstalledVersion(context)
        val req = Request.Builder()
            .url(QConst.GITHUB_RELEASE_API)
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", QConst.USER_AGENT)
            .get()
            .build()
        return runCatching {
            client.newCall(req).execute().use { resp ->
                when (resp.code) {
                    200 -> {
                        val raw = resp.body?.string().orEmpty()
                        val json = JSONObject(raw)
                        val body = json.optString("body", "")
                        val verCode = VER_CODE_REGEX.find(body)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
                        val verName = VER_NAME_REGEX.find(body)?.groupValues?.get(1) ?: ""
                        var dlUrl = ""
                        var size = -1L
                        val assets = json.optJSONArray("assets")
                        if (assets != null) {
                            for (i in 0 until assets.length()) {
                                val a = assets.optJSONObject(i) ?: continue
                                if (a.optString("name", "") == QConst.RELEASE_APK_NAME) {
                                    dlUrl = a.optString("browser_download_url", "")
                                    size = a.optLong("size", -1L)
                                    break
                                }
                            }
                        }
                        QReleaseInfo(true, instCode, instName, verCode, verName, dlUrl, size, "")
                    }
                    404 -> QReleaseInfo(false, instCode, instName, 0L, "", "", -1L, "No \"latest\" release or repo is private (404)")
                    403, 429 -> QReleaseInfo(false, instCode, instName, 0L, "", "", -1L, "GitHub rate limit — try later (${resp.code})")
                    else -> QReleaseInfo(false, instCode, instName, 0L, "", "", -1L, "GitHub HTTP ${resp.code}")
                }
            }
        }.getOrElse { err ->
            QReleaseInfo(false, instCode, instName, 0L, "", "", -1L, err.message ?: "Network error")
        }
    }

    fun downloadAndInstallViaShizuku(context: Context, release: QReleaseInfo): String {
        if (!ShizukuShell.isReady()) return "SHIZUKU NOT READY"
        val updatesDir = File(context.cacheDir, "updates").apply { mkdirs() }
        val apkFile = File(updatesDir, QConst.RELEASE_APK_NAME)
        val dlClient = client.newBuilder()
            .callTimeout(180, TimeUnit.SECONDS)
            .readTimeout(180, TimeUnit.SECONDS)
            .build()
        val req = Request.Builder()
            .url(release.downloadUrl)
            .header("User-Agent", QConst.USER_AGENT)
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

        if (release.assetSize > 0L && apkFile.length() != release.assetSize) {
            return String.format(
                Locale.US,
                "Download size mismatch (%d != %d bytes)",
                apkFile.length(),
                release.assetSize
            )
        }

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

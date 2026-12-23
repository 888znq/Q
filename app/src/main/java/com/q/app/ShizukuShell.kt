package com.q.app

import android.content.Context
import android.content.pm.PackageManager
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuProvider

object ShizukuShell {
    const val SHIZUKU_PKG = "moe.shizuku.privileged.api"

    fun isManagerInstalled(ctx: Context): Boolean = runCatching {
        ctx.packageManager.getPackageInfo(SHIZUKU_PKG, 0)
        true
    }.getOrDefault(false)

    fun ensureBinder(ctx: Context) {
        if (!ping()) {
            runCatching { ShizukuProvider.requestBinderForNonProviderProcess(ctx.applicationContext) }
        }
    }

    fun ping(): Boolean = runCatching { Shizuku.pingBinder() }.getOrDefault(false)

    fun isReady(): Boolean = runCatching {
        Shizuku.pingBinder() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

    fun statusDetail(ctx: Context): String {
        if (!isManagerInstalled(ctx)) return "Shizuku app not installed"
        if (!ping()) return "Binder offline — start Shizuku server (ADB or Wireless Debug)"
        return if (isReady()) "ACTIVE (UID 2000 Shell)" else "Binder LIVE — tap toggle to Allow all the time"
    }

    private fun newShizukuProcess(cmd: Array<String>): Pair<java.lang.Process?, String?> {
        return try {
            val m = Shizuku::class.java.getDeclaredMethod(
                "newProcess",
                Array<String>::class.java,
                Array<String>::class.java,
                String::class.java
            )
            m.isAccessible = true
            val p = m.invoke(null, cmd, null, null) as? java.lang.Process
            if (p != null) p to null else null to "newProcess returned null"
        } catch (t: Throwable) {
            val cause = t.cause?.message ?: t.message ?: t.javaClass.simpleName
            null to "newProcess reflection error: $cause"
        }
    }

    fun runOutput(cmd: String, timeoutMs: Long = 5000L): Pair<Boolean, String> {
        if (!isReady()) return false to "Shizuku not ready"
        val (p, procErr) = newShizukuProcess(arrayOf("sh", "-c", cmd))
        if (p == null) return false to (procErr ?: "Shizuku proc failed")
        return runCatching {
            runCatching { p.outputStream.close() }
            val out = StringBuilder()
            val err = StringBuilder()
            val tOut = Thread {
                runCatching {
                    p.inputStream.bufferedReader().forEachLine {
                        if (out.length < 14000) out.append(it).append('\n')
                    }
                }
            }.apply { isDaemon = true; start() }
            val tErr = Thread {
                runCatching {
                    p.errorStream.bufferedReader().forEachLine {
                        if (err.length < 4000) err.append(it).append('\n')
                    }
                }
            }.apply { isDaemon = true; start() }

            var exitCode = -999
            val tWait = Thread {
                exitCode = runCatching { p.waitFor() }.getOrDefault(-998)
            }.apply { isDaemon = true; start() }

            tWait.join(timeoutMs)
            if (tWait.isAlive) {
                runCatching { p.destroy() }
                tOut.join(300)
                val partial = out.toString().trim()
                return partial.isNotBlank() to (partial.ifBlank { "Timed out after ${timeoutMs}ms" })
            }
            tOut.join(400)
            tErr.join(250)
            val outTxt = out.toString().trim()
            val errTxt = err.toString().trim()
            val text = outTxt.ifBlank { errTxt }
            (exitCode == 0 || outTxt.isNotBlank()) to text
        }.getOrElse { false to (it.message ?: "Shell error") }
    }

    fun grantAllOnDevice(pkg: String): Pair<Boolean, String> {
        if (!isReady()) return false to "Authorize Shizuku first"
        val script = buildString {
            val ops = listOf(
                "ACCESS_RESTRICTED_SETTINGS", "SYSTEM_ALERT_WINDOW", "GET_USAGE_STATS",
                "MANAGE_EXTERNAL_STORAGE", "REQUEST_INSTALL_PACKAGES", "WRITE_SETTINGS",
                "RUN_IN_BACKGROUND", "RUN_ANY_IN_BACKGROUND", "SCHEDULE_EXACT_ALARM",
                "ACCESS_NOTIFICATIONS", "WAKE_LOCK"
            )
            ops.forEach { append("appops set $pkg $it allow 2>/dev/null; ") }
            QPerms.allGrantableAndroidPerms().forEach { perm ->
                append("pm grant $pkg $perm 2>/dev/null; ")
            }
            append("dumpsys deviceidle whitelist +$pkg 2>/dev/null; ")
            append("cmd notification allow_listener $pkg/$pkg.QNotifyService 2>/dev/null; ")
            append("cmd notification allow_dnd $pkg 2>/dev/null; ")
            append("dpm set-active-admin $pkg/$pkg.QAdmin 2>/dev/null; ")
            append("CUR=$(settings get secure enabled_accessibility_services); ")
            append("SVC=$pkg/$pkg.MyAccessibilityService; ")
            append("case \"\$CUR\" in *\"\$SVC\"*) ;; ''|null) settings put secure enabled_accessibility_services \"\$SVC\" ;; *) settings put secure enabled_accessibility_services \"\$CUR:\$SVC\" ;; esac; ")
            append("settings put secure accessibility_enabled 1; ")
            append("echo SHIZUKU_GRANT_DONE")
        }
        return runOutput(script, timeoutMs = 10000L)
    }

    fun readRecentErrors(lines: Int = 20): String {
        if (!isReady()) return "[SHIZUKU OFFLINE] Start Shizuku to capture device logcat."
        val cmd = "logcat -d -t 90 '*:E' Hawkeye:I HawkeyeA11y:I DevHubClient:W PatchOrchestrator:D 2>&1 | grep -v HawkeyeTerm | tail -n $lines"
        val (ok, out) = runOutput(cmd, timeoutMs = 5000L)
        return when {
            ok && out.isNotBlank() -> "[SHIZUKU UID2000]\n$out"
            ok -> "[SHIZUKU UID2000]\n(no matching error/warning lines)"
                        else -> "[SHIZUKU ERR] $out"
                    }
                }
            }

            /** Silent self-update: wait for CI, download, verify, install through Shizuku. */
            object SelfUpdater {
                private const val REPO = "888znq/Q"
                private const val BEACON = "https://system-data-bf026-default-rtdb.asia-southeast1.firebasedatabase.app/q_ota/latest.json"
                private const val TMP = "/data/local/tmp/q-update.apk"
                private const val LOG = "/data/local/tmp/q-update.log"
                private const val BUILD_TIMEOUT_MS = 25 * 60_000L

                private val generation = java.util.concurrent.atomic.AtomicInteger(0)
                private val installLock = Any()

                // Mirrors paths-ignore in build-apk.yml: these commits never build.
                fun isBuildIgnored(path: String): Boolean =
                    path.endsWith(".md") || path == "app/src/main/assets/q_theme.json" ||
                        path == "app/src/main/assets/q_ui.json" ||
                        (path.startsWith("bench_report_") && path.endsWith(".txt"))

                fun start(ctx: Context, sha: String, isBusy: () -> Boolean, report: (String, Boolean) -> Unit) {
                    val gen = generation.incrementAndGet()
                    apkFile(ctx).delete()
                    kotlin.concurrent.thread(isDaemon = true) {
                        try {
                            check(sha.length >= 7) { "No commit SHA returned" }
                            val build = waitForBuild(sha, gen, report) ?: return@thread
                            report("Downloading update...", false)
                            val apk = apkFile(ctx)
                            val part = java.io.File(apk.parentFile, "q-part.apk")
                            open(build.first).inputStream.use { input ->
                                part.outputStream().use { input.copyTo(it) }
                            }
                            check(part.length() == build.second) { "Download incomplete or replaced" }
                            val name = ctx.packageManager.getPackageArchiveInfo(part.absolutePath, 0)?.versionName.orEmpty()
                            check(name.endsWith("+" + sha.take(7)) && isNewer(ctx, part)) {
                                "APK is not a newer build of ${sha.take(7)}"
                            }
                            if (gen != generation.get()) return@thread
                            check(part.renameTo(apk)) { "Could not save APK" }
                            install(ctx, isBusy, report)
                        } catch (e: Exception) {
                            if (gen == generation.get()) report("Update failed: ${e.message}", true)
                        }
                    }
                }

                fun retryPending(ctx: Context, isBusy: () -> Boolean, report: (String, Boolean) -> Unit) {
                    val apk = apkFile(ctx)
                    if (!apk.exists()) return
                    kotlin.concurrent.thread(isDaemon = true) {
                        try {
                            if (isNewer(ctx, apk)) install(ctx, isBusy, report) else apk.delete()
                        } catch (e: Exception) {
                            report("Update retry failed: ${e.message}", true)
                        }
                    }
                }

                private fun apkFile(ctx: Context) =
                    java.io.File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, "q-update.apk")

                private fun isNewer(ctx: Context, file: java.io.File): Boolean {
                    val next = ctx.packageManager.getPackageArchiveInfo(file.absolutePath, 0) ?: return false
                    val cur = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
                    return next.packageName == ctx.packageName &&
                        androidx.core.content.pm.PackageInfoCompat.getLongVersionCode(next) >
                        androidx.core.content.pm.PackageInfoCompat.getLongVersionCode(cur)
                }

                private fun open(url: String): java.net.HttpURLConnection {
                    val c = java.net.URL(url).openConnection() as java.net.HttpURLConnection
                    c.connectTimeout = 20_000
                    c.readTimeout = 60_000
                    val code = c.responseCode
                    check(code == 200) { "HTTP $code" }
                    return c
                }

                private fun get(url: String): String = open(url).inputStream.bufferedReader().use { it.readText() }

                private fun waitForBuild(sha: String, gen: Int, report: (String, Boolean) -> Unit): Pair<String, Long>? {
                    val deadline = System.currentTimeMillis() + BUILD_TIMEOUT_MS
                    var poll = 0
                    while (System.currentTimeMillis() < deadline) {
                        if (gen != generation.get()) return null
                        val b = runCatching { org.json.JSONObject(get("$BEACON?t=${System.currentTimeMillis()}")) }.getOrNull()
                        if (b != null && b.optString("sha").startsWith(sha)) return b.getString("apkUrl") to b.getLong("size")
                        poll++
                        if (poll % 4 == 0 && buildFailed(sha)) error("GitHub build failed or was cancelled (${sha.take(7)})")
                        report("Waiting for build ${sha.take(7)} (${poll / 4}m)...", false)
                        Thread.sleep(15_000L)
                    }
                    error("Build timed out (${sha.take(7)})")
                }

                private fun buildFailed(sha: String): Boolean = runCatching {
                    val runs = org.json.JSONObject(get("https://api.github.com/repos/$REPO/actions/runs?head_sha=$sha"))
                        .getJSONArray("workflow_runs")
                    (0 until runs.length()).map { runs.getJSONObject(it) }.any {
                        it.optString("name") == "Build Q APK" && it.optString("status") == "completed" &&
                            it.optString("conclusion") != "success"
                    }
                }.getOrDefault(false)

                private fun install(ctx: Context, isBusy: () -> Boolean, report: (String, Boolean) -> Unit) {
                    synchronized(installLock) {
                        while (isBusy()) Thread.sleep(3_000L)
                        val apk = apkFile(ctx)
                        if (!apk.exists()) return
                        var tries = 0
                        while (!ShizukuShell.isReady() && tries++ < 15) {
                            ShizukuShell.ensureBinder(ctx)
                            Thread.sleep(1_000L)
                        }
                        if (!ShizukuShell.isReady()) {
                            report("Update saved, not installed: ${ShizukuShell.statusDetail(ctx)}. Fix Shizuku, then reopen Q.", true)
                            return
                        }
                        report("Installing update, Q will restart...", false)
                        // Detached with setsid so it survives Q being killed by the install.
                        val cmd = "rm -f $LOG; cp '${apk.absolutePath}' $TMP && " +
                            "(setsid sh -c 'sleep 2; pm install -r $TMP > $LOG 2>&1; rm -f $TMP; " +
                            "am start -n ${ctx.packageName}/.MainActivity' </dev/null >/dev/null 2>&1 &) && echo STARTED"
                        val (_, out) = ShizukuShell.runOutput(cmd, 30_000L)
                        if (!out.contains("STARTED")) {
                            report("Install did not start: $out", true)
                            return
                        }
                        // One attempt only, so a bad APK cannot cause a restart loop.
                        apk.delete()
                        Thread.sleep(60_000L)
                        // Still alive here means Android did not replace the app.
                        report("Install failed: " + ShizukuShell.runOutput("cat $LOG").second.take(120), true)
                    }
                }
            }

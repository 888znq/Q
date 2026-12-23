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

package com.q.app

import android.net.Uri
import android.util.Log
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit
import kotlin.math.abs

object DevHubClient {
    private const val TAG = "DevHubClient"

    const val DEV_HUB_URL =
        "https://script.google.com/macros/s/AKfycbxnYLw-OoRaamVcb-ACFXOQ3ul3UdyJszbzHTEfiB-hY2sFHqLKLciT8dxTToP38lBK4w/exec"
    const val FFTBOT_RENDER_URL = "https://fftbot-8edi.onrender.com/"

    private val http = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    private fun getText(queryParams: Map<String, String>): String {
        val sb = StringBuilder(DEV_HUB_URL)
        var sep = '?'
        for ((k, v) in queryParams) {
            sb.append(sep).append(Uri.encode(k)).append('=').append(Uri.encode(v))
            sep = '&'
        }
        val url = sb.toString()
        val req = Request.Builder().url(url).get().build()
        http.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IllegalStateException("DEV_HUB GET HTTP ${resp.code}: ${body.take(180)}")
            }
            return body
        }
    }

    private fun postJson(payload: JSONObject): JSONObject {
        val media = "application/json; charset=utf-8".toMediaType()
        val body = payload.toString().toRequestBody(media)
        val req = Request.Builder().url(DEV_HUB_URL).post(body).build()
        http.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IllegalStateException("DEV_HUB POST HTTP ${resp.code}: ${raw.take(200)}")
            }
            return try {
                JSONObject(raw)
            } catch (e: Throwable) {
                Log.e(TAG, "Non-JSON response: ${raw.take(200)}")
                JSONObject().put("ok", false).put("error", "Non-JSON DEV_HUB response: ${raw.take(120)}")
            }
        }
    }

    fun fetchRawUrl(url: String): String? {
        return try {
            val req = Request.Builder().url(url).get().build()
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                resp.body?.string()
            }
        } catch (_: Throwable) {
            null
        }
    }

    fun fetchRenderIndexEtag(ifNoneMatch: String = ""): String {
        return try {
            val rb = Request.Builder().url(FFTBOT_RENDER_URL)
            if (ifNoneMatch.isNotBlank()) rb.header("If-None-Match", ifNoneMatch)
            http.newCall(rb.get().build()).execute().use { resp ->
                val etag = resp.header("ETag").orEmpty()
                if (etag.isNotBlank()) etag else ifNoneMatch
            }
        } catch (_: Throwable) {
            ifNoneMatch
        }
    }

    fun fetchRenderBootEpoch(): Long {
        return try {
            val url = FFTBOT_RENDER_URL.trimEnd('/') + "/status"
            val req = Request.Builder().url(url).get().build()
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return 0L
                val raw = resp.body?.string().orEmpty()
                JSONObject(raw).optLong("lastRestartEpoch", 0L)
            }
        } catch (_: Throwable) {
            0L
        }
    }
    fun applyRenderDevPatch(patch: String, autoPush: Boolean): JSONObject {
        val url = FFTBOT_RENDER_URL.trimEnd('/') + "/dev/api/apply"
        val bodyObj = JSONObject()
            .put("patch", patch)
            .put("opts", JSONObject().put("autoPush", autoPush))
        val media = "application/json; charset=utf-8".toMediaType()
        val req = Request.Builder().url(url).post(bodyObj.toString().toRequestBody(media)).build()
        http.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                return JSONObject().put("ok", false).put("http", resp.code).put("error", "HTTP ${resp.code}: ${raw.take(160)}")
            }
            return try { JSONObject(raw) } catch (_: Throwable) {
                JSONObject().put("ok", false).put("error", "Non-JSON apply reply: ${raw.take(120)}")
            }
        }
    }

    fun pushRenderDevPatch(): JSONObject {
        val url = FFTBOT_RENDER_URL.trimEnd('/') + "/dev/api/push"
        val media = "application/json; charset=utf-8".toMediaType()
        val req = Request.Builder().url(url).post("{}".toRequestBody(media)).build()
        http.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                return JSONObject().put("ok", false).put("http", resp.code).put("error", "HTTP ${resp.code}: ${raw.take(160)}")
            }
            return try { JSONObject(raw) } catch (_: Throwable) {
                JSONObject().put("ok", false).put("error", "Non-JSON push reply: ${raw.take(120)}")
            }
        }
    }
    private const val THIRD_EYE_FB_URL =
        "https://system-data-bf026-default-rtdb.asia-southeast1.firebasedatabase.app/third_eye_audit/fft/events.json"
    private const val THIRD_EYE_DEVICE_URL =
        "https://system-data-bf026-default-rtdb.asia-southeast1.firebasedatabase.app/third_eye_audit/q_device.json"
    @Volatile private var lastHeartbeatMs: Long = 0L

    fun emitThirdEyeAsync(
        level: String,
        loop: String,
        quantumId: String,
        edgeId: String,
        nodeId: String,
        ms: Long? = null,
        msg: String,
        repo: String = ""
    ) {
        val targetRepo = repo.ifBlank { runCatching { PatchOrchestrator.getActiveRepo() }.getOrDefault("") }
        Thread {
            try {
                val obj = JSONObject()
                    .put("ts", System.currentTimeMillis())
                    .put("workspace", "fft")
                    .put("level", level)
                    .put("loop", loop)
                    .put("quantumId", quantumId)
                    .put("edgeId", edgeId)
                    .put("nodeId", nodeId)
                    .put("msg", msg)
                if (targetRepo.isNotBlank()) obj.put("repo", targetRepo)
                if (ms != null) obj.put("ms", ms)
                val media = "application/json; charset=utf-8".toMediaType()
                val req = Request.Builder().url(THIRD_EYE_FB_URL).post(obj.toString().toRequestBody(media)).build()
                http.newCall(req).execute().close()
            } catch (_: Throwable) {}
        }.start()
    }

    fun publishDeviceHeartbeatAsync(
        context: android.content.Context,
        activeRepo: String,
        ideMicMode: Boolean,
        fastVoiceRunning: Boolean,
        aiPaneVisible: Boolean,
        repoCount: Int,
        force: Boolean = false
    ) {
        val now = System.currentTimeMillis()
        if (!force && (now - lastHeartbeatMs) < 3_000L) return
        lastHeartbeatMs = now
        val appCtx = context.applicationContext
        Thread {
            try {
                val (verCode, verName) = com.q.app.projectq.QAutoUpdater.getInstalledVersion(appCtx)
                val istFmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).apply {
                    timeZone = TimeZone.getTimeZone("Asia/Kolkata")
                }
                val obj = JSONObject()
                    .put("ts", System.currentTimeMillis())
                    .put("updatedIst", istFmt.format(Date()))
                    .put("verCode", verCode)
                    .put("verName", verName)
                    .put("activeRepo", activeRepo)
                    .put("micMode", if (ideMicMode) "ide" else "norm")
                    .put("fastVoice", fastVoiceRunning)
                    .put("aiPaneVisible", aiPaneVisible)
                    .put("repoCount", repoCount)
                    .put("shizuku", com.q.app.fastvoice.ShizukuShell.isReady())
                    .put("a11y", MyAccessibilityService.isRunning)
                    .put("themeBg", com.q.app.projectq.QHotTheme.bgHex())
                    .put("uiRules", com.q.app.projectq.QHotUi.activeRuleCount())
                val media = "application/json; charset=utf-8".toMediaType()
                val req = Request.Builder().url(THIRD_EYE_DEVICE_URL).put(obj.toString().toRequestBody(media)).build()
                http.newCall(req).execute().close()
            } catch (_: Throwable) {}
        }.start()
    }

    fun fetchRenderTrade(): JSONObject {
        val t0 = System.currentTimeMillis()
        val url = FFTBOT_RENDER_URL.trimEnd('/') + "/trade"
        val req = Request.Builder().url(url).get().build()
        http.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            val dt = System.currentTimeMillis() - t0
            if (!resp.isSuccessful) {
                emitThirdEyeAsync("ERR", "L3", "P11", "E06", "S1", dt, "Direct /trade HTTP ${resp.code}", repo = "FFTBOT")
                throw IllegalStateException("Render /trade HTTP ${resp.code}: ${raw.take(160)}")
            }
            emitThirdEyeAsync(if (dt <= 250L) "OK" else "DRIFT", "L3", "P11", "E06", "S1", dt, "Direct /trade OK (${dt}ms)", repo = "FFTBOT")
            return JSONObject(raw)
        }
    }

    fun formatRenderTradeSummary(j: JSONObject): String {
        val istFmt = SimpleDateFormat("HH:mm:ss", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("Asia/Kolkata")
        }
        val istFullFmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss 'IST'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("Asia/Kolkata")
        }
        fun fmtUsd(v: Double): String =
            if (v >= 0.0) String.format(Locale.US, "+$%.2f", v) else String.format(Locale.US, "-$%.2f", abs(v))

        val bal = j.optDouble("bal", Double.NaN)
        val cur = j.optString("cur", "USD")
        val stake = j.optDouble("stake", 0.35)
        val autoOn = j.optBoolean("auto", false)

        val mg = j.optJSONObject("mg")
        val mgStepsMax = mg?.optInt("mgSteps", 0) ?: 0
        val mgWait = mg?.optInt("mgWait", 0) ?: 0
        val mgMult = mg?.optDouble("mgMult", 2.3) ?: 2.3
        val ladderArr = mg?.optJSONArray("ladder")
        val ladder = mutableListOf<Double>()
        if (ladderArr != null) {
            for (i in 0 until ladderArr.length()) ladder.add(ladderArr.optDouble(i, 0.0))
        }
        fun mgLabelForStake(amt: Double): String {
            val idx = ladder.indexOfFirst { abs(it - amt) < 0.02 }
            return if (idx >= 0) "MG:$idx (Step ${mgWait + idx + 1})" else "MG:?"
        }

        // Active pair from top object (Render /trade truth)
        val top = j.optJSONObject("top")
        val activePair = top?.optString("pair", "").orEmpty().ifBlank { "NONE" }
        val topLocked = top?.optBoolean("locked", false) ?: false
        val topType = top?.optString("type", "").orEmpty()
        val topCount = top?.optInt("c", 0) ?: 0
        val topPct = top?.optInt("pct", 0) ?: 0

        // Per-pair active MG steps (> 0)
        val activeMgSteps = mutableListOf<String>()
        val stepsObj = mg?.optJSONObject("steps")
        if (stepsObj != null) {
            val keys = stepsObj.keys()
            val pairs = mutableListOf<Pair<String, Int>>()
            while (keys.hasNext()) {
                val k = keys.next()
                val st = stepsObj.optInt(k, 0)
                if (st > 0) pairs.add(k to st)
            }
            pairs.sortedByDescending { it.second }.forEach { (k, st) ->
                activeMgSteps.add("$k:MG$st")
            }
        }

        // UTC-Day & Hourly Sessions breakdown
        val sess = j.optJSONObject("sessions")
        val day0Sec = sess?.optLong("day0", 0L) ?: 0L
        val dayStartIst = if (day0Sec > 0L) istFullFmt.format(Date(day0Sec * 1000L)) else "05:30 IST (00:00 UTC)"
        val wins = sess?.optInt("wins", 0) ?: 0
        val losses = sess?.optInt("losses", 0) ?: 0
        val count = sess?.optInt("count", wins + losses) ?: (wins + losses)
        val totalPnl = sess?.optDouble("total", 0.0) ?: 0.0
        val wr = if (count > 0) (wins * 100.0 / count) else 0.0
        val curSessNum = sess?.optInt("cur", 0) ?: 0
        val ssMinVal = sess?.optInt("ssMin", 1440) ?: 1440
        val day0Ms = if (day0Sec > 0L) day0Sec * 1000L else (System.currentTimeMillis() / 86400000L) * 86400000L
        val wMin = if (ssMinVal > 0) ssMinVal else 1440
        val sessCount = maxOf(1, java.lang.Math.round(1440.0 / wMin).toInt())
        val sessSec = maxOf(1, java.lang.Math.round(86400.0 / sessCount).toInt())
        fun jsRound2(v: Double): Double = java.lang.Math.round(v * 100.0) / 100.0
        fun sessKeyForSec(sec: Long): String {
            val dayIdx = sec / 86400L
            val ix = ((sec % 86400L) / sessSec.toLong()).toInt()
            val sNum = (ix + 1).coerceIn(1, sessCount)
            return "$dayIdx|$sNum"
        }

        val sessLines = mutableListOf<String>()
        var activeSessSummary = ""
        val sessList = sess?.optJSONArray("list")
        if (sessList != null) {
            for (i in 0 until sessList.length()) {
                val s = sessList.optJSONObject(i) ?: continue
                val num = s.optInt("sess", i + 1)
                val sw = s.optInt("wins", 0)
                val sl = s.optInt("losses", 0)
                val sc = s.optInt("count", sw + sl)
                val sp = s.optDouble("pnl", 0.0)
                val isAct = s.optBoolean("active", false) || num == curSessNum
                val swr = if (sc > 0) (sw * 100.0 / sc) else 0.0
                val tag = if (isAct) " [ACTIVE]" else ""
                val line = String.format(Locale.US, "S%d(%dW/%dL %.1f%% %s)%s", num, sw, sl, swr, fmtUsd(sp), tag)
                sessLines.add(line)
                if (isAct) activeSessSummary = line
            }
        }

        val trades = j.optJSONArray("trades")
        val byPair = linkedMapOf<String, Triple<Int, Int, Double>>()
        val settledToday = mutableListOf<JSONObject>()
        val openLines = mutableListOf<String>()
        val recentLines = mutableListOf<String>()
        var openCount = 0

        if (trades != null) {
            for (i in 0 until trades.length()) {
                val tr = trades.optJSONObject(i) ?: continue
                val sym = tr.optString("sym", "-")
                val status = tr.optString("status", "")
                val amt = tr.optDouble("amt", 0.0)
                val type = tr.optString("type", "")
                val tMs = tr.optLong("t", 0L)
                val ts = if (tMs > 0L) istFmt.format(Date(tMs)) else "--:--:--"

                if (status == "WON" || status == "LOST") {
                    if (tMs >= day0Ms) settledToday.add(tr)
                    val profit = if (tr.isNull("profit")) 0.0 else tr.optDouble("profit", 0.0)
                    val prev = byPair[sym] ?: Triple(0, 0, 0.0)
                    byPair[sym] = Triple(
                        prev.first + if (status == "WON") 1 else 0,
                        prev.second + if (status == "LOST") 1 else 0,
                        prev.third + profit
                    )
                    if (recentLines.size < 12) {
                        recentLines.add(
                            String.format(
                                Locale.US,
                                "  %s %s %s $%.2f -> %s [%s, %s]",
                                ts, sym, type, amt, fmtUsd(profit), status, mgLabelForStake(amt)
                            )
                        )
                    }
                } else {
                    openCount++
                    val liveVal = if (tr.isNull("live")) Double.NaN else tr.optDouble("live", Double.NaN)
                    val liveStr = if (liveVal.isNaN()) "pending" else fmtUsd(liveVal)
                    val openLine = String.format(
                        Locale.US,
                        "  %s %s %s $%.2f -> live %s [OPEN, %s]",
                        ts, sym, type, amt, liveStr, mgLabelForStake(amt)
                    )
                    openLines.add(openLine)
                    if (recentLines.size < 12) recentLines.add(openLine)
                }
            }
        }

        // Exact 1:1 FFTBOT public/index.html daySeq() + histHtml() Max Drawdown & dayStreaks()
        settledToday.sortWith(compareBy<JSONObject>(
            { tr ->
                val exp = if (tr.isNull("exp")) 0.0 else tr.optDouble("exp", 0.0)
                if (!exp.isNaN() && exp > 0.0) exp else tr.optLong("t", 0L) / 1000.0
            },
            { tr -> tr.optLong("t", 0L) }
        ))

        var screenMaxDd = 0.0
        var screenMaxDdSess = 0
        var cumSess = 0.0
        var peakSess = 0.0
        var lastSessKey = ""

        var fullDayMaxDd = 0.0
        var cumDay = 0.0
        var peakDay = 0.0

        var curG = 0
        var curR = 0
        var maxG = 0
        var maxR = 0

        for (tr in settledToday) {
            val tMs = tr.optLong("t", 0L)
            val sec = tMs / 1000L
            val k = sessKeyForSec(sec)
            val sNum = k.substringAfter('|').toIntOrNull() ?: 0
            val p = if (tr.isNull("profit")) 0.0 else tr.optDouble("profit", 0.0)
            val st = tr.optString("status", "")

            if (k != lastSessKey) {
                lastSessKey = k
                cumSess = 0.0
                peakSess = 0.0
            }
            cumSess = jsRound2(cumSess + p)
            if (cumSess > peakSess) peakSess = cumSess
            val ddS = jsRound2(peakSess - cumSess)
            if (ddS > screenMaxDd) {
                screenMaxDd = ddS
                screenMaxDdSess = sNum
            }

            cumDay = jsRound2(cumDay + p)
            if (cumDay > peakDay) peakDay = cumDay
            val ddD = jsRound2(peakDay - cumDay)
            if (ddD > fullDayMaxDd) fullDayMaxDd = ddD

            if (st == "WON") {
                curG++
                curR = 0
                if (curG > maxG) maxG = curG
            } else if (st == "LOST") {
                curR++
                curG = 0
                if (curR > maxR) maxR = curR
            }
        }

        val balStr = if (bal.isNaN()) "N/A" else String.format(Locale.US, "$%.2f %s", bal, cur)
        val worstPair = byPair.entries.minByOrNull { it.value.third }
        val pairSummary = byPair.entries
            .sortedByDescending { it.value.third }
            .joinToString(" | ") { (k, v) -> "$k(${v.first}W/${v.second}L ${fmtUsd(v.third)})" }

        return buildString {
            append("=== LIVE RENDER /trade (1:1 SCREEN TRUTH @ ").append(istFullFmt.format(Date())).append(") ===\n")
            append("Window: ").append(dayStartIst).append(" -> NOW | AUTO: ").append(if (autoOn) "ON" else "OFF").append("\n")
            append("Balance: ").append(balStr)
                .append(" | Today UTC PnL: ").append(fmtUsd(totalPnl))
                .append(" | Settled: ").append(count).append(" (").append(wins).append("W/").append(losses).append("L, WR=")
                .append(String.format(Locale.US, "%.2f%%", wr)).append(")")
                .append(" | Open: ").append(openCount).append("\n")
            append("Account Max Drawdown (FFTBOT Screen 1:1): $")
                .append(String.format(Locale.US, "%.2f", screenMaxDd))
                .append(if (screenMaxDdSess > 0) " (in S$screenMaxDdSess)" else "")
                .append(" | Full-Day Equity Max DD: $")
                .append(String.format(Locale.US, "%.2f", fullDayMaxDd))
                .append(" | Streaks: MAX ").append(maxG).append("G / ").append(maxR).append("R\n")
            if (worstPair != null) {
                append("Worst Pair Net PnL (NOT Account Max Drawdown): ")
                    .append(worstPair.key).append(" ")
                    .append(fmtUsd(worstPair.value.third))
                    .append(" (").append(worstPair.value.first).append("W/").append(worstPair.value.second).append("L)\n")
            }
            if (activeSessSummary.isNotEmpty()) {
                append("Current Session (${ssMinVal}m): ").append(activeSessSummary).append("\n")
            }
            if (sessLines.isNotEmpty()) {
                append("All Sessions Today: ").append(sessLines.joinToString(" | ")).append("\n")
            }
            append("Active Top Pair: ").append(activePair)
                .append(if (topLocked) " [LOCKED]" else "")
                .append(if (topType.isNotEmpty()) " ($topType c=$topCount ${topPct}%)" else "")
                .append(" | Base Stake: $").append(String.format(Locale.US, "%.2f", stake))
                .append(" | MG: ").append(mgMult).append("x max=").append(mgStepsMax).append(" wait=").append(mgWait).append("\n")
            if (activeMgSteps.isNotEmpty()) {
                append("Active Pair MG Steps (>0): ").append(activeMgSteps.take(12).joinToString(", ")).append("\n")
            }
            if (openLines.isNotEmpty()) {
                append("Open Trades Now:\n").append(openLines.joinToString("\n")).append("\n")
            }
            if (pairSummary.isNotEmpty()) {
                append("Pair Breakdown (Best -> Worst): ").append(pairSummary).append("\n")
            }
            if (recentLines.isNotEmpty()) {
                append("Latest Trades:\n").append(recentLines.joinToString("\n"))
            }
        }
    }
    fun fetchPromptInit(repo: String = "FFTBOT"): String =
        getText(mapOf("action" to "prompt", "repo" to repo))

    fun fetchMap(repo: String = "FFTBOT"): String =
        getText(mapOf("action" to "map", "repo" to repo))

    fun grep(repo: String, query: String, limit: Int = 18): JSONObject =
        JSONObject(getText(mapOf(
            "action" to "grep",
            "repo" to repo,
            "q" to query,
            "limit" to limit.toString(),
            "format" to "json"
        )))

    fun slice(repo: String, specs: List<String>, live: Boolean = true): String =
        getText(mapOf(
            "action" to "slice",
            "repo" to repo,
            "specs" to specs.joinToString(","),
            "live" to if (live) "1" else "0",
            "format" to "raw"
        ))

    fun fetchHotCache(scope: String = "today", refresh: Boolean = false): JSONObject =
        JSONObject(getText(mapOf(
            "action" to "hotcache",
            "scope" to scope,
            "refresh" to if (refresh) "1" else "0",
            "format" to "json"
        )))

    fun fetchDeployStatus(): JSONObject =
        JSONObject(getText(mapOf("action" to "deploy_status")))

    fun syncRepo(repo: String): JSONObject =
        JSONObject(getText(mapOf("action" to "sync", "repo" to repo)))

    fun applyCodePatch(repo: String, path: String, patch: String, message: String): JSONObject {
        val inner = JSONObject()
            .put("repo", repo)
            .put("path", path)
            .put("message", message)
            .put("patch", patch)
        val req = JSONObject()
            .put("action", "enqueue")
            .put("run_now", true)
            .put("type", "CODE_PATCH")
            .put("target", repo)
            .put("payload", inner)
        return postJson(req)
    }

    fun rollbackFile(repo: String, path: String, prevBlobSha: String): JSONObject {
        val inner = JSONObject()
            .put("repo", repo)
            .put("path", path)
        if (prevBlobSha.isNotBlank()) inner.put("prev_blob_sha", prevBlobSha)
        val req = JSONObject()
            .put("action", "enqueue")
            .put("run_now", true)
            .put("type", "ROLLBACK")
            .put("target", repo)
            .put("payload", inner)
        return postJson(req)
    }

    fun triggerRenderDeploy(clearCache: Boolean = false): JSONObject =
        postJson(JSONObject().put("action", "trigger_deploy").put("clear_cache", clearCache))
}
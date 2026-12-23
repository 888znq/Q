package com.q.app

import android.app.Activity
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.Log
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.lang.ref.WeakReference
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

object HawkeyeEngine {
    private const val TAG = "Hawkeye"
    private const val PREFS = "hawkeye_passive_v1"
    private const val KEY_HUD_DOT = "hud_dot_enabled"
    private const val KEY_DOM_BOXES = "dom_boxes_enabled"

    private const val DEFAULT_FB_URL = "https://system-data-bf026-default-rtdb.asia-southeast1.firebasedatabase.app"
    private const val DEFAULT_RENDER_URL = "https://fftbot-8edi.onrender.com"
    private const val DEFAULT_GH_OWNER = "888znq"
    private const val DEFAULT_GH_REPO = "FFTBOT"
    private const val DEFAULT_CLIENT_REPO = "Q"

    private val mainHandler = Handler(Looper.getMainLooper())
    private val http = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(14, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    private val errHandler = CoroutineExceptionHandler { _, t ->
        Log.e(TAG, "Isolated Hawkeye error: ${t.message}", t)
        ingestLocal("DRIFT", "L1", "", "", "S1", null, "Hawkeye guard caught: ${t.message?.take(80)}")
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + errHandler)
    private val started = AtomicBoolean(false)
    private val probeMutex = Mutex()
    private var loopJob: Job? = null

    @Volatile private var appCtx: Context? = null
    private var activityRef: WeakReference<Activity>? = null
    private var onStateRef: ((String, Int) -> Unit)? = null

    @Volatile var firebaseDbUrl: String = DEFAULT_FB_URL
    @Volatile var renderUrl: String = DEFAULT_RENDER_URL
    @Volatile var devHubUrl: String = DevHubClient.DEV_HUB_URL
    @Volatile var githubOwner: String = DEFAULT_GH_OWNER
    @Volatile var githubRepo: String = DEFAULT_GH_REPO
    @Volatile var clientRepo: String = DEFAULT_CLIENT_REPO
    @Volatile var pollIntervalSec: Int = 30
    @Volatile private var runtimeGhPat: String = ""
    @Volatile private var firebaseAuth: String = ""

    val nodes = HawkeyeTopology.initialNodes()
    val edges = HawkeyeTopology.initialEdges()
    val quanta = HawkeyeTopology.initialQuanta()
    val probes = HawkeyeTopology.initialProbes()
    private val logs = ArrayDeque<HawkeyeTopology.AuditEvent>()
    private val seenFbKeys = LinkedHashSet<String>()

    // STRICT RULE: Pending alert inbox (never auto-popups; always surfaced as a badge on 👁)
    private val pendingFaults = LinkedHashMap<String, HawkeyeTopology.LiveFault>()
    private val acknowledgedSigs = HashSet<String>()

    @Volatile var mode: String = "STANDBY"
        private set
    @Volatile var overallState: String = "S"
        private set
    @Volatile var latestFault: HawkeyeTopology.LiveFault? = null
        private set
    @Volatile private var lastSweepCompletedAtMs: Long = 0L

    fun istNow(ts: Long = System.currentTimeMillis()): String {
        val fmt = SimpleDateFormat("HH:mm:ss", Locale.US)
        fmt.timeZone = TimeZone.getTimeZone("Asia/Kolkata")
        return fmt.format(Date(ts))
    }

    private fun parseIstMs(str: String?): Long? {
        if (str.isNullOrBlank()) return null
        val m = Regex("^(\\d{4}-\\d{2}-\\d{2})\\s+(\\d{2}:\\d{2}:\\d{2})").find(str.trim()) ?: return null
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("Asia/Kolkata")
        }
        return runCatching { fmt.parse("${m.groupValues[1]} ${m.groupValues[2]}")?.time }.getOrNull()
    }

    fun redact(raw: String): String {
        var s = raw
        if (runtimeGhPat.isNotBlank()) s = s.replace(runtimeGhPat, "[REDACTED]")
        if (firebaseAuth.isNotBlank()) s = s.replace(firebaseAuth, "[REDACTED]")
        return s.replace(Regex("(gh[pousr]_\\w+|github_pat_\\w+|AIza[\\w\\-]{16,})"), "[REDACTED]")
    }

    fun isHudEnabled(ctx: Context? = appCtx): Boolean =
        ctx?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)?.getBoolean(KEY_HUD_DOT, false) ?: false

    fun setHudEnabled(ctx: Context, enabled: Boolean) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_HUD_DOT, enabled).apply()
        if (enabled) HawkeyeOverlay.showDot(ctx) else HawkeyeOverlay.hideDot()
    }

    fun isDomBoxesEnabled(ctx: Context? = appCtx): Boolean =
        ctx?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)?.getBoolean(KEY_DOM_BOXES, false) ?: false

    fun setDomBoxesEnabled(ctx: Context, enabled: Boolean) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_DOM_BOXES, enabled).apply()
        if (enabled) {
            HawkeyeOverlay.showDomBoxes(ctx)
            HawkeyeDomCache.warmHotDomAsync(force = true)
        } else {
            HawkeyeOverlay.hideDomBoxes()
        }
    }

    @Synchronized
    fun pendingCount(): Int = pendingFaults.size

    @Synchronized
    fun getPendingFaults(): List<HawkeyeTopology.LiveFault> = pendingFaults.values.toList().reversed()

    @Synchronized
    fun dismissFault(sig: String) {
        pendingFaults.remove(sig)
        acknowledgedSigs.add(sig)
        if (latestFault?.signature == sig) {
            latestFault = pendingFaults.values.lastOrNull()
        }
        notifyUiState()
    }

    @Synchronized
    fun clearAllPending() {
        acknowledgedSigs.addAll(pendingFaults.keys)
        pendingFaults.clear()
        latestFault = null
        notifyUiState()
    }

    fun ensureRunning(ctx: Context) {
        appCtx = ctx.applicationContext
        if (started.compareAndSet(false, true)) {
            loopJob = scope.launch {
                hydrateConfigFromFirebase()
                delay(1200L)
                while (isActive) {
                    runCatching { runAllProbesSync(force = true) }
                    delay((pollIntervalSec.coerceIn(15, 180)) * 1000L)
                }
            }
        }
    }

    fun attachActivity(activity: Activity, onState: (String, Int) -> Unit) {
        appCtx = activity.applicationContext
        activityRef = WeakReference(activity)
        onStateRef = onState
        ensureRunning(activity.applicationContext)
        if (isHudEnabled(activity)) HawkeyeOverlay.showDot(activity.applicationContext)
        if (isDomBoxesEnabled(activity)) HawkeyeOverlay.showDomBoxes(activity.applicationContext)
        notifyUiState()
    }

    fun detachActivity(activity: Activity) {
        if (activityRef?.get() === activity) {
            activityRef = null
            onStateRef = null
        }
    }

    fun openFromDot() {
        val act = activityRef?.get() ?: return
        mainHandler.post { HawkeyeUi.showInspector(act) }
    }

    fun runProbesAsync(force: Boolean = true, onDone: (() -> Unit)? = null) {
        scope.launch {
            if (runtimeGhPat.isBlank() || force) hydrateConfigFromFirebase()
            runAllProbesSync(force = force)
            if (onDone != null) mainHandler.post { onDone() }
        }
    }

    @Synchronized
    fun ingestLocal(
        level: String,
        loop: String,
        quantumId: String,
        edgeId: String,
        nodeId: String,
        ms: Long?,
        msg: String,
        detail: String = ""
    ) {
        val ev = HawkeyeTopology.AuditEvent(
            ts = System.currentTimeMillis(),
            level = level.uppercase(),
            loop = loop,
            quantumId = quantumId,
            edgeId = edgeId,
            nodeId = nodeId,
            ms = ms,
            msg = redact(msg),
            detail = redact(detail)
        )
        logs.addLast(ev)
        while (logs.size > 250) logs.removeFirst()
    }

    @Synchronized
    fun getRecentEvents(limit: Int = 30): List<HawkeyeTopology.AuditEvent> = logs.takeLast(limit).reversed()

    fun reportWebViewError(pane: String, url: String?, detail: String) {
        val cleanUrl = url.orEmpty().take(100)
        val msg = "$pane WebView error ($cleanUrl): $detail"
        reportFrontendFault("WEBVIEW_ERR", "$pane WebView Load Error", msg, "url=$cleanUrl\ndetail=$detail")
    }

    fun reportFrontendFault(code: String, title: String, msg: String, evidence: String) {
        ingestLocal("ERR", "L1", "P04", "E05", "S1", null, "$code: $msg", evidence)
        nodes["S1"]?.apply { status = "B"; updatedIst = istNow() }
        quanta["P04"]?.apply { status = "B"; lastError = msg; updatedIst = istNow() }
        val fault = HawkeyeTopology.LiveFault(
            signature = "FE|$code|${msg.take(70)}",
            plane = "FRONTEND",
            level = "ERR",
            entityId = code,
            title = title,
            msg = redact(msg),
            diff = redact(evidence.take(500)),
            fixHint = HawkeyeTopology.fixFor(code, "P04", "S1", msg, evidence),
            files = "MainActivity.kt,AiWebBridge.kt,MyAccessibilityService.kt",
            timeIst = istNow()
        )
        queuePendingFault(fault)
    }

    private data class FetchRes(
        val ok: Boolean,
        val status: Int,
        val ms: Long,
        val text: String,
        val json: JSONObject?,
        val error: String?
    )

    private fun timedGet(url: String, headers: Map<String, String> = emptyMap()): FetchRes {
        val t0 = System.currentTimeMillis()
        return try {
            val rb = Request.Builder().url(url).get().header("Cache-Control", "no-store")
            headers.forEach { (k, v) -> rb.header(k, v) }
            http.newCall(rb.build()).execute().use { resp ->
                val txt = resp.body?.string().orEmpty()
                val dt = System.currentTimeMillis() - t0
                val js = runCatching { if (txt.trimStart().startsWith("{")) JSONObject(txt) else null }.getOrNull()
                FetchRes(resp.isSuccessful, resp.code, dt, txt, js, if (resp.isSuccessful) null else "HTTP ${resp.code}")
            }
        } catch (e: Throwable) {
            FetchRes(false, 0, System.currentTimeMillis() - t0, "", null, e.message ?: "Network error")
        }
    }

    private fun timedPostEmptyJson(url: String): FetchRes {
        val t0 = System.currentTimeMillis()
        return try {
            val body = "{}".toRequestBody("application/json; charset=utf-8".toMediaType())
            val req = Request.Builder().url(url).post(body).build()
            http.newCall(req).execute().use { resp ->
                val txt = resp.body?.string().orEmpty()
                val dt = System.currentTimeMillis() - t0
                val js = runCatching { if (txt.trimStart().startsWith("{")) JSONObject(txt) else null }.getOrNull()
                FetchRes(resp.isSuccessful, resp.code, dt, txt, js, if (resp.isSuccessful) null else "HTTP ${resp.code}")
            }
        } catch (e: Throwable) {
            FetchRes(false, 0, System.currentTimeMillis() - t0, "", null, e.message ?: "Network error")
        }
    }

    private fun ghHeaders(): Map<String, String> {
        val m = mutableMapOf("Accept" to "application/vnd.github+json")
        if (runtimeGhPat.isNotBlank()) m["Authorization"] = "Bearer $runtimeGhPat"
        return m
    }

    private fun hydrateConfigFromFirebase() {
        val fb = firebaseDbUrl.trimEnd('/')
        val authQ = if (firebaseAuth.isNotBlank()) "?auth=${URLEncoder.encode(firebaseAuth, "UTF-8")}" else ""
        val r = timedGet("$fb/third_eye_audit/config.json$authQ")
        if (r.ok && r.json != null) {
            val c = r.json
            c.optString("firebaseDbUrl").takeIf { it.isNotBlank() }?.let { firebaseDbUrl = it.trimEnd('/') }
            c.optString("renderUrl").takeIf { it.isNotBlank() }?.let { renderUrl = it.trimEnd('/') }
            c.optString("devHubUrl").takeIf { it.isNotBlank() }?.let { devHubUrl = it.trimEnd('/') }
            c.optString("githubOwner").takeIf { it.isNotBlank() }?.let { githubOwner = it.trim() }
            c.optString("githubRepo").takeIf { it.isNotBlank() }?.let { githubRepo = it.trim() }
            c.optString("clientRepo").takeIf { it.isNotBlank() }?.let { clientRepo = it.trim() }
            c.optInt("pollIntervalSec", 30).takeIf { it >= 15 }?.let { pollIntervalSec = it }
            c.optString("githubPat").takeIf { it.isNotBlank() }?.let { runtimeGhPat = it.trim() }
            c.optString("firebaseAuth").takeIf { it.isNotBlank() }?.let { firebaseAuth = it.trim() }
            ingestLocal("OK", "L1", "P02", "E01", "S5", r.ms, "Firebase config hydrated ($githubOwner/$githubRepo)")
        }
        if (runtimeGhPat.isBlank()) {
            val kr = timedGet("$fb/splitView/keys.json$authQ")
            if (kr.ok && kr.json != null) {
                val k = kr.json
                runtimeGhPat = listOf("ghToken", "GH_TOKEN", "githubToken", "github_token", "token")
                    .firstNotNullOfOrNull { k.optString(it).takeIf { v -> v.isNotBlank() } }
                    .orEmpty().trim()
            }
        }
    }

    private fun pullFirebaseFlightEvents() {
        val fb = firebaseDbUrl.trimEnd('/')
        val authQ = if (firebaseAuth.isNotBlank()) "&auth=${URLEncoder.encode(firebaseAuth, "UTF-8")}" else ""
        val r = timedGet("$fb/third_eye_audit/fft/events.json?orderBy=%22\$key%22&limitToLast=25$authQ")
        val obj = r.json ?: return
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            if (!seenFbKeys.add(k)) continue
            if (seenFbKeys.size > 400) seenFbKeys.clear()
            val ev = obj.optJSONObject(k) ?: continue
            val lvl = ev.optString("level", "INFO").uppercase()
            val msVal = if (ev.has("ms") && !ev.isNull("ms")) ev.optLong("ms") else null
            ingestLocal(
                level = lvl,
                loop = ev.optString("loop", ""),
                quantumId = ev.optString("quantumId", ""),
                edgeId = ev.optString("edgeId", ""),
                nodeId = ev.optString("nodeId", ""),
                ms = msVal,
                msg = "[FB] " + ev.optString("msg", "event"),
                detail = ev.opt("payload")?.toString().orEmpty()
            )
        }
    }

    private fun fetchClientDevHubKt(): FetchRes {
        val path = "app/src/main/java/com/q/app/DevHubClient.kt"
        if (runtimeGhPat.isNotBlank()) {
            val r = timedGet("https://api.github.com/repos/$githubOwner/$clientRepo/contents/$path?ref=main", ghHeaders())
            val b64 = r.json?.optString("content", "").orEmpty().replace(Regex("\\s+"), "")
            if (r.ok && b64.isNotBlank()) {
                val decoded = runCatching { String(Base64.decode(b64, Base64.DEFAULT), Charsets.UTF_8) }.getOrNull()
                if (decoded != null) return FetchRes(true, 200, r.ms, decoded, null, null)
            }
        }
        return timedGet("https://raw.githubusercontent.com/$githubOwner/$clientRepo/main/$path")
    }

    suspend fun runAllProbesSync(force: Boolean = false) {
        probeMutex.withLock {
            if (!force && (System.currentTimeMillis() - lastSweepCompletedAtMs) < 3500L && probes.values.any { it.status != "S" }) {
                return
            }
            mode = "LIVE"
            val rUrl = renderUrl.trimEnd('/')
            val hUrl = devHubUrl.trimEnd('/')
            val repoEnc = URLEncoder.encode(githubRepo, "UTF-8")

            val dPing = scope.async { timedGet("$rUrl/ping") }
            val dStatus = scope.async { timedGet("$rUrl/status") }
            val dTrade = scope.async { timedGet("$rUrl/trade") }
            val dDevState = scope.async { timedPostEmptyJson("$rUrl/dev/api/state") }
            val dHubHealth = scope.async { timedGet("$hUrl?action=health") }
            val dHubHot = scope.async { timedGet("$hUrl?action=hotcache&scope=today&refresh=0") }
            val dHubMap = scope.async { timedGet("$hUrl?action=map&repo=$repoEnc") }
            val dHubSlice = scope.async { timedGet("$hUrl?action=slice&repo=$repoEnc&specs=server.js:1-2&live=0&format=raw") }
            val dBotCommit = scope.async { timedGet("https://api.github.com/repos/$githubOwner/$githubRepo/commits/main", ghHeaders()) }
            val dCliCommit = scope.async { timedGet("https://api.github.com/repos/$githubOwner/$clientRepo/commits/main", ghHeaders()) }
            val dCliKt = scope.async { fetchClientDevHubKt() }
            val dFbEvents = scope.async { runCatching { pullFirebaseFlightEvents() } }

            val rPing = dPing.await()
            val rStatus = dStatus.await()
            val rTrade = dTrade.await()
            val rDevState = dDevState.await()
            val hHealth = dHubHealth.await()
            val hHot = dHubHot.await()
            val hMap = dHubMap.await()
            val hSlice = dHubSlice.await()
            val gBotCommit = dBotCommit.await()
            val gCliCommit = dCliCommit.await()
            val gCliKt = dCliKt.await()
            dFbEvents.await()

            val now = istNow()

            // --- 1. POINTER PARITY ---
            val qSha = gCliCommit.json?.optString("sha", "").orEmpty().take(7)
            val qDevHubUrl = if (gCliKt.ok) Regex("DEV_HUB_URL\\s*=\\s*\"([^\"]+)\"").find(gCliKt.text)?.groupValues?.get(1)?.trimEnd('/') else DevHubClient.DEV_HUB_URL.trimEnd('/')
            val qRenderUrl = if (gCliKt.ok) Regex("FFTBOT_RENDER_URL\\s*=\\s*\"([^\"]+)\"").find(gCliKt.text)?.groupValues?.get(1)?.trimEnd('/') else DevHubClient.FFTBOT_RENDER_URL.trimEnd('/')
            val hubVer = hHealth.json?.optString("version", "").orEmpty()
            val hubDay = hHealth.json?.optString("day_mode", "").orEmpty()
            val sliceOk = hSlice.ok && Regex("(?m)^====\\s*SLICE:").containsMatchIn(hSlice.text)
            val urlMatch = !qDevHubUrl.isNullOrBlank() && qDevHubUrl == hUrl
            val renderMatch = qRenderUrl.isNullOrBlank() || qRenderUrl == rUrl

            nodes["S1"]?.apply {
                status = if (urlMatch && renderMatch) "O" else "B"
                version = if (qSha.isNotBlank()) "main@$qSha" else "Q APK"
                meta = "A11y=${MyAccessibilityService.isRunning} Shizuku=${ShizukuShell.isReady()} HotDOM=${HawkeyeDomCache.lastDomSnapshot?.elements?.size ?: 0}"
                updatedIst = now
            }
            nodes["S4"]?.apply {
                status = if (hHealth.ok && hHealth.json?.optBoolean("ok", false) == true) (if (sliceOk) "O" else "D") else "B"
                version = hubVer.ifBlank { "GAS ERR" }
                meta = "day=$hubDay sliceOk=$sliceOk"
                updatedIst = now
            }
            val ptrOk = hHealth.ok && urlMatch && sliceOk && hubDay == "UTC_DAY"
            val ptrSt = if (!hHealth.ok || !urlMatch) "B" else if (!sliceOk || hubDay != "UTC_DAY") "D" else "O"
            val ptrDiff = if (ptrOk) "" else "expected=(urlTail=${hUrl.takeLast(12)}, UTC_DAY, slice=true) actual=(qTail=${qDevHubUrl?.takeLast(12)}, ver=$hubVer, day=$hubDay, slice=$sliceOk, err=${hHealth.error})"
            edges["E03"]?.apply { status = ptrSt; latencyMs = hHealth.ms; badgeText = if (ptrOk) "v4.1 OK" else if (!urlMatch) "PTR DRIFT" else "HUB ERR"; diff = ptrDiff; updatedIst = now }
            quanta["P06"]?.apply { status = if (urlMatch) "O" else "B"; lastMs = hHealth.ms; lastError = ptrDiff; updatedIst = now }
            quanta["P07"]?.apply { status = if (hHealth.ok) "O" else "B"; lastMs = hHealth.ms; updatedIst = now }
            quanta["P22"]?.apply { status = if (sliceOk) "O" else "D"; lastMs = hSlice.ms; updatedIst = now }
            probes["pointer"]?.apply {
                status = ptrSt
                summary = if (ptrOk) "Q DevHubClient.kt matches $hubVer ($hubDay) + specs= OK" else "Pointer or DEV_HUB contract mismatch"
                expected = "${hUrl.takeLast(12)} · UTC_DAY · slice=true"
                actual = "${qDevHubUrl?.takeLast(12) ?: "?"} · $hubDay · slice=$sliceOk"
                delta = if (ptrOk) "none" else if (!urlMatch) "URL drift" else "contract/slice err"
                checkedAtIst = now
            }

            // --- 2. COMMIT & MIRROR PARITY ---
            val ghSha = gBotCommit.json?.optString("sha", "").orEmpty().take(7)
            val rState = if (rDevState.ok) rDevState.json else null
            val rSha = rState?.optString("commit", "").orEmpty().take(7)
            val rBoot = rState?.optString("boot", "").orEmpty().ifBlank { rStatus.json?.optJSONObject("bridge")?.optString("bootId", "").orEmpty() }
            val ghObj = rState?.optJSONObject("gh")
            val ghHydrated = ghObj != null && ghObj.optBoolean("configured", false) && ghObj.optBoolean("hasToken", false)
            val autoPush = rState?.optBoolean("autoPush", false) == true
            val mapFiles = hMap.json?.optJSONArray("files")?.length() ?: 0

            nodes["S5"]?.apply {
                status = if (gBotCommit.ok) "O" else "D"
                version = if (ghSha.isNotBlank()) "HEAD@$ghSha" else "GH ERR"
                meta = "qHead=$qSha"
                updatedIst = now
            }
            if (rState != null) {
                edges["E01"]?.apply { status = if (ghHydrated) "O" else "B"; badgeText = if (ghHydrated) "KEYS OK" else "NO GH KEY"; diff = if (ghHydrated) "" else "gh.configured/hasToken=false"; updatedIst = now }
                quanta["P02"]?.apply { status = if (ghHydrated) "O" else "B"; updatedIst = now }
                edges["E07"]?.apply { status = if (ghHydrated && autoPush) "O" else "D"; badgeText = if (autoPush) "PUSH ON" else "PUSH OFF"; updatedIst = now }
                quanta["P21"]?.apply { status = if (ghHydrated) "O" else "B"; updatedIst = now }
            }
            val shaMatch = ghSha.isNotBlank() && rSha.isNotBlank() && ghSha == rSha
            val mirrorOk = mapFiles > 0
            val commitSt = if (ghSha.isBlank() || (rState == null && !rStatus.ok)) "B" else if (shaMatch && mirrorOk && ghHydrated) "O" else "D"
            edges["E08"]?.apply { status = if (rState == null) "D" else if (shaMatch) "O" else "D"; badgeText = if (shaMatch) rSha else "$rSha≠$ghSha"; diff = if (shaMatch) "" else "expected=$ghSha actual=$rSha"; updatedIst = now }
            edges["E09"]?.apply { status = if (mirrorOk) "O" else "B"; latencyMs = hMap.ms; badgeText = if (mirrorOk) "$mapFiles files" else "EMPTY MAP"; diff = if (mirrorOk) "" else "manifest empty (${hMap.error})"; updatedIst = now }
            quanta["P23"]?.apply { status = if (shaMatch) "O" else "D"; updatedIst = now }
            probes["commit"]?.apply {
                status = commitSt
                summary = if (shaMatch && mirrorOk) "GitHub $ghSha == Render $rSha (boot ${rBoot.take(6)}) · $mapFiles files" else "Commit SHA, GH token, or manifest drift"
                expected = "HEAD=$ghSha · ghKey=true · files>0"
                actual = "Render=$rSha · ghKey=$ghHydrated · files=$mapFiles"
                delta = if (shaMatch && mirrorOk && ghHydrated) "none" else "$rSha vs $ghSha (keys=$ghHydrated)"
                checkedAtIst = now
            }

            // --- 3. TELEMETRY TRUTH PARITY ---
            val rt = if (rTrade.ok) rTrade.json else null
            val ht = if (hHot.ok) hHot.json else null
            val rBal = if (rt != null && !rt.isNull("bal")) rt.optDouble("bal", Double.NaN).takeIf { !it.isNaN() } else null
            val rSess = rt?.optJSONObject("sessions")
            val rTrades = rSess?.optInt("count", -1)?.takeIf { it >= 0 }
            val rPnl = if (rSess != null && !rSess.isNull("total")) rSess.optDouble("total", Double.NaN).takeIf { !it.isNaN() } else null
            val rMg = rt?.optJSONObject("mg")?.optInt("step", 0) ?: 0

            val hSum = ht?.optJSONObject("today_summary")
            val hLive = ht?.optJSONObject("live_state")
            val hBal = hSum?.optDouble("balance", Double.NaN)?.takeIf { !it.isNaN() }
                ?: hLive?.optDouble("balance", Double.NaN)?.takeIf { !it.isNaN() }
            val hTrades = hSum?.optInt("trades", -1)?.takeIf { it >= 0 }
            val hPnl = hSum?.optDouble("net_pnl", Double.NaN)?.takeIf { !it.isNaN() }
            val hMg = hLive?.optInt("mg_step", 0) ?: 0

            edges["E02"]?.apply { status = if (rBal != null) "O" else if (rt != null) "B" else "D"; badgeText = if (rBal != null) String.format(Locale.US, "$%.2f", rBal) else "BAL NULL"; diff = if (rBal != null) "" else "Deriv WS returned bal:null"; updatedIst = now }
            quanta["P03"]?.apply { status = if (rBal != null) "O" else "B"; updatedIst = now }
            quanta["P11"]?.apply { status = if (rt != null) (if (rTrade.ms <= 450L) "O" else "D") else "B"; lastMs = rTrade.ms; updatedIst = now }

            val syncMs = parseIstMs(ht?.optString("last_sync_ist"))
            val syncAgeMin = syncMs?.let { ((System.currentTimeMillis() - it) / 60000.0) }

            if (rt != null && ht != null) {
                val pnlDelta = if (rPnl != null && hPnl != null) abs(rPnl - hPnl) else 999.0
                val trDelta = if (rTrades != null && hTrades != null) abs(rTrades - hTrades) else 999
                val mgDelta = abs(rMg - hMg)
                val exact = pnlDelta <= 0.02 && trDelta == 0 && mgDelta == 0
                val telSt = if (exact) "O" else if (trDelta <= 2 && (syncAgeMin ?: 99.0) < 6.0) "D" else "B"
                val deltaStr = String.format(Locale.US, "Δ$%.2f | Δtr:%d | ΔMG:%d", pnlDelta, trDelta, mgDelta)
                edges["E04"]?.apply {
                    status = telSt; latencyMs = hHot.ms
                    badgeText = String.format(Locale.US, "Δ$%.2f", pnlDelta)
                    diff = if (exact) "" else "Render(bal=$rBal tr=$rTrades pnl=$rPnl mg=$rMg) vs HotCache(bal=$hBal tr=$hTrades pnl=$hPnl mg=$hMg)"
                    updatedIst = now
                }
                quanta["P12"]?.apply { status = telSt; lastMs = hHot.ms; lastError = if (exact) "" else deltaStr; updatedIst = now }
                quanta["P13"]?.apply { status = if (ht.optString("day_mode") == "UTC_DAY") "O" else "D"; updatedIst = now }
                probes["telemetry"]?.apply {
                    status = telSt
                    summary = if (exact) "1:1 UTC_DAY parity ($rTrades trades, PnL $rPnl, MG$rMg)" else "Telemetry drift: $deltaStr"
                    expected = "bal=$rBal tr=$rTrades pnl=$rPnl mg=$rMg"
                    actual = "bal=$hBal tr=$hTrades pnl=$hPnl mg=$hMg"
                    delta = deltaStr
                    checkedAtIst = now
                }
            } else {
                val why = rTrade.error ?: hHot.error ?: "Missing /trade or hotcache"
                edges["E04"]?.apply { status = "B"; badgeText = "NO PARITY"; diff = why; updatedIst = now }
                probes["telemetry"]?.apply { status = "B"; summary = "Telemetry comparison blocked: $why"; expected = "HTTP 200 both"; actual = why; delta = "blocked"; checkedAtIst = now }
            }

            // --- 4. LATENCY BUDGET COMPLIANCE ---
            var applyTotal: Long? = null
            var applyDetail = ""
            val logArr: JSONArray? = rState?.optJSONArray("log")
            if (logArr != null) {
                val rx = Regex("PATCH OK \\d+ block\\(s\\) \\[(\\d+)ms scan=(\\d+) guard=(\\d+) graph=(\\d+) write=(\\d+)\\]")
                for (i in logArr.length() - 1 downTo 0) {
                    val m = rx.find(logArr.optString(i))
                    if (m != null) {
                        applyTotal = m.groupValues[1].toLongOrNull()
                        val graphMs = m.groupValues[4].toLongOrNull() ?: 0L
                        applyDetail = "total=${m.groupValues[1]}ms scan=${m.groupValues[2]} guard=${m.groupValues[3]} graph=$graphMs write=${m.groupValues[5]}"
                        val p19St = if ((applyTotal ?: 0L) <= 40L && graphMs == 0L) "O" else "D"
                        quanta["P19"]?.apply { status = p19St; lastMs = applyTotal; lastError = if (p19St == "O") "" else applyDetail; updatedIst = now }
                        break
                    }
                }
            }
            val latSt = if (rt == null) "B" else if (quanta["P19"]?.status == "D") "D" else "O"
            edges["E06"]?.apply {
                status = latSt
                latencyMs = applyTotal ?: rTrade.ms
                badgeText = if (applyTotal != null) "apply ${applyTotal}ms" else "${rTrade.ms}ms"
                diff = if (latSt == "O") "" else applyDetail.ifBlank { "trade RTT=${rTrade.ms}ms" }
                updatedIst = now
            }
            probes["latency"]?.apply {
                status = latSt
                summary = if (applyDetail.isNotBlank()) "$applyDetail | /trade ${rTrade.ms}ms" else "No patch since boot | /trade ${rTrade.ms}ms"
                expected = "apply <=40ms (graph=0ms)"
                actual = applyDetail.ifBlank { "/trade ${rTrade.ms}ms" }
                delta = if (applyTotal != null && applyTotal > 40L) "+${applyTotal - 40L}ms over" else "0 over"
                checkedAtIst = now
            }

            // --- 5. CRON & KEEP-ALIVE LIVENESS ---
            val pingOk = rPing.ok && rPing.status == 200
            val wsUp = rStatus.json?.let { it.optBoolean("wsConnected", false) }
            val cronFresh = syncAgeMin != null && syncAgeMin < 10.0
            val liveSt = if (!pingOk || wsUp == false) "B" else if (cronFresh) "O" else "D"
            val ageStr = syncAgeMin?.let { String.format(Locale.US, "%.1fm", it) } ?: "unknown"

            nodes["S3"]?.apply {
                status = if (pingOk && wsUp != false) "O" else "B"
                version = (rSha.ifBlank { "live" }) + if (rBoot.isNotBlank()) " · ${rBoot.take(6)}" else ""
                meta = "ping=${rPing.ms}ms ws=$wsUp uptime=${rStatus.json?.optLong("uptime", 0L) ?: 0L}s"
                updatedIst = now
            }
            quanta["P01"]?.apply { status = if (pingOk) "O" else "B"; lastMs = rPing.ms; updatedIst = now }
            probes["liveness"]?.apply {
                status = liveSt
                summary = if (pingOk) "Render /ping 200 (${rPing.ms}ms), WS=$wsUp, cron sync age $ageStr" else "Render /ping failed (${rPing.error})"
                expected = "ping=200 · ws=true · sync<10m"
                actual = "ping=${rPing.status} · ws=$wsUp · sync=$ageStr"
                delta = when {
                    liveSt == "O" -> "none"
                    !pingOk -> "Render down/sleeping"
                    wsUp == false -> "Deriv WS down"
                    else -> "5m cron stale ($ageStr)"
                }
                checkedAtIst = now
            }

            quanta["P04"]?.apply {
                status = if (MyAccessibilityService.isRunning) "O" else "D"
                updatedIst = now
            }

            ingestLocal(
                if (liveSt == "O" && ptrSt == "O") "OK" else if (liveSt == "B" || ptrSt == "B") "ERR" else "DRIFT",
                "L1", "P01", "E06", "S3", rPing.ms,
                "Probe sweep: ping=${rPing.status}(${rPing.ms}ms) ws=$wsUp cron=$ageStr parity=${probes["telemetry"]?.status}"
            )

            lastSweepCompletedAtMs = System.currentTimeMillis()
            evaluateBackendFaults()
        }
    }

    private fun evaluateBackendFaults() {
        val badEdges = edges.values.filter { it.status == "B" || it.status == "D" }
        val badProbes = probes.values.filter { it.status == "B" || it.status == "D" }

        val worst = when {
            edges.values.any { it.status == "B" } || probes.values.any { it.status == "B" } || nodes.values.any { it.status == "B" } -> "B"
            edges.values.any { it.status == "D" } || probes.values.any { it.status == "D" } || nodes.values.any { it.status == "D" } -> "D"
            edges.values.any { it.status == "O" } -> "O"
            else -> "S"
        }

        if (badEdges.isNotEmpty()) {
            badEdges.forEach { e ->
                val f = HawkeyeTopology.LiveFault(
                    signature = "BE|${e.id}|${e.status}|${e.badgeText}",
                    plane = "BACKEND",
                    level = if (e.status == "B") "ERR" else "DRIFT",
                    entityId = e.id,
                    title = "${e.id} · ${e.label}",
                    msg = "${e.label} (${e.badgeText.ifBlank { HawkeyeTopology.word(e.status) }})",
                    diff = redact(e.diff),
                    fixHint = HawkeyeTopology.fixFor(e.id, "", e.to, e.label, e.diff),
                    files = e.files,
                    timeIst = istNow()
                )
                queuePendingFault(f, overrideWorst = worst)
            }
        } else if (badProbes.isNotEmpty()) {
            badProbes.forEach { p ->
                val f = HawkeyeTopology.LiveFault(
                    signature = "BE|${p.id}|${p.status}|${p.delta}",
                    plane = "BACKEND",
                    level = if (p.status == "B") "ERR" else "DRIFT",
                    entityId = p.id.uppercase(),
                    title = "Probe: ${p.title}",
                    msg = p.summary,
                    diff = redact("expected=${p.expected}\nactual=${p.actual}\ndelta=${p.delta}"),
                    fixHint = HawkeyeTopology.fixFor("", "", "", p.summary, p.delta),
                    files = "DevHubClient.kt,devpatch.js,DEV_HUB v4.1",
                    timeIst = istNow()
                )
                queuePendingFault(f, overrideWorst = worst)
            }
        } else {
            updateOverall(worst)
        }
    }

    // STRICT NO-AUTO-POPUP RULE: Only queues into pending inbox and updates 👁 badge.
    @Synchronized
    private fun queuePendingFault(fault: HawkeyeTopology.LiveFault, overrideWorst: String? = null) {
        if (!acknowledgedSigs.contains(fault.signature)) {
            pendingFaults[fault.signature] = fault
            if (pendingFaults.size > 20) {
                val oldestKey = pendingFaults.keys.firstOrNull()
                if (oldestKey != null) pendingFaults.remove(oldestKey)
            }
            latestFault = fault
        }
        val st = overrideWorst ?: if (fault.level == "ERR") "B" else "D"
        updateOverall(st)
    }

    private fun updateOverall(st: String) {
        overallState = st
        notifyUiState()
    }

    private fun notifyUiState() {
        val st = overallState
        val count = pendingCount()
        mainHandler.post {
            onStateRef?.invoke(st, count)
            HawkeyeOverlay.updateDotState(st, count)
        }
    }

    fun buildUnifiedRepairPacket(targetId: String? = null, includeLogcat: Boolean = true): String {
        val f = latestFault ?: getPendingFaults().firstOrNull()
        val edge = targetId?.let { edges[it] }
        val node = targetId?.let { nodes[it] }
        val failingProbes = probes.values.filter { it.status == "B" || it.status == "D" }
        val dom = HawkeyeDomCache.lastDomSnapshot
        val logcatSnippet = if (includeLogcat) ShizukuShell.readRecentErrors(20) else "(skipped)"

        val sb = StringBuilder()
        sb.append("<HAWKEYE_REPAIR_PACKET workspace=\"FFTBOT+Q\" overall=\"").append(HawkeyeTopology.word(overallState))
            .append("\" pending=\"").append(pendingCount())
            .append("\" generated=\"").append(istNow()).append(" IST\">\n")

        if (edge != null) {
            sb.append("FOCUS: EDGE ").append(edge.id).append(" [").append(HawkeyeTopology.word(edge.status)).append("] ").append(edge.label).append('\n')
            sb.append("INVARIANT: ").append(edge.invariant).append('\n')
            sb.append("FAILURE_SIG: ").append(edge.failureSig).append('\n')
            sb.append("DIFF: ").append(edge.diff.ifBlank { "none" }).append('\n')
            sb.append("TARGET_FILES: ").append(edge.files).append('\n')
            sb.append("FIX_HINT: ").append(HawkeyeTopology.fixFor(edge.id, "", edge.to, edge.label, edge.diff)).append('\n')
        } else if (node != null) {
            sb.append("FOCUS: NODE ").append(node.id).append(" [").append(HawkeyeTopology.word(node.status)).append("] ").append(node.name).append(" (").append(node.version).append(")\n")
            sb.append("META: ").append(node.meta).append('\n')
            sb.append("TARGET_FILES: ").append(node.files).append('\n')
        } else if (f != null) {
            sb.append("PLANE: ").append(f.plane).append(" | LEVEL: ").append(f.level).append(" | ID: ").append(f.entityId).append('\n')
            sb.append("TITLE: ").append(f.title).append('\n')
            sb.append("SYMPTOM: ").append(f.msg).append('\n')
            sb.append("LIVE_DIFF: ").append(f.diff.ifBlank { "none" }).append('\n')
            sb.append("TARGET_FILES: ").append(f.files).append('\n')
            sb.append("FIX_HINT: ").append(f.fixHint).append('\n')
        } else {
            sb.append("STATUS: All checked systems NOMINAL.\n")
        }

        sb.append("\nFAILING_PROBES:\n")
        if (failingProbes.isEmpty()) sb.append("- none\n")
        else failingProbes.forEach { p ->
            sb.append("- ").append(p.id).append(" [").append(HawkeyeTopology.word(p.status)).append("] ")
                .append(p.summary).append(" | exp=").append(p.expected).append(" | act=").append(p.actual).append(" | delta=").append(p.delta).append('\n')
        }

        sb.append("\nFRONTEND_HOT_DOM (A11y=").append(MyAccessibilityService.isRunning).append("):\n")
        if (dom != null) sb.append(dom.neuralDump.lines().take(22).joinToString("\n")).append('\n')
        else sb.append("(No Hot-DOM snapshot yet)\n")

        sb.append("\nLOGCAT_ERRORS (Shizuku=").append(ShizukuShell.isReady()).append("):\n").append(logcatSnippet.take(1200)).append('\n')

        sb.append("\nRECENT_EVENTS:\n")
        getRecentEvents(10).forEach { ev ->
            sb.append("- ").append(istNow(ev.ts)).append(' ').append(ev.level)
                .append(if (ev.edgeId.isNotBlank()) " [${ev.edgeId}]" else "")
                .append(' ').append(ev.msg).append('\n')
        }

        sb.append("\nTASK: Diagnose root cause across backend + screen state. Give the smallest exact fix steps.\n</HAWKEYE_REPAIR_PACKET>")
        return redact(sb.toString())
    }

    fun buildFullSnapshot(): String {
        val sb = StringBuilder()
        sb.append("HAWKEYE UNIFIED SNAPSHOT | ").append(HawkeyeTopology.word(overallState))
            .append(" | pending=").append(pendingCount()).append(" | ").append(istNow()).append(" IST\n\n")
        sb.append("PROBES:\n")
        probes.values.forEach { p ->
            sb.append("- ").append(p.id).append(" [").append(HawkeyeTopology.word(p.status)).append("] ").append(p.summary).append(" (delta=").append(p.delta).append(")\n")
        }
        sb.append("\nEDGES:\n")
        edges.values.forEach { e ->
            sb.append("- ").append(e.id).append(" [").append(HawkeyeTopology.word(e.status)).append("] ").append(e.badgeText.ifBlank { "--" }).append(" · ").append(e.label).append('\n')
        }
        sb.append("\nNODES:\n")
        nodes.values.forEach { n ->
            sb.append("- ").append(n.id).append(" [").append(HawkeyeTopology.word(n.status)).append("] ").append(n.name).append(" ").append(n.version).append(" ").append(n.meta).append('\n')
        }
        sb.append("\nFRONTEND HOT-DOM:\n")
        sb.append(HawkeyeDomCache.lastDomSnapshot?.neuralDump?.take(1200) ?: "(offline)\n")
        return redact(sb.toString())
    }
}

package com.q.app

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.webkit.WebView
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONObject
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

object PatchOrchestrator {
    private const val TAG = "PatchOrchestrator"
    private const val WATCH_TAG = "QPatchWatcher"
    private const val PREFS_NAME = "q_cutter_workspace_v1"
    private const val KEY_TOP_URL = "top_url"
    private const val KEY_ACTIVE_REPO = "active_patch_repo"

    private const val MAX_PULL_HOPS = 8
    private const val MAX_REPAIR_RETRIES = 3
    private const val PHASE_B_OP_TIMEOUT_MS = 60_000L
    private const val MAX_APPLIED_HASH_HISTORY = 64

    private val TOK_SPLIT = "===" + "SPLIT" + "==="
    private val TOK_BLOCK = "===" + "BLOCK" + "==="
    private val TOK_END_PATCH = "===" + "END_PATCH" + "==="
    private val TOK_PULL = "===" + "PULL" + "==="
    private val TOK_END_PULL = "===" + "END_PULL" + "==="

    private enum class PipelinePhase {
        IDLE,
        PHASE_A_INIT,
        PHASE_A_SLICE,
        PHASE_A_GENERATING,
        PHASE_A_PULL,
        PHASE_A_SLOW,
        PHASE_B_APPLYING,
        SUCCESS,
        ERROR
    }

    private data class FilePatch(val path: String, val patchBody: String)
    private data class CommittedFile(val repo: String, val path: String, val prevBlobSha: String, val commitSha: String)
    private data class PendingLatePatch(
        val rawPatch: String,
        val turnKey: String,
        val contentHash: String,
        val filePaths: List<String>,
        val promptTurnId: Int
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()
    private val applyNetIo = Executors.newCachedThreadPool()
    private val hotCacheIo = Executors.newSingleThreadExecutor()
    private val busy = AtomicBoolean(false)
    private val promptTurnSeq = AtomicInteger(0)

    private var activityRef: Activity? = null
    private var topWebViewRef: WebView? = null
    private var bottomWebViewRef: WebView? = null
    private var loopFillRef: View? = null
    private var loopStatusBarRef: LinearLayout? = null
    private var loopStatusTextRef: TextView? = null
    private var btnApplyLateRef: Button? = null
    private var btnDismissStatusRef: TextView? = null
    private var barPromptRef: EditText? = null
    private var btnPayloadRef: Button? = null
    private var onFlashRef: ((String, String, String) -> Unit)? = null
    private var bridge: AiWebBridge? = null
    private val bridges = mutableMapOf<WebView, AiWebBridge>()
    private var dpVal: Float = 1f

    private var activeRepo = "FFTBOT"
    private var sessionReady = false
    private var pullHopCount = 0
    private var repairAttempts = 0
    private var lastErrorFingerprint = ""
    private var lastBatchPatchHash = ""
    private var currentPhase = PipelinePhase.IDLE
    private var currentPct = 0
    private var currentStatus = "TAP RED \u25B2 TO INIT"

    // Strict session-wide SHA-256 idempotency sets
    private val appliedPatchHashes = LinkedHashSet<String>()
    private val inFlightPatchHashes = HashSet<String>()
    @Volatile private var pendingLatePatch: PendingLatePatch? = null

    private val logs = ArrayDeque<String>()
    private val lastCommitBatch = mutableListOf<CommittedFile>()
    private var hotCacheRunnable: Runnable? = null
    private var statusAutoHideRunnable: Runnable? = null

    fun attach(
        activity: Activity,
        topWebView: WebView,
        bottomWebView: WebView,
        loopFill: View,
        barPrompt: EditText,
        btnPayload: Button,
        dp: Float,
        onFlash: (title: String, sub: String, tone: String) -> Unit,
        loopStatusBar: LinearLayout? = null,
        loopStatusText: TextView? = null,
        btnApplyLate: Button? = null,
        btnDismissStatus: TextView? = null
    ) {
        activityRef = activity
        topWebViewRef = topWebView
        bottomWebViewRef = bottomWebView
        loopFillRef = loopFill
        loopStatusBarRef = loopStatusBar
        loopStatusTextRef = loopStatusText
        btnApplyLateRef = btnApplyLate
        btnDismissStatusRef = btnDismissStatus
        barPromptRef = barPrompt
        btnPayloadRef = btnPayload
        dpVal = dp
        onFlashRef = onFlash

        val prefs = activity.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        activeRepo = prefs.getString(KEY_ACTIVE_REPO, "FFTBOT") ?: "FFTBOT"

        val savedTop = prefs.getString(KEY_TOP_URL, "") ?: ""
        if (savedTop.isBlank() || savedTop.contains("fftbot-ofa6") || savedTop.contains("drvbot-bridge")) {
            prefs.edit().putString(KEY_TOP_URL, DevHubClient.FFTBOT_RENDER_URL).apply()
            mainHandler.post { topWebView.loadUrl(DevHubClient.FFTBOT_RENDER_URL) }
        }

        HotCacheStore.setEndpoints(
            activity,
            todayUrl = DevHubClient.DEV_HUB_URL + "?action=hotcache&scope=today&format=raw",
            historyUrl = DevHubClient.DEV_HUB_URL + "?action=hotcache&scope=history"
        )

        bridge = prepareAiView(bottomWebView)

        btnPayload.setOnClickListener { triggerPayload() }
        btnPayload.setOnLongClickListener {
            showControlDrawer()
            true
        }

        (loopFill.parent as? View)?.setOnClickListener { showControlDrawer() }
        loopStatusBar?.setOnClickListener { showControlDrawer() }
        btnApplyLate?.setOnClickListener { applyPendingLatePatch() }
        btnDismissStatus?.setOnClickListener {
            pendingLatePatch = null
            hideStatusBar()
        }

        loopFill.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {}
            override fun onViewDetachedFromWindow(v: View) {
                hotCacheRunnable?.let { mainHandler.removeCallbacks(it) }
                statusAutoHideRunnable?.let { mainHandler.removeCallbacks(it) }
                bridge?.stopWatching(keepPassive = false)
            }
        })

        sessionReady = false
        currentPhase = PipelinePhase.IDLE
        syncPayloadVisual()
        setProgress(0, "#00F5D4", "IDLE · TAP RED \u25B2 ($activeRepo)", showBar = false)
                log("DEV_HUB v4.1 armed (repo=$activeRepo, TwoPhaseWatcher+SHA256)")
        SelfUpdater.retryPending(activity.applicationContext, { isBusy() }, { m, e -> reportUpdate(m, e) })
        startHotCacheAutoSync()
        LocalRepoCache.prewarm(activeRepo) { log(it) }
    }

    /** Each AI session has its own WebView, so each one gets its own bridge. */
    fun prepareAiView(web: WebView): AiWebBridge = bridges.getOrPut(web) {
        AiWebBridge(
            webView = web,
            onReadyDetected = { reply -> handleAiReady(reply) },
            onPullDetected = { specs -> handleAiPull(specs) },
            onPatchDetected = { raw, turnKey -> handleAiPatch(raw, turnKey, isLateRecovery = false) },
            onNonPatchReply = { preview -> handleNonPatchReply(preview) },
            onStreamProgress = { chars -> handleAiStream(chars) },
            onBridgeError = { code, reason -> handlePhaseAError(code, reason) },
            onSlowWarning = { idleSec, totalSec, gen -> handlePhaseASlowWarning(idleSec, totalSec, gen) },
            onHeartbeat = { kind, chars, gen, elapsedMs -> handlePhaseAHeartbeat(kind, chars, gen, elapsedMs) },
            onLatePatchDetected = { raw, turnKey -> handleLatePatchArrival(raw, turnKey) }
        ).also { it.attach() }
    }

    fun useAiView(web: WebView) {
        onAiProviderSwitched()
        bottomWebViewRef = web
        bridge = prepareAiView(web)
    }

    fun forgetAiView(web: WebView) {
        bridges.remove(web)
    }

        fun isBusy(): Boolean = busy.get()

    // Native backstop: the JS watcher dies silently if the AI page reloads or crashes.
    // A live watcher reports at least every ~35s, so 150s of silence means it is gone.
    private const val NATIVE_SILENCE_MS = 150_000L
    private val silenceWatchdog = Runnable {
        if (busy.get() && currentPhase != PipelinePhase.PHASE_B_APPLYING) {
            handlePhaseAError("AI_STALLED_NO_OUTPUT", "No signal from AI page for ${NATIVE_SILENCE_MS / 1000}s")
        }
    }

    private fun armSilenceWatchdog() {
        mainHandler.removeCallbacks(silenceWatchdog)
        mainHandler.postDelayed(silenceWatchdog, NATIVE_SILENCE_MS)
    }

    fun onAiProviderSwitched() {
        bridge?.stopWatching(keepPassive = false)
        busy.set(false)
        sessionReady = false
        pullHopCount = 0
        repairAttempts = 0
        pendingLatePatch = null
        currentPhase = PipelinePhase.IDLE
        syncPayloadVisual()
        setProgress(0, "#00F5D4", "AI SWITCHED · TAP RED \u25B2", showBar = false)
        log("AI provider switched -> session gate reset to RED")
    }

    fun triggerPayload() {
        if (busy.get()) {
            flash("LOOP BUSY", currentStatus, "amber")
            return
        }

        if (!sessionReady) {
            runStep1SessionInit()
        } else {
            val userText = barPromptRef?.text?.toString()?.trim().orEmpty()
            if (userText.isEmpty()) {
                barPromptRef?.requestFocus()
                flash("WRITE PROMPT FIRST", "Type or speak prompt before tapping Cyan \u25B2", "amber")
                return
            }
            runStep3InjectPayload(userText)
        }
    }

    // ---- STEP 1: RED ▲ -> Pull DEV_HUB Init Prompt (Repo Map + Today HotCache) -> READY ----
        private fun runStep1SessionInit() {
        mainHandler.removeCallbacks(silenceWatchdog)
        busy.set(true)
        pullHopCount = 0
        repairAttempts = 0
        lastErrorFingerprint = ""
        pendingLatePatch = null
        currentPhase = PipelinePhase.PHASE_A_INIT
        setProgress(14, "#00F5D4", "STEP 1: PULLING $activeRepo INIT...", showBar = true)
        flash("RED \u25B2 INIT", "Pulling $activeRepo map + Today Hot Cache...", "red")
        log("Step 1: Fetching DEV_HUB prompt pack for $activeRepo")
        Log.i(WATCH_TAG, "PHASE_A_INIT repo=$activeRepo")
        updateHotCacheLoop("STEP 1: Fetching $activeRepo init prompt", "")

        io.execute {
            try {
                val u = DevHubClient.DEV_HUB_URL
                val repo = activeRepo
                val cachedPack = LocalRepoCache.getPrewarmedInit(repo)
                val serverPack = if (!cachedPack.isNullOrBlank()) {
                    log("Step 1: Using pre-warmed init pack (0ms)")
                    LocalRepoCache.refreshInitAsync(repo)
                    cachedPack
                } else {
                    try {
                        DevHubClient.fetchPromptInit(repo)
                            .replace("YOUR_DEV_HUB_EXEC_URL", u)
                            .replace(Regex("https://script\\.google\\.com/macros/s/[^\\s\"']+/dev"), u)
                    } catch (eFetch: Throwable) {
                        log("Server prompt fallback: ${eFetch.message}")
                        ""
                    }
                }

                val initPrompt = serverPack.trim()

                mainHandler.post {
                    setProgress(22, "#00F5D4", "INJECTING 1ST PROMPT...", showBar = true)
                    log("Injecting Step 1 v4.1 init (${initPrompt.length} chars) into AI pane")
                    focusAiPaneAndInject(initPrompt, "READY")
                }
            } catch (e: Throwable) {
                mainHandler.post { handleLoopError("APPLY_API_FAILED", "DEV_HUB INIT FAILED: ${e.message ?: "Network error"}", keepPassive = false) }
            }
        }
    }

    private fun handleAiReady(reply: String) {
        busy.set(false)
        sessionReady = true
        currentPhase = PipelinePhase.IDLE
        syncPayloadVisual()
        setProgress(30, "#10B981", "$activeRepo READY", showBar = true, autoHideMs = 2500L)
        flash("REPO PULLED -> READY", "Cyan \u25B2 armed for $activeRepo", "green")
        log("AI confirmed READY: ${reply.take(80)}")
        Log.i(WATCH_TAG, "PHASE_A_READY repo=$activeRepo")
        updateHotCacheLoop("READY ($activeRepo)", "")
    }

    private fun focusAiPaneAndInject(text: String, expectMode: String) {
        val act = activityRef
        val prompt = barPromptRef
        val wv = bottomWebViewRef
        try {
            if (act != null && prompt != null) {
                val imm = act.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                imm?.hideSoftInputFromWindow(prompt.windowToken, 0)
                prompt.clearFocus()
            }
            if (wv != null) {
                wv.isFocusable = true
                wv.isFocusableInTouchMode = true
                wv.requestFocusFromTouch()
                wv.requestFocus()
            }
        } catch (e: Throwable) {
            Log.w(TAG, "Focus handoff warning: ${e.message}")
                }
        armSilenceWatchdog()
        mainHandler.postDelayed({
            bridge?.injectAndWatch(text, expectMode)
        }, 25L)
    }

    private fun isTradeAnalysisPrompt(prompt: String): Boolean {
        val low = prompt.lowercase()
        val editRe = Regex("""\b(fix|patch|change|edit|add|remove|delete|update|refactor|rename|move|color|colour|theme|button|css|html|layout|zoom|splitter|implement|write code|code)\b|\.(js|html|css|kt|json|gs)\b""")
        if (editRe.containsMatchIn(low)) return false
        val tradeRe = Regex("""\b(trade|trades|fetails|details|pnl|p&l|profit|loss|losses|balance|bal|win\s*rate|winrate|drawdown|dd|streak|martingale|mg|ladder|history|today|session|summary|report|status|stats|performance)\b""")
        return tradeRe.containsMatchIn(low)
    }

    // ---- STEP 3: CYAN ▲ -> Live Trade Telemetry OR Auto-Grep + Deduplicated Slice + 3-in-1 Injection ----
        private fun runStep3InjectPayload(userPrompt: String) {
        mainHandler.removeCallbacks(silenceWatchdog)
        busy.set(true)
        pullHopCount = 0
        repairAttempts = 0
        lastErrorFingerprint = ""
        pendingLatePatch = null
        val turnId = promptTurnSeq.incrementAndGet()

        barPromptRef?.setText("")
        val isTradeQuery = activeRepo.equals("FFTBOT", ignoreCase = true) && isTradeAnalysisPrompt(userPrompt)

        if (isTradeQuery) {
            currentPhase = PipelinePhase.PHASE_A_GENERATING
            setProgress(44, "#00F5D4", "PULLING LIVE RENDER /trade...", showBar = true)
            flash("LIVE TRADE FETCH", "Fetching Render /trade + DEV_HUB HotCache...", "cyan")
            log("Step 3 (TRADE QUERY #$turnId): ${userPrompt.take(100)}")
            updateHotCacheLoop("STEP 3: Fetching live trade telemetry", "")

            io.execute {
                try {
                    val renderBlock = try {
                        DevHubClient.formatRenderTradeSummary(DevHubClient.fetchRenderTrade())
                    } catch (e: Throwable) {
                        "=== LIVE RENDER /trade ERROR: ${e.message} ===\n"
                    }
                    val hubBlock = HotCacheStore.buildContextSnapshot(activityRef).trim()
                    refreshHotCacheOnce(force = false)

                    val tradePayload = buildString {
                        append("[USER TRADE QUESTION — Live FFTBOT Telemetry]\n")
                        append(userPrompt).append("\n\n")
                        append(renderBlock).append("\n")
                        if (hubBlock.isNotBlank()) {
                            append("=== DEV_HUB IST ROLLING SNAPSHOT (00:00 IST -> NOW; NOTE: crosses 05:30 IST UTC reset) ===\n")
                            append(hubBlock).append("\n\n")
                        }
                        append("[INSTRUCTION]\n")
                        append("Answer directly using the LIVE RENDER /trade numbers above as the authoritative source for the current FFTBOT UTC day (05:30 IST onward). Clearly separate any pre-05:30 IST numbers if mentioning the DEV_HUB IST snapshot. Do NOT edit code or emit a patch.")
                    }

                    mainHandler.post {
                        setProgress(56, "#00F5D4", "INJECTING TRADE DATA...", showBar = true)
                        flash("TRADE DATA -> AI", "Injected live Render /trade snapshot", "cyan")
                        log("Injecting live trade telemetry (${tradePayload.length} chars)")
                        focusAiPaneAndInject(tradePayload, "INFO")
                    }
                } catch (e: Throwable) {
                    mainHandler.post { handleLoopError("APPLY_API_FAILED", "TRADE FETCH FAILED: ${e.message ?: "Network error"}", keepPassive = false) }
                }
            }
            return
        }

        currentPhase = PipelinePhase.PHASE_A_SLICE
        setProgress(42, "#00F5D4", "SLICING $activeRepo CODE...", showBar = true)
        flash("CYAN \u25B2 SLICING", "Auto-slicing $activeRepo via DEV_HUB...", "cyan")
        log("Step 3 (Turn #$turnId): User prompt -> ${userPrompt.take(100)}")
        Log.i(WATCH_TAG, "PHASE_A_START turn=$turnId repo=$activeRepo")
        updateHotCacheLoop("STEP 3: Auto-slicing $activeRepo", "")

        io.execute {
            try {
                val autoSliceText = buildAutoSlice(activeRepo, userPrompt)
                val fullPayload = buildString {
                    append("[USER INSTRUCTION — Repo: 888znq/").append(activeRepo).append("]\n")
                    append(userPrompt).append("\n\n")
                    if (autoSliceText.isNotBlank()) {
                        append("[AUTO-SLICED SOURCE FROM DEV_HUB]\n")
                        append(autoSliceText).append("\n\n")
                    }
                    append("[STRICT OUTPUT CONTRACT]\n")
                                        append("- If you need exact lines from another file first, output ONLY:\n")
                    append(TOK_PULL).append("\nrelative/path:start-end (or just relative/path for the whole file)\n").append(TOK_END_PULL).append("\n")
                    append("- Otherwise output ONE fenced code block with:\n")
                    append("  ==== FILE: relative/path ====\n")
                    append("  <exact unique OLD lines>\n")
                    append("  ").append(TOK_SPLIT).append("\n")
                    append("  <NEW lines>\n")
                    append("  (Use ").append(TOK_BLOCK).append(" between edits in the same file.)\n")
                    append("- Immediately after the closing fence output ONLY: ").append(TOK_END_PATCH)
                }

                mainHandler.post {
                    currentPhase = PipelinePhase.PHASE_A_GENERATING
                    setProgress(52, "#00F5D4", "Generating patch...", showBar = true)
                    flash("PAYLOAD -> AI PANE", "Injected prompt + slice + patch rules", "purple")
                    log("Injecting 3-in-1 payload (${fullPayload.length} chars)")
                    focusAiPaneAndInject(fullPayload, "PATCH")
                }
            } catch (e: Throwable) {
                mainHandler.post { handleLoopError("APPLY_API_FAILED", "SLICE FAILED: ${e.message ?: "DEV_HUB slice error"}", keepPassive = false) }
            }
        }
    }

    private fun handleNonPatchReply(preview: String) {
        busy.set(false)
        currentPhase = PipelinePhase.IDLE
        setProgress(30, "#10B981", "AI REPLIED (PASSIVE WATCH ON)", showBar = true, autoHideMs = 4000L)
        val clean = preview.replace("\n", " ").trim()
        flash("AI REPLIED", clean.take(78), "green")
        log("AI replied (non-patch; passive late watcher kept alive): ${clean.take(140)}")
        updateHotCacheLoop("AI REPLIED", clean.take(240))
    }

    private fun handlePhaseAHeartbeat(kind: String, chars: Int, generating: Boolean, elapsedMs: Long) {
        if (!busy.get()) return
                if (currentPhase == PipelinePhase.PHASE_B_APPLYING) return
        armSilenceWatchdog()
        val sec = (elapsedMs / 1000L).toInt()
        if (kind == "RECOVERED") {
            Log.i(WATCH_TAG, "HEARTBEAT_RECOVERED chars=$chars gen=$generating elapsedSec=$sec")
            log("AI activity resumed after slow warning (${chars}c, ${sec}s)")
        }
        currentPhase = PipelinePhase.PHASE_A_GENERATING
        val pct = (54 + (chars / 180).coerceAtMost(18)).coerceIn(54, 72)
        val label = when {
            chars > 0 -> "Generating patch (${chars}c · ${sec}s)..."
            generating -> "Generating patch (thinking ${sec}s)..."
            else -> "Waiting for AI (${sec}s)..."
        }
        setProgress(pct, "#00F5D4", label, showBar = true)
    }

    private fun handlePhaseASlowWarning(idleSec: Int, totalSec: Int, generating: Boolean) {
                if (!busy.get() || currentPhase == PipelinePhase.PHASE_B_APPLYING) return
        armSilenceWatchdog()
        currentPhase = PipelinePhase.PHASE_A_SLOW
        val label = "Slow (${idleSec}s idle) — still listening for patch..."
        setProgress(currentPct.coerceAtLeast(60), "#F59E0B", label, showBar = true)
        flash("STILL LISTENING", "Taking longer than usual (${totalSec}s) — watcher active", "amber")
        log("SLOW_WARNING: idle=${idleSec}s total=${totalSec}s gen=$generating (watcher stays alive)")
        updateHotCacheLoop("SLOW WAIT (${idleSec}s)", "Still listening")
    }

    private fun handlePhaseAError(code: String, reason: String) {
        Log.w(WATCH_TAG, "PHASE_A_STALL code=$code reason=$reason")
        // Keep passive late-arrival observer running when a PATCH watch stalls
        val keepPassive = (code == "AI_STALLED_NO_OUTPUT")
        handleLoopError(code, reason, keepPassive = keepPassive)
    }

    private fun handleLatePatchArrival(rawPatch: String, turnKey: String) {
        val files = splitMultiFilePatch(rawPatch)
        if (files.isEmpty()) {
            Log.d(WATCH_TAG, "LATE_PATCH_IGNORED_UNPARSEABLE turn=$turnKey len=${rawPatch.length}")
            return
        }
        val contentHash = computePatchHash(files)
        val alreadyDone = synchronized(appliedPatchHashes) {
            appliedPatchHashes.contains(contentHash) || inFlightPatchHashes.contains(contentHash)
        }
        if (alreadyDone) {
            Log.i(WATCH_TAG, "IDEMPOTENCY_CHECK hash=${contentHash.take(12)} turn=$turnKey result=DUPLICATE_SKIP (late)")
            return
        }

        // If we are still actively listening in Phase A (including Amber Slow), auto-resume straight into Phase B!
        if (busy.get() && currentPhase != PipelinePhase.PHASE_B_APPLYING) {
            Log.i(WATCH_TAG, "LATE_PATCH_AUTO_RESUME hash=${contentHash.take(12)} turn=$turnKey files=${files.map { it.path }}")
            handleAiPatch(rawPatch, turnKey, isLateRecovery = true)
            return
        }

        // Otherwise (after hard stall red bar or non-patch settle), surface 1-tap recovery banner without dropping the patch
        val existing = pendingLatePatch
        if (existing != null && existing.contentHash == contentHash) return

        val pending = PendingLatePatch(
            rawPatch = rawPatch,
            turnKey = turnKey,
            contentHash = contentHash,
            filePaths = files.map { it.path },
            promptTurnId = promptTurnSeq.get()
        )
        pendingLatePatch = pending
        Log.i(WATCH_TAG, "LATE_PATCH_STAGED hash=${contentHash.take(12)} turn=$turnKey files=${pending.filePaths}")
        log("LATE PATCH READY (${pending.filePaths.size} file · ${contentHash.take(8)}): ${pending.filePaths}")
        setProgress(
            75,
            "#F59E0B",
            "Late patch ready (${files.size}f · ${contentHash.take(6)})",
            showBar = true,
            showApplyBtn = true
        )
        flash("LATE PATCH DETECTED", "Tap APPLY PATCH (${files.size} file · ${contentHash.take(6)})", "amber")
        updateHotCacheLoop("LATE PATCH READY (${contentHash.take(6)})", "")
    }

    fun applyPendingLatePatch() {
        val pending = pendingLatePatch
        if (pending == null) {
            flash("NO PENDING PATCH", "Nothing waiting to recover", "amber")
            return
        }
        if (busy.get()) {
            flash("LOOP BUSY", currentStatus, "amber")
            return
        }
        pendingLatePatch = null
        Log.i(WATCH_TAG, "LATE_PATCH_USER_APPLY hash=${pending.contentHash.take(12)} turn=${pending.turnKey}")
        handleAiPatch(pending.rawPatch, pending.turnKey, isLateRecovery = true)
    }

    // ---- TEST / DIAGNOSTIC HOOKS (for deterministic ADB verification) ----
    fun getWatcherDiagnostics(): String {
        val appliedCnt = synchronized(appliedPatchHashes) { appliedPatchHashes.size }
        val pendingHash = pendingLatePatch?.contentHash?.take(8) ?: "none"
        return "phase=$currentPhase busy=${busy.get()} repo=$activeRepo pullHops=$pullHopCount/$MAX_PULL_HOPS appliedHashes=$appliedCnt pendingLate=$pendingHash status=$currentStatus"
    }

    fun simulateSlowWarningForTest() {
        mainHandler.post {
            busy.set(true)
            currentPhase = PipelinePhase.PHASE_A_GENERATING
            handlePhaseASlowWarning(idleSec = 40, totalSec = 95, generating = false)
        }
    }

    fun simulateLatePatchForTest(rawPatch: String, turnKey: String = "sim-turn") {
        mainHandler.post {
            busy.set(false)
            currentPhase = PipelinePhase.ERROR
            handleLatePatchArrival(rawPatch, turnKey)
        }
    }

    private fun mergeOverlappingSpecs(rawSpecs: List<String>, maxCount: Int = 2): List<String> {
        val byFile = LinkedHashMap<String, MutableList<Pair<Int, Int>>>()
        val specRe = Regex("""^(.+):(\d+)-(\d+)$""")
        for (s in rawSpecs) {
            val m = specRe.matchEntire(s.trim()) ?: continue
            val path = m.groupValues[1].trim()
            val a = m.groupValues[2].toIntOrNull() ?: continue
            val b = m.groupValues[3].toIntOrNull() ?: continue
            val lo = minOf(a, b).coerceAtLeast(1)
            val hi = maxOf(a, b).coerceAtLeast(lo)
            byFile.getOrPut(path) { mutableListOf() }.add(lo to hi)
        }
        val out = mutableListOf<String>()
        for ((path, ranges) in byFile) {
            ranges.sortBy { it.first }
            var curLo = ranges[0].first
            var curHi = ranges[0].second
            for (i in 1 until ranges.size) {
                val (lo, hi) = ranges[i]
                if (lo <= curHi + 10) {
                    curHi = maxOf(curHi, hi)
                } else {
                    out.add("$path:$curLo-$curHi")
                    curLo = lo
                    curHi = hi
                }
            }
            out.add("$path:$curLo-$curHi")
            if (out.size >= maxCount) break
        }
        return out.take(maxCount)
    }

    private fun buildAutoSlice(repo: String, prompt: String): String {
        val t0 = System.currentTimeMillis()
        if (LocalRepoCache.isHydrated(repo)) {
            val localHit = LocalRepoCache.localAutoSlice(repo, prompt).orEmpty()
            val dt = System.currentTimeMillis() - t0
            log(if (localHit.isNotEmpty()) "RAM auto-slice hit in ${dt}ms (${localHit.length}c)" else "RAM auto-slice (0 hits, skipped GAS) in ${dt}ms")
            return localHit
        }
        val stop = setOf(
            "the", "and", "for", "with", "this", "that", "from", "into", "make", "change", "update",
            "please", "want", "need", "add", "fix", "remove", "button", "color", "text", "show", "hide",
            "light", "dark", "purple", "green", "blue", "white", "black", "red", "yellow"
        )
        val keywords = Regex("[A-Za-z0-9_./-]{3,}").findAll(prompt)
            .map { it.value }
            .filter { it.lowercase() !in stop }
            .distinct()
            .take(3)
            .toList()

        val rawSpecs = mutableListOf<String>()
        for (kw in keywords) {
            if (kw.contains(".") && !kw.startsWith(".")) {
                rawSpecs.add("$kw:1-120")
            }
        }

        if (rawSpecs.size < 2 && keywords.isNotEmpty()) {
            val pool = Executors.newFixedThreadPool(keywords.size.coerceAtMost(3))
            try {
                val futures = keywords.map { kw ->
                    pool.submit<List<String>> {
                        val found = mutableListOf<String>()
                        try {
                            val res = DevHubClient.grep(repo, kw, 6)
                            val hits = res.optJSONObject("grep")?.optJSONArray("hits")
                            if (hits != null) {
                                for (i in 0 until hits.length()) {
                                    val h = hits.optJSONObject(i) ?: continue
                                    val p = h.optString("path")
                                    val ln = h.optInt("line", 1)
                                    if (p.isNotBlank()) {
                                        found.add("$p:${(ln - 25).coerceAtLeast(1)}-${ln + 35}")
                                    }
                                    if (found.size >= 2) break
                                }
                            }
                        } catch (_: Throwable) {}
                        found
                    }
                }
                for (f in futures) {
                    val list = try { f.get(10, TimeUnit.SECONDS) } catch (_: Throwable) { emptyList() }
                    rawSpecs.addAll(list)
                }
            } finally {
                pool.shutdownNow()
            }
        }

        val merged = mergeOverlappingSpecs(rawSpecs, maxCount = 2)
        if (merged.isEmpty()) return ""
        return try {
            DevHubClient.slice(repo, merged, live = true).take(8500)
        } catch (e: Throwable) {
            log("Auto-slice fallback (AI can use PULL): ${e.message}")
            ""
        }
    }

    private fun handleAiStream(chars: Int) {
                if (!busy.get() || currentPhase == PipelinePhase.PHASE_B_APPLYING) return
        armSilenceWatchdog()
        currentPhase = PipelinePhase.PHASE_A_GENERATING
        val pct = (54 + (chars / 180).coerceAtMost(18)).coerceIn(54, 72)
        setProgress(pct, "#00F5D4", "Generating patch (${chars}c)...", showBar = true)
    }

    // ---- SILENT ===PULL=== HOP (Resets Phase A Generation Heartbeat) ----
    private fun handleAiPull(specs: List<String>) {
        if (specs.isEmpty()) {
            handleLoopError("PATCH_PARSE_ERROR", "AI emitted empty PULL block", keepPassive = true)
            return
        }
        pullHopCount++
        Log.i(WATCH_TAG, "PULL_HOP hop=$pullHopCount/$MAX_PULL_HOPS specs=$specs")
        if (pullHopCount > MAX_PULL_HOPS) {
            handleLoopError("AI_STALLED_NO_OUTPUT", "Exceeded $MAX_PULL_HOPS file-inspection PULL hops", keepPassive = true)
            return
                }
        mainHandler.removeCallbacks(silenceWatchdog)
        currentPhase = PipelinePhase.PHASE_A_PULL
        val firstFile = specs.firstOrNull()?.substringBefore(':')?.takeLast(24).orEmpty()
        setProgress(58, "#A855F7", "Reading file $pullHopCount/$MAX_PULL_HOPS ($firstFile)...", showBar = true)
        flash("READING FILE $pullHopCount/$MAX_PULL_HOPS", specs.joinToString(", ").take(60), "purple")
        log("Silent PULL #$pullHopCount/$MAX_PULL_HOPS -> $specs")

        io.execute {
            try {
                                val slices = LocalRepoCache.localSliceSpecs(activeRepo, specs)?.also { log("RAM PULL hit (0 GAS)") }
                    ?: DevHubClient.slice(
                        activeRepo,
                        specs.map { if (Regex(""":\d+-\d+$""").containsMatchIn(it)) it else "$it:1-4000" },
                        live = true
                    )
                val nextRule = if (pullHopCount >= MAX_PULL_HOPS - 1) {
                    "Now output ONLY the final fenced patch block ending with $TOK_END_PATCH."
                } else {
                    "If you still need exact lines from another file, emit another $TOK_PULL block; otherwise output ONLY the final fenced patch block ending with $TOK_END_PATCH."
                }
                val msg = "[DEV_HUB SLICE #$pullHopCount — 888znq/$activeRepo]\n$slices\n\n$nextRule"
                mainHandler.post {
                    currentPhase = PipelinePhase.PHASE_A_GENERATING
                    setProgress(60, "#00F5D4", "Generating patch (after read $pullHopCount)...", showBar = true)
                    focusAiPaneAndInject(msg, "PATCH")
                }
            } catch (e: Throwable) {
                mainHandler.post { handleLoopError("APPLY_API_FAILED", "PULL SLICE ERROR: ${e.message ?: "Slice failed"}", keepPassive = false) }
            }
        }
    }

    // ---- SHA-256 IDEMPOTENCY HELPER ----
    private fun computePatchHash(files: List<FilePatch>): String {
        val normalized = files.joinToString("\n---FILE---\n") { fp ->
            val cleanBody = fp.patchBody.replace("\r\n", "\n").replace("\r", "\n").trim()
            "${fp.path.trim()}\n$cleanBody"
        }
        val payload = "$activeRepo|$normalized"
        val digest = MessageDigest.getInstance("SHA-256").digest(payload.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun markPatchApplied(contentHash: String) {
        synchronized(appliedPatchHashes) {
            inFlightPatchHashes.remove(contentHash)
            appliedPatchHashes.add(contentHash)
            while (appliedPatchHashes.size > MAX_APPLIED_HASH_HISTORY) {
                val first = appliedPatchHashes.firstOrNull() ?: break
                appliedPatchHashes.remove(first)
            }
        }
        lastBatchPatchHash = contentHash
    }

    private fun clearInFlightHash(contentHash: String) {
        synchronized(appliedPatchHashes) {
            inFlightPatchHashes.remove(contentHash)
        }
    }

    private fun <T> runPhaseBTimed(opName: String, block: () -> T): T {
        val fut = applyNetIo.submit<T> { block() }
        return try {
            fut.get(PHASE_B_OP_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (e: TimeoutException) {
            fut.cancel(true)
            throw IllegalStateException("$opName timed out after ${PHASE_B_OP_TIMEOUT_MS / 1000}s")
        } catch (e: java.util.concurrent.ExecutionException) {
            throw (e.cause ?: e)
        }
    }

    // ---- PHASE B: ISOLATED ATOMIC PATCH APPLY + SELF-REPAIR + RENDER DEPLOY ----
    private fun handleAiPatch(rawPatch: String, turnKey: String = "active", isLateRecovery: Boolean = false) {
        val files = splitMultiFilePatch(rawPatch)
        if (files.isEmpty()) {
            Log.w(WATCH_TAG, "PATCH_PARSE_ERROR turn=$turnKey len=${rawPatch.length}")
            triggerSelfRepair(
                path = "(unknown)",
                errCode = "PATCH_PARSE_ERROR",
                errMsg = "Missing '==== FILE: relative/path ====' header or $TOK_SPLIT marker.",
                actualSnippet = "",
                lineStart = 0,
                lineEnd = 0
            )
            return
        }

        val contentHash = computePatchHash(files)
        val allowApply = synchronized(appliedPatchHashes) {
            if (appliedPatchHashes.contains(contentHash) || inFlightPatchHashes.contains(contentHash)) {
                false
            } else {
                inFlightPatchHashes.add(contentHash)
                true
            }
        }
        if (!allowApply) {
            Log.i(WATCH_TAG, "IDEMPOTENCY_CHECK hash=${contentHash.take(12)} turn=$turnKey result=DUPLICATE_SKIP")
            log("Duplicate patch skipped (SHA-256 ${contentHash.take(8)})")
                        flash("ALREADY APPLIED", "Skipped duplicate patch (${contentHash.take(6)})", "amber")
            // Release the loop unless a real Phase B apply is still running.
            if (busy.get() && currentPhase != PipelinePhase.PHASE_B_APPLYING) {
                busy.set(false)
                currentPhase = PipelinePhase.IDLE
                setProgress(30, "#10B981", "Duplicate patch skipped", showBar = true, autoHideMs = 4000L)
            }
            return
        }

        Log.i(WATCH_TAG, "IDEMPOTENCY_CHECK hash=${contentHash.take(12)} turn=$turnKey result=ALLOW")
        Log.i(WATCH_TAG, "PHASE_B_START files=${files.map { it.path }} hash=${contentHash.take(12)} recovered=$isLateRecovery")

        busy.set(true)
        pendingLatePatch = null
        currentPhase = PipelinePhase.PHASE_B_APPLYING
        bridge?.stopWatching(keepPassive = false)

        val labelPrefix = if (isLateRecovery) "Recovering" else "Applying"
        setProgress(76, "#A855F7", "$labelPrefix patch (${files.size} file${if (files.size == 1) "" else "s"})...", showBar = true)
        flash("APPLYING PATCH", "Committing ${files.size} file(s) to $activeRepo...", "purple")
        log("Phase B started (${files.size} file, sha=${contentHash.take(8)}, recovered=$isLateRecovery): ${files.map { it.path }}")
        updateHotCacheLoop("PHASE B: Applying ${files.size} file(s)", "")

        io.execute {
            val isFftbot = activeRepo.equals("FFTBOT", ignoreCase = true)
            val preDeployFut = if (isFftbot) {
                hotCacheIo.submit<Pair<String, Long>> {
                    DevHubClient.fetchRenderIndexEtag() to DevHubClient.fetchRenderBootEpoch()
                }
            } else null
            val touchedPublicOnly = files.all { it.path.startsWith("public/") }

            // BARE-METAL FAST PATH: Apply directly on live Render container (<1s for UI, background GitHub sync)
            if (isFftbot) {
                val renderPatch = buildDevPatchPayload(files)
                if (renderPatch.isNotBlank() && touchedPublicOnly) {
                    val tHot = System.currentTimeMillis()
                    val hot = try {
                        runPhaseBTimed("Render hot-apply") {
                            DevHubClient.applyRenderDevPatch(renderPatch, autoPush = false)
                        }
                    } catch (e: Throwable) {
                        JSONObject().put("ok", false).put("error", e.message ?: "net")
                    }
                    if (hot.optBoolean("ok", false)) {
                        val dt = System.currentTimeMillis() - tHot
                        markPatchApplied(contentHash)
                        for (fp in files) LocalRepoCache.applyPatchToRam(activeRepo, fp.path, fp.patchBody)
                        Log.i(WATCH_TAG, "PHASE_B_SUCCESS path=render-hot-apply hash=${contentHash.take(12)} ms=$dt")
                        mainHandler.post {
                            setProgress(98, "#00F5D4", "Applying patch -> Reloading (${dt}ms)...", showBar = true)
                            topWebViewRef?.clearCache(true)
                            topWebViewRef?.loadUrl(DevHubClient.FFTBOT_RENDER_URL + "?_r=" + System.currentTimeMillis())
                            busy.set(false)
                            currentPhase = PipelinePhase.SUCCESS
                            setProgress(100, "#10B981", "Success · Hot-apply live (${dt}ms)", showBar = true, autoHideMs = 5000L)
                            flash("LIVE HOT-APPLY (${dt}ms)", "Top pane reloaded · syncing GitHub in bg", "green")
                            log("PATCH LOOP COMPLETE (HOT-APPLY ${dt}ms): ${files.map { it.path }}")
                            updateHotCacheLoop("HOT-APPLY LIVE (${dt}ms)", "")
                        }
                        hotCacheIo.execute {
                            try {
                                DevHubClient.emitThirdEyeAsync(if (dt <= 400L) "OK" else "DRIFT", "L4", "P20", "E06", "S1", dt, "HOT-APPLY live ${dt}ms: ${files.map { it.path }}")
                                val tPush = System.currentTimeMillis()
                                val pr = DevHubClient.pushRenderDevPatch()
                                if (pr.optBoolean("ok", false)) {
                                    val sha = pr.optString("sha", "").take(7)
                                    log("BG GitHub push OK via Render in ${System.currentTimeMillis() - tPush}ms ($sha)")
                                } else {
                                    log("BG Render push skipped (${pr.optString("error").take(60)}) -> syncing via DEV_HUB")
                                    for (fp in files) {
                                        val cr = DevHubClient.applyCodePatch(activeRepo, fp.path, fp.patchBody, "Q APK bg-sync: ${fp.path}")
                                        val sha = cr.optJSONObject("execution")?.optJSONObject("verified_diff")?.optString("commit_sha", "")?.take(7) ?: ""
                                        log("BG DEV_HUB sync ${fp.path} ok=${cr.optBoolean("ok")} ($sha)")
                                    }
                                }
                            } catch (e: Throwable) {
                                log("BG GitHub sync warning: ${e.message}")
                            }
                        }
                        return@execute
                    } else {
                        log("Render hot-apply skipped (${hot.optString("error").take(90)}) -> fallback DEV_HUB")
                    }
                } else if (renderPatch.isNotBlank()) {
                    val tSrv = System.currentTimeMillis()
                    val srv = try {
                        runPhaseBTimed("Render direct commit+push") {
                            DevHubClient.applyRenderDevPatch(renderPatch, autoPush = true)
                        }
                    } catch (e: Throwable) {
                        JSONObject().put("ok", false).put("error", e.message ?: "net")
                    }
                    if (srv.optBoolean("ok", false) && srv.optString("stage") == "pushed") {
                        val dt = System.currentTimeMillis() - tSrv
                        val sha = srv.optString("sha").ifBlank { srv.optJSONObject("push")?.optString("sha").orEmpty() }
                        markPatchApplied(contentHash)
                        for (fp in files) LocalRepoCache.applyPatchToRam(activeRepo, fp.path, fp.patchBody)
                        Log.i(WATCH_TAG, "PHASE_B_SUCCESS path=render-direct-push sha=${sha.take(7)} hash=${contentHash.take(12)} ms=$dt")
                        log("Direct Render commit+push OK in ${dt}ms (${sha.take(7)})")
                        mainHandler.post {
                            setProgress(84, "#10B981", "Pushed ${sha.take(7)} (${dt}ms) · Watching Render...", showBar = true)
                            flash("PUSHED VIA RENDER", "$activeRepo @ ${sha.take(7)} (${dt}ms)", "green")
                        }
                        val (beforeEtag, beforeBoot) = try {
                            preDeployFut?.get(3, TimeUnit.SECONDS) ?: ("" to 0L)
                        } catch (_: Throwable) { "" to 0L }
                        pollRenderDeployDirect(sha, beforeEtag, beforeBoot, false)
                        return@execute
                    } else {
                        log("Direct Render push skipped (${srv.optString("stage")}/${srv.optString("error").take(70)}) -> fallback DEV_HUB")
                    }
                }
            }

            val batch = mutableListOf<CommittedFile>()
            var lastSha = ""

            for ((idx, fp) in files.withIndex()) {
                val resp = try {
                    runPhaseBTimed("DEV_HUB apply (${fp.path})") {
                        DevHubClient.applyCodePatch(
                            repo = activeRepo,
                            path = fp.path,
                            patch = fp.patchBody,
                            message = "Q APK auto-patch: ${fp.path}"
                        )
                    }
                } catch (e: Throwable) {
                    clearInFlightHash(contentHash)
                    Log.e(WATCH_TAG, "PHASE_B_ERROR code=APPLY_API_FAILED file=${fp.path} err=${e.message}")
                    mainHandler.post {
                        handleLoopError("APPLY_API_FAILED", "${fp.path}: ${e.message ?: "POST failed"}", keepPassive = false)
                    }
                    return@execute
                }

                if (!resp.optBoolean("ok", false)) {
                    clearInFlightHash(contentHash)
                    val code = resp.optString("error_code", "PATCH_PARSE_ERROR")
                    val msg = resp.optString("error", "Patch validation failed")
                    val snippet = resp.optString("actual_snippet", "")
                    val lStart = resp.optInt("snippet_line_start", 0)
                    val lEnd = resp.optInt("snippet_line_end", 0)
                    Log.w(WATCH_TAG, "PHASE_B_VALIDATION_ERR file=${fp.path} code=$code msg=$msg")
                    mainHandler.post {
                        triggerSelfRepair(fp.path, code, msg, snippet, lStart, lEnd)
                    }
                    return@execute
                }

                val diff = resp.optJSONObject("execution")?.optJSONObject("verified_diff")
                val commitSha = diff?.optString("commit_sha", "") ?: ""
                val prevSha = diff?.optString("prev_blob_sha", "") ?: ""
                lastSha = commitSha
                batch.add(CommittedFile(activeRepo, fp.path, prevSha, commitSha))
                LocalRepoCache.applyPatchToRam(activeRepo, fp.path, fp.patchBody)
                log("Committed ${fp.path} (${commitSha.take(7)}) [${idx + 1}/${files.size}]")
            }

            markPatchApplied(contentHash)
            Log.i(WATCH_TAG, "PHASE_B_SUCCESS path=devhub sha=${lastSha.take(7)} hash=${contentHash.take(12)} files=${batch.size}")

            synchronized(lastCommitBatch) {
                lastCommitBatch.clear()
                lastCommitBatch.addAll(batch)
            }

            mainHandler.post {
                setProgress(84, "#10B981", "Committed ${lastSha.take(7)} (${batch.size}f)", showBar = true)
                flash("PATCHED & COMMITTED", "$activeRepo @ ${lastSha.take(7)} (${batch.size} file)", "green")
                updateHotCacheLoop("COMMITTED $activeRepo @ ${lastSha.take(7)}", "")
            }

            if (isFftbot) {
                val (beforeEtag, beforeBoot) = try {
                    preDeployFut?.get(3, TimeUnit.SECONDS) ?: ("" to 0L)
                } catch (_: Throwable) { "" to 0L }
                pollRenderDeployDirect(lastSha, beforeEtag, beforeBoot, touchedPublicOnly)
            } else {
                mainHandler.post {
                    busy.set(false)
                    currentPhase = PipelinePhase.SUCCESS
                    setProgress(100, "#10B981", "Success · $activeRepo committed (${lastSha.take(7)})", showBar = true, autoHideMs = 5000L)
                                        flash("Q PATCH COMPLETE", "Pushed ${lastSha.take(7)} to 888znq/Q", "green")
                    if (activeRepo.equals("Q", ignoreCase = true)) {
                        val sha = batch.lastOrNull { !SelfUpdater.isBuildIgnored(it.path) }?.commitSha
                        val app = activityRef?.applicationContext
                        if (sha != null && app != null) {
                            SelfUpdater.start(app, sha, { isBusy() }, { m, e -> reportUpdate(m, e) })
                        }
                    }
                }
            }
        }
    }

        private fun reportUpdate(text: String, isError: Boolean) {
        mainHandler.post {
            log(text)
            if (isError) flash("UPDATE FAILED", text.take(80), "red")
            if (!busy.get()) {
                setProgress(if (isError) 100 else 96, if (isError) "#EF4444" else "#A855F7", text, showBar = true)
            }
        }
    }

    private fun triggerSelfRepair(
        path: String,
        errCode: String,
        errMsg: String,
        actualSnippet: String,
        lineStart: Int,
        lineEnd: Int
    ) {
        val fp = "$path|$errCode|$errMsg"
        repairAttempts++
        updateHotCacheLoop("SELF-REPAIR $repairAttempts/$MAX_REPAIR_RETRIES ($path)", "[$errCode] $errMsg")

        if (repairAttempts > MAX_REPAIR_RETRIES || fp == lastErrorFingerprint) {
            handleLoopError("PATCH_PARSE_ERROR", "$errCode in $path: $errMsg", keepPassive = true)
            return
        }
        lastErrorFingerprint = fp
        currentPhase = PipelinePhase.PHASE_A_GENERATING

        setProgress(74, "#F59E0B", "Self-repair $repairAttempts/$MAX_REPAIR_RETRIES ($path)...", showBar = true)
        flash("SELF-REPAIR $repairAttempts/$MAX_REPAIR_RETRIES", "$errCode in $path -> feeding real lines", "amber")
        log("Self-repair $repairAttempts/$MAX_REPAIR_RETRIES: [$errCode] $errMsg")

        val repairPrompt = buildString {
            append("PATCH ERROR ($errCode) in $path: $errMsg\n")
            if (actualSnippet.isNotBlank()) {
                append("ACTUAL CURRENT LINES ($path L$lineStart-L$lineEnd):\n")
                append(actualSnippet).append("\n\n")
                append("Copy OLD verbatim from the actual lines above and resend the corrected patch in ONE fenced code block ending with $TOK_END_PATCH.")
            } else {
                append("Fix the patch format (include ==== FILE: relative/path ====, unique OLD, $TOK_SPLIT, NEW) and resend ending with $TOK_END_PATCH.")
            }
        }
        focusAiPaneAndInject(repairPrompt, "PATCH")
    }

    private fun pollRenderDeployDirect(
        committedSha: String,
        beforeEtag: String,
        beforeBoot: Long,
        publicOnly: Boolean
    ) {
        val shortSha = committedSha.take(7)
        mainHandler.post {
            setProgress(88, "#F59E0B", "Applying patch · Watching Render ($shortSha)...", showBar = true)
            flash("RENDER DEPLOYING", "Direct ETag/Boot watch for $shortSha...", "amber")
        }

        for (attempt in 1..45) {
            try { Thread.sleep(2000L) } catch (_: InterruptedException) { break }
            val curEtag = if (publicOnly) DevHubClient.fetchRenderIndexEtag(beforeEtag) else ""
            val curBoot = DevHubClient.fetchRenderBootEpoch()
            val etagChanged = beforeEtag.isNotBlank() && curEtag.isNotBlank() && curEtag != beforeEtag
            val bootChanged = beforeBoot > 0L && curBoot > 0L && curBoot != beforeBoot

            if (attempt == 1 || attempt % 3 == 0 || etagChanged || bootChanged) {
                log("Direct Render #$attempt: etagChg=$etagChanged bootChg=$bootChanged target=$shortSha")
            }

            if (etagChanged || bootChanged) {
                mainHandler.post {
                    setProgress(97, "#00F5D4", "Live -> Reloading FFTBOT...", showBar = true)
                    flash("DEPLOY LIVE · RELOADING", "Detected live switchover ($shortSha)", "cyan")
                    topWebViewRef?.clearCache(true)
                    topWebViewRef?.loadUrl(DevHubClient.FFTBOT_RENDER_URL + "?_r=" + System.currentTimeMillis())
                    busy.set(false)
                    currentPhase = PipelinePhase.SUCCESS
                    setProgress(100, "#10B981", "Success · Render live ($shortSha)", showBar = true, autoHideMs = 5000L)
                    updateHotCacheLoop("DEPLOYED & VERIFIED ($shortSha)", "")
                }
                refreshHotCacheOnce(force = true)
                return
            }

            val pct = (88 + (attempt / 5).coerceAtMost(7)).coerceAtMost(95)
            mainHandler.post { setProgress(pct, "#F59E0B", "Render deploying (${attempt * 2}s)...", showBar = true) }
        }

        mainHandler.post {
            busy.set(false)
            currentPhase = PipelinePhase.SUCCESS
            setProgress(95, "#F59E0B", "Reloaded FFTBOT ($shortSha)", showBar = true, autoHideMs = 5000L)
            topWebViewRef?.clearCache(true)
            topWebViewRef?.loadUrl(DevHubClient.FFTBOT_RENDER_URL + "?_r=" + System.currentTimeMillis())
            flash("RELOADED FFTBOT", "Refreshed top pane after poll window", "amber")
        }
    }

    private fun buildDevPatchPayload(files: List<FilePatch>): String {
        val sb = StringBuilder()
        for (fp in files) {
            val blocks = fp.patchBody.split(TOK_BLOCK)
            for (blk in blocks) {
                val clean = blk.trim()
                if (clean.contains(TOK_SPLIT)) {
                    sb.append("==== FILE: ").append(fp.path).append(" ====\n")
                    sb.append(clean).append("\n")
                }
            }
        }
        return sb.toString().trim()
    }

    private fun splitMultiFilePatch(raw: String): List<FilePatch> {
        var clean = raw.replace("\r\n", "\n").replace("\r", "\n").trim()
        clean = clean.replace(Regex("^```[a-zA-Z0-9_-]*\\n"), "")
        clean = clean.replace(Regex("\\n```\\s*$"), "")
        clean = clean.replace(TOK_END_PATCH, "").trim()

        val headerRe = Regex("""(?m)^\s*====\s*FILE:\s*(.+?)\s*====\s*$""")
        val matches = headerRe.findAll(clean).toList()
        if (matches.isEmpty()) return emptyList()

        val out = mutableListOf<FilePatch>()
        for (i in matches.indices) {
            val m = matches[i]
            val path = m.groupValues[1].trim().removePrefix("/")
            val bodyStart = m.range.last + 1
            val bodyEnd = if (i + 1 < matches.size) matches[i + 1].range.first else clean.length
            val body = clean.substring(bodyStart, bodyEnd).trim()
            if (path.isNotBlank() && body.contains(TOK_SPLIT)) {
                out.add(FilePatch(path, body))
            }
        }
        return out
    }

    private fun rollbackLastBatch() {
        val snapshot = synchronized(lastCommitBatch) { lastCommitBatch.toList() }
        if (snapshot.isEmpty()) {
            flash("NOTHING TO ROLLBACK", "No committed patch in this session yet", "amber")
            return
                }
        mainHandler.removeCallbacks(silenceWatchdog)
        busy.set(true)
        setProgress(50, "#F59E0B", "Rolling back ${snapshot.size} file(s)...", showBar = true)
        flash("ROLLBACK STARTED", "Restoring ${snapshot.size} file(s)...", "amber")

        io.execute {
            var okCount = 0
            for (item in snapshot.reversed()) {
                try {
                    val r = DevHubClient.rollbackFile(item.repo, item.path, item.prevBlobSha)
                    if (r.optBoolean("ok", false)) {
                        okCount++
                        log("Rolled back ${item.path}")
                    }
                } catch (e: Throwable) {
                    log("Rollback failed ${item.path}: ${e.message}")
                }
            }
            if (okCount > 0 && lastBatchPatchHash.isNotBlank()) {
                synchronized(appliedPatchHashes) { appliedPatchHashes.remove(lastBatchPatchHash) }
                lastBatchPatchHash = ""
            }
            mainHandler.post {
                busy.set(false)
                currentPhase = PipelinePhase.IDLE
                setProgress(100, "#10B981", "Rolled back $okCount/${snapshot.size}", showBar = true, autoHideMs = 4000L)
                flash("ROLLBACK DONE", "Restored $okCount/${snapshot.size} file(s)", "green")
            }
        }
    }

    // ---- ALWAYS-ON HOT CACHE SYNC (TODAY 00:00 IST FOR GEMINI 4 LIVE) ----
    private fun startHotCacheAutoSync() {
        hotCacheRunnable?.let { mainHandler.removeCallbacks(it) }
        val r = object : Runnable {
            override fun run() {
                refreshHotCacheOnce(force = false)
                mainHandler.postDelayed(this, 60000L)
            }
        }
        hotCacheRunnable = r
        mainHandler.postDelayed(r, 1500L)
    }

    private fun refreshHotCacheOnce(force: Boolean) {
        val ctx = activityRef ?: return
        hotCacheIo.execute {
            try {
                val res = DevHubClient.fetchHotCache("today", refresh = force)
                val summary = res.optString("summary_text", "").trim()
                if (summary.isNotBlank()) {
                    HotCacheStore.updateTodayTrades(ctx, summary)
                    log("HotCache synced (${summary.length}c)")
                }
            } catch (e: Throwable) {
                Log.w(TAG, "HotCache sync skipped: ${e.message}")
            }
        }
    }

    // ---- UI HELPERS & DIAGNOSTIC DRAWER ----
    private fun syncPayloadVisual() {
        val btn = btnPayloadRef ?: return
        val bgHex = if (sessionReady) "#00F5D4" else "#FF2E5B"
        val txtHex = if (sessionReady) "#020617" else "#FFFFFF"
        val gd = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 10f * dpVal
            setColor(Color.parseColor(bgHex))
            setStroke((1f * dpVal).toInt().coerceAtLeast(1), Color.parseColor(bgHex))
        }
        btn.background = gd
        btn.setTextColor(Color.parseColor(txtHex))
    }

    private fun hideStatusBar() {
        statusAutoHideRunnable?.let { mainHandler.removeCallbacks(it) }
        loopStatusBarRef?.visibility = View.GONE
        btnApplyLateRef?.visibility = View.GONE
    }

    private fun setProgress(
        pct: Int,
        hexColor: String,
        statusLabel: String,
        showBar: Boolean = false,
        showApplyBtn: Boolean = false,
        autoHideMs: Long = 0L
    ) {
        currentPct = pct.coerceIn(0, 100)
        currentStatus = statusLabel
        val fill = loopFillRef
        val parent = fill?.parent as? View
        if (fill != null && parent != null) {
            fill.setBackgroundColor(Color.parseColor(hexColor))
            parent.post {
                val w = parent.width
                if (w > 0) {
                    val lp = fill.layoutParams
                    lp.width = (w * currentPct) / 100
                    fill.layoutParams = lp
                }
            }
        }

        val bar = loopStatusBarRef
        val txt = loopStatusTextRef
        val applyBtn = btnApplyLateRef
        val dismissBtn = btnDismissStatusRef
        if (bar != null && txt != null) {
            statusAutoHideRunnable?.let { mainHandler.removeCallbacks(it) }
            if (!showBar) {
                bar.visibility = View.GONE
            } else {
                bar.visibility = View.VISIBLE
                txt.text = statusLabel
                txt.setTextColor(Color.parseColor(hexColor))
                applyBtn?.visibility = if (showApplyBtn) View.VISIBLE else View.GONE
                val terminalOrRecover = showApplyBtn || currentPhase == PipelinePhase.ERROR || currentPhase == PipelinePhase.SUCCESS
                dismissBtn?.visibility = if (terminalOrRecover) View.VISIBLE else View.GONE
                if (autoHideMs > 0L && !showApplyBtn) {
                    val hide = Runnable {
                        if (pendingLatePatch == null && !busy.get()) {
                            bar.visibility = View.GONE
                        }
                    }
                    statusAutoHideRunnable = hide
                    mainHandler.postDelayed(hide, autoHideMs)
                }
            }
        }
    }

    private fun handleLoopError(errorCode: String, msg: String, keepPassive: Boolean = false) {
        busy.set(false)
        currentPhase = PipelinePhase.ERROR
        bridge?.stopWatching(keepPassive = keepPassive)
        val hasLate = pendingLatePatch != null
        val label = "ERR: $errorCode" + if (keepPassive) " · passive watch on" else ""
        setProgress(100, "#F43F5E", label, showBar = true, showApplyBtn = hasLate)
        flash(errorCode, msg.take(85), "red")
        log("ERROR [$errorCode]: $msg")
        Log.e(WATCH_TAG, "HARD_ERROR code=$errorCode keepPassive=$keepPassive msg=$msg")
        updateHotCacheLoop("ERROR: $errorCode", msg)
    }

    private fun updateHotCacheLoop(state: String, err: String) {
        val ctx = activityRef ?: return
        HotCacheStore.updatePatchLoop(ctx, state, err)
    }

    private fun flash(title: String, sub: String, tone: String) {
        onFlashRef?.invoke(title, sub, tone)
    }

    private fun log(msg: String) {
        val ts = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        val entry = "[$ts] $msg"
        Log.d(TAG, entry)
        synchronized(logs) {
            logs.addLast(entry)
            while (logs.size > 40) logs.removeFirst()
        }
    }

    private fun showControlDrawer() {
        val act = activityRef ?: return
        val otherRepo = if (activeRepo == "FFTBOT") "Q" else "FFTBOT"
        val trail = synchronized(logs) { logs.takeLast(14).joinToString("\n") }
        val pending = pendingLatePatch
        val firstItem = if (pending != null) {
            "Apply Detected Late Patch (${pending.filePaths.size}f · ${pending.contentHash.take(6)})"
        } else {
            "Capture & Apply Last AI Patch Now"
        }
        val items = arrayOf(
            firstItem,
            "Switch Target Repo -> $otherRepo (now: $activeRepo)",
            "Sync FFTBOT Hot Cache Now",
            "Mark Session READY (Cyan \u25B2)",
            "Rollback Last Patch (${lastCommitBatch.size} file)",
            "Hard Reload FFTBOT Top Pane",
            "Reset Loop / Clear Busy",
            "View Patch Loop Logs"
        )
        AlertDialog.Builder(act)
            .setTitle("DEV_HUB v4.1 | $activeRepo ($currentPct%)")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> {
                        if (pending != null) {
                            applyPendingLatePatch()
                        } else {
                                                        busy.set(true)
                            armSilenceWatchdog()
                            flash("CAPTURING PATCH", "Reading latest AI reply on page...", "purple")
                            bridge?.captureLatestFromPage()
                        }
                    }
                    1 -> {
                        activeRepo = otherRepo
                        act.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                            .edit().putString(KEY_ACTIVE_REPO, activeRepo).apply()
                        sessionReady = false
                        pendingLatePatch = null
                        currentPhase = PipelinePhase.IDLE
                        syncPayloadVisual()
                        setProgress(0, "#00F5D4", "REPO: $activeRepo · TAP RED \u25B2", showBar = false)
                        LocalRepoCache.prewarm(activeRepo) { log(it) }
                        flash("REPO -> $activeRepo", "Tap Red \u25B2 to init $activeRepo", "cyan")
                    }
                    2 -> {
                        refreshHotCacheOnce(force = true)
                        flash("HOT CACHE SYNCING", "Pulling today's FFTBOT trades...", "cyan")
                    }
                    3 -> {
                        busy.set(false)
                        sessionReady = true
                        currentPhase = PipelinePhase.IDLE
                        syncPayloadVisual()
                        setProgress(30, "#10B981", "$activeRepo ARMED (MANUAL)", showBar = true, autoHideMs = 2500L)
                        flash("CYAN \u25B2 ARMED", "Ready to inject 3-in-1 payload", "green")
                    }
                    4 -> rollbackLastBatch()
                    5 -> {
                        topWebViewRef?.clearCache(true)
                        topWebViewRef?.loadUrl(DevHubClient.FFTBOT_RENDER_URL + "?_r=" + System.currentTimeMillis())
                        flash("RELOADING FFTBOT", DevHubClient.FFTBOT_RENDER_URL, "cyan")
                    }
                    6 -> {
                        bridge?.stopWatching(keepPassive = false)
                        busy.set(false)
                        sessionReady = false
                        pendingLatePatch = null
                        currentPhase = PipelinePhase.IDLE
                        syncPayloadVisual()
                        setProgress(0, "#00F5D4", "RESET · TAP RED \u25B2", showBar = false)
                        flash("LOOP RESET", "Gate reset to Red \u25B2", "amber")
                    }
                    7 -> {
                        AlertDialog.Builder(act)
                            .setTitle("Patch Loop Logs ($currentStatus)")
                            .setMessage(trail.ifBlank { "No events logged yet." })
                            .setPositiveButton("Close", null)
                            .show()
                    }
                }
            }
            .setNegativeButton("Close", null)
            .show()
    }
}
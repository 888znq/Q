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
import android.webkit.WebView
import android.widget.Button
import android.widget.EditText
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

object PatchOrchestrator {
    private const val TAG = "PatchOrchestrator"
    private const val PREFS_NAME = "q_cutter_workspace_v1"
    private const val KEY_TOP_URL = "top_url"
    private const val KEY_ACTIVE_REPO = "active_patch_repo"

    private const val MAX_PULL_HOPS = 3
    private const val MAX_REPAIR_RETRIES = 3

    private val TOK_SPLIT = "===" + "SPLIT" + "==="
    private val TOK_BLOCK = "===" + "BLOCK" + "==="
    private val TOK_END_PATCH = "===" + "END_PATCH" + "==="
    private val TOK_PULL = "===" + "PULL" + "==="
    private val TOK_END_PULL = "===" + "END_PULL" + "==="

    private data class FilePatch(val path: String, val patchBody: String)
    private data class CommittedFile(val repo: String, val path: String, val prevBlobSha: String, val commitSha: String)

    private val mainHandler = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()
    private val hotCacheIo = Executors.newSingleThreadExecutor()
    private val busy = AtomicBoolean(false)

    private var activityRef: Activity? = null
    private var topWebViewRef: WebView? = null
    private var bottomWebViewRef: WebView? = null
    private var loopFillRef: View? = null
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
    private var lastCapturedPatchHash = 0
    private var currentPct = 0
    private var currentStatus = "TAP RED \u25B2 TO INIT"

    private val logs = ArrayDeque<String>()
    private val lastCommitBatch = mutableListOf<CommittedFile>()
    private var hotCacheRunnable: Runnable? = null

    fun attach(
        activity: Activity,
        topWebView: WebView,
        bottomWebView: WebView,
        loopFill: View,
        barPrompt: EditText,
        btnPayload: Button,
        dp: Float,
        onFlash: (title: String, sub: String, tone: String) -> Unit
    ) {
        activityRef = activity
        topWebViewRef = topWebView
        bottomWebViewRef = bottomWebView
        loopFillRef = loopFill
        barPromptRef = barPrompt
        btnPayloadRef = btnPayload
        dpVal = dp
        onFlashRef = onFlash

        val prefs = activity.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        activeRepo = prefs.getString(KEY_ACTIVE_REPO, "FFTBOT") ?: "FFTBOT"

        // Migrate any old fftbot-ofa6 or drvbot top URL straight to fftbot-8edi.onrender.com
        val savedTop = prefs.getString(KEY_TOP_URL, "") ?: ""
        if (savedTop.isBlank() || savedTop.contains("fftbot-ofa6") || savedTop.contains("drvbot-bridge")) {
            prefs.edit().putString(KEY_TOP_URL, DevHubClient.FFTBOT_RENDER_URL).apply()
            mainHandler.post { topWebView.loadUrl(DevHubClient.FFTBOT_RENDER_URL) }
        }

        // Configure Always-On HotCache endpoints for Gemini 4 Live
        HotCacheStore.setEndpoints(
            activity,
            todayUrl = DevHubClient.DEV_HUB_URL + "?action=hotcache&scope=today&format=raw",
            historyUrl = DevHubClient.DEV_HUB_URL + "?action=hotcache&scope=history"
        )

        // Attach headless AI WebView bridge
        bridge = prepareAiView(bottomWebView)

        // Wire Red/Cyan Payload Button (Tap = Step 1 Init or Step 3 3-in-1 Payload | Long-Press = Diagnostics)
        btnPayload.setOnClickListener { triggerPayload() }
        btnPayload.setOnLongClickListener {
            showControlDrawer()
            true
        }

        // Tap 3dp progress strip -> open Diagnostics / Rollback / Repo Switch drawer
        (loopFill.parent as? View)?.setOnClickListener { showControlDrawer() }

        // Stop periodic sync cleanly if activity view detaches
        loopFill.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {}
            override fun onViewDetachedFromWindow(v: View) {
                hotCacheRunnable?.let { mainHandler.removeCallbacks(it) }
                bridge?.stopWatching()
            }
        })

        sessionReady = false
        syncPayloadVisual()
        setProgress(0, "#00F5D4", "IDLE · TAP RED \u25B2 ($activeRepo)")
        log("DEV_HUB v4.0 armed (repo=$activeRepo)")
        startHotCacheAutoSync()
    }

    /** Each AI session has its own WebView, so each one gets its own bridge. */
    fun prepareAiView(web: WebView): AiWebBridge = bridges.getOrPut(web) {
        AiWebBridge(
            webView = web,
            onReadyDetected = { reply -> handleAiReady(reply) },
            onPullDetected = { specs -> handleAiPull(specs) },
            onPatchDetected = { raw -> handleAiPatch(raw) },
            onNonPatchReply = { preview -> handleNonPatchReply(preview) },
            onStreamProgress = { chars -> handleAiStream(chars) },
            onBridgeError = { reason -> handleLoopError("AI BRIDGE ERROR", reason) }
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

    fun onAiProviderSwitched() {
        bridge?.stopWatching()
        busy.set(false)
        sessionReady = false
        pullHopCount = 0
        repairAttempts = 0
        syncPayloadVisual()
        setProgress(0, "#00F5D4", "AI SWITCHED · TAP RED \u25B2")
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
        busy.set(true)
        pullHopCount = 0
        repairAttempts = 0
        lastErrorFingerprint = ""
        setProgress(14, "#00F5D4", "STEP 1: PULLING $activeRepo INIT...")
        flash("RED \u25B2 INIT", "Pulling $activeRepo map + Today Hot Cache...", "red")
        log("Step 1: Fetching DEV_HUB prompt pack for $activeRepo")
        updateHotCacheLoop("STEP 1: Fetching $activeRepo init prompt", "")

        io.execute {
            try {
                val u = DevHubClient.DEV_HUB_URL
                val repo = activeRepo
                val serverPack = try {
                    DevHubClient.fetchPromptInit(repo)
                        .replace("YOUR_DEV_HUB_EXEC_URL", u)
                        .replace(Regex("https://script\\.google\\.com/macros/s/[^\\s\"']+/dev"), u)
                } catch (eFetch: Throwable) {
                    log("Server prompt fallback: ${eFetch.message}")
                    ""
                }

                val initPrompt = buildString {
                    append("DEV_HUB v4.0 SESSION INIT - Repo: 888znq/").append(repo).append(" (branch: main)\n")
                    append("Live FFTBOT App: ").append(DevHubClient.FFTBOT_RENDER_URL).append("\n\n")
                    append("=== LIVE DEV_HUB URLS (OPEN/FETCH THESE NOW) ===\n")
                    append("- Skill Contract : ").append(u).append("?action=skill\n")
                    append("- Repo Map (").append(repo).append(") : ").append(u).append("?action=map&repo=").append(repo).append("\n")
                    append("- Grep Repo      : ").append(u).append("?action=grep&repo=").append(repo).append("&q=SEARCH_TERM\n")
                    append("- Exact Slice    : ").append(u).append("?action=slice&repo=").append(repo).append("&specs=path:start-end&live=1\n")
                    append("- Today HotCache : ").append(u).append("?action=hotcache&scope=today\n")
                    append("- Trade History  : ").append(u).append("?action=hotcache&scope=history\n")
                    append("- Render Status  : ").append(u).append("?action=deploy_status\n\n")
                    append("=== PHASE 1 INSTRUCTION (RUN NOW) ===\n")
                    append("1. Inspect the Repo Map URL and Today HotCache URL above (or use the synced context below).\n")
                    append("2. Do NOT edit code or write patches yet.\n")
                    append("3. Reply ONLY with: READY (").append(repo).append(")\n")
                    if (serverPack.isNotBlank()) {
                        append("\n=== SYNCED CONTEXT SNAPSHOT ===\n")
                        append(serverPack)
                    }
                }

                mainHandler.post {
                    setProgress(22, "#00F5D4", "INJECTING 1ST PROMPT...")
                    log("Injecting Step 1 init with live URLs (${initPrompt.length} chars) into AI pane")
                    bridge?.injectAndWatch(initPrompt, "READY")
                }
            } catch (e: Throwable) {
                mainHandler.post { handleLoopError("DEV_HUB INIT FAILED", e.message ?: "Network error") }
            }
        }
    }

    private fun handleAiReady(reply: String) {
        busy.set(false)
        sessionReady = true
        syncPayloadVisual()
        setProgress(30, "#10B981", "$activeRepo READY")
        flash("REPO PULLED -> READY", "Cyan \u25B2 armed for $activeRepo", "green")
        log("AI confirmed READY: ${reply.take(80)}")
        updateHotCacheLoop("READY ($activeRepo)", "")
    }

    // ---- STEP 3: CYAN ▲ -> Auto-Grep + Auto-Slice + 3-in-1 Payload Injection ----
    private fun runStep3InjectPayload(userPrompt: String) {
        busy.set(true)
        pullHopCount = 0
        repairAttempts = 0
        lastErrorFingerprint = ""
        lastCapturedPatchHash = 0

        barPromptRef?.setText("")
        setProgress(42, "#00F5D4", "SLICING $activeRepo CODE...")
        flash("CYAN \u25B2 SLICING", "Auto-slicing $activeRepo via DEV_HUB...", "cyan")
        log("Step 3: User prompt -> ${userPrompt.take(100)}")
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
                    append(TOK_PULL).append("\nrelative/path:start-end\n").append(TOK_END_PULL).append("\n")
                    append("- Otherwise output ONE fenced code block with:\n")
                    append("  ==== FILE: relative/path ====\n")
                    append("  <exact unique OLD lines>\n")
                    append("  ").append(TOK_SPLIT).append("\n")
                    append("  <NEW lines>\n")
                    append("  (Use ").append(TOK_BLOCK).append(" between edits in the same file.)\n")
                    append("- Immediately after the closing fence output ONLY: ").append(TOK_END_PATCH)
                }

                mainHandler.post {
                    setProgress(52, "#00F5D4", "INJECTING 3-IN-1 PAYLOAD...")
                    flash("PAYLOAD -> AI PANE", "Injected prompt + slice + patch rules", "purple")
                    log("Injecting 3-in-1 payload (${fullPayload.length} chars)")
                    bridge?.injectAndWatch(fullPayload, "PATCH")
                }
            } catch (e: Throwable) {
                mainHandler.post { handleLoopError("SLICE FAILED", e.message ?: "DEV_HUB slice error") }
            }
        }
    }

    private fun handleNonPatchReply(preview: String) {
        busy.set(false)
        setProgress(30, "#10B981", "AI REPLIED (NO PATCH)")
        val clean = preview.replace("\n", " ").trim()
        flash("AI REPLIED (NO PATCH)", clean.take(78), "amber")
        log("AI replied without patch: ${clean.take(140)}")
        updateHotCacheLoop("AI REPLIED (NO PATCH)", clean.take(240))
    }

    private fun buildAutoSlice(repo: String, prompt: String): String {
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

        val specs = LinkedHashSet<String>()
        for (kw in keywords) {
            if (kw.contains(".") && !kw.startsWith(".")) {
                specs.add("$kw:1-120")
            }
        }

        // Parallel DEV_HUB grep so Step 3 finishes in ~4-6s instead of ~29s
        if (specs.size < 2 && keywords.isNotEmpty()) {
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
                    val list = try { f.get(10, java.util.concurrent.TimeUnit.SECONDS) } catch (_: Throwable) { emptyList() }
                    for (sp in list) {
                        if (specs.size < 2) specs.add(sp)
                    }
                }
            } finally {
                pool.shutdownNow()
            }
        }

        if (specs.isEmpty()) return ""
        return try {
            DevHubClient.slice(repo, specs.toList(), live = true).take(8500)
        } catch (e: Throwable) {
            log("Auto-slice fallback (AI can use PULL): ${e.message}")
            ""
        }
    }

    private fun handleAiStream(chars: Int) {
        if (!busy.get()) return
        val pct = (54 + (chars / 180).coerceAtMost(18)).coerceIn(54, 72)
        setProgress(pct, "#00F5D4", "AI STREAMING (${chars}c)...")
    }

    // ---- SILENT ===PULL=== HOP ----
    private fun handleAiPull(specs: List<String>) {
        if (specs.isEmpty()) {
            handleLoopError("EMPTY PULL", "AI emitted empty PULL block")
            return
        }
        pullHopCount++
        if (pullHopCount > MAX_PULL_HOPS) {
            handleLoopError("PULL LIMIT", "Exceeded $MAX_PULL_HOPS silent PULL hops")
            return
        }
        setProgress(58, "#A855F7", "SILENT PULL #$pullHopCount (${specs.size} specs)...")
        flash("SILENT PULL #$pullHopCount", specs.joinToString(", ").take(60), "purple")
        log("Silent PULL #$pullHopCount -> $specs")

        io.execute {
            try {
                val slices = DevHubClient.slice(activeRepo, specs, live = true)
                val msg = "[DEV_HUB SLICE #$pullHopCount — 888znq/$activeRepo]\n$slices\n\nNow output ONLY the final fenced patch block ending with $TOK_END_PATCH."
                mainHandler.post {
                    bridge?.injectAndWatch(msg, "PATCH")
                }
            } catch (e: Throwable) {
                mainHandler.post { handleLoopError("PULL SLICE ERROR", e.message ?: "Slice failed") }
            }
        }
    }

    // ---- STEP 4 & 5: REVERSE-PATCH + SELF-REPAIR + RENDER DEPLOY + RELOAD ----
    private fun handleAiPatch(rawPatch: String) {
        val fpHash = rawPatch.hashCode()
        if (fpHash == lastCapturedPatchHash) return
        lastCapturedPatchHash = fpHash

        val files = splitMultiFilePatch(rawPatch)
        if (files.isEmpty()) {
            triggerSelfRepair(
                path = "(unknown)",
                errCode = "MALFORMED_PATCH_BLOCK",
                errMsg = "Missing '==== FILE: relative/path ====' header or $TOK_SPLIT marker.",
                actualSnippet = "",
                lineStart = 0,
                lineEnd = 0
            )
            return
        }

        setProgress(76, "#A855F7", "REVERSE-PATCHING ${files.size} FILE(S)...")
        flash("REVERSE-PATCHING", "Validating & committing ${files.size} file(s)...", "purple")
        log("Captured patch for ${files.size} file(s): ${files.map { it.path }}")
        updateHotCacheLoop("STEP 5: Reverse-patching ${files.size} file(s)", "")

        io.execute {
            val batch = mutableListOf<CommittedFile>()
            var lastSha = ""

            for ((idx, fp) in files.withIndex()) {
                val resp = try {
                    DevHubClient.applyCodePatch(
                        repo = activeRepo,
                        path = fp.path,
                        patch = fp.patchBody,
                        message = "Q APK auto-patch: ${fp.path}"
                    )
                } catch (e: Throwable) {
                    mainHandler.post { handleLoopError("PATCH HTTP ERROR", e.message ?: "POST failed") }
                    return@execute
                }

                if (!resp.optBoolean("ok", false)) {
                    val code = resp.optString("error_code", "PATCH_FAILED")
                    val msg = resp.optString("error", "Patch validation failed")
                    val snippet = resp.optString("actual_snippet", "")
                    val lStart = resp.optInt("snippet_line_start", 0)
                    val lEnd = resp.optInt("snippet_line_end", 0)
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
                log("Committed ${fp.path} (${commitSha.take(7)}) [${idx + 1}/${files.size}]")
            }

            synchronized(lastCommitBatch) {
                lastCommitBatch.clear()
                lastCommitBatch.addAll(batch)
            }

            mainHandler.post {
                setProgress(84, "#10B981", "COMMITTED ${lastSha.take(7)}")
                flash("PATCHED & COMMITTED", "$activeRepo @ ${lastSha.take(7)} (${batch.size} file)", "green")
                updateHotCacheLoop("COMMITTED $activeRepo @ ${lastSha.take(7)}", "")
            }

            if (activeRepo.equals("FFTBOT", ignoreCase = true)) {
                pollRenderDeployAndReload(lastSha)
            } else {
                mainHandler.post {
                    busy.set(false)
                    setProgress(100, "#10B981", "Q COMMITTED (${lastSha.take(7)})")
                    flash("Q PATCH COMPLETE", "Pushed ${lastSha.take(7)} to 888znq/Q", "green")
                }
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
            handleLoopError("REPAIR STOPPED ($errCode)", errMsg)
            return
        }
        lastErrorFingerprint = fp
        lastCapturedPatchHash = 0

        setProgress(74, "#F59E0B", "SELF-REPAIR $repairAttempts/$MAX_REPAIR_RETRIES...")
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
        bridge?.injectAndWatch(repairPrompt, "PATCH")
    }

    private fun pollRenderDeployAndReload(committedSha: String) {
        val shortSha = committedSha.take(7)
        val startedMs = System.currentTimeMillis()
        var sawBuilding = false
        var triggeredManual = false

        mainHandler.post {
            setProgress(88, "#F59E0B", "RENDER REDEPLOYING ($shortSha)...")
            flash("RENDER DEPLOYING", "Watching fftbot-8edi for $shortSha...", "amber")
        }

        for (attempt in 1..45) {
            try { Thread.sleep(4000L) } catch (_: InterruptedException) { break }
            val st = try {
                DevHubClient.fetchDeployStatus()
            } catch (e: Throwable) {
                log("Deploy poll #$attempt err: ${e.message}")
                continue
            }

            val apiOk = st.optBoolean("render_api_connected", false)
            val state = st.optString("state", "unknown").lowercase()
            val depCommit = st.optString("commit_id", "")
            val depId = st.optString("deploy_id", "")
            val isLive = st.optBoolean("live", false) || state == "live"
            val shaMatched = shortSha.isNotBlank() && depCommit.startsWith(shortSha, ignoreCase = true)

            log("Render poll #$attempt: api=$apiOk state=$state dep=${depId.take(10)} commit=${depCommit.take(7)} target=$shortSha")

            if (state.contains("fail") || state == "canceled") {
                mainHandler.post { handleLoopError("RENDER DEPLOY FAILED", "Render status: $state ($shortSha)") }
                return
            }

            // If Render API is connected but auto-deploy didn't start within ~12s, trigger deploy automatically
            if (apiOk && isLive && !shaMatched && !sawBuilding && !triggeredManual && attempt >= 3) {
                triggeredManual = true
                log("Render still on ${depCommit.take(7)} -> triggering Render deploy for $shortSha")
                mainHandler.post {
                    setProgress(89, "#F59E0B", "TRIGGERING RENDER DEPLOY...")
                    flash("TRIGGERING RENDER", "Starting deploy for $shortSha...", "amber")
                }
                try {
                    val tr = DevHubClient.triggerRenderDeploy(clearCache = false)
                    log("Trigger deploy response: ok=${tr.optBoolean("ok")} http=${tr.optInt("http")}")
                } catch (e: Throwable) {
                    log("Trigger deploy error: ${e.message}")
                }
                continue
            }

            if (!isLive || state.contains("build") || state.contains("progress") || state == "created" || state == "queued") {
                sawBuilding = true
                val pct = (88 + (attempt / 3).coerceAtMost(6)).coerceAtMost(94)
                mainHandler.post { setProgress(pct, "#F59E0B", "RENDER: ${state.uppercase()}...") }
                continue
            }

            val elapsed = System.currentTimeMillis() - startedMs
            val fallbackReady = (!apiOk && elapsed >= 28000L) || (apiOk && sawBuilding && isLive) || (apiOk && elapsed >= 45000L)
            if (isLive && (shaMatched || fallbackReady)) {
                mainHandler.post {
                    setProgress(96, "#00F5D4", "DEPLOY LIVE -> RELOADING FFTBOT...")
                    flash("DEPLOY LIVE · RELOADING", "Refreshing fftbot-8edi.onrender.com", "cyan")
                    val reloadUrl = DevHubClient.FFTBOT_RENDER_URL + "?_r=" + System.currentTimeMillis()
                    topWebViewRef?.clearCache(true)
                    topWebViewRef?.loadUrl(reloadUrl)
                }
                try { Thread.sleep(1800L) } catch (_: InterruptedException) {}
                refreshHotCacheOnce(force = true)
                mainHandler.post {
                    busy.set(false)
                    setProgress(100, "#10B981", "PATCH LOOP COMPLETE ($shortSha)")
                    flash("PATCH LOOP COMPLETE", "Render live & FFTBOT reloaded (100%)", "green")
                    updateHotCacheLoop("DEPLOYED & VERIFIED ($shortSha)", "")
                }
                return
            }
        }

        mainHandler.post {
            busy.set(false)
            setProgress(95, "#F59E0B", "DEPLOY POLL TIMEOUT - RELOADING")
            topWebViewRef?.loadUrl(DevHubClient.FFTBOT_RENDER_URL + "?_r=" + System.currentTimeMillis())
            flash("RELOADED FFTBOT", "Deploy poll timed out; refreshed top pane", "amber")
        }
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
        busy.set(true)
        setProgress(50, "#F59E0B", "ROLLING BACK ${snapshot.size} FILE(S)...")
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
            mainHandler.post {
                busy.set(false)
                setProgress(100, "#10B981", "ROLLED BACK $okCount/${snapshot.size}")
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

    private fun setProgress(pct: Int, hexColor: String, statusLabel: String) {
        currentPct = pct.coerceIn(0, 100)
        currentStatus = statusLabel
        val fill = loopFillRef ?: return
        val parent = fill.parent as? View ?: return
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

    private fun handleLoopError(title: String, msg: String) {
        busy.set(false)
        bridge?.stopWatching()
        setProgress(100, "#F43F5E", "ERR: ${title.take(28)}")
        flash(title, msg.take(85), "red")
        log("ERROR [$title]: $msg")
        updateHotCacheLoop("ERROR: $title", msg)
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
        val items = arrayOf(
            "Capture & Apply Last AI Patch Now",
            "Switch Target Repo -> $otherRepo (now: $activeRepo)",
            "Sync FFTBOT Hot Cache Now",
            "Mark Session READY (Cyan \u25B2)",
            "Rollback Last Patch (${lastCommitBatch.size} file)",
            "Hard Reload FFTBOT Top Pane",
            "Reset Loop / Clear Busy",
            "View Patch Loop Logs"
        )
        AlertDialog.Builder(act)
            .setTitle("DEV_HUB v4.0 | $activeRepo ($currentPct%)")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> {
                        lastCapturedPatchHash = 0
                        busy.set(true)
                        flash("CAPTURING PATCH", "Reading latest AI reply on page...", "purple")
                        bridge?.captureLatestFromPage()
                    }
                    1 -> {
                        activeRepo = otherRepo
                        act.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                            .edit().putString(KEY_ACTIVE_REPO, activeRepo).apply()
                        sessionReady = false
                        syncPayloadVisual()
                        setProgress(0, "#00F5D4", "REPO: $activeRepo · TAP RED \u25B2")
                        flash("REPO -> $activeRepo", "Tap Red \u25B2 to init $activeRepo", "cyan")
                    }
                    2 -> {
                        refreshHotCacheOnce(force = true)
                        flash("HOT CACHE SYNCING", "Pulling today's FFTBOT trades...", "cyan")
                    }
                    3 -> {
                        busy.set(false)
                        sessionReady = true
                        syncPayloadVisual()
                        setProgress(30, "#10B981", "$activeRepo ARMED (MANUAL)")
                        flash("CYAN \u25B2 ARMED", "Ready to inject 3-in-1 payload", "green")
                    }
                    4 -> rollbackLastBatch()
                    5 -> {
                        topWebViewRef?.clearCache(true)
                        topWebViewRef?.loadUrl(DevHubClient.FFTBOT_RENDER_URL + "?_r=" + System.currentTimeMillis())
                        flash("RELOADING FFTBOT", DevHubClient.FFTBOT_RENDER_URL, "cyan")
                    }
                    6 -> {
                        bridge?.stopWatching()
                        busy.set(false)
                        sessionReady = false
                        syncPayloadVisual()
                        setProgress(0, "#00F5D4", "RESET · TAP RED \u25B2")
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
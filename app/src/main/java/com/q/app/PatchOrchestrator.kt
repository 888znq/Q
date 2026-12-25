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
    private var renderWatchRunnable: Runnable? = null
    @Volatile private var lastRenderEtag: String = ""
    @Volatile private var lastRenderBoot: Long = 0L
    @Volatile private var useClaudePane: Boolean = true
    private var claudeWebProvider: (() -> WebView?)? = null
    private var activeVoiceFeedback: ((String) -> Unit)? = null
    @Volatile private var awaitingReloadVerify: Boolean = false
    @Volatile private var pendingReloadSummary: String = ""
    private var reloadFallbackRunnable: Runnable? = null
    private var streamNotified: Boolean = false

    fun attachClaudePane(provider: () -> WebView?) {
        claudeWebProvider = provider
    }

    fun isUsingClaudePane(): Boolean = useClaudePane

    fun activeAiLabel(): String = ClaudeAskBridge.providerLabel(claudeWebProvider?.invoke()?.url)

    @Volatile var onActiveRepoChanged: ((String) -> Unit)? = null

    fun getActiveRepo(): String = activeRepo

    fun getActivePreviewUrl(): String = GitHubRepoEngine.resolvePreviewUrl(activityRef, activeRepo)

    fun switchActiveRepo(repoName: String, customUrl: String? = null) {
        val clean = GitHubRepoEngine.shortRepoKey(repoName)
        if (clean.isBlank()) return
        activeRepo = clean
        val act = activityRef
        if (act != null) {
            if (!customUrl.isNullOrBlank()) {
                GitHubRepoEngine.saveCustomPreviewUrl(act, clean, customUrl)
            }
            val url = GitHubRepoEngine.resolvePreviewUrl(act, clean)
            act.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_ACTIVE_REPO, activeRepo)
                .putString(KEY_TOP_URL, url)
                .apply()
            mainHandler.post {
                topWebViewRef?.clearCache(true)
                topWebViewRef?.loadUrl(url)
            }
        }
        HawkeyeEngine.githubRepo = clean.substringAfter('/')
        sessionReady = false
        lastCapturedPatchHash = 0
        syncPayloadVisual()
        setProgress(0, "#00F5D4", "REPO: $activeRepo")
        LocalRepoCache.prewarm(activeRepo) { log(it) }
        flash("REPO -> $activeRepo", GitHubRepoEngine.resolvePreviewUrl(act, activeRepo), "cyan")
        log("Active repo switched -> $activeRepo")
        DevHubClient.emitThirdEyeAsync("OK", "L1", "P05", "E06", "S1", null, "Active repo switched -> $activeRepo", repo = activeRepo)
        mainHandler.post { runCatching { onActiveRepoChanged?.invoke(activeRepo) } }
    }

    fun showRepoPickerDialog(activity: Activity? = activityRef) {
        val act = activity ?: return
        flash("LOADING REPOS", "Fetching 888znq repositories...", "cyan")
        io.execute {
            val repos = runCatching { GitHubRepoEngine.listUserRepos(act) }
                .getOrElse { GitHubRepoEngine.getCachedRepos(act) }
            mainHandler.post {
                val labels = mutableListOf<String>()
                val keys = mutableListOf<String>()
                for (r in repos) {
                    val key = GitHubRepoEngine.shortRepoKey(r.fullName)
                    val isCur = key.equals(activeRepo, ignoreCase = true)
                    val tag = when {
                        r.name.equals("FFTBOT", ignoreCase = true) -> "RENDER"
                        r.hasPages -> "PAGES"
                        r.homepage.startsWith("http", true) -> "WEB"
                        else -> "CODE"
                    }
                    val lock = if (r.isPrivate) " [PRIV]" else ""
                    labels.add("${if (isCur) "★ " else ""}$key [$tag]$lock")
                    keys.add(key)
                }
                labels.add("+ Enter Custom Repo (owner/repo)")
                labels.add("✎ Edit Preview URL ($activeRepo)")
                labels.add("🔑 Set GitHub Token (PAT)")

                AlertDialog.Builder(act, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                    .setTitle("Target Repo (now: $activeRepo)")
                    .setItems(labels.toTypedArray()) { _, which ->
                        when {
                            which < keys.size -> switchActiveRepo(keys[which])
                            which == keys.size -> {
                                val inp = EditText(act).apply {
                                    hint = "e.g. PTT or 888znq/QFomo"
                                    isSingleLine = true
                                }
                                AlertDialog.Builder(act, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                                    .setTitle("Custom GitHub Repo")
                                    .setView(inp)
                                    .setPositiveButton("Select") { _, _ ->
                                        val v = inp.text.toString().trim()
                                        if (v.isNotEmpty()) switchActiveRepo(v)
                                    }
                                    .setNegativeButton("Cancel", null)
                                    .show()
                            }
                            which == keys.size + 1 -> {
                                val curUrl = getActivePreviewUrl()
                                val inp = EditText(act).apply {
                                    setText(curUrl)
                                    hint = "https://..."
                                    isSingleLine = true
                                }
                                AlertDialog.Builder(act, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                                    .setTitle("Preview URL for $activeRepo")
                                    .setView(inp)
                                    .setPositiveButton("Save & Load") { _, _ ->
                                        val raw = inp.text.toString().trim()
                                        if (raw.isNotEmpty()) {
                                            val u = if (raw.startsWith("http://", true) || raw.startsWith("https://", true)) raw else "https://$raw"
                                            switchActiveRepo(activeRepo, u)
                                        }
                                    }
                                    .setNegativeButton("Cancel", null)
                                    .show()
                            }
                            else -> {
                                val inp = EditText(act).apply {
                                    hint = "ghp_... (repo scope)"
                                    isSingleLine = true
                                }
                                AlertDialog.Builder(act, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                                    .setTitle("GitHub Personal Access Token")
                                    .setView(inp)
                                    .setPositiveButton("Save") { _, _ ->
                                        val tok = inp.text.toString().trim()
                                        if (tok.isNotEmpty()) {
                                            GitHubRepoEngine.setManualPat(act, tok)
                                            flash("PAT SAVED", "GitHub direct pipeline armed", "green")
                                            LocalRepoCache.prewarm(activeRepo) { log(it) }
                                        }
                                    }
                                    .setNegativeButton("Cancel", null)
                                    .show()
                            }
                        }
                    }
                    .setNegativeButton("Close", null)
                    .show()
            }
        }
    }

    fun setUseClaudePane(enabled: Boolean) {
        useClaudePane = enabled
        log("Patch backend switched -> ${if (enabled) "AI Pane (${activeAiLabel()})" else "Direct Gemini API"}")
    }

    private fun emitVoice(msg: String) {
        val cb = activeVoiceFeedback ?: return
        mainHandler.post { runCatching { cb.invoke(msg) } }
    }

    fun cancelActiveLoop(reason: String = "Cancelled"): String {
        reloadFallbackRunnable?.let { mainHandler.removeCallbacks(it) }
        reloadFallbackRunnable = null
        awaitingReloadVerify = false
        ClaudeAskBridge.cancel(claudeWebProvider?.invoke())
        bridge?.stopWatching()
        busy.set(false)
        setProgress(0, "#00F5D4", "IDLE ($reason)")
        log("Loop cancelled: $reason")
        ThirdEyeLoopController.resetToIdle()
        return "Patch loop cancelled and unlocked."
    }

    fun onTopPageReloaded(url: String) {
        if (!awaitingReloadVerify) return
        awaitingReloadVerify = false
        reloadFallbackRunnable?.let { mainHandler.removeCallbacks(it) }
        reloadFallbackRunnable = null
        val summary = pendingReloadSummary.ifBlank { "Patch applied" }
        mainHandler.postDelayed({ finalizeReloadVerification(summary, url) }, 500L)
    }

    private fun beginReloadVerification(summary: String) {
        mainHandler.post {
            awaitingReloadVerify = true
            pendingReloadSummary = summary
            val baseUrl = getActivePreviewUrl()
            val clean = baseUrl.replace(Regex("([?&])_r=\\d+&?"), "$1").trimEnd('?', '&')
            val sep = if (clean.contains("?")) "&" else "?"
            setProgress(96, "#00F5D4", "RELOADING & VERIFYING...")
            flash("RELOADING $activeRepo", summary.take(72), "cyan")
            topWebViewRef?.clearCache(true)
            topWebViewRef?.loadUrl("$clean${sep}_r=${System.currentTimeMillis()}")
            reloadFallbackRunnable?.let { mainHandler.removeCallbacks(it) }
            val fb = Runnable {
                if (awaitingReloadVerify) {
                    awaitingReloadVerify = false
                    finalizeReloadVerification("$summary (reload timer)", topWebViewRef?.url.orEmpty())
                }
            }
            reloadFallbackRunnable = fb
            mainHandler.postDelayed(fb, 10_000L)
        }
    }

    private fun finalizeReloadVerification(summary: String, url: String) {
        val wv = topWebViewRef
        val checkJs = "(function(){try{var cs=getComputedStyle(document.documentElement);var bs=document.body?getComputedStyle(document.body):null;return JSON.stringify({title:document.title,bodyBg:bs?bs.backgroundColor:'',chartBg:cs.getPropertyValue('--chart-bg').trim(),chartLine:cs.getPropertyValue('--chart-line').trim(),canvases:document.querySelectorAll('canvas').length});}catch(e){return JSON.stringify({err:String(e)});}})();"
        val finish: (String) -> Unit = { domInfo ->
            busy.set(false)
            setProgress(100, "#10B981", "VERIFIED LIVE")
            flash("PATCH VERIFIED LIVE", summary.take(76), "green")
            log("PATCH VERIFIED LIVE: $summary | DOM=$domInfo")
        DevHubClient.emitThirdEyeAsync("OK", "L4", "P20", "E06", "S1", null, "VERIFIED LIVE ($activeRepo): ${summary.take(72)}", repo = activeRepo)
            updateHotCacheLoop("VERIFIED LIVE: $summary", "")
            ThirdEyeLoopController.completeLoop("VERIFIED LIVE")
            emitVoice("[STAGE: PATCH_VERIFIED_LIVE] $summary. $activeRepo finished reloading ($url). Live DOM check: $domInfo. You may now confirm to Chandan that the patch is live.")
        }
        if (wv != null) {
            wv.evaluateJavascript(checkJs) { raw ->
                val clean = runCatching {
                    if (raw == null || raw == "null") "{}"
                    else org.json.JSONTokener(raw).nextValue()?.toString().orEmpty()
                }.getOrDefault("{}")
                finish(clean)
            }
        } else {
            finish("{}")
        }
    }

    private fun runClaudePanePatch(userPrompt: String, onVoiceFeedback: ((String) -> Unit)?) {
        val web = claudeWebProvider?.invoke()
        if (web == null) {
            handleLoopError("CLAUDE PANE MISSING", "Claude WebView is not ready.")
            return
        }
        busy.set(true)
        sessionReady = true
        activeVoiceFeedback = onVoiceFeedback
        pullHopCount = 0
        repairAttempts = 0
        lastErrorFingerprint = ""
        lastCapturedPatchHash = 0
        streamNotified = false
        awaitingReloadVerify = false

        val aiName = ClaudeAskBridge.providerLabel(web.url)
        ThirdEyeLoopController.startLoop("$aiName: ${userPrompt.take(28)}", 1)
        setProgress(32, "#A855F7", "SLICING FOR ${aiName.uppercase()}...")
        flash("${aiName.uppercase()} PANE", "Slicing $activeRepo code...", "purple")
        log("$aiName patch ($activeRepo): $userPrompt")

        io.execute {
            try {
                val fullRepo = GitHubRepoEngine.fullRepoName(activeRepo)
                val fileMap = LocalRepoCache.getFileMapSummary(activeRepo, 65)
                val slice = buildAutoSlice(activeRepo, userPrompt)
                val isFft = activeRepo.equals("FFTBOT", ignoreCase = true)
                val payload = buildString {
                    append("[USER REQUEST - Repo: ").append(fullRepo).append("]\n")
                    append(userPrompt).append("\n\n")
                    if (fileMap.isNotBlank() && !isFft) {
                        append("[REPO FILE MAP]\n").append(fileMap).append("\n\n")
                    }
                    if (slice.isNotBlank()) {
                        append("[LIVE SOURCE CODE]\n")
                        append(slice).append("\n\n")
                    }
                    append("[STRICT PATCH RULES]\n")
                    if (isFft) {
                        append("1. Preserve exact requested target (e.g. line color vs background color). Check <style id=\"fft-5color-lock\"> in public/index.html because !important rules there can override :root colors.\n")
                    } else {
                        append("1. Preserve exact requested target and edit ONLY files belonging to ").append(fullRepo).append(".\n")
                    }
                    append("2. If you need exact lines from another file or line range first, reply ONLY with:\n")
                    append(TOK_PULL).append("\nrelative/path:start-end\n").append(TOK_END_PULL).append("\n")
                    append("3. Otherwise reply with ONE fenced code block containing ONLY exact Find-and-Replace blocks:\n")
                    append("==== FILE: relative/path ====\n")
                    append("<exact unique OLD lines copied verbatim>\n")
                    append(TOK_SPLIT).append("\n")
                    append("<NEW lines>\n")
                    append("(Separate multiple blocks in the same file with ").append(TOK_BLOCK).append(".)\n")
                    append("4. End right after the closing code fence with: ").append(TOK_END_PATCH)
                }
                mainHandler.post {
                    ThirdEyeLoopController.completeStage(1, 0L, "${slice.length}c slice")
                    ThirdEyeLoopController.enterStage(2, aiName)
                    injectIntoActiveCoder(payload, "PATCH")
                }
            } catch (e: Throwable) {
                mainHandler.post { handleLoopError("SLICE FAILED", e.message ?: "Failed to build code slice") }
            }
        }
    }

    private fun injectIntoActiveCoder(payload: String, expectMode: String) {
        if (useClaudePane) {
            val web = claudeWebProvider?.invoke()
            if (web == null) {
                handleLoopError("CLAUDE PANE MISSING", "Claude WebView is not ready.")
                return
            }
            val aiName = ClaudeAskBridge.providerLabel(web.url)
            setProgress(48, "#A855F7", "SENDING TO ${aiName.uppercase()}...")
            val ok = ClaudeAskBridge.ask(
                web = web,
                prompt = payload,
                onSent = { ms ->
                    setProgress(52, "#00F5D4", "${aiName.uppercase()} THINKING (${ms}ms)...")
                    log("Sent to $aiName (${payload.length}c, ${ms}ms)")
                    emitVoice("[STAGE: SENT_TO_AI] Sent patch to $aiName (${payload.length} chars). Waiting for reply - do NOT say done yet.")
                },
                onStream = { chars, _ ->
                    handleAiStream(chars)
                    if (!streamNotified && chars > 20) {
                        streamNotified = true
                        emitVoice("[STAGE: AI_STREAMING] $aiName started writing the patch.")
                    }
                },
                onDone = { fullText, codePatch, replyMs ->
                    handleClaudeReply(fullText, codePatch, replyMs)
                },
                onError = { err ->
                    handleLoopError("${aiName.uppercase()} PANE ERROR", err)
                }
            )
            if (!ok && busy.get()) {
                busy.set(false)
            }
        } else {
            focusAiPaneAndInject(payload, expectMode)
        }
    }

    private fun handleClaudeReply(fullText: String, codePatch: String, replyMs: Long) {
        val aiName = activeAiLabel(); ThirdEyeLoopController.completeStage(2, replyMs, "$aiName ${replyMs}ms")
        val combined = if (codePatch.isNotBlank()) codePatch else fullText
        val pullRe = Regex("={1,4}\\s*PULL\\s*={1,4}([\\s\\S]*?)={1,4}\\s*END_PULL\\s*={1,4}", RegexOption.IGNORE_CASE)
        val pullMatch = pullRe.find(combined) ?: pullRe.find(fullText)
        if (pullMatch != null && !combined.contains(TOK_SPLIT)) {
            val specs = pullMatch.groupValues[1]
                .lines()
                .map { it.trim().removePrefix("-").removePrefix("*").trim() }
                .filter { it.matches(Regex("^[^:\\s]+:\\d+-\\d+$")) }
            if (specs.isNotEmpty()) {
                handleAiPull(specs)
                return
            }
        }

        if (codePatch.contains(TOK_SPLIT) && codePatch.contains("==== FILE:")) {
            handleAiPatch(codePatch)
            return
        }
        if (fullText.contains(TOK_SPLIT)) {
            val fenceRe = Regex("```[a-zA-Z0-9_-]*\\n([\\s\\S]*?)\\n```")
            val fenced = fenceRe.findAll(fullText)
                .map { it.groupValues[1].trim() }
                .filter { it.contains(TOK_SPLIT) }
                .joinToString("\n")
            val candidate = if (fenced.isNotBlank()) fenced else fullText
            handleAiPatch(candidate)
            return
        }

        handleNonPatchReply(fullText.take(360))
        emitVoice("[STAGE: AI_TEXT_REPLY] $aiName replied without a patch block: ${fullText.replace("\n", " ").take(300)}")
    }

    fun attach(
        activity: Activity,
        topWebView: WebView,
        bottomWebView: WebView? = null,
        loopFill: View,
        barPrompt: EditText? = null,
        btnPayload: Button? = null,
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

        GitHubRepoEngine.init(activity)
        val prefs = activity.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        activeRepo = prefs.getString(KEY_ACTIVE_REPO, "FFTBOT") ?: "FFTBOT"

        // Migrate any old fftbot-ofa6 or drvbot top URL straight to active repo URL
        val savedTop = prefs.getString(KEY_TOP_URL, "") ?: ""
        if (savedTop.isBlank() || savedTop.contains("fftbot-ofa6") || savedTop.contains("drvbot-bridge")) {
            val initUrl = getActivePreviewUrl()
            prefs.edit().putString(KEY_TOP_URL, initUrl).apply()
            mainHandler.post { topWebView.loadUrl(initUrl) }
        }

        // Configure Always-On HotCache endpoints for Gemini 4 Live
        HotCacheStore.setEndpoints(
            activity,
            todayUrl = DevHubClient.DEV_HUB_URL + "?action=hotcache&scope=today&format=raw",
            historyUrl = DevHubClient.DEV_HUB_URL + "?action=hotcache&scope=history"
        )

        // Attach headless AI WebView bridge only if a bottom WebView is present
        bridge = bottomWebView?.let { prepareAiView(it) }

        // Wire Red/Cyan Payload Button when present
        btnPayload?.setOnClickListener { triggerPayload() }
        btnPayload?.setOnLongClickListener {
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
                renderWatchRunnable?.let { mainHandler.removeCallbacks(it) }
                bridge?.stopWatching()
            }
        })

        sessionReady = false
        syncPayloadVisual()
        setProgress(0, "#00F5D4", "IDLE Â· TAP RED \u25B2 ($activeRepo)")
        log("DEV_HUB v4.1 armed (repo=$activeRepo)")
        startHotCacheAutoSync()
        startRenderRedeployWatcher()
        LocalRepoCache.prewarm(activeRepo) { log(it) }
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
        setProgress(0, "#00F5D4", "AI SWITCHED Â· TAP RED \u25B2")
        log("AI provider switched -> session gate reset to RED")
    }

    fun showDiagnostics() {
        showControlDrawer()
    }

    fun triggerAutoInit() {
        if (busy.get()) {
            flash("LOOP BUSY", currentStatus, "amber")
            return
        }
        runStep1SessionInit()
    }

    fun triggerAutoPrompt(userText: String) {
        val clean = userText.trim()
        if (clean.isEmpty()) return
        if (busy.get()) {
            flash("LOOP BUSY", currentStatus, "amber")
            return
        }
        sessionReady = true
        runStep3InjectPayload(clean)
    }

    fun submitVoicePatch(instruction: String, onVoiceFeedback: ((String) -> Unit)? = null) {
        val clean = instruction.trim()
        if (clean.isEmpty()) return
        if (busy.get()) {
            flash("PATCH BUSY", currentStatus, "amber")
            onVoiceFeedback?.invoke("[STAGE: BUSY] Patch loop is already running ($currentStatus). Call cancel_patch if it is stuck.")
            return
        }
        if (useClaudePane && claudeWebProvider?.invoke() != null) {
            runClaudePanePatch(clean, onVoiceFeedback)
            return
        }
        activeVoiceFeedback = onVoiceFeedback
        busy.set(true)
        sessionReady = true
        pullHopCount = 0
        repairAttempts = 0
        setProgress(32, "#A855F7", "VOICE PATCH: ${clean.take(28)}")
        log("Voice -> Direct API fallback ($activeRepo): $clean")
        DirectApiPatchLoop.runPrompt(
            io = io,
            activity = activityRef,
            repo = activeRepo,
            userPrompt = clean,
            isTradeQuery = false,
            onLog = { log(it) },
            onProgress = { pct, hex, label -> setProgress(pct, hex, label) },
            onPatch = { rawPatch ->
                emitVoice("[STAGE: APPLYING_RENDER] Patch generated via Direct API; applying to $activeRepo now.")
                handleAiPatch(rawPatch)
            },
            onReply = { reply ->
                busy.set(false)
                setProgress(100, "#10B981", "VOICE REPLY READY")
                emitVoice(reply.take(420))
            },
            onError = { title, msg ->
                handleLoopError(title, msg)
            },
            showDialog = false
        )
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

    // ---- STEP 1: RED â–² -> Pull DEV_HUB Init Prompt (Repo Map + Today HotCache) -> READY ----
    private const val USE_DIRECT_API_V5 = true

    private fun runStep1SessionInit() {
        busy.set(true)
        pullHopCount = 0
        repairAttempts = 0
        lastErrorFingerprint = ""
        setProgress(14, "#00F5D4", "STEP 1: PULLING $activeRepo INIT...")
        flash("RED \u25B2 INIT", "Pulling $activeRepo map + Today Hot Cache...", "red")
        if (USE_DIRECT_API_V5) {
            DirectApiPatchLoop.runInit(
                io = io,
                repo = activeRepo,
                onLog = { log(it) },
                onProgress = { pct, hex, label -> setProgress(pct, hex, label) },
                onReady = { reply -> handleAiReady(reply) },
                onError = { title, msg -> handleLoopError(title, msg) }
            )
            return
        }
        log("Step 1: Fetching DEV_HUB prompt pack for $activeRepo")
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
                    setProgress(22, "#00F5D4", "INJECTING 1ST PROMPT...")
                    log("Injecting Step 1 v4.1 init (${initPrompt.length} chars) into AI pane")
                    focusAiPaneAndInject(initPrompt, "READY")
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

    // ---- FOCUS HANDOFF: Release barPrompt keyboard & give Android View focus to bottomWebView ----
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

    // ---- STEP 3: CYAN â–² -> Live Trade Telemetry OR Auto-Grep + Deduplicated Slice + 3-in-1 Injection ----
    private fun runStep3InjectPayload(userPrompt: String) {
        busy.set(true)
        pullHopCount = 0
        repairAttempts = 0
        lastErrorFingerprint = ""
        lastCapturedPatchHash = 0

        barPromptRef?.setText("")
        val isTradeQuery = activeRepo.equals("FFTBOT", ignoreCase = true) && isTradeAnalysisPrompt(userPrompt)
        if (!isTradeQuery && useClaudePane && claudeWebProvider?.invoke() != null) {
            busy.set(false)
            runClaudePanePatch(userPrompt, activeVoiceFeedback)
            return
        }
        if (USE_DIRECT_API_V5) {
            DirectApiPatchLoop.runPrompt(
                io = io,
                activity = activityRef,
                repo = activeRepo,
                userPrompt = userPrompt,
                isTradeQuery = isTradeQuery,
                onLog = { log(it) },
                onProgress = { pct, hex, label -> setProgress(pct, hex, label) },
                onPatch = { patch -> handleAiPatch(patch) },
                onReply = { reply -> handleNonPatchReply(reply) },
                onError = { title, msg -> handleLoopError(title, msg) }
            )
            return
        }

        if (isTradeQuery) {
            setProgress(44, "#00F5D4", "PULLING LIVE RENDER /trade...")
            flash("LIVE TRADE FETCH", "Fetching Render /trade + DEV_HUB HotCache...", "cyan")
            log("Step 3 (TRADE QUERY): ${userPrompt.take(100)}")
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
                        append("[USER TRADE QUESTION â€” Live FFTBOT Telemetry]\n")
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
                        setProgress(56, "#00F5D4", "INJECTING TRADE DATA...")
                        flash("TRADE DATA -> AI", "Injected live Render /trade snapshot", "cyan")
                        log("Injecting live trade telemetry (${tradePayload.length} chars)")
                        focusAiPaneAndInject(tradePayload, "INFO")
                    }
                } catch (e: Throwable) {
                    mainHandler.post { handleLoopError("TRADE FETCH FAILED", e.message ?: "Network error") }
                }
            }
            return
        }

        setProgress(42, "#00F5D4", "SLICING $activeRepo CODE...")
        flash("CYAN \u25B2 SLICING", "Auto-slicing $activeRepo via DEV_HUB...", "cyan")
        log("Step 3: User prompt -> ${userPrompt.take(100)}")
        updateHotCacheLoop("STEP 3: Auto-slicing $activeRepo", "")

        io.execute {
            try {
                val autoSliceText = buildAutoSlice(activeRepo, userPrompt)
                val fullPayload = buildString {
                    append("[USER INSTRUCTION â€” Repo: 888znq/").append(activeRepo).append("]\n")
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
                    focusAiPaneAndInject(fullPayload, "PATCH")
                }
            } catch (e: Throwable) {
                mainHandler.post { handleLoopError("SLICE FAILED", e.message ?: "DEV_HUB slice error") }
            }
        }
    }

    private fun handleNonPatchReply(preview: String) {
        busy.set(false)
        setProgress(30, "#10B981", "AI REPLIED (READY)")
        val clean = preview.replace("\n", " ").trim()
        flash("AI REPLIED", clean.take(78), "green")
        log("AI replied (non-patch): ${clean.take(140)}")
        updateHotCacheLoop("AI REPLIED", clean.take(240))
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
                    val list = try { f.get(10, java.util.concurrent.TimeUnit.SECONDS) } catch (_: Throwable) { emptyList() }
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
        emitVoice("[STAGE: AI_PULL] ${activeAiLabel()} requested more code (${specs.joinToString(", ")}). Sending slice round $pullHopCount/$MAX_PULL_HOPS.")

        io.execute {
            try {
                val slices = LocalRepoCache.localSliceSpecs(activeRepo, specs)?.also { log("RAM PULL hit (0 GAS)") } ?: DevHubClient.slice(activeRepo, specs, live = true)
                val msg = "[DEV_HUB SLICE #$pullHopCount â€” 888znq/$activeRepo]\n$slices\n\nNow output ONLY the final fenced patch block ending with $TOK_END_PATCH."
                mainHandler.post {
                    injectIntoActiveCoder(msg, "PATCH")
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

        ThirdEyeLoopController.enterStage(4, "Applying to Render")
        setProgress(76, "#A855F7", "REVERSE-PATCHING ${files.size} FILE(S)...")
        flash("REVERSE-PATCHING", "Validating & committing ${files.size} file(s)...", "purple")
        log("Captured patch for ${files.size} file(s): ${files.map { it.path }}")
        emitVoice("[STAGE: APPLYING_RENDER] Patch captured for ${files.joinToString { it.path }}. Applying to live Render now - do NOT say done yet.")
        updateHotCacheLoop("STEP 5: Reverse-patching ${files.size} file(s)", "")

        io.execute {
            val isFftbot = activeRepo.equals("FFTBOT", ignoreCase = true)
            val preDeployFut = if (isFftbot) hotCacheIo.submit<Pair<String, Long>> { DevHubClient.fetchRenderIndexEtag() to DevHubClient.fetchRenderBootEpoch() } else null
            val touchedPublicOnly = files.all { it.path.startsWith("public/") }

            // BARE-METAL FAST PATH: Apply directly on live Render container (<1s for UI, background GitHub sync)
            if (isFftbot) {
                val renderPatch = buildDevPatchPayload(files)
                if (renderPatch.isNotBlank() && touchedPublicOnly) {
                    val tHot = System.currentTimeMillis()
                    val hot = try {
                        DevHubClient.applyRenderDevPatch(renderPatch, autoPush = false)
                    } catch (e: Throwable) {
                        JSONObject().put("ok", false).put("error", e.message ?: "net")
                    }
                    if (hot.optBoolean("ok", false)) {
                        val dt = System.currentTimeMillis() - tHot
                        for (fp in files) LocalRepoCache.applyPatchToRam(activeRepo, fp.path, fp.patchBody)
                        lastRenderEtag = ""
                        lastRenderBoot = 0L
                        beginReloadVerification("Hot-applied ${files.joinToString { it.path }} (${dt}ms)")
                        hotCacheIo.execute {
                            try {
                                DevHubClient.emitThirdEyeAsync(if (dt <= 400L) "OK" else "DRIFT", "L4", "P20", "E06", "S1", dt, "HOT-APPLY live ${dt}ms: ${files.map { it.path }}")
                                val tPush = System.currentTimeMillis()
                                val pr = DevHubClient.pushRenderDevPatch()
                                if (pr.optBoolean("ok", false)) {
                                    val sha = pr.optString("sha", "").take(7)
                                    log("BG GitHub push OK via Render in ${System.currentTimeMillis() - tPush}ms ($sha)")
                                    emitVoice("[STAGE: GITHUB_PUSHED] Background GitHub push succeeded (commit $sha).")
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
                                emitVoice("[STAGE: GITHUB_PUSH_WARN] Live patch is active, but background GitHub push warned: ${e.message}")
                            }
                        }
                        return@execute
                    } else {
                        log("Render hot-apply skipped (${hot.optString("error").take(90)}) -> fallback DEV_HUB")
                    }
                } else if (renderPatch.isNotBlank()) {
                    val tSrv = System.currentTimeMillis()
                    val srv = try {
                        DevHubClient.applyRenderDevPatch(renderPatch, autoPush = true)
                    } catch (e: Throwable) {
                        JSONObject().put("ok", false).put("error", e.message ?: "net")
                    }
                    if (srv.optBoolean("ok", false) && srv.optString("stage") == "pushed") {
                        val dt = System.currentTimeMillis() - tSrv
                        val sha = srv.optString("sha").ifBlank { srv.optJSONObject("push")?.optString("sha").orEmpty() }
                        for (fp in files) LocalRepoCache.applyPatchToRam(activeRepo, fp.path, fp.patchBody)
                        log("Direct Render commit+push OK in ${dt}ms (${sha.take(7)})")
                        mainHandler.post {
                            setProgress(84, "#10B981", "PUSHED ${sha.take(7)} (${dt}ms)")
                            flash("PUSHED VIA RENDER", "$activeRepo @ ${sha.take(7)} (${dt}ms)", "green")
                        }
                        emitVoice("[STAGE: SERVER_PUSHED] Server patch pushed (${sha.take(7)}). Waiting for Render restart and reload - do NOT say done yet.")
                        val (beforeEtag, beforeBoot) = try {
                            preDeployFut?.get(3, java.util.concurrent.TimeUnit.SECONDS) ?: ("" to 0L)
                        } catch (_: Throwable) { "" to 0L }
                        pollRenderDeployDirect(sha, beforeEtag, beforeBoot, false)
                        return@execute
                    } else {
                        log("Direct Render push skipped (${srv.optString("stage")}/${srv.optString("error").take(70)}) -> fallback DEV_HUB")
                    }
                }
            }
            // UNIVERSAL DIRECT GITHUB PIPELINE for any non-FFTBOT repository
            if (!isFftbot) {
                val edits = files.map { GitHubRepoEngine.FileEdit(it.path, it.patchBody) }
                val msg = "Q universal patch (${files.size} file): ${files.joinToString { it.path }.take(64)}"
                val ghRes = GitHubRepoEngine.applyAndCommitFiles(activityRef, activeRepo, edits, msg)
                if (!ghRes.ok) {
                    if (ghRes.errorCode == "NO_GH_PAT") {
                        mainHandler.post { handleLoopError("GITHUB PAT MISSING", ghRes.error) }
                    } else if (ghRes.errorCode in setOf("CHUNK_NOT_FOUND", "AMBIGUOUS_MATCH", "MALFORMED_BLOCK", "EMPTY_OLD", "SYNTAX_GUARD", "NO_OP")) {
                        mainHandler.post {
                            triggerSelfRepair(ghRes.failPath.ifBlank { files.first().path }, ghRes.errorCode, ghRes.error, ghRes.actualSnippet, ghRes.snippetLineStart, ghRes.snippetLineEnd)
                        }
                    } else {
                        mainHandler.post { handleLoopError("GITHUB COMMIT ERROR", ghRes.error) }
                    }
                    return@execute
                }

                val commitSha = ghRes.commitSha
                val shortSha = commitSha.take(7)
                val batch = ghRes.committedFiles.map { (p, prevSha, sha) -> CommittedFile(activeRepo, p, prevSha, sha) }
                for (fp in files) LocalRepoCache.applyPatchToRam(activeRepo, fp.path, fp.patchBody)
                synchronized(lastCommitBatch) {
                    lastCommitBatch.clear()
                    lastCommitBatch.addAll(batch)
                }

                val fullName = GitHubRepoEngine.fullRepoName(activeRepo)
                val previewUrl = getActivePreviewUrl()
                log("Atomic GitHub commit $fullName @ $shortSha (${batch.size} file)")
                DevHubClient.emitThirdEyeAsync("OK", "L4", "P21", "E07", "S5", null, "Atomic GitHub commit $fullName @ $shortSha (${batch.size}f)", repo = activeRepo)
                mainHandler.post {
                    setProgress(86, "#10B981", "PUSHED $activeRepo @ $shortSha")
                    flash("PATCHED & PUSHED", "$fullName @ $shortSha (${batch.size} file)", "green")
                    updateHotCacheLoop("COMMITTED $activeRepo @ $shortSha", "")
                }

                if (GitHubRepoEngine.isGitHubPagesUrl(previewUrl)) {
                    mainHandler.post {
                        setProgress(88, "#F59E0B", "WATCHING PAGES ($shortSha)...")
                        flash("PAGES BUILDING", "Waiting for $activeRepo @ $shortSha...", "amber")
                    }
                    GitHubRepoEngine.pollGitHubPagesDeploy(activityRef, activeRepo, commitSha) { pct, lbl ->
                        mainHandler.post { setProgress(pct, "#F59E0B", lbl) }
                    }
                    beginReloadVerification("$activeRepo Pages live ($shortSha)")
                } else if (GitHubRepoEngine.isWebPreviewRepo(activityRef, activeRepo)) {
                    beginReloadVerification("$activeRepo pushed ($shortSha)")
                } else {
                    mainHandler.post {
                        busy.set(false)
                        setProgress(100, "#10B981", "$activeRepo COMMITTED ($shortSha)")
                        flash("$activeRepo PUSHED", "Committed $shortSha to $fullName", "green")
                        ThirdEyeLoopController.completeLoop("COMMITTED $shortSha")
                        emitVoice("[STAGE: PATCH_VERIFIED_LIVE] Committed ${batch.size} file(s) to $fullName ($shortSha). You may now confirm to Chandan that the patch is pushed.")
                    }
                }
                return@execute
            }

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
                LocalRepoCache.applyPatchToRam(activeRepo, fp.path, fp.patchBody)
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

            val (beforeEtag, beforeBoot) = try { preDeployFut?.get(3, java.util.concurrent.TimeUnit.SECONDS) ?: ("" to 0L) } catch (_: Throwable) { "" to 0L }; pollRenderDeployDirect(lastSha, beforeEtag, beforeBoot, touchedPublicOnly)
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
        DevHubClient.emitThirdEyeAsync("DRIFT", "L4", "P17", "E05", "S2", null, "Self-repair $repairAttempts/$MAX_REPAIR_RETRIES [$errCode] $path", repo = activeRepo)
        emitVoice("[STAGE: SELF_REPAIR] Render rejected patch ($errCode in $path: ${errMsg.take(110)}). Asking ${activeAiLabel()} to repair (attempt $repairAttempts/$MAX_REPAIR_RETRIES).")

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
        injectIntoActiveCoder(repairPrompt, "PATCH")
    }

    private fun pollRenderDeployDirect(
        committedSha: String,
        beforeEtag: String,
        beforeBoot: Long,
        publicOnly: Boolean
    ) {
        val shortSha = committedSha.take(7)
        mainHandler.post {
            setProgress(88, "#F59E0B", "WATCHING RENDER ($shortSha)...")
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
                beginReloadVerification("Render deploy live ($shortSha)")
                refreshHotCacheOnce(force = true)
                return
            }

            val pct = (88 + (attempt / 5).coerceAtMost(7)).coerceAtMost(95)
            mainHandler.post { setProgress(pct, "#F59E0B", "RENDER DEPLOYING (${attempt * 2}s)...") }
        }

        mainHandler.post {
            busy.set(false)
            setProgress(95, "#F59E0B", "RELOADING FFTBOT")
            topWebViewRef?.clearCache(true)
            topWebViewRef?.loadUrl(DevHubClient.FFTBOT_RENDER_URL + "?_r=" + System.currentTimeMillis())
            flash("RELOADED FFTBOT", "Refreshed top pane after poll window", "amber")
        }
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
                    flash("DEPLOY LIVE Â· RELOADING", "Refreshing fftbot-8edi.onrender.com", "cyan")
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
                val summary = HotCacheStore.syncTodayFromRender(ctx)
                if (!summary.isNullOrBlank()) {
                    log("HotCache live Render /trade synced (${summary.length}c)")
                }
            } catch (e: Throwable) {
                Log.w(TAG, "HotCache Render /trade sync skipped: ${e.message}")
            }
        }
    }

    private fun startRenderRedeployWatcher() {
        renderWatchRunnable?.let { mainHandler.removeCallbacks(it) }
        lastRenderEtag = ""
        lastRenderBoot = 0L
        val r = object : Runnable {
            override fun run() {
                if (activeRepo.equals("FFTBOT", ignoreCase = true) && !busy.get()) {
                    hotCacheIo.execute {
                        try {
                            val etag = DevHubClient.fetchRenderIndexEtag()
                            val boot = DevHubClient.fetchRenderBootEpoch()
                            if (lastRenderEtag.isBlank() && lastRenderBoot == 0L) {
                                lastRenderEtag = etag
                                lastRenderBoot = boot
                            } else {
                                val etagChanged = etag.isNotBlank() && lastRenderEtag.isNotBlank() && etag != lastRenderEtag
                                val bootChanged = boot > 0L && lastRenderBoot > 0L && boot != lastRenderBoot
                                if (etagChanged || bootChanged) {
                                    lastRenderEtag = etag
                                    lastRenderBoot = boot
                                    mainHandler.post {
                                        if (!busy.get()) {
                                            topWebViewRef?.clearCache(true)
                                            topWebViewRef?.loadUrl(DevHubClient.FFTBOT_RENDER_URL + "?_r=" + System.currentTimeMillis())
                                            flash("RENDER REDEPLOYED", "Auto hard-refreshed FFTBOT", "cyan")
                                            log("Auto hard-refreshed FFTBOT (etagChanged=$etagChanged bootChanged=$bootChanged)")
                                        }
                                    }
                                } else {
                                    if (etag.isNotBlank()) lastRenderEtag = etag
                                    if (boot > 0L) lastRenderBoot = boot
                                }
                            }
                        } catch (_: Throwable) {}
                    }
                }
                mainHandler.postDelayed(this, 15000L)
            }
        }
        renderWatchRunnable = r
        mainHandler.postDelayed(r, 4000L)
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
        reloadFallbackRunnable?.let { mainHandler.removeCallbacks(it) }
        reloadFallbackRunnable = null
        awaitingReloadVerify = false
        ClaudeAskBridge.cancel(claudeWebProvider?.invoke())
        busy.set(false)
        bridge?.stopWatching()
        setProgress(100, "#F43F5E", "ERR: ${title.take(28)}")
        flash(title, msg.take(85), "red")
        log("ERROR [$title]: $msg")
        updateHotCacheLoop("ERROR: $title", msg)
        emitVoice("[STAGE: PATCH_FAILED] $title: $msg. You can call inspect_claude_pane or switch_pane(\"claude\") to see what happened.")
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
        val trail = synchronized(logs) { logs.takeLast(14).joinToString("\n") }
        val items = arrayOf(
            "Capture & Apply Last AI Patch Now",
            "Switch Target Repo (now: $activeRepo)",
            "Sync FFTBOT Hot Cache Now",
            "Mark Session READY (Cyan \u25B2)",
            "Rollback Last Patch (${lastCommitBatch.size} file)",
            "Hard Reload $activeRepo Top Pane",
            "Reset Loop / Clear Busy",
            "View Patch Loop Logs"
        )
        AlertDialog.Builder(act)
            .setTitle("DEV_HUB v4.1 | $activeRepo ($currentPct%)")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> {
                        lastCapturedPatchHash = 0
                        busy.set(true)
                        flash("CAPTURING PATCH", "Reading latest ${activeAiLabel()} reply...", "purple")
                        val cw = claudeWebProvider?.invoke()
                        if (useClaudePane && cw != null) {
                            ClaudeAskBridge.captureLatest(
                                web = cw,
                                onDone = { full, code -> handleClaudeReply(full, code, 0L) },
                                onError = { err -> handleLoopError("CAPTURE FAILED", err) }
                            )
                        } else {
                            bridge?.captureLatestFromPage()
                        }
                    }
                    1 -> showRepoPickerDialog(act)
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
                        val u = getActivePreviewUrl()
                        val clean = u.replace(Regex("([?&])_r=\\d+&?"), "$1").trimEnd('?', '&')
                        val sep = if (clean.contains("?")) "&" else "?"
                        topWebViewRef?.clearCache(true)
                        topWebViewRef?.loadUrl("$clean${sep}_r=${System.currentTimeMillis()}")
                        flash("RELOADING $activeRepo", u, "cyan")
                    }
                    6 -> {
                        cancelActiveLoop("Manual reset")
                        flash("LOOP RESET", "Unlocked & ready", "amber")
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
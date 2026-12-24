package com.q.app

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Color
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.widget.ScrollView
import android.widget.TextView
import java.util.concurrent.ExecutorService

object DirectApiPatchLoop {
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var cachedInitPack: String = ""

    fun runInit(
        io: ExecutorService,
        repo: String,
        onLog: (String) -> Unit,
        onProgress: (Int, String, String) -> Unit,
        onReady: (String) -> Unit,
        onError: (String, String) -> Unit
    ) {
        ThirdEyeLoopController.startLoop("INIT $repo", 0)
        io.execute {
            val t0 = System.currentTimeMillis()
            try {
                ThirdEyeLoopController.enterStage(1, "Hydrating init pack")
                GeminiApiClient.resolveApiKey()
                val prewarmed = LocalRepoCache.getPrewarmedInit(repo)
                val pack = if (!prewarmed.isNullOrBlank()) {
                    LocalRepoCache.refreshInitAsync(repo)
                    prewarmed
                } else {
                    DevHubClient.fetchPromptInit(repo)
                }
                cachedInitPack = pack.trim()
                val dt = System.currentTimeMillis() - t0
                onLog("API v5.0 armed for $repo (${cachedInitPack.length}c context, ${dt}ms)")
                DevHubClient.emitThirdEyeAsync("OK", "L2", "P09", "E05", "S2", dt, "API v5.0 READY ($repo, ${dt}ms)")
                ThirdEyeLoopController.completeLoop("API v5.0 READY (${dt}ms)")
                mainHandler.post {
                    onProgress(28, "#10B981", "API v5.0 READY ($repo)")
                    onReady("READY ($repo | API v5.0)")
                }
            } catch (e: Throwable) {
                val dt = System.currentTimeMillis() - t0
                val errMsg = e.message ?: "Unknown error"
                DevHubClient.emitThirdEyeAsync("ERR", "L2", "P09", "E05", "S2", dt, "API v5.0 init failed: $errMsg")
                ThirdEyeLoopController.failLoop(2, "API v5.0 INIT FAILED", errMsg)
                mainHandler.post { onError("API v5.0 INIT FAILED", errMsg) }
            }
        }
    }

    fun runPrompt(
        io: ExecutorService,
        activity: Activity?,
        repo: String,
        userPrompt: String,
        isTradeQuery: Boolean,
        onLog: (String) -> Unit,
        onProgress: (Int, String, String) -> Unit,
        onPatch: (String) -> Unit,
        onReply: (String) -> Unit,
        onError: (String, String) -> Unit,
        showDialog: Boolean = true
    ) {
        if (!ThirdEyeLoopController.isRunning()) {
            ThirdEyeLoopController.startLoop(if (isTradeQuery) "TRADE: ${userPrompt.take(28)}" else "PATCH: ${userPrompt.take(28)}", 0)
        }
        io.execute {
            try {
                if (cachedInitPack.isBlank()) {
                    runCatching {
                        val pre = LocalRepoCache.getPrewarmedInit(repo)
                        cachedInitPack = (if (!pre.isNullOrBlank()) pre else DevHubClient.fetchPromptInit(repo)).trim()
                    }
                }
                if (isTradeQuery) {
                    runTradeQuery(activity, repo, userPrompt, onLog, onProgress, onReply, showDialog)
                } else {
                    runCodePatch(activity, repo, userPrompt, onLog, onProgress, onPatch, onReply, onError, showDialog)
                }
            } catch (e: Throwable) {
                val errMsg = e.message ?: "Request failed"
                DevHubClient.emitThirdEyeAsync("ERR", "L4", "P17", "E05", "S2", 0L, "API v5.0 error: $errMsg")
                ThirdEyeLoopController.failLoop(-1, "API v5.0 ERROR", errMsg)
                mainHandler.post { onError("API v5.0 ERROR", errMsg) }
            }
        }
    }

    private fun runTradeQuery(
        activity: Activity?,
        repo: String,
        userPrompt: String,
        onLog: (String) -> Unit,
        onProgress: (Int, String, String) -> Unit,
        onReply: (String) -> Unit,
        showDialog: Boolean
    ) {
        ThirdEyeLoopController.enterStage(1, "Fetching Render /trade")
        mainHandler.post { onProgress(42, "#00F5D4", "API v5.0: FETCHING LIVE /trade...") }
        val tTrade = System.currentTimeMillis()
        val renderSummary = DevHubClient.formatRenderTradeSummary(DevHubClient.fetchRenderTrade())
        val tradeMs = System.currentTimeMillis() - tTrade
        DevHubClient.emitThirdEyeAsync(if (tradeMs <= 450L) "OK" else "DRIFT", "L3", "P11", "E06", "S3", tradeMs, "Live /trade fetched (${tradeMs}ms)")
        ThirdEyeLoopController.completeStage(1, tradeMs, "Render /trade")

        val sys = "You are Q API v5.0 for 888znq/$repo. Answer concisely using ONLY the exact live telemetry provided. Never invent numbers."
        val msg = "$renderSummary\n\nUSER QUESTION:\n$userPrompt"

        ThirdEyeLoopController.enterStage(2, "Asking ${GeminiApiClient.MODEL_FLASH}")
        mainHandler.post { onProgress(68, "#00F5D4", "API v5.0: ASKING GEMINI...") }
        val res = GeminiApiClient.generateChat(
            primaryModel = GeminiApiClient.MODEL_FLASH,
            fallbackModel = GeminiApiClient.MODEL_FALLBACK,
            systemInstruction = sys,
            turns = listOf(GeminiApiClient.Turn("user", msg)),
            temperature = 0.2
        )
        onLog("API v5.0 trade reply (${res.modelUsed}, ${res.latencyMs}ms, ${res.text.length}c)")
        DevHubClient.emitThirdEyeAsync("OK", "L3", "P14", "E05", "S2", res.latencyMs, "Trade reply via ${res.modelUsed} (${res.latencyMs}ms)")
        ThirdEyeLoopController.completeLoop("Trade reply via ${res.modelUsed} (${res.latencyMs}ms)")

        mainHandler.post {
            if (showDialog) {
                showDarkReplyDialog(activity, "TRADE TELEMETRY \u00B7 ${res.modelUsed} (${res.latencyMs}ms)", res.text)
            }
            onReply(res.text)
        }
    }

    private fun runCodePatch(
        activity: Activity?,
        repo: String,
        userPrompt: String,
        onLog: (String) -> Unit,
        onProgress: (Int, String, String) -> Unit,
        onPatch: (String) -> Unit,
        onReply: (String) -> Unit,
        onError: (String, String) -> Unit,
        showDialog: Boolean
    ) {
        ThirdEyeLoopController.enterStage(1, "0ms RAM auto-slice")
        mainHandler.post { onProgress(36, "#00F5D4", "API v5.0: SLICING TARGET FILE...") }
        val tSlice = System.currentTimeMillis()
        val ramSlice = runCatching { LocalRepoCache.localAutoSlice(repo, userPrompt) }.getOrNull().orEmpty()
        val targetSpec: String
        val initialSlice: String
        if (ramSlice.isNotBlank()) {
            targetSpec = "RAM_AUTO_SLICE"
            initialSlice = ramSlice
        } else {
            targetSpec = guessInitialSpec(userPrompt)
            initialSlice = runCatching {
                DevHubClient.slice(repo, listOf(targetSpec), live = true)
            }.getOrElse { "" }
        }
        val sliceMs = System.currentTimeMillis() - tSlice
        onLog("API v5.0 initial slice $targetSpec (${initialSlice.length}c, ${sliceMs}ms)")
        DevHubClient.emitThirdEyeAsync(if (sliceMs <= 50L || targetSpec == "RAM_AUTO_SLICE") "OK" else "DRIFT", "L4", "P15", "E06", "S1", sliceMs, "Slice $targetSpec (${initialSlice.length}c, ${sliceMs}ms)")
        ThirdEyeLoopController.completeStage(1, sliceMs, "$targetSpec (${initialSlice.length}c)")

        val sys = buildString {
            append("You are Q API v5.0 deterministic code patcher for 888znq/").append(repo).append(".\n")
            if (cachedInitPack.isNotBlank()) {
                append(cachedInitPack.take(2600)).append("\n\n")
            }
            append("STRICT OUTPUT CONTRACT:\n")
            append("1. If you need exact lines from any file before patching, output ONLY:\n")
            append("===PULL===\npath/to/file.ext:start-end\n===END_PULL===\n")
            append("2. When ready to patch, output ONE fenced block with exact OLD/NEW diff:\n")
            append("```patch\n==== FILE: relative/path ====\n<exact unique OLD lines>\n===SPLIT===\n<NEW lines>\n```\n===END_PATCH===\n")
            append("3. Never invent line contents. Keep patches minimal and exact.\n")
            append("4. TIER-2 COSMETIC FAST-PATH (CRITICAL): For ANY visual, UI, CSS, color, chart, canvas, font, or layout edit in FFTBOT, read and patch ONLY public/index.html (or files inside public/*) so Render hot-applies live in <500ms with ZERO redeploy. NEVER pull or edit root index.html or server.js unless backend/server logic is explicitly requested.")
        }

        val turns = mutableListOf<GeminiApiClient.Turn>()
        val firstMsg = buildString {
            append("TASK:\n").append(userPrompt).append("\n\n")
            if (initialSlice.isNotBlank()) {
                append("AUTO-SLICE ($targetSpec):\n").append(initialSlice.take(24000))
            }
        }
        turns.add(GeminiApiClient.Turn("user", firstMsg))

        for (round in 1..3) {
            ThirdEyeLoopController.enterStage(2, "Gemini 4 round $round/3")
            mainHandler.post { onProgress(48 + round * 10, "#00F5D4", "API v5.0: GEMINI 4 ROUND $round/3...") }
            val res = GeminiApiClient.generateChat(
                primaryModel = GeminiApiClient.MODEL_PRO,
                fallbackModel = GeminiApiClient.MODEL_FALLBACK,
                systemInstruction = sys,
                turns = turns,
                temperature = 0.1
            )
            onLog("API v5.0 round $round (${res.modelUsed}, ${res.latencyMs}ms, ${res.text.length}c)")
            turns.add(GeminiApiClient.Turn("model", res.text))

            val pullSpecs = extractPullSpecs(res.text)
            if (pullSpecs.isNotEmpty() && round < 3) {
                onLog("API v5.0 autonomous PULL (${pullSpecs.joinToString(", ")})")
                val fetched = runCatching {
                    val specs = pullSpecs.take(3)
                    LocalRepoCache.localSliceSpecs(repo, specs)?.takeIf { it.isNotBlank() }
                        ?: DevHubClient.slice(repo, specs, live = true)
                }.getOrElse { "PULL ERROR: ${it.message}" }
                turns.add(GeminiApiClient.Turn("user", "PULLED SLICES:\n${fetched.take(24000)}\nNow emit the exact patch block."))
                continue
            }

            val patchBody = extractPatchBlock(res.text)
            if (patchBody != null) {
                DevHubClient.emitThirdEyeAsync("OK", "L4", "P17", "E05", "S2", res.latencyMs, "Patch generated via ${res.modelUsed} (${res.latencyMs}ms)")
                ThirdEyeLoopController.completeStage(2, res.latencyMs, res.modelUsed)
                ThirdEyeLoopController.enterStage(3, "Diff verified")
                ThirdEyeLoopController.completeStage(3, 0L, "Patch captured")
                ThirdEyeLoopController.enterStage(4, "Hot-Apply Render")
                mainHandler.post { onPatch(patchBody) }
                return
            }

            DevHubClient.emitThirdEyeAsync("OK", "L4", "P17", "E05", "S2", res.latencyMs, "Non-patch reply via ${res.modelUsed}")
            ThirdEyeLoopController.completeLoop("Reply via ${res.modelUsed}")
            mainHandler.post {
                if (showDialog) {
                    showDarkReplyDialog(activity, "Q API v5.0 \u00B7 ${res.modelUsed} (${res.latencyMs}ms)", res.text)
                }
                onReply(res.text)
            }
            return
        }

        ThirdEyeLoopController.failLoop(2, "API v5.0 PULL LIMIT", "Exceeded 3 autonomous PULL rounds without emitting a valid patch.")
        mainHandler.post { onError("API v5.0 PULL LIMIT", "Exceeded 3 autonomous PULL rounds without a patch.") }
    }

    private fun guessInitialSpec(prompt: String): String {
        val m = Regex("""([A-Za-z0-9_./-]+\.(?:html|js|kt|css|json|py))""").find(prompt)
        val file = m?.groupValues?.get(1) ?: "public/index.html"
        return if (prompt.contains("</body>", ignoreCase = true) || prompt.contains("bottom", ignoreCase = true)) {
            "$file:3050-3250"
        } else {
            "$file:1-140"
        }
    }

    private fun extractPullSpecs(text: String): List<String> {
        val m = Regex("""===PULL===([\s\S]*?)===END_PULL===""").find(text) ?: return emptyList()
        return m.groupValues[1].lines()
            .map { it.trim() }
            .filter { it.matches(Regex("""^[^:\s]+:\d+-\d+$""")) }
    }

    private fun extractPatchBlock(text: String): String? {
        if (!text.contains("==== FILE:") || !text.contains("===SPLIT===")) return null
        val fenced = Regex("""```[a-zA-Z0-9_-]*\s*\n([\s\S]*?==== FILE:[\s\S]*?)\n```""").find(text)
        if (fenced != null) return fenced.groupValues[1].trim()
        val idx = text.indexOf("==== FILE:")
        if (idx < 0) return null
        val endIdx = text.indexOf("===END_PATCH===", idx)
        return (if (endIdx > idx) text.substring(idx, endIdx) else text.substring(idx)).trim()
    }

    private fun showDarkReplyDialog(activity: Activity?, title: String, body: String) {
        if (activity == null || activity.isFinishing) return
        val tv = TextView(activity).apply {
            text = body
            setTextColor(Color.parseColor("#E6EDF7"))
            setBackgroundColor(Color.parseColor("#000000"))
            typeface = Typeface.MONOSPACE
            textSize = 12f
            setPadding(28, 22, 28, 22)
            setTextIsSelectable(true)
        }
        val sc = ScrollView(activity).apply {
            setBackgroundColor(Color.parseColor("#000000"))
            addView(tv)
        }
        AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(title)
            .setView(sc)
            .setPositiveButton("CLOSE", null)
            .show()
    }
}
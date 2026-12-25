package com.q.app

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.sqrt

class GeminiLiveVoice(
    private val apiKey: String,
    private val onVoicePatch: (instruction: String) -> Unit,
    private val onReloadBot: () -> Unit,
    private val onCaptureScreenJpeg: () -> Pair<String, String>?,
    private val onCaptureWebDom: () -> String,
    private val onStatus: (title: String, sub: String, tone: String) -> Unit,
    private val onStateChanged: (active: Boolean) -> Unit,
    private val context: Context? = null,
    private val onInspectClaudePane: () -> String = { "{\"error\":\"no_claude_pane\"}" },
    private val onSwitchPane: (pane: String) -> String = { "unsupported" },
    private val onCancelPatch: () -> String = { "ok" },
    private val onSetPayloadPrompt: (prompt: String) -> Unit = {},
    private val onGetPayloadPrompt: () -> String = { "" },
    private val onClickPayload: () -> String = { "ok" }
) {
    companion object {
        private const val TAG = "GeminiLive"
        private const val MODEL = Gemini4LiveConfig.DEFAULT_MODEL_RESOURCE
        private const val IN_RATE = 16000
        private const val OUT_RATE = 24000
        private const val CHUNK_BYTES = 3200
        private const val ECHO_TAIL_MS = 650L
        private const val VISION_INTERVAL_MS = 3000L
        private const val WS_BASE = Gemini4LiveConfig.WS_ENDPOINT + "?key="
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val running = AtomicBoolean(false)
    private val setupDone = AtomicBoolean(false)
    private val playingNow = AtomicBoolean(false)
    private val lastAudioRxMs = AtomicLong(0L)
    private val lastPlayWriteDoneMs = AtomicLong(0L)

    private val playQueue = LinkedBlockingQueue<ByteArray>()
    private val silentB64 = Base64.encodeToString(ByteArray(CHUNK_BYTES), Base64.NO_WRAP)

    private val client = OkHttpClient.Builder()
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    private var ws: WebSocket? = null
    private var recorder: AudioRecord? = null
    private var aec: AcousticEchoCanceler? = null
    private var ns: NoiseSuppressor? = null
    private var recordThread: Thread? = null
    private var playThread: Thread? = null
    private var visionThread: Thread? = null
    private var player: AudioTrack? = null
    private val playerLock = Any()

    fun isActive(): Boolean = running.get()

    fun sendSystemUpdate(message: String) {
        if (!running.get() || !setupDone.get()) return
        GeminiBrainInspector.recordEvent("SYS_PUSH", message)
        val turn = JSONObject()
            .put("role", "user")
            .put("parts", JSONArray().put(JSONObject().put("text", "[SYSTEM UPDATE] $message")))
        val payload = JSONObject().put(
            "clientContent",
            JSONObject()
                .put("turns", JSONArray().put(turn))
                .put("turnComplete", true)
        )
        runCatching { ws?.send(payload.toString()) }
    }

    fun start() {
        if (!running.compareAndSet(false, true)) return
        runCatching { com.q.app.fastvoice.FastVoiceService.pauseForLiveSession() }
        setupDone.set(false)
        playingNow.set(false)
        lastAudioRxMs.set(0L)
        lastPlayWriteDoneMs.set(0L)
        playQueue.clear()
        GeminiBrainInspector.onMicState(true)
        ThirdEyeLoopController.startLoop("CONNECT GEMINI 4 LIVE", 0)

        postUi {
            onStateChanged(true)
            onStatus("GEMINI 4 LIVE", "Connecting voice + screen vision + DOM...", "purple")
        }

        val req = Request.Builder().url(WS_BASE + Uri.encode(apiKey.trim())).build()
        ws = client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                Log.d(TAG, "WS open (HTTP ${response.code}), sending full-vision setup")
                sendSetup(webSocket)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                handleServerJson(text)
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                handleServerJson(bytes.utf8())
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                Log.w(TAG, "WS closing: code=$code reason=$reason")
                webSocket.close(1000, null)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val msg = t.message ?: response?.message ?: "Connection failed"
                Log.e(TAG, "WS failure (code=${response?.code}): $msg", t)
                DevHubClient.emitThirdEyeAsync("ERR", "L2", "P08", "E05", "S2", 0L, "Gemini 4 Live WS fail: ${msg.take(80)}")
                ThirdEyeLoopController.failLoop(0, "GEMINI 4 LIVE WS ERROR", msg)
                stopInternal("VOICE ERROR", msg.take(80), "red")
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                Log.w(TAG, "WS closed: code=$code reason=$reason")
                if (running.get()) {
                    val sub = reason.ifBlank { "Closed ($code)" }
                    stopInternal("VOICE STOPPED", sub.take(80), "amber")
                }
            }
        })
    }

    fun stop() {
        if (!running.get()) return
        stopInternal("MIC OFF", "Gemini 4 Live disconnected", "cyan")
    }

    private fun stopInternal(title: String, sub: String, tone: String) {
        val wasRunning = running.getAndSet(false)
        setupDone.set(false)
        playingNow.set(false)
        lastAudioRxMs.set(0L)
        lastPlayWriteDoneMs.set(0L)
        playQueue.clear()
        GeminiBrainInspector.onMicState(false)

        try { ws?.close(1000, "user_stop") } catch (_: Throwable) {}
        ws = null

        try { aec?.release() } catch (_: Throwable) {}
        aec = null
        try { ns?.release() } catch (_: Throwable) {}
        ns = null

        try { recorder?.stop() } catch (_: Throwable) {}
        try { recorder?.release() } catch (_: Throwable) {}
        recorder = null
        recordThread?.interrupt()
        if (wasRunning) {
            runCatching { com.q.app.fastvoice.FastVoiceService.resumeFromLiveSession() }
        }
        recordThread = null

        visionThread?.interrupt()
        visionThread = null

        playThread?.interrupt()
        playThread = null

        synchronized(playerLock) {
            try { player?.pause() } catch (_: Throwable) {}
            try { player?.flush() } catch (_: Throwable) {}
            try { player?.stop() } catch (_: Throwable) {}
            try { player?.release() } catch (_: Throwable) {}
            player = null
        }

        if (wasRunning) {
            postUi {
                onStateChanged(false)
                onStatus(title, sub, tone)
            }
        }
    }

    private fun isHeadsetConnected(): Boolean {
        val am = context?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
        val outputs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        return outputs.any { d ->
            when (d.type) {
                AudioDeviceInfo.TYPE_WIRED_HEADSET,
                AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                AudioDeviceInfo.TYPE_USB_HEADSET,
                AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
                AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> true
                else -> Build.VERSION.SDK_INT >= 31 && d.type == AudioDeviceInfo.TYPE_BLE_HEADSET
            }
        }
    }

    private fun isEchoGateActive(): Boolean {
        if (isHeadsetConnected()) return false
        if (playingNow.get() || playQueue.isNotEmpty()) return true
        val now = SystemClock.elapsedRealtime()
        val rx = lastAudioRxMs.get()
        if (rx > 0L && (now - rx) < 450L) return true
        val done = lastPlayWriteDoneMs.get()
        if (done > 0L && (now - done) < ECHO_TAIL_MS) return true
        return false
    }

    private fun sendSetup(webSocket: WebSocket) {
        if (context != null) HotCacheStore.syncTodayFromRender(context)
        val hotCache = HotCacheStore.buildContextSnapshot(context)
        val a11ySnap = runCatching { HawkeyeDomCache.getHotDomFast(maxAgeMs = 3000L, maxElements = 80) }.getOrNull()
        if (a11ySnap != null) GeminiBrainInspector.onA11yCaptured(a11ySnap)
        val webDom = runCatching { onCaptureWebDom() }.getOrElse { "" }
        if (webDom.isNotBlank()) GeminiBrainInspector.onWebDomCaptured(webDom)

        val baseRules = HardcoreRulesStore.buildFullSystemInstruction(context)
        val liveDomBlock = buildString {
            append("\n\n=== LIVE SCREEN & DOM SNAPSHOT AT CONNECT ===\n")
            if (webDom.isNotBlank()) {
                append("FFTBOT WEBVIEW DOM:\n").append(webDom.take(2800)).append("\n")
            }
            if (a11ySnap != null && a11ySnap.neuralDump.isNotBlank()) {
                append("ACCESSIBILITY DOM:\n").append(a11ySnap.neuralDump.take(1800)).append("\n")
            }
            append("You also receive live JPEG screenshots of the FFTBOT screen via video frames.\n")
            append("=== END LIVE SCREEN SNAPSHOT ===")
        }

        val payloadProtocolBlock = """

            === INTERACTIVE PAYLOAD BOX PROTOCOL (HIGHEST PRIORITY) ===
            1. NEVER execute or send a code patch in one shot when Chandan first describes a change.
            2. Whenever Chandan asks for a UI/code change, refinement, or improvement, consult briefly in Hindi AND call set_prompt(prompt, exact_values) to write or update the exact self-contained English coding prompt inside his visible Payload text box.
            3. You can call set_prompt() as many times as Chandan wants to tweak, expand, or correct the prompt — every call visibly updates the text box on screen without firing.
            4. Call click_payload() ONLY when Chandan explicitly commands you to fire/send it (e.g. "click payload", "payload dabao", "bhej do", "send it", "go", "execute").
            5. Include EVERY literal hex color, pixel size, target element, and constraint in set_prompt() because the coding AI pane cannot hear our voice chat.
            === END PAYLOAD BOX PROTOCOL ===
        """.trimIndent()
        val sysPrompt = baseRules + liveDomBlock + "\n\n" + payloadProtocolBlock
        GeminiBrainInspector.onSessionSetup(MODEL, sysPrompt, hotCache)

        val getLiveTradesDecl = JSONObject()
            .put("name", "get_live_trades")
            .put("description", "Fetch real-time FFTBOT Render /trade 1:1 screen telemetry (balance, UTC-day PnL, Account Max Drawdown, max green/red streaks, win rate, wins/losses, sessions, open trades, worst pair net PnL, and full pair breakdown). MUST be called for ANY question about PnL, drawdown, streaks, sessions, win rate, or pairs.")
            .put("parameters", JSONObject().put("type", "OBJECT").put("properties", JSONObject()))

        val inspectDomDecl = JSONObject()
            .put("name", "inspect_screen_dom")
            .put("description", "Capture fresh FFTBOT WebView HTML/CSS/Canvas styles (exact colors, visible text, buttons, chart elements) AND Android Accessibility DOM #nodes, plus push a fresh screenshot frame.")
            .put("parameters", JSONObject().put("type", "OBJECT").put("properties", JSONObject()))

        val setPromptDecl = JSONObject()
            .put("name", "set_prompt")
            .put("description", "Write or update the self-contained English coding prompt inside Chandan's visible Payload text box WITHOUT sending it. Call this whenever Chandan describes a change or revises the prompt. Never auto-fire; wait for Chandan to say click payload.")
            .put("parameters", JSONObject()
                .put("type", "OBJECT")
                .put("properties", JSONObject()
                    .put("prompt", JSONObject()
                        .put("type", "STRING")
                        .put("description", "Complete, revised English coding prompt for the active repo preserving every exact target and literal value.")
                    )
                    .put("exact_values", JSONObject()
                        .put("type", "STRING")
                        .put("description", "Optional comma-separated literal values (hex colors, sizes, labels, thresholds).")
                    )
                )
                .put("required", JSONArray().put("prompt"))
            )

        val clickPayloadDecl = JSONObject()
            .put("name", "click_payload")
            .put("description", "Click the PAYLOAD button to execute the exact prompt currently inside Chandan's Payload text box. Call ONLY when Chandan explicitly says to click payload, send, go, or execute.")
            .put("parameters", JSONObject().put("type", "OBJECT").put("properties", JSONObject()))

        val patchRepoDecl = JSONObject()
            .put("name", "patch_fftbot_repo")
            .put("description", "Alias for set_prompt: stages the coding prompt into Chandan's visible Payload text box WITHOUT firing. Only click_payload executes it.")
            .put("parameters", JSONObject()
                .put("type", "OBJECT")
                .put("properties", JSONObject()
                    .put("instruction", JSONObject()
                        .put("type", "STRING")
                        .put("description", "Self-contained English coding instruction preserving exact target and values.")
                    )
                    .put("exact_values", JSONObject()
                        .put("type", "STRING")
                        .put("description", "Comma-separated literal values required by the edit.")
                    )
                )
                .put("required", JSONArray().put("instruction"))
            )
        val inspectClaudeDecl = JSONObject()
            .put("name", "inspect_claude_pane")
            .put("description", "Inspect the hidden background AI pane (Gemini, Claude, ChatGPT, DeepSeek, etc.) without leaving FFTBOT: returns active provider, URL, login state, streaming progress, busy state, and latest reply preview.")
            .put("parameters", JSONObject().put("type", "OBJECT").put("properties", JSONObject()))

        val switchPaneDecl = JSONObject()
            .put("name", "switch_pane")
            .put("description", "Switch the visible screen between 'fftbot' (trading bot, default) and 'ai' (or 'claude') to visually inspect the background AI pane via live screenshots if a patch stalls or needs login, then switch back to 'fftbot'.")
            .put("parameters", JSONObject()
                .put("type", "OBJECT")
                .put("properties", JSONObject()
                    .put("pane", JSONObject()
                        .put("type", "STRING")
                        .put("description", "Either 'fftbot' or 'ai'.")
                    )
                )
                .put("required", JSONArray().put("pane"))
            )

        val cancelPatchDecl = JSONObject()
            .put("name", "cancel_patch")
            .put("description", "Stop a stalled or running Claude patch loop and immediately unlock the busy lock so a new patch can start.")
            .put("parameters", JSONObject().put("type", "OBJECT").put("properties", JSONObject()))

        val readCodeDecl = JSONObject()
            .put("name", "read_repo_code")
            .put("description", "Read live code lines directly from the 0ms RAM mirror of 888znq/FFTBOT by keyword or file:start-end spec.")
            .put("parameters", JSONObject()
                .put("type", "OBJECT")
                .put("properties", JSONObject()
                    .put("query", JSONObject()
                        .put("type", "STRING")
                        .put("description", "Keyword (e.g., 'tick chart background') or file spec (e.g., 'public/index.html:1-120').")
                    )
                )
                .put("required", JSONArray().put("query"))
            )

        val askProDecl = JSONObject()
            .put("name", "ask_gemini_pro")
            .put("description", "Run deeper quantitative analysis on live FFTBOT trade performance, win rate patterns, or risk settings using Gemini 4 Hydrogen.")
            .put("parameters", JSONObject()
                .put("type", "OBJECT")
                .put("properties", JSONObject()
                    .put("question", JSONObject()
                        .put("type", "STRING")
                        .put("description", "Analytical question to answer using live FFTBOT telemetry.")
                    )
                )
                .put("required", JSONArray().put("question"))
            )

        val getHotCacheDecl = JSONObject()
            .put("name", "get_hot_cache")
            .put("description", "Fetch FFTBOT Hot Cache: today's trades, historical performance, or latest patch loop status/errors.")
            .put("parameters", JSONObject()
                .put("type", "OBJECT")
                .put("properties", JSONObject()
                    .put("scope", JSONObject()
                        .put("type", "STRING")
                        .put("description", "One of: today, history, patch_loop, all")
                    )
                )
                .put("required", JSONArray().put("scope"))
            )

        val reloadBotDecl = JSONObject()
            .put("name", "reload_bot")
            .put("description", "Hard-reload the full-screen FFTBOT web view.")
            .put("parameters", JSONObject().put("type", "OBJECT").put("properties", JSONObject()))

        val addHardcoreRuleDecl = JSONObject()
            .put("name", "add_hardcore_rule")
            .put("description", "Add a new permanent FFTBOT hardcore rule immediately and stage the repo patch.")
            .put("parameters", JSONObject()
                .put("type", "OBJECT")
                .put("properties", JSONObject()
                    .put("title", JSONObject().put("type", "STRING").put("description", "Short uppercase title."))
                    .put("rule_text", JSONObject().put("type", "STRING").put("description", "Exact permanent rule instruction."))
                )
                .put("required", JSONArray().put("rule_text"))
            )

        val setup = JSONObject()
            .put("model", MODEL)
            .put("generationConfig", JSONObject()
                .put("responseModalities", JSONArray().put("AUDIO"))
                .put("speechConfig", JSONObject()
                    .put("voiceConfig", JSONObject()
                        .put("prebuiltVoiceConfig", JSONObject().put("voiceName", "Aoede"))
                    )
                )
            )
            .put("inputAudioTranscription", JSONObject())
            .put("outputAudioTranscription", JSONObject())
            .put("systemInstruction", JSONObject()
                .put("parts", JSONArray().put(JSONObject().put("text", sysPrompt)))
            )
            .put("tools", JSONArray()
                .put(JSONObject().put("functionDeclarations", JSONArray()
                    .put(getLiveTradesDecl)
                    .put(inspectDomDecl)
                    .put(setPromptDecl)
                    .put(clickPayloadDecl)
                    .put(patchRepoDecl)
                    .put(readCodeDecl)
                    .put(askProDecl)
                    .put(getHotCacheDecl)
                    .put(reloadBotDecl)
                    .put(addHardcoreRuleDecl)
                    .put(inspectClaudeDecl)
                    .put(switchPaneDecl)
                    .put(cancelPatchDecl)
                ))
            )

        val payload = JSONObject().put("setup", setup).toString()
        Log.d(TAG, "Sent v5.0 full-vision setup (${payload.length} chars)")
        webSocket.send(payload)
    }

    private fun pushOneVisionFrame() {
        if (!running.get() || !setupDone.get()) return
        val captured = runCatching { onCaptureScreenJpeg() }.getOrNull() ?: return
        val (b64, res) = captured
        if (b64.isBlank()) return
        val msg = JSONObject().put(
            "realtimeInput",
            JSONObject().put(
                "video",
                JSONObject()
                    .put("mimeType", "image/jpeg")
                    .put("data", b64)
            )
        )
        runCatching { ws?.send(msg.toString()) }
        val approxKb = ((b64.length * 3) / 4 / 1024).coerceAtLeast(1)
        GeminiBrainInspector.onVisionFrameSent(approxKb, res)
    }

    private fun startVisionLoop() {
        visionThread = Thread {
            while (running.get() && setupDone.get()) {
                pushOneVisionFrame()
                try {
                    Thread.sleep(VISION_INTERVAL_MS)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }.apply {
            name = "GeminiLiveVision"
            isDaemon = true
            start()
        }
    }

    private fun handleServerJson(raw: String) {
        if (!running.get()) return
        val json = try { JSONObject(raw) } catch (_: Throwable) { return }

        if (json.has("setupComplete")) {
            Log.d(TAG, "setupComplete received - Gemini 4 Live + Vision armed")
            if (setupDone.compareAndSet(false, true)) {
                startAudioPipeline()
                startVisionLoop()
                GeminiBrainInspector.recordEvent("READY", "Audio + Vision + DOM tools armed")
                DevHubClient.emitThirdEyeAsync("OK", "L2", "P08", "E05", "S2", 0L, "Gemini 4 Live ON (audio+vision+DOM)")
                ThirdEyeLoopController.completeLoop("GEMINI 4 LIVE ARMED")
                postUi { onStatus("GEMINI 4 LIVE", "Voice + Screen Vision + DOM active", "green") }
            }
            return
        }

        val toolCall = json.optJSONObject("toolCall")
        if (toolCall != null) {
            val calls = toolCall.optJSONArray("functionCalls")
            if (calls != null && calls.length() > 0) {
                Thread {
                    val responses = JSONArray()
                    for (i in 0 until calls.length()) {
                        val c = calls.optJSONObject(i) ?: continue
                        val id = c.optString("id")
                        val name = c.optString("name")
                        val args = c.optJSONObject("args") ?: JSONObject()
                        Log.d(TAG, "Tool call: $name($args)")
                        GeminiBrainInspector.recordEvent("TOOL_CALL", "$name($args)")

                        when (name) {
                            "get_live_trades" -> {
                                ThirdEyeLoopController.startLoop("VOICE: LIVE TRADES", 0)
                                ThirdEyeLoopController.enterStage(1, "Fetching Render /trade")
                                postUi { onStatus("LIVE /trade", "Syncing 1:1 screen truth...", "cyan") }
                                val tLive = System.currentTimeMillis()
                                val respObj = JSONObject()
                                var tradeErr: String? = null
                                val liveText = runCatching {
                                    val txt = DevHubClient.formatRenderTradeSummary(DevHubClient.fetchRenderTrade())
                                    if (context != null) HotCacheStore.saveTodayRaw(context, txt)
                                    txt
                                }.getOrElse {
                                    tradeErr = it.message ?: "Render /trade failed"
                                    "Render /trade error: $tradeErr"
                                }
                                val screenText = runCatching {
                                    val rawDom = onCaptureWebDom()
                                    if (rawDom.isNotBlank()) JSONObject(rawDom).optString("visibleText", "").take(900) else ""
                                }.getOrDefault("")
                                GeminiBrainInspector.onHotCacheUpdated(HotCacheStore.buildContextSnapshot(context))
                                respObj.put("authoritative_source", "LIVE_RENDER_TRADE_1_TO_1_SCREEN_TRUTH")
                                respObj.put("live_render_trade", liveText)
                                if (screenText.isNotBlank()) respObj.put("visible_on_screen_now", screenText)
                                respObj.put("instruction", "Report ONLY these exact live numbers. When asked for Max Drawdown / aaj ka max drawdown, ALWAYS report the exact 'Account Max Drawdown (FFTBOT Screen 1:1)' dollar figure (and session if helpful) — NEVER substitute 'Worst Pair Net PnL' or any single pair loss. Clearly distinguish Today UTC Total PnL vs Current Session PnL vs Open Trade unrealized PnL.")
                                val dtLive = (System.currentTimeMillis() - tLive).coerceAtLeast(1L)
                                if (tradeErr != null) {
                                    ThirdEyeLoopController.failLoop(1, "RENDER /trade ERROR", tradeErr!!)
                                } else {
                                    DevHubClient.emitThirdEyeAsync("OK", "L3", "P14", "E05", "S2", dtLive, "Voice 1:1 live /trade synced (${dtLive}ms)")
                                    ThirdEyeLoopController.completeLoop("1:1 LIVE /trade (${dtLive}ms)")
                                }
                                responses.put(JSONObject().put("id", id).put("name", name).put("response", respObj))
                            }
                            "inspect_screen_dom" -> {
                                ThirdEyeLoopController.startLoop("VOICE: DOM + VISION", 0)
                                ThirdEyeLoopController.enterStage(1, "Capturing Web+A11Y DOM")
                                postUi { onStatus("DOM + VISION", "Inspecting live FFTBOT screen...", "cyan") }
                                pushOneVisionFrame()
                                val webDom = runCatching { onCaptureWebDom() }.getOrElse { "WebDOM error: ${it.message}" }
                                if (webDom.isNotBlank()) GeminiBrainInspector.onWebDomCaptured(webDom)
                                val a11ySnap = runCatching { HawkeyeDomCache.scrapeFullDom(maxElements = 100, buildDump = true) }.getOrNull()
                                if (a11ySnap != null) GeminiBrainInspector.onA11yCaptured(a11ySnap)
                                DevHubClient.emitThirdEyeAsync("OK", "L1", "P04", "E05", "S1", 0L, "Voice DOM+Vision (a11y=${a11ySnap?.elements?.size ?: 0}, vis=${GeminiBrainInspector.visionFramesSent}f)")
                                ThirdEyeLoopController.completeLoop("DOM + VISION SYNCED")
                                val respObj = JSONObject()
                                    .put("webview_dom", webDom.take(4500))
                                    .put("accessibility_dom", (a11ySnap?.neuralDump ?: "ACCESSIBILITY_NOT_CONNECTED").take(2500))
                                    .put("vision_frames_sent", GeminiBrainInspector.visionFramesSent)
                                responses.put(JSONObject().put("id", id).put("name", name).put("response", respObj))
                            }
                            "set_prompt", "patch_fftbot_repo" -> {
                                val baseInstr = args.optString("prompt", "").ifBlank {
                                    args.optString("instruction", "")
                                }.trim()
                                val exactVals = args.optString("exact_values", "").trim()
                                val draft = if (exactVals.isNotEmpty() && !baseInstr.contains(exactVals, ignoreCase = true)) {
                                    "$baseInstr (EXACT VALUES: $exactVals)"
                                } else {
                                    baseInstr
                                }
                                if (draft.isEmpty()) {
                                    responses.put(JSONObject()
                                        .put("id", id).put("name", name)
                                        .put("response", JSONObject().put("status", "error").put("reason", "Empty prompt"))
                                    )
                                } else {
                                    val targetRepo = PatchOrchestrator.getActiveRepo()
                                    postUi {
                                        onSetPayloadPrompt(draft)
                                        onStatus("DRAFT IN PAYLOAD BOX", draft.take(56), "cyan")
                                    }
                                    responses.put(JSONObject()
                                        .put("id", id).put("name", name)
                                        .put("response", JSONObject()
                                            .put("status", "drafted_in_payload_box")
                                            .put("repo", targetRepo)
                                            .put("prompt", draft)
                                            .put("instruction_to_voice", "Tell Chandan briefly in Hindi that the prompt is updated in the Payload box and ask if he wants to tweak it or click payload. Do NOT claim it has been sent.")
                                        )
                                    )
                                }
                            }
                            "click_payload" -> {
                                val (draft, aiName) = run {
                                    if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
                                        runCatching { onGetPayloadPrompt().trim() }.getOrDefault("") to
                                            runCatching { PatchOrchestrator.activeAiLabel() }.getOrDefault("AI")
                                    } else {
                                        var d = ""
                                        var a = "AI"
                                        val latch = java.util.concurrent.CountDownLatch(1)
                                        postUi {
                                            d = runCatching { onGetPayloadPrompt().trim() }.getOrDefault("")
                                            a = runCatching { PatchOrchestrator.activeAiLabel() }.getOrDefault("AI")
                                            latch.countDown()
                                        }
                                        runCatching { latch.await(500L, java.util.concurrent.TimeUnit.MILLISECONDS) }
                                        d to a
                                    }
                                }
                                val targetRepo = PatchOrchestrator.getActiveRepo()
                                when {
                                    PatchOrchestrator.isBusy() -> {
                                        responses.put(JSONObject()
                                            .put("id", id).put("name", name)
                                            .put("response", JSONObject()
                                                .put("status", "already_running")
                                                .put("note", "Patch loop is already running. Call cancel_patch if stuck.")
                                            )
                                        )
                                    }
                                    draft.isEmpty() -> {
                                        responses.put(JSONObject()
                                            .put("id", id).put("name", name)
                                            .put("response", JSONObject()
                                                .put("status", "empty_payload_box")
                                                .put("instruction_to_voice", "Tell Chandan in Hindi that the Payload box is empty so nothing was sent.")
                                            )
                                        )
                                    }
                                    else -> {
                                        DevHubClient.emitThirdEyeAsync("OK", "L4", "P16", "E05", "S1", 0L, "Voice -> Click Payload: ${draft.take(80)}")
                                        postUi { onClickPayload() }
                                        responses.put(JSONObject()
                                            .put("id", id).put("name", name)
                                            .put("response", JSONObject()
                                                .put("status", "payload_fired")
                                                .put("repo", targetRepo)
                                                .put("model", if (PatchOrchestrator.isUsingClaudePane()) aiName else GeminiApiClient.MODEL_PRO)
                                                .put("prompt", draft)
                                                .put("instruction_to_voice", "Tell Chandan in 3-5 Hindi words that you clicked Payload and sent it to $aiName. Do NOT say it is done until [STAGE: PATCH_VERIFIED_LIVE] arrives.")
                                            )
                                        )
                                    }
                                }
                            }                            "read_repo_code" -> {
                                val q = args.optString("query", "").trim()
                                val targetRepo = PatchOrchestrator.getActiveRepo()
                                val snippet = runCatching {
                                    if (q.matches(Regex("""^[^:\s]+:\d+-\d+$"""))) {
                                        LocalRepoCache.localSliceSpecs(targetRepo, listOf(q))
                                    } else {
                                        LocalRepoCache.localAutoSlice(targetRepo, q)
                                    }
                                }.getOrNull().orEmpty()
                                responses.put(JSONObject()
                                    .put("id", id).put("name", name)
                                    .put("response", JSONObject()
                                        .put("query", q)
                                        .put("code_slice", snippet.ifBlank { "No RAM match found for '$q'" }.take(5000))
                                    )
                                )
                            }
                            "ask_gemini_pro" -> {
                                val question = args.optString("question", "").trim()
                                ThirdEyeLoopController.startLoop("PRO: ${question.take(28)}", 0)
                                ThirdEyeLoopController.enterStage(2, "gemini-4-hydrogen analysis")
                                postUi { onStatus("GEMINI 4 ANALYSIS", question.take(48), "cyan") }
                                val answer = runCatching {
                                    val live = DevHubClient.formatRenderTradeSummary(DevHubClient.fetchRenderTrade())
                                    val res = GeminiApiClient.generateChat(
                                        primaryModel = GeminiApiClient.MODEL_PRO,
                                        fallbackModel = GeminiApiClient.MODEL_FALLBACK,
                                        systemInstruction = "You are a concise quantitative analyst for 888znq/FFTBOT. Use ONLY the live telemetry provided. Answer in 3-5 tight spoken-friendly sentences.",
                                        turns = listOf(GeminiApiClient.Turn("user", "$live\n\nQUESTION:\n$question")),
                                        temperature = 0.2
                                    )
                                    DevHubClient.emitThirdEyeAsync("OK", "L3", "P14", "E05", "S2", res.latencyMs, "Voice Pro analysis (${res.modelUsed}, ${res.latencyMs}ms)")
                                    ThirdEyeLoopController.completeLoop("G4 PRO (${res.latencyMs}ms)")
                                    JSONObject().put("model", res.modelUsed).put("latency_ms", res.latencyMs).put("analysis", res.text)
                                }.getOrElse {
                                    val msg = it.message ?: "Analysis failed"
                                    ThirdEyeLoopController.failLoop(2, "GEMINI 4 PRO ERROR", msg)
                                    JSONObject().put("error", msg)
                                }
                                responses.put(JSONObject().put("id", id).put("name", name).put("response", answer))
                            }
                            "get_hot_cache" -> {
                                val scope = args.optString("scope", "today")
                                val data = HotCacheStore.queryScope(context, scope)
                                GeminiBrainInspector.onHotCacheUpdated(HotCacheStore.buildContextSnapshot(context))
                                postUi { onStatus("FFTBOT HOT CACHE", "Synced $scope snapshot", "cyan") }
                                responses.put(JSONObject().put("id", id).put("name", name).put("response", data))
                            }
                            "reload_bot" -> {
                                val targetRepo = PatchOrchestrator.getActiveRepo()
                                postUi {
                                    onStatus("RELOADING $targetRepo", "Refreshing live view...", "cyan")
                                    onReloadBot()
                                }
                                responses.put(JSONObject().put("id", id).put("name", name).put("response", JSONObject().put("status", "reloaded")))
                            }
                            "add_hardcore_rule" -> {
                                val title = args.optString("title", "CUSTOM HARDCORE RULE")
                                val ruleTxt = args.optString("rule_text", "")
                                val res = HardcoreRulesStore.addPendingRule(context, title, ruleTxt)
                                val rNum = res.optInt("rule_number", 0)
                                postUi { onStatus("HARDCORE RULE #$rNum", "Active now - staged for repo patch", "green") }
                                responses.put(JSONObject().put("id", id).put("name", name).put("response", res))
                            }
                            "inspect_claude_pane" -> {
                                val rawStatus = runCatching { onInspectClaudePane() }.getOrElse { "{\"error\":\"${it.message}\"}" }
                                val parsed = runCatching { JSONObject(rawStatus) }.getOrElse { JSONObject().put("raw", rawStatus) }
                                responses.put(JSONObject().put("id", id).put("name", name).put("response", parsed))
                            }
                            "switch_pane" -> {
                                val pane = args.optString("pane", "fftbot").trim().lowercase()
                                val resTxt = runCatching { onSwitchPane(pane) }.getOrElse { "switch error: ${it.message}" }
                                try { Thread.sleep(350L) } catch (_: InterruptedException) {}
                                pushOneVisionFrame()
                                responses.put(JSONObject()
                                    .put("id", id).put("name", name)
                                    .put("response", JSONObject()
                                        .put("status", resTxt)
                                        .put("active_pane", pane)
                                        .put("vision_frame_pushed", true)
                                    )
                                )
                            }
                            "cancel_patch" -> {
                                val msg = runCatching { onCancelPatch() }.getOrElse { "cancel error: ${it.message}" }
                                postUi { onStatus("PATCH CANCELLED", "Unlocked for new request", "amber") }
                                responses.put(JSONObject()
                                    .put("id", id).put("name", name)
                                    .put("response", JSONObject().put("status", "cancelled").put("detail", msg))
                                )
                            }
                        }
                    }
                    if (responses.length() > 0 && running.get()) {
                        val reply = JSONObject().put("toolResponse", JSONObject().put("functionResponses", responses))
                        ws?.send(reply.toString())
                    }
                }.apply {
                    name = "GeminiLiveTools"
                    isDaemon = true
                    start()
                }
            }
        }

        val sc = json.optJSONObject("serverContent") ?: return
        if (sc.optBoolean("interrupted", false)) {
            flushPlayer()
            return
        }

        sc.optJSONObject("inputTranscription")?.optString("text")?.takeIf { it.isNotBlank() }?.let {
            Log.d(TAG, "User heard: $it")
            GeminiBrainInspector.recordEvent("USER", it)
        }
        sc.optJSONObject("outputTranscription")?.optString("text")?.takeIf { it.isNotBlank() }?.let {
            Log.d(TAG, "Gemini said: $it")
            GeminiBrainInspector.recordEvent("GEMINI", it)
        }

        val turn = sc.optJSONObject("modelTurn") ?: return
        val parts = turn.optJSONArray("parts") ?: return
        for (i in 0 until parts.length()) {
            val p = parts.optJSONObject(i) ?: continue
            val inline = p.optJSONObject("inlineData") ?: continue
            val mime = inline.optString("mimeType", "")
            val b64 = inline.optString("data", "")
            if (mime.startsWith("audio/pcm") && b64.isNotEmpty()) {
                val pcm = Base64.decode(b64, Base64.DEFAULT)
                enqueuePcm(pcm)
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun startAudioPipeline() {
        initPlayer()
        startPlayThread()

        val minBuf = AudioRecord.getMinBufferSize(
            IN_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(CHUNK_BYTES * 2)

        val rec = AudioRecord(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            IN_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            minBuf * 2
        )

        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release()
            ThirdEyeLoopController.failLoop(0, "MIC INIT ERROR", "AudioRecord failed to initialize.")
            stopInternal("MIC ERROR", "AudioRecord failed to initialize", "red")
            return
        }

        if (AcousticEchoCanceler.isAvailable()) {
            aec = runCatching { AcousticEchoCanceler.create(rec.audioSessionId)?.apply { enabled = true } }.getOrNull()
        }
        if (NoiseSuppressor.isAvailable()) {
            ns = runCatching { NoiseSuppressor.create(rec.audioSessionId)?.apply { enabled = true } }.getOrNull()
        }

        recorder = rec
        rec.startRecording()

        recordThread = Thread {
            val chunk = ByteArray(CHUNK_BYTES)
            var frames = 0
            while (running.get() && setupDone.get()) {
                val n = try { rec.read(chunk, 0, chunk.size) } catch (_: Throwable) { -1 }
                if (n > 0) {
                    frames++
                    val gated = isEchoGateActive()
                    if (!gated && (frames == 1 || frames % 25 == 0)) {
                        var sumSq = 0.0
                        var idx = 0
                        while (idx + 1 < n) {
                            val s = ((chunk[idx + 1].toInt() shl 8) or (chunk[idx].toInt() and 0xFF)).toShort().toDouble()
                            sumSq += s * s
                            idx += 2
                        }
                        val rms = sqrt(sumSq / (n / 2).coerceAtLeast(1)).toInt()
                        Log.d(TAG, "Mic frame #$frames (rms=$rms)")
                    }

                    val b64 = if (gated) {
                        if (n == CHUNK_BYTES) silentB64 else Base64.encodeToString(ByteArray(n), Base64.NO_WRAP)
                    } else {
                        Base64.encodeToString(chunk, 0, n, Base64.NO_WRAP)
                    }

                    val msg = JSONObject().put(
                        "realtimeInput",
                        JSONObject().put(
                            "audio",
                            JSONObject()
                                .put("mimeType", "audio/pcm;rate=$IN_RATE")
                                .put("data", b64)
                        )
                    )
                    ws?.send(msg.toString())
                } else if (n < 0) {
                    break
                }
            }
        }.apply {
            name = "GeminiLiveMic"
            isDaemon = true
            start()
        }
    }

    private fun initPlayer() {
        synchronized(playerLock) {
            if (player != null) return
            val minBuf = AudioTrack.getMinBufferSize(
                OUT_RATE,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(9600)

            player = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(OUT_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(minBuf * 3)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
                .apply {
                    setVolume(AudioTrack.getMaxVolume())
                    play()
                }
        }
    }

    private fun startPlayThread() {
        playThread = Thread {
            while (running.get()) {
                val pcm = try {
                    playQueue.poll(150, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    break
                } ?: continue

                val trk = synchronized(playerLock) { player } ?: continue
                playingNow.set(true)
                try {
                    trk.write(pcm, 0, pcm.size)
                } catch (_: Throwable) {
                } finally {
                    lastPlayWriteDoneMs.set(SystemClock.elapsedRealtime())
                    if (playQueue.isEmpty()) playingNow.set(false)
                }
            }
            playingNow.set(false)
        }.apply {
            name = "GeminiLivePlay"
            isDaemon = true
            start()
        }
    }

    private fun enqueuePcm(pcm: ByteArray) {
        lastAudioRxMs.set(SystemClock.elapsedRealtime())
        playQueue.offer(pcm)
    }

    private fun flushPlayer() {
        playQueue.clear()
        playingNow.set(false)
        lastAudioRxMs.set(0L)
        lastPlayWriteDoneMs.set(0L)
        synchronized(playerLock) {
            val trk = player ?: return
            try {
                trk.pause()
                trk.flush()
                trk.play()
            } catch (_: Throwable) {}
        }
    }

    private fun postUi(block: () -> Unit) {
        mainHandler.post(block)
    }
}
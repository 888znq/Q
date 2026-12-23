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
    private val getCurrentPrompt: () -> String,
    private val onSetPrompt: (String) -> Unit,
    private val onClickPayload: () -> Unit,
    private val onStatus: (title: String, sub: String, tone: String) -> Unit,
    private val onStateChanged: (active: Boolean) -> Unit,
    private val context: Context? = null
) {
    companion object {
        private const val TAG = "GeminiLive"
        private const val MODEL = Gemini4LiveConfig.DEFAULT_MODEL_RESOURCE
        private const val IN_RATE = 16000
        private const val OUT_RATE = 24000
        private const val CHUNK_BYTES = 3200
        private const val ECHO_TAIL_MS = 650L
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
    private var player: AudioTrack? = null
    private val playerLock = Any()

    fun isActive(): Boolean = running.get()

    fun start() {
        if (!running.compareAndSet(false, true)) return
        setupDone.set(false)
        playingNow.set(false)
        lastAudioRxMs.set(0L)
        lastPlayWriteDoneMs.set(0L)
        playQueue.clear()

        postUi {
            onStateChanged(true)
            onStatus("FFTBOT G4 LIVE", "Loading 12 Hardcore Rules + Hot Cache...", "purple")
        }

        val req = Request.Builder().url(WS_BASE + Uri.encode(apiKey.trim())).build()
        ws = client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                Log.d(TAG, "WS open (HTTP ${response.code}), sending FFTBOT Hardcore Rules")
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
        stopInternal("WRITE MODE", "FFTBOT Gemini Live mic off", "cyan")
    }

    private fun stopInternal(title: String, sub: String, tone: String) {
        val wasRunning = running.getAndSet(false)
        setupDone.set(false)
        playingNow.set(false)
        lastAudioRxMs.set(0L)
        lastPlayWriteDoneMs.set(0L)
        playQueue.clear()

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
        recordThread = null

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
        val sysPrompt = HardcoreRulesStore.buildFullSystemInstruction(context)

        val setPromptDecl = JSONObject()
            .put("name", "set_prompt")
            .put("description", "Write or update the clean English prompt inside the bottom bar prompt input box.")
            .put("parameters", JSONObject()
                .put("type", "OBJECT")
                .put("properties", JSONObject()
                    .put("text", JSONObject()
                        .put("type", "STRING")
                        .put("description", "The clean, concise English prompt to put into the bottom input box (empty string to clear).")
                    )
                )
                .put("required", JSONArray().put("text"))
            )

        val getPromptDecl = JSONObject()
            .put("name", "get_current_prompt")
            .put("description", "Read the current text inside the bottom bar prompt box before doing delta edits.")
            .put("parameters", JSONObject()
                .put("type", "OBJECT")
                .put("properties", JSONObject())
            )

        val clickPayloadDecl = JSONObject()
            .put("name", "click_payload")
            .put("description", "Click the bottom bar Payload triangle button ONLY when Chandan explicitly says to click payload, fire, or send.")
            .put("parameters", JSONObject()
                .put("type", "OBJECT")
                .put("properties", JSONObject())
            )

        val getHotCacheDecl = JSONObject()
            .put("name", "get_hot_cache")
            .put("description", "Fetch FFTBOT Hot Cache: today's live trades since 00:00 IST, older history, or latest patching loop errors.")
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

        val addHardcoreRuleDecl = JSONObject()
            .put("name", "add_hardcore_rule")
            .put("description", "Add a new permanent FFTBOT hardcore rule immediately and stage the exact repo patch for 888znq/Q.")
            .put("parameters", JSONObject()
                .put("type", "OBJECT")
                .put("properties", JSONObject()
                    .put("title", JSONObject()
                        .put("type", "STRING")
                        .put("description", "Short uppercase title for the rule.")
                    )
                    .put("rule_text", JSONObject()
                        .put("type", "STRING")
                        .put("description", "Exact permanent rule instruction to enforce in all future sessions.")
                    )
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
                    .put(setPromptDecl)
                    .put(getPromptDecl)
                    .put(clickPayloadDecl)
                    .put(getHotCacheDecl)
                    .put(addHardcoreRuleDecl)
                ))
            )

        val payload = JSONObject().put("setup", setup).toString()
        Log.d(TAG, "Sent setup with 12 FFTBOT Hardcore Rules + Hot Cache (${payload.length} chars)")
        webSocket.send(payload)
    }

    private fun handleServerJson(raw: String) {
        if (!running.get()) return
        val json = try { JSONObject(raw) } catch (_: Throwable) { return }

        if (json.has("setupComplete")) {
            Log.d(TAG, "setupComplete received - FFTBOT Hardcore Rules armed")
            if (setupDone.compareAndSet(false, true)) {
                startAudioPipeline()
                postUi { onStatus("FFTBOT LIVE", "12 Hardcore Rules (Hindi) + Hot Cache active", "green") }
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

                        when (name) {
                            "set_prompt" -> {
                                val txt = args.optString("text", "").trim()
                                postUi {
                                    onSetPrompt(txt)
                                    onStatus(
                                        if (txt.isEmpty()) "PROMPT CLEARED" else "PROMPT DRAFTED",
                                        txt.ifEmpty { "Bottom box cleared" }.take(48),
                                        "cyan"
                                    )
                                }
                                responses.put(JSONObject()
                                    .put("id", id)
                                    .put("name", name)
                                    .put("response", JSONObject().put("result", "ok").put("prompt", txt))
                                )
                            }
                            "get_current_prompt" -> {
                                val cur = getCurrentPrompt()
                                responses.put(JSONObject()
                                    .put("id", id)
                                    .put("name", name)
                                    .put("response", JSONObject().put("prompt", cur))
                                )
                            }
                            "click_payload" -> {
                                val cur = getCurrentPrompt()
                                postUi {
                                    onStatus("VOICE -> PAYLOAD", "Clicking \u25B2 Payload button...", "purple")
                                    onClickPayload()
                                }
                                responses.put(JSONObject()
                                    .put("id", id)
                                    .put("name", name)
                                    .put("response", JSONObject().put("result", "clicked").put("prompt", cur))
                                )
                            }
                            "get_hot_cache" -> {
                                val scope = args.optString("scope", "today")
                                val data = HotCacheStore.queryScope(context, scope)
                                postUi {
                                    onStatus("FFTBOT HOT CACHE", "Synced $scope snapshot", "cyan")
                                }
                                responses.put(JSONObject()
                                    .put("id", id)
                                    .put("name", name)
                                    .put("response", data)
                                )
                            }
                            "add_hardcore_rule" -> {
                                val title = args.optString("title", "CUSTOM HARDCORE RULE")
                                val ruleTxt = args.optString("rule_text", "")
                                val res = HardcoreRulesStore.addPendingRule(context, title, ruleTxt)
                                val rNum = res.optInt("rule_number", 0)
                                postUi {
                                    onStatus("HARDCORE RULE #$rNum", "Active now - staged for repo patch", "green")
                                }
                                responses.put(JSONObject()
                                    .put("id", id)
                                    .put("name", name)
                                    .put("response", res)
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
        }
        sc.optJSONObject("outputTranscription")?.optString("text")?.takeIf { it.isNotBlank() }?.let {
            Log.d(TAG, "Gemini said: $it")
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
                    if (playQueue.isEmpty()) {
                        playingNow.set(false)
                    }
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
package com.q.app.fastvoice

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Process
import android.os.SystemClock
import android.util.Log
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import java.io.File
import java.net.URL
import java.util.zip.ZipFile
import kotlin.math.sqrt

/**
 * Offline word spotter used while a song plays: only "play", "stop", "pause".
 * Uses phonetic distractor words + Vosk word confidence + multi-chunk streak
 * so song lyrics/beats do not falsely trigger pause or duck.
 */
object SongWordListener {

    private const val TAG = "FastVoice"
    private const val RATE = 16000
    private const val MODEL_DIR = "vosk-en-in"
    private const val MODEL_URL = "https://alphacephei.com/vosk/models/vosk-model-small-en-in-0.4.zip"

    // Phonetic distractors absorb similar-sounding song lyrics instead of force-fitting into stop/pause/play
    private const val GRAMMAR =
        "[\"play\",\"stop\",\"pause\"," +
        "\"top\",\"drop\",\"pop\",\"shop\",\"shot\",\"not\",\"got\",\"hot\",\"lot\",\"rock\",\"hop\"," +
        "\"spot\",\"stock\",\"step\",\"start\",\"star\",\"stuff\",\"up\",\"out\",\"what\",\"talk\",\"walk\",\"off\",\"all\"," +
        "\"stay\",\"say\",\"day\",\"way\",\"hey\",\"they\",\"may\",\"pay\",\"lay\",\"pray\",\"place\",\"please\",\"wait\",\"make\",\"take\"," +
        "\"cause\",\"was\",\"boss\",\"loss\",\"call\",\"fall\",\"for\",\"more\",\"your\",\"yeah\",\"no\",\"oh\",\"the\",\"and\",\"in\",\"on\",\"it\",\"is\",\"to\",\"you\",\"me\",\"my\"," +
        "\"[unk]\"]"

    private val WORDS = setOf("play", "stop", "pause")
    private val modelLock = Any()

    @Volatile private var gen = 0
    @Volatile private var record: AudioRecord? = null
    @Volatile private var downloading = false
    private var model: Model? = null

    /** One-time model download in the background. */
    @Synchronized
    fun prepare(ctx: Context) {
        val dir = File(ctx.filesDir, MODEL_DIR)
        if (dir.exists()) {
            if (model == null) {
                Thread({
                    runCatching {
                        synchronized(modelLock) { if (model == null) model = Model(dir.absolutePath) }
                        Log.i(TAG, "SONG-WORDS model pre-loaded in RAM")
                    }
                }, "SongModelPreload").start()
            }
            return
        }
        if (downloading) return
        downloading = true
        Thread({
            val tmp = File(ctx.filesDir, "$MODEL_DIR.tmp")
            val zipFile = File(ctx.cacheDir, "$MODEL_DIR.zip")
            runCatching {
                tmp.deleteRecursively()
                val conn = URL(MODEL_URL).openConnection().apply {
                    connectTimeout = 10_000
                    readTimeout = 30_000
                }
                conn.getInputStream().use { input -> zipFile.outputStream().use { input.copyTo(it) } }
                ZipFile(zipFile).use { zip ->
                    for (e in zip.entries()) {
                        val rel = e.name.substringAfter('/')
                        if (e.isDirectory || rel.isEmpty() || rel.contains("..")) continue
                        val out = File(tmp, rel)
                        out.parentFile?.mkdirs()
                        zip.getInputStream(e).use { input -> out.outputStream().use { input.copyTo(it) } }
                    }
                }
                check(tmp.renameTo(dir)) { "rename failed" }
                synchronized(modelLock) { if (model == null) model = Model(dir.absolutePath) }
                Log.i(TAG, "SONG-WORDS model ready & loaded in RAM")
            }.onFailure {
                Log.w(TAG, "SONG-WORDS model download failed: ${it.message}")
                tmp.deleteRecursively()
            }
            zipFile.delete()
            downloading = false
        }, "SongModelDownload").start()
    }

    /** Returns false when the model is not downloaded yet so caller can arm fallback. */
    @Synchronized
    fun start(ctx: Context, onWord: (String) -> Unit): Boolean {
        val appCtx = ctx.applicationContext
        val dir = File(appCtx.filesDir, MODEL_DIR)
        stop()
        if (!dir.exists()) {
            Log.w(TAG, "SONG-WORDS model missing -> downloading in background")
            prepare(appCtx)
            return false
        }
        val g = gen
        Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            while (g == gen) {
                var waitMs = 1000L
                if (dir.exists()) {
                    val word = runCatching { listen(dir, g) }
                        .onFailure { Log.w(TAG, "SONG-WORDS error: $it") }
                        .getOrNull()
                    if (word != null) {
                        onWord(word)
                        break
                    }
                } else {
                    prepare(appCtx)
                    waitMs = 5000L
                }
                if (g == gen) Thread.sleep(waitMs)
            }
        }, "SongWordLoop").start()
        return true
    }

    @Synchronized
    fun stop() {
        gen++
        runCatching { record?.stop() }
    }

    private fun chunkRms(buf: ShortArray, n: Int): Double {
        if (n <= 0) return 0.0
        var sum = 0.0
        for (i in 0 until n) {
            val v = buf[i].toDouble()
            sum += v * v
        }
        return sqrt(sum / n)
    }

    private fun extractWordConfidence(json: JSONObject, target: String): Double {
        val arr = json.optJSONArray("result") ?: return 0.0
        var best = 0.0
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (o.optString("word") == target) {
                val c = o.optDouble("conf", 0.0)
                if (c > best) best = c
            }
        }
        return best
    }

    @SuppressLint("MissingPermission")
    private fun listen(dir: File, g: Int): String? {
        val m = synchronized(modelLock) { model ?: Model(dir.absolutePath).also { model = it } }
        if (g != gen) return null
        var heard: String? = null
        Recognizer(m, RATE.toFloat(), GRAMMAR).use { rec ->
            runCatching { rec.setWords(true) }
            val min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val mic = AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION, RATE,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, RATE)
            )
            val aec = runCatching { AcousticEchoCanceler.create(mic.audioSessionId)?.apply { enabled = true } }.getOrNull()
            val ns = runCatching {
                if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(mic.audioSessionId)?.apply { enabled = true }
                else null
            }.getOrNull()
            record = mic
            try {
                mic.startRecording()
                val startedAtMs = SystemClock.elapsedRealtime()
                Log.i(TAG, "SONG-WORDS listening (aec=${aec != null}, ns=${ns != null}, anti-lyric=on)")
                val buf = ShortArray(RATE / 20) // 50ms chunks
                var lastText = ""
                var lastWord = ""
                var lastPartialWord = ""
                var streak = 0
                var noiseSinceMs = 0L
                var recentPeakRms = 0.0

                while (g == gen) {
                    val n = mic.read(buf, 0, buf.size)
                    if (n <= 0) {
                        Log.w(TAG, "SONG-WORDS mic read=$n")
                        break
                    }
                    val rms = chunkRms(buf, n)
                    recentPeakRms = maxOf(rms, recentPeakRms * 0.85)

                    val done = rec.acceptWaveForm(buf, n)
                    val json = JSONObject(if (done) rec.result else rec.partialResult)
                    val text = json.optString(if (done) "text" else "partial").trim()

                    val cleanTokens = text.split(' ').filter { it.isNotBlank() && it != "[unk]" }
                    // Must be a short isolated trigger ending on stop/pause/play (not buried inside lyric lines)
                    val word = if (cleanTokens.size in 1..2 && cleanTokens.last() in WORDS) {
                        cleanTokens.last()
                    } else ""

                    if (word.isNotEmpty() && text != lastText) {
                        Log.i(TAG, "SONG-WORDS cand '$word' raw='$text' done=$done streak=$streak rms=${recentPeakRms.toInt()}")
                    }
                    lastText = text

                    val now = SystemClock.elapsedRealtime()
                    val armed = (now - startedAtMs) >= 500L

                    if (!done) {
                        if (word.isNotEmpty()) {
                            streak = if (word == lastWord) streak + 1 else 1
                            lastWord = word
                            lastPartialWord = word
                        } else {
                            streak = 0
                            lastWord = ""
                        }
                        val needStreak = if (word == "play") 4 else 3 // 200ms play, 150ms stop/pause
                        if (g == gen && armed && word.isNotEmpty() && streak >= needStreak && recentPeakRms >= 140.0) {
                            Log.i(TAG, "SONG-WORDS heard '$word' (partial streak=$streak rms=${recentPeakRms.toInt()})")
                            if (word == "stop" || word == "pause") {
                                FastMusicEngine.pauseIfActive()
                            } else if (word == "play") {
                                FastMusicEngine.setDuck(true)
                            }
                            heard = word
                            break
                        }
                    } else {
                        val conf = if (word.isNotEmpty()) extractWordConfidence(json, word) else 0.0
                        val matchedPartial = word.isNotEmpty() && word == lastPartialWord
                        val minConf = when {
                            word == "play" && matchedPartial -> 0.90
                            word == "play" -> 0.96
                            matchedPartial -> 0.86
                            else -> 0.95
                        }
                        val accepted = g == gen && armed && word.isNotEmpty() &&
                            recentPeakRms >= 140.0 &&
                            conf >= minConf &&
                            (matchedPartial || cleanTokens.size == 1)

                        if (accepted) {
                            Log.i(TAG, "SONG-WORDS heard '$word' (final conf=${"%.2f".format(conf)} rms=${recentPeakRms.toInt()})")
                            if (word == "stop" || word == "pause") {
                                FastMusicEngine.pauseIfActive()
                            } else if (word == "play") {
                                FastMusicEngine.setDuck(true)
                            }
                            heard = word
                            break
                        } else if (word.isNotEmpty()) {
                            Log.i(TAG, "SONG-WORDS rejected lyric '$word' (conf=${"%.2f".format(conf)} partial=$matchedPartial rms=${recentPeakRms.toInt()})")
                        }
                        streak = 0
                        lastWord = ""
                        lastPartialWord = ""
                        noiseSinceMs = 0L
                    }

                    // Keep Vosk's beam crisp by resetting after 1.2s of continuous non-command music/lyrics
                    if (!done && word.isEmpty() && text.isNotBlank()) {
                        if (noiseSinceMs == 0L) noiseSinceMs = now
                        else if (now - noiseSinceMs >= 1200L) {
                            rec.reset()
                            lastText = ""
                            lastPartialWord = ""
                            noiseSinceMs = 0L
                        }
                    } else if (!done) {
                        noiseSinceMs = 0L
                    }
                }
            } finally {
                runCatching { mic.stop() }
                runCatching { mic.release() }
                runCatching { ns?.release() }
                runCatching { aec?.release() }
                if (record === mic) record = null
            }
        }
        return heard
    }
}
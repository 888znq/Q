package com.q.app.fastvoice

import android.content.Context
import android.media.AudioAttributes as SysAudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

/**
 * Physics-Limit Ceiling Audio-Only Daemon:
 * - Tier 0 (RAM PCM Intro + Low-Latency AudioTrack): ~10-25ms first sound on cached songs, seamless handoff to ExoPlayer at 2.0s.
 * - Tier 1 (Single-Hop JioSaavn 48kbps AAC + 50ms ExoPlayer buffer + speculative prepare()): fastest possible cold internet start.
 * - Fallback: YouTube InnerTube (ANDROID_VR itag 18 / IOS) -> Brave emergency fallback.
 */
@OptIn(UnstableApi::class)
object FastMusicEngine {

    private const val TAG = "FastMusic"
    private const val CACHE_DIR = "fomo_song_cache"
    private const val INDEX_FILE = "index.json"
    private const val MAX_CACHE_BYTES = 450L * 1024L * 1024L
    private const val INTRO_MS = 2000L
    private const val MAX_RAM_INTROS = 80
    private const val SAAVN_DES_KEY = "38346591"

    private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
    private val TITLE_CLEAN_RE = Regex("\\s*[\\(\\[\\|].*$")
    private val QUALITY_SUFFIX_RE = Regex("_(12|48|96|160|320)\\.mp4$", RegexOption.IGNORE_CASE)

    private const val UA_WEB =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"
    private const val UA_VR =
        "com.google.android.apps.youtube.vr.oculus/1.60.19 (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip"
    private const val UA_IOS =
        "com.google.ios.youtube/19.45.4 (iPhone16,2; U; CPU iOS 18_1_0 like Mac OS X;)"
    private const val UA_ANDROID =
        "com.google.android.youtube/19.29.37 (Linux; U; Android 14) gzip"

    data class CachedTrack(
        val trackId: String,
        val title: String,
        val query: String,
        val file: File,
        val aliases: List<String> = emptyList()
    )

    private data class PcmIntro(
        val sampleRate: Int,
        val channels: Int,
        val durationMs: Long,
        val pcm: ByteArray
    )

    private data class ResolvedTrack(
        val trackId: String,
        val title: String,
        val source: String,
        val url: String,
        val userAgent: String,
        val fallbacks: List<Pair<String, String>> = emptyList()
    )

    private data class SpecState(
        val normQuery: String,
        val future: Future<ResolvedTrack?>,
        val startedAtMs: Long
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private val netPool = Executors.newFixedThreadPool(2) { r ->
        Thread({
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
            r.run()
        }, "FastMusicNet").apply {
            priority = Thread.MAX_PRIORITY
            isDaemon = true
        }
    }
    private val pcmPool = Executors.newSingleThreadExecutor { r ->
        Thread({
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
            r.run()
        }, "FastMusicPcm").apply {
            priority = Thread.MAX_PRIORITY
            isDaemon = true
        }
    }
    private val cachePool = Executors.newSingleThreadExecutor { r ->
        Thread(r, "FastMusicCache").apply {
            priority = Thread.MIN_PRIORITY
            isDaemon = true
        }
    }
    private val warmPool = Executors.newFixedThreadPool(2) { r ->
        Thread(r, "FastMusicWarm").apply {
            priority = Thread.NORM_PRIORITY
            isDaemon = true
        }
    }

    @Volatile private var activeStreamUa: String = UA_WEB
    @Volatile private var lastCdnProbeUrl: String = ""
    @Volatile private var lastEdgeWarmMs: Long = 0L

    private val sharedPool = okhttp3.ConnectionPool(8, 2, TimeUnit.MINUTES)

    private val apiHttp: OkHttpClient = OkHttpClient.Builder()
        .connectionPool(sharedPool)
        .connectTimeout(1600, TimeUnit.MILLISECONDS)
        .readTimeout(3000, TimeUnit.MILLISECONDS)
        .callTimeout(4500, TimeUnit.MILLISECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private val streamHttp: OkHttpClient = apiHttp.newBuilder()
        .connectTimeout(2500, TimeUnit.MILLISECONDS)
        .readTimeout(12_000, TimeUnit.MILLISECONDS)
        .callTimeout(0, TimeUnit.MILLISECONDS)
        .eventListenerFactory {
            object : okhttp3.EventListener() {
                private var tCall = 0L
                private var tDns = 0L
                private var tConn = 0L
                private var tTls = 0L
                private var tReq = 0L
                private var dnsMs = 0L
                private var tcpMs = 0L
                private var tlsMs = 0L
                private var reused = true

                override fun callStart(call: Call) {
                    tCall = SystemClock.elapsedRealtime()
                }
                override fun dnsStart(call: Call, domainName: String) {
                    tDns = SystemClock.elapsedRealtime()
                }
                override fun dnsEnd(call: Call, domainName: String, inetAddressList: List<java.net.InetAddress>) {
                    dnsMs = SystemClock.elapsedRealtime() - tDns
                }
                override fun connectStart(call: Call, inetSocketAddress: java.net.InetSocketAddress, proxy: java.net.Proxy) {
                    reused = false
                    tConn = SystemClock.elapsedRealtime()
                }
                override fun secureConnectStart(call: Call) {
                    tTls = SystemClock.elapsedRealtime()
                    if (tConn > 0L) tcpMs = tTls - tConn
                }
                override fun secureConnectEnd(call: Call, handshake: okhttp3.Handshake?) {
                    if (tTls > 0L) tlsMs = SystemClock.elapsedRealtime() - tTls
                }
                override fun requestHeadersStart(call: Call) {
                    tReq = SystemClock.elapsedRealtime()
                }
                override fun responseHeadersEnd(call: Call, response: okhttp3.Response) {
                    val now = SystemClock.elapsedRealtime()
                    val ttfb = if (tReq > 0L) now - tReq else 0L
                    Log.i(
                        TAG,
                        "CDN-TIMING [${now - tCall}ms] reused=$reused dns=${dnsMs}ms tcp=${tcpMs}ms tls=${tlsMs}ms ttfb=${ttfb}ms host=${call.request().url.host} code=${response.code} proto=${response.protocol}"
                    )
                }
            }
        }
        .addInterceptor { chain ->
            val req = chain.request().newBuilder()
                .header("User-Agent", activeStreamUa)
                .build()
            val t0 = SystemClock.elapsedRealtime()
            val resp = chain.proceed(req)
            val ms = SystemClock.elapsedRealtime() - t0
            if (resp.code in 200..299 && req.url.host.contains("saavncdn")) {
                val u = req.url.toString()
                if (u != lastCdnProbeUrl) {
                    lastCdnProbeUrl = u
                    appCtx?.getSharedPreferences("fast_music_prefs", Context.MODE_PRIVATE)
                        ?.edit()?.putString("last_cdn_probe", u)?.apply()
                }
            }
            Log.i(TAG, "CDN-RESP [${ms}ms] host=${req.url.host} code=${resp.code} proto=${resp.protocol}")
            resp
        }
        .build()

    private val downloadHttp: OkHttpClient = apiHttp.newBuilder()
        .connectTimeout(4000, TimeUnit.MILLISECONDS)
        .readTimeout(15_000, TimeUnit.MILLISECONDS)
        .callTimeout(45_000, TimeUnit.MILLISECONDS)
        .build()

    private val exactCache = ConcurrentHashMap<String, CachedTrack>()
    private val byTrackId = ConcurrentHashMap<String, CachedTrack>()
    private val introRamCache = ConcurrentHashMap<String, PcmIntro>()
    private val resolvedMemCache = ConcurrentHashMap<String, ResolvedTrack>()
    private val cachingInFlight = ConcurrentHashMap.newKeySet<String>()
    private val warmedHosts = ConcurrentHashMap.newKeySet<String>()
    private val indexLock = Any()
    private val pcmLock = Any()
    private val playSeq = AtomicInteger(0)

    @Volatile private var appCtx: Context? = null
    @Volatile private var initialized = false
    @Volatile private var player: ExoPlayer? = null
    @Volatile private var hotTrack: AudioTrack? = null
    @Volatile private var hotTrackRate = 0
    @Volatile private var hotTrackCh = 0
    @Volatile private var playingIntro = false
    @Volatile private var halWarmedSilent = false
    @Volatile private var lastHalWarmMs = 0L
    @Volatile private var lastNativePauseMs = 0L
    private val silenceBuf = ByteArray(1764) // 10ms zero-PCM @ 44.1kHz stereo
    private val halIdleRunnable = Runnable {
        if (!isPlaying && !isLoading && !playingIntro) {
            pcmPool.execute {
                if (!isPlaying && !isLoading && !playingIntro) stopHotIntroLocked()
            }
        }
    }

    @Volatile private var specState: SpecState? = null
    @Volatile private var activeSpecCall: Call? = null
    @Volatile private var preppedQuery: String = ""
    @Volatile private var preppedTrack: ResolvedTrack? = null
    @Volatile private var preppedSeq: Int = -1
    @Volatile private var activeFallbacks: List<Pair<String, String>> = emptyList()
    @Volatile private var activeQuery: String = ""
    @Volatile private var activeTrack: ResolvedTrack? = null
    @Volatile private var playStartNs: Long = 0L

    @Volatile var isPlaying: Boolean = false
        private set
    @Volatile var isLoading: Boolean = false
        private set
    @Volatile var currentTitle: String = ""
        private set
    @Volatile var onPlaybackEnded: (() -> Unit)? = null
    @Volatile var onFirstAudioFrame: (() -> Unit)? = null
    @Volatile var onTrackState: ((String) -> Unit)? = null

    private val abandonSpecRunnable = Runnable {
        if (!isPlaying && preppedQuery.isNotEmpty()) {
            preppedQuery = ""
            preppedTrack = null
            runCatching { player?.stop() }
        }
    }

    fun init(ctx: Context) {
        val c = ctx.applicationContext
        appCtx = c
        if (initialized) return
        initialized = true
        lastCdnProbeUrl = c.getSharedPreferences("fast_music_prefs", Context.MODE_PRIVATE)
            .getString("last_cdn_probe", "").orEmpty()
        cachePool.execute { loadCacheIndex(c) }
        mainHandler.post { ensurePlayerOnMain(c) }
        pcmPool.execute { ensureHotAudioTrack(44100, 2) }
        netPool.execute { warmSockets() }
    }

    private fun warmSockets() {
        warmEdgeSocketsAsync(force = true)
        warmPool.execute {
            runCatching {
                val req = Request.Builder()
                    .url("https://youtubei.googleapis.com/generate_204")
                    .header("User-Agent", UA_WEB)
                    .get()
                    .build()
                apiHttp.newCall(req).execute().use { it.body?.bytes() }
            }
        }
    }

    /** Keeps fresh keep-alive TLS sockets to JioSaavn API + aac.saavncdn.com in sharedPool. */
    private fun warmEdgeSocketsAsync(force: Boolean) {
        val now = SystemClock.elapsedRealtime()
        if (!force && now - lastEdgeWarmMs < 10_000L) return
        lastEdgeWarmMs = now

        // 1) Keep JioSaavn API socket warm (drains body so OkHttp pools it)
        warmPool.execute {
            runCatching {
                val t0 = SystemClock.elapsedRealtime()
                val req = Request.Builder()
                    .url("https://www.jiosaavn.com/api.php?__call=search.getResults&_format=json&_marker=0&api_version=4&ctx=web6dot0&n=1&q=a")
                    .header("User-Agent", UA_WEB)
                    .get()
                    .build()
                apiHttp.newCall(req).execute().use { resp ->
                    resp.body?.bytes()
                    val ms = SystemClock.elapsedRealtime() - t0
                    Log.i(TAG, "WARM-API [${ms}ms] code=${resp.code} proto=${resp.protocol} idle=${sharedPool.idleConnectionCount()}")
                }
            }
        }

        // 2) Keep aac.saavncdn.com HTTP/1.1 TLS socket warm (Range 0-0 -> 206 keep-alive)
        warmPool.execute {
            runCatching {
                val t0 = SystemClock.elapsedRealtime()
                val probe = lastCdnProbeUrl
                val req = if (probe.isNotEmpty()) {
                    Request.Builder()
                        .url(probe)
                        .header("User-Agent", UA_WEB)
                        .header("Range", "bytes=0-0")
                        .get()
                        .build()
                } else {
                    Request.Builder()
                        .url("https://aac.saavncdn.com/")
                        .header("User-Agent", UA_WEB)
                        .head()
                        .build()
                }
                apiHttp.newCall(req).execute().use { resp ->
                    resp.body?.bytes()
                    val ms = SystemClock.elapsedRealtime() - t0
                    Log.i(TAG, "WARM-CDN [${ms}ms] code=${resp.code} proto=${resp.protocol} conn=${resp.header("Connection") ?: "keep"} idle=${sharedPool.idleConnectionCount()}")
                }
            }
        }
    }

    fun release() {
        playSeq.incrementAndGet()
        isPlaying = false
        isLoading = false
        playingIntro = false
        preppedQuery = ""
        preppedTrack = null
        mainHandler.removeCallbacks(abandonSpecRunnable)
        mainHandler.removeCallbacks(halIdleRunnable)
        synchronized(pcmLock) {
            runCatching { hotTrack?.stop(); hotTrack?.release() }
            hotTrack = null
        }
        mainHandler.post {
            runCatching { player?.stop(); player?.release() }
            player = null
        }
        initialized = false
    }

    /** O(1) RAM lookup for locally cached tracks (~10-25ms with PCM intro, no "play" needed). */
    fun matchCachedO1(rawNormalized: String): CachedTrack? {
        val key = TwoStepVoiceMatcher.normalizeSpoken(rawNormalized)
        if (key.length < 2) return null
        val hit = exactCache[key] ?: return null
        if (!hit.file.exists() || hit.file.length() < 8192L) {
            exactCache.remove(key)
            return null
        }
        return hit
    }

    /** True if another cached trigger starts with this partial (e.g. "brown" -> "brown munde"). */
    fun hasLongerCachedAlias(rawNormalized: String): Boolean {
        val key = TwoStepVoiceMatcher.normalizeSpoken(rawNormalized)
        if (key.length < 2) return false
        val prefixSpace = "$key "
        for (k in exactCache.keys) {
            if (k.length > key.length && (k.startsWith(prefixSpace) || (!key.contains(' ') && k.startsWith(key)))) {
                return true
            }
        }
        return false
    }

    /** Ducks music to 15% while user speaks the next song name, then restores to 100%. */
    fun setDuck(duck: Boolean) {
        val vol = if (duck) 0.15f else 1.0f
        synchronized(pcmLock) {
            runCatching { hotTrack?.setVolume(vol) }
        }
        runOnMainImmediate {
            runCatching { player?.volume = vol }
        }
    }

    fun cachedTrackTitles(): List<String> =
        byTrackId.values.map { it.title.ifBlank { it.query } }.distinct().sorted()

    fun canResume(): Boolean {
        val p = player ?: return false
        return p.mediaItemCount > 0 && p.playbackState != Player.STATE_IDLE && p.playbackState != Player.STATE_ENDED
    }

    private fun ensureHotAudioTrack(sampleRate: Int, channels: Int): AudioTrack? {
        synchronized(pcmLock) {
            val existing = hotTrack
            if (existing != null && hotTrackRate == sampleRate && hotTrackCh == channels &&
                existing.state == AudioTrack.STATE_INITIALIZED
            ) {
                return existing
            }
            runCatching { existing?.stop(); existing?.release() }
            hotTrack = null
            val chMask = if (channels <= 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
            val minBuf = AudioTrack.getMinBufferSize(sampleRate, chMask, AudioFormat.ENCODING_PCM_16BIT).coerceAtLeast(4096)
            val builder = AudioTrack.Builder()
                .setAudioAttributes(
                    SysAudioAttributes.Builder()
                        .setUsage(SysAudioAttributes.USAGE_MEDIA)
                        .setContentType(SysAudioAttributes.CONTENT_TYPE_MUSIC)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(sampleRate)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(chMask)
                        .build()
                )
                .setBufferSizeInBytes(minBuf * 2)
                .setTransferMode(AudioTrack.MODE_STREAM)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                builder.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            }
            val built = runCatching { builder.build() }.getOrNull() ?: return null
            if (built.state != AudioTrack.STATE_INITIALIZED) {
                built.release()
                return null
            }
            hotTrack = built
            hotTrackRate = sampleRate
            hotTrackCh = channels
            Log.i(TAG, "Pre-warmed Low-Latency AudioTrack (${sampleRate}Hz, ${channels}ch)")
            return built
        }
    }

    private fun stopHotIntroLocked() {
        playingIntro = false
        halWarmedSilent = false
        synchronized(pcmLock) {
            runCatching {
                hotTrack?.pause()
                hotTrack?.flush()
            }
        }
    }

    /** Wakes AudioFlinger/DSP on speech onset so cold first Tier-0 play matches warm ~25ms latency. */
    fun warmAudioHal() {
        if (isPlaying || isLoading || playingIntro) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastHalWarmMs < 1500L) return
        lastHalWarmMs = now
        mainHandler.removeCallbacks(halIdleRunnable)
        mainHandler.postDelayed(halIdleRunnable, 1500L)
        warmEdgeSocketsAsync(force = false)
        pcmPool.execute {
            if (isPlaying || isLoading || playingIntro) return@execute
            val sample = introRamCache.values.firstOrNull()
            val rate = sample?.sampleRate ?: 44100
            val ch = sample?.channels ?: 2
            val at = ensureHotAudioTrack(rate, ch) ?: return@execute
            synchronized(pcmLock) {
                if (isPlaying || isLoading || playingIntro) return@synchronized
                runCatching {
                    if (at.playState != AudioTrack.PLAYSTATE_PLAYING) at.play()
                    at.write(silenceBuf, 0, silenceBuf.size)
                    halWarmedSilent = true
                }
            }
        }
    }

    /** Tier-0 physics-limit play: blasts RAM PCM intro to pre-opened AudioTrack (~10-25ms) + seamless ExoPlayer handoff. */
    fun playCachedImmediate(track: CachedTrack) {
        val seq = playSeq.incrementAndGet()
        mainHandler.removeCallbacks(abandonSpecRunnable)
        mainHandler.removeCallbacks(halIdleRunnable)
        specState?.future?.cancel(true)
        specState = null
        runCatching { activeSpecCall?.cancel() }
        preppedQuery = ""
        preppedTrack = null
        setDuck(false)
        playStartNs = SystemClock.elapsedRealtimeNanos()
        activeQuery = track.query
        activeTrack = null
        activeFallbacks = emptyList()
        currentTitle = track.title.ifBlank { track.query }
        val uri = Uri.fromFile(track.file)
        val intro = introRamCache[track.trackId]

        if (intro != null && intro.pcm.size >= 4096) {
            isLoading = false
            isPlaying = true
            playingIntro = true

            // 1) Immediate hardware speaker blast on URGENT_AUDIO thread (~10-25ms)
            pcmPool.execute {
                val at = ensureHotAudioTrack(intro.sampleRate, intro.channels) ?: return@execute
                if (playSeq.get() != seq) return@execute
                synchronized(pcmLock) {
                    val alreadyHotSilent = halWarmedSilent && at.playState == AudioTrack.PLAYSTATE_PLAYING
                    halWarmedSilent = false
                    if (!alreadyHotSilent) {
                        runCatching { at.pause(); at.flush(); at.play() }
                    }
                }
                val firstChunk = minOf(1024, intro.pcm.size)
                at.write(intro.pcm, 0, firstChunk)
                val firstMs = ((SystemClock.elapsedRealtimeNanos() - playStartNs) / 1_000_000L).coerceAtLeast(1L)
                Log.i(TAG, "TIER0-PCM AUDIO-FIRST-FRAME [${firstMs}ms] '${track.title}' (RAM->LowLatency AudioTrack)")
                onTrackState?.invoke("PLAY [PCM ${firstMs}ms] ${track.title}")
                onFirstAudioFrame?.invoke()

                // Stream remaining intro bytes until 2.0s mark, checking playSeq for instant stop/switch
                var offset = firstChunk
                while (offset < intro.pcm.size && playSeq.get() == seq) {
                    val len = minOf(8192, intro.pcm.size - offset)
                    val written = at.write(intro.pcm, offset, len)
                    if (written <= 0) break
                    offset += written
                }
                if (playSeq.get() == seq) {
                    playingIntro = false
                    mainHandler.post {
                        if (playSeq.get() == seq) {
                            player?.playWhenReady = true
                            player?.play()
                        }
                    }
                }
            }

            // 2) Silently pre-seek ExoPlayer to intro.durationMs in background so handoff is zero-gap
            runOnMainImmediate {
                if (playSeq.get() != seq) return@runOnMainImmediate
                val ctx = appCtx ?: return@runOnMainImmediate
                val p = ensurePlayerOnMain(ctx)
                p.stop()
                p.setMediaItem(MediaItem.fromUri(uri))
                p.seekTo(intro.durationMs)
                p.playWhenReady = false
                p.prepare()
            }
            return
        }

        // Fallback if PCM intro isn't built yet: standard local ExoPlayer + build PCM intro in background
        stopHotIntroLocked()
        isLoading = true
        isPlaying = false
        cachePool.execute { appCtx?.let { ensurePcmIntroBuilt(it, track) } }
        runOnMainImmediate {
            if (playSeq.get() != seq) return@runOnMainImmediate
            val ctx = appCtx ?: return@runOnMainImmediate
            val p = ensurePlayerOnMain(ctx)
            p.stop()
            p.setMediaItem(MediaItem.fromUri(uri))
            p.prepare()
            p.playWhenReady = true
            val ms = ((SystemClock.elapsedRealtimeNanos() - playStartNs) / 1_000_000L).coerceAtLeast(1L)
            Log.i(TAG, "TIER0-CACHE PLAY [${ms}ms] '${track.title}' (${track.file.length() / 1024} KB)")
            onTrackState?.invoke("PLAY [CACHE ${ms}ms] ${track.title}")
            onFirstAudioFrame?.invoke()
        }
    }

    /** Speculative resolve + ExoPlayer.prepare(playWhenReady=false) while user is still speaking. */
    fun speculateAndPrepare(rawQuery: String) {
        val norm = TwoStepVoiceMatcher.normalizeSpoken(rawQuery)
        if (norm.length < 3) return
        if (exactCache.containsKey(norm)) return
        val cur = specState
        if (cur != null && cur.normQuery == norm && !cur.future.isCancelled &&
            SystemClock.elapsedRealtime() - cur.startedAtMs < 15_000L
        ) return

        cur?.future?.cancel(true)
        runCatching { activeSpecCall?.cancel() }
        val specSeq = playSeq.get()

        val fut = netPool.submit<ResolvedTrack?> {
            val track = runCatching { resolveTrack(norm, isSpeculative = true) }.getOrNull() ?: return@submit null
            if (!isPlaying && playSeq.get() == specSeq) {
                mainHandler.post {
                    if (!isPlaying && playSeq.get() == specSeq) {
                        val ctx = appCtx ?: return@post
                        activeStreamUa = track.userAgent
                        val p = ensurePlayerOnMain(ctx)
                        p.stop()
                        p.setMediaItem(MediaItem.fromUri(Uri.parse(track.url)))
                        p.playWhenReady = false
                        p.prepare()
                        preppedQuery = norm
                        preppedTrack = track
                        preppedSeq = specSeq
                        mainHandler.removeCallbacks(abandonSpecRunnable)
        mainHandler.removeCallbacks(halIdleRunnable)
                        mainHandler.postDelayed(abandonSpecRunnable, 2800L)
                        Log.i(TAG, "SPEC-PREPARE armed '${track.title}' [${track.source}]")
                    }
                }
            }
            track
        }
        specState = SpecState(norm, fut, SystemClock.elapsedRealtime())
    }

    fun playQuery(ctx: Context, rawQuery: String) {
        playQueryBlocking(ctx, rawQuery)
    }

    fun playQueryBlocking(ctx: Context, rawQuery: String): String {
        val c = ctx.applicationContext
        appCtx = c
        val norm = TwoStepVoiceMatcher.normalizeSpoken(rawQuery).ifBlank { rawQuery.trim().lowercase(Locale.US) }
        if (norm.isEmpty()) return "err:empty_query"

        // 1) Tier-0 O(1) local cache hit
        matchCachedO1(norm)?.let { cached ->
            playCachedImmediate(cached)
            return "tier0_cache:${cached.trackId}"
        }

        val commitNs = SystemClock.elapsedRealtimeNanos()
        mainHandler.removeCallbacks(abandonSpecRunnable)
        mainHandler.removeCallbacks(halIdleRunnable)
        stopHotIntroLocked()

        // 2) Speculative ExoPlayer.prepare() HIT -> flip playWhenReady = true immediately
        val readyTrack = preppedTrack
        if (preppedQuery == norm && readyTrack != null && preppedSeq == playSeq.get()) {
            val seq = playSeq.incrementAndGet()
            playStartNs = commitNs
            preppedQuery = ""
            preppedTrack = null
            activeQuery = norm
            activeTrack = readyTrack
            activeFallbacks = readyTrack.fallbacks
            activeStreamUa = readyTrack.userAgent
            currentTitle = readyTrack.title
            isLoading = true
            runOnMainImmediate {
                if (playSeq.get() != seq) return@runOnMainImmediate
                val p = ensurePlayerOnMain(c)
                p.playWhenReady = true
                p.play()
                val flipMs = ((SystemClock.elapsedRealtimeNanos() - commitNs) / 1_000_000L).coerceAtLeast(1L)
                Log.i(TAG, "SPEC-COMMIT FLIP [${flipMs}ms] '${readyTrack.title}' [${readyTrack.source}] state=${p.playbackState}")
                if (p.playbackState == Player.STATE_READY) {
                    isLoading = false
                    isPlaying = true
                    playStartNs = 0L
                    Log.i(TAG, "AUDIO-FIRST-FRAME [${flipMs}ms] '${readyTrack.title}' [${readyTrack.source} SPEC-HIT]")
                    onTrackState?.invoke("PLAYING [${flipMs}ms] ${readyTrack.title}")
                    onFirstAudioFrame?.invoke()
                    scheduleBackgroundCache(c, norm, readyTrack)
                }
            }
            return "spec_hit:${readyTrack.trackId}"
        }

        val seq = playSeq.incrementAndGet()
        playStartNs = commitNs
        preppedQuery = ""
        preppedTrack = null
        activeQuery = norm
        currentTitle = rawQuery.trim()
        isLoading = true
        isPlaying = false

        val spec = specState
        val track: ResolvedTrack? = if (spec != null && spec.normQuery == norm &&
            SystemClock.elapsedRealtime() - spec.startedAtMs < 20_000L
        ) {
            runCatching { spec.future.get(4200L, TimeUnit.MILLISECONDS) }.getOrNull()
        } else {
            spec?.future?.cancel(true)
            resolveTrack(norm, isSpeculative = false)
        }

        if (playSeq.get() != seq) return "cancelled"

        if (track == null) {
            isLoading = false
            Log.w(TAG, "JioSaavn + InnerTube missed '$norm' -> Brave emergency fallback")
            return CommandRouter.playYoutubeInBrave(c, rawQuery)
        }

        byTrackId[track.trackId]?.takeIf { it.file.exists() && it.file.length() >= 8192L }?.let { existing ->
            registerAliasInCache(c, existing, norm)
            playCachedImmediate(existing)
            return "tier0_id_hit:${existing.trackId}"
        }

        activeTrack = track
        activeFallbacks = track.fallbacks
        activeStreamUa = track.userAgent
        currentTitle = track.title.ifBlank { rawQuery.trim() }

        val resolveMs = ((SystemClock.elapsedRealtimeNanos() - commitNs) / 1_000_000L).coerceAtLeast(1L)
        Log.i(TAG, "RESOLVED [${resolveMs}ms] [${track.source}] '${track.title}' -> ExoPlayer")

        runOnMainImmediate {
            if (playSeq.get() != seq) return@runOnMainImmediate
            val p = ensurePlayerOnMain(c)
            p.stop()
            p.setMediaItem(MediaItem.fromUri(Uri.parse(track.url)))
            p.prepare()
            p.playWhenReady = true
        }
        return "stream:${track.source}:${track.trackId}"
    }

    fun pauseIfActive(): Boolean {
        if (!isPlaying && !isLoading && !playingIntro) return false
        lastNativePauseMs = SystemClock.elapsedRealtime()
        pause()
        return true
    }

    fun wasPausedNativelyRecently(windowMs: Long = 800L): Boolean =
        (SystemClock.elapsedRealtime() - lastNativePauseMs) in 0L..windowMs

    fun pause() {
        playSeq.incrementAndGet()
        mainHandler.removeCallbacks(abandonSpecRunnable)
        mainHandler.removeCallbacks(halIdleRunnable)
        stopHotIntroLocked()
        preppedQuery = ""
        preppedTrack = null
        isLoading = false
        isPlaying = false
        runOnMainImmediate {
            runCatching {
                player?.playWhenReady = false
                player?.pause()
            }
            mainHandler.postDelayed({
                if (!isPlaying && !isLoading) warmEdgeSocketsAsync(force = true)
            }, 220L)
        }
        Log.i(TAG, "PAUSED")
    }

    fun resume(): Boolean {
        if (!canResume()) return false
        isPlaying = true
        runOnMainImmediate {
            runCatching {
                player?.playWhenReady = true
                player?.play()
            }
        }
        Log.i(TAG, "RESUMED '$currentTitle'")
        return true
    }

    fun stop() {
        playSeq.incrementAndGet()
        mainHandler.removeCallbacks(abandonSpecRunnable)
        mainHandler.removeCallbacks(halIdleRunnable)
        stopHotIntroLocked()
        preppedQuery = ""
        preppedTrack = null
        isLoading = false
        isPlaying = false
        runOnMainImmediate {
            runCatching { player?.stop() }
        }
        Log.i(TAG, "STOPPED")
    }

    private fun runOnMainImmediate(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block()
        else mainHandler.post(block)
    }

    private fun ensurePlayerOnMain(ctx: Context): ExoPlayer {
        player?.let { return it }
        // 50ms playback buffer (~300 bytes on 48kbps AAC -> instant start)
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                500, // minBufferMs
                12_000, // maxBufferMs
                50, // bufferForPlaybackMs
                150  // bufferForPlaybackAfterRebufferMs
            )
            .build()

        val httpFactory = OkHttpDataSource.Factory(streamHttp)
        val dataSourceFactory = DefaultDataSource.Factory(ctx, httpFactory)
        val audioAttrs = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .build()

        val exo = ExoPlayer.Builder(ctx)
            .setLoadControl(loadControl)
            .setMediaSourceFactory(DefaultMediaSourceFactory(dataSourceFactory))
            .setAudioAttributes(audioAttrs, true)
            .build()

        exo.trackSelectionParameters = exo.trackSelectionParameters
            .buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, true)
            .build()

        exo.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                when (state) {
                    Player.STATE_READY -> {
                        if (!playingIntro) {
                            isLoading = false
                            isPlaying = exo.playWhenReady
                        }
                        if (exo.playWhenReady && playStartNs > 0L) {
                            val totalMs = ((SystemClock.elapsedRealtimeNanos() - playStartNs) / 1_000_000L).coerceAtLeast(1L)
                            playStartNs = 0L
                            val src = activeTrack?.source ?: "CACHE"
                            Log.i(TAG, "AUDIO-FIRST-FRAME [${totalMs}ms] '$currentTitle' [$src]")
                            onTrackState?.invoke("PLAYING [$src ${totalMs}ms] $currentTitle")
                            onFirstAudioFrame?.invoke()
                            val tr = activeTrack
                            val q = activeQuery
                            if (tr != null && q.isNotEmpty()) {
                                scheduleBackgroundCache(ctx, q, tr)
                            }
                        }
                    }
                    Player.STATE_ENDED -> {
                        isLoading = false
                        isPlaying = false
                        Log.i(TAG, "TRACK ENDED '$currentTitle'")
                        onPlaybackEnded?.invoke()
                    }
                    Player.STATE_IDLE -> {
                        if (!playingIntro) {
                            isLoading = false
                            isPlaying = false
                        }
                    }
                    Player.STATE_BUFFERING -> {}
                }
            }

            override fun onIsPlayingChanged(playing: Boolean) {
                if (!playingIntro) {
                    isPlaying = playing
                    if (playing) isLoading = false
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                Log.w(TAG, "ExoPlayer error (${error.errorCodeName}): ${error.message}")
                val next = activeFallbacks.firstOrNull()
                if (next != null) {
                    activeFallbacks = activeFallbacks.drop(1)
                    activeStreamUa = next.second
                    Log.i(TAG, "Retrying next audio stream candidate...")
                    exo.stop()
                    exo.setMediaItem(MediaItem.fromUri(Uri.parse(next.first)))
                    exo.prepare()
                    exo.playWhenReady = true
                    return
                }
                val q = activeQuery
                val c = appCtx
                if (activeTrack?.source == "SAAVN" && c != null && q.isNotEmpty()) {
                    Log.w(TAG, "Saavn CDN failed for '$q' -> trying YouTube InnerTube")
                    netPool.execute {
                        val yt = resolveYoutubeInnerTube(q, isSpeculative = false)
                        if (yt != null) {
                            activeTrack = yt
                            activeFallbacks = yt.fallbacks
                            activeStreamUa = yt.userAgent
                            mainHandler.post {
                                exo.stop()
                                exo.setMediaItem(MediaItem.fromUri(Uri.parse(yt.url)))
                                exo.prepare()
                                exo.playWhenReady = true
                            }
                        } else {
                            CommandRouter.playYoutubeInBrave(c, q)
                        }
                    }
                    return
                }
                isLoading = false
                isPlaying = false
                if (c != null && q.isNotEmpty()) {
                    netPool.execute { CommandRouter.playYoutubeInBrave(c, q) }
                }
            }
        })

        player = exo
        Log.i(TAG, "Pre-warmed Media3 ExoPlayer (audio-only, 50ms buffer)")
        return exo
    }

    // ---- Source 1: Single-Hop JioSaavn Indian CDN (48kbps fast-start) ----

    private fun resolveTrack(normQuery: String, isSpeculative: Boolean): ResolvedTrack? {
        resolvedMemCache[normQuery]?.let { return it }
        val saavn = resolveJioSaavn(normQuery, isSpeculative)
        if (saavn != null) {
            resolvedMemCache[normQuery] = saavn
            return saavn
        }
        val yt = resolveYoutubeInnerTube(normQuery, isSpeculative)
        if (yt != null) {
            resolvedMemCache[normQuery] = yt
            return yt
        }
        return null
    }

    private fun resolveJioSaavn(query: String, isSpeculative: Boolean): ResolvedTrack? {
        val t0 = SystemClock.elapsedRealtime()
        val url = "https://www.jiosaavn.com/api.php" +
            "?__call=search.getResults&_format=json&_marker=0&api_version=4&ctx=web6dot0&n=3&p=1&q=${Uri.encode(query)}"
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", UA_WEB)
            .header("Accept", "application/json")
            .get()
            .build()

        val call = apiHttp.newCall(req)
        if (isSpeculative) activeSpecCall = call
        return runCatching {
            call.execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val raw = resp.body?.string().orEmpty().trim()
                val jsonStart = raw.indexOf('{')
                if (jsonStart < 0) return@use null
                val root = JSONObject(raw.substring(jsonStart))
                val results = root.optJSONArray("results") ?: return@use null
                for (i in 0 until results.length()) {
                    val item = results.optJSONObject(i) ?: continue
                    val more = item.optJSONObject("more_info")
                    val enc = more?.optString("encrypted_media_url", "").orEmpty()
                        .ifBlank { item.optString("encrypted_media_url", "") }
                    if (enc.isBlank()) continue
                    val decrypted = decryptSaavnUrl(enc) ?: continue
                    val ultraFast48 = toSaavnBitrate(decrypted, 48)
                    val fast96 = toSaavnBitrate(decrypted, 96)
                    val id = item.optString("id", "").ifBlank { "sv_${query.hashCode()}" }
                    val rawTitle = item.optString("title", "").ifBlank { item.optString("song", query) }
                    val title = cleanHtmlEntities(rawTitle)
                    val ms = SystemClock.elapsedRealtime() - t0
                    val host = runCatching { Uri.parse(ultraFast48).host.orEmpty() }.getOrDefault("")
                    if (host.isNotEmpty() && warmedHosts.add(host)) {
                        netPool.execute {
                            runCatching {
                                apiHttp.newCall(Request.Builder().url("https://$host/").header("User-Agent", UA_WEB).get().build()).execute().close()
                            }
                        }
                    }
                    Log.i(TAG, "SAAVN 1-HOP [${ms}ms] id=$id host=$host title='$title' (48kbps AAC)")
                    val fbs = if (fast96 != ultraFast48) listOf(fast96 to UA_WEB) else emptyList()
                    return@use ResolvedTrack(
                        trackId = "sv_$id",
                        title = title,
                        source = "SAAVN",
                        url = ultraFast48,
                        userAgent = UA_WEB,
                        fallbacks = fbs
                    )
                }
                null
            }
        }.onFailure {
            if (!isSpeculative) Log.w(TAG, "Saavn lookup err: ${it.message}")
        }.getOrNull()
    }

    private fun decryptSaavnUrl(encryptedBase64: String): String? {
        return runCatching {
            val cipher = Cipher.getInstance("DES/ECB/PKCS5Padding")
            val keySpec = SecretKeySpec(SAAVN_DES_KEY.toByteArray(Charsets.UTF_8), "DES")
            cipher.init(Cipher.DECRYPT_MODE, keySpec)
            val decoded = Base64.decode(encryptedBase64.trim(), Base64.DEFAULT)
            val plain = String(cipher.doFinal(decoded), Charsets.UTF_8).trim()
            if (plain.startsWith("http://")) "https://${plain.removePrefix("http://")}" else plain
        }.getOrNull()?.takeIf { it.startsWith("https://") }
    }

    private fun toSaavnBitrate(url: String, kbps: Int): String =
        if (QUALITY_SUFFIX_RE.containsMatchIn(url)) QUALITY_SUFFIX_RE.replace(url, "_$kbps.mp4") else url

    private fun cleanHtmlEntities(s: String): String = s
        .replace("&quot;", "")
        .replace("&amp;", "&")
        .replace("&#039;", "'")
        .replace("&apos;", "'")
        .trim()

    // ---- Source 2: YouTube InnerTube Audio-Only Fallback ----

    private fun resolveYoutubeInnerTube(query: String, isSpeculative: Boolean): ResolvedTrack? {
        val (vid, searchTitle) = searchYoutubeFirstVideo(query, isSpeculative) ?: return null
        val vr = fetchYoutubePlayer(
            videoId = vid,
            clientObj = JSONObject().apply {
                put("clientName", "ANDROID_VR")
                put("clientVersion", "1.60.19")
                put("deviceMake", "Oculus")
                put("deviceModel", "Quest 3")
                put("osName", "Android")
                put("osVersion", "12L")
                put("androidSdkVersion", 32)
                put("hl", "en")
                put("gl", "IN")
            },
            clientIdHeader = "28",
            clientVerHeader = "1.60.19",
            userAgent = UA_VR,
            isSpeculative = isSpeculative
        ) ?: fetchYoutubePlayer(
            videoId = vid,
            clientObj = JSONObject().apply {
                put("clientName", "IOS")
                put("clientVersion", "19.45.4")
                put("deviceMake", "Apple")
                put("deviceModel", "iPhone16,2")
                put("osName", "iPhone")
                put("osVersion", "18.1.0.22B83")
                put("hl", "en")
                put("gl", "IN")
            },
            clientIdHeader = "5",
            clientVerHeader = "19.45.4",
            userAgent = UA_IOS,
            isSpeculative = isSpeculative
        ) ?: return null

        val first = vr.second.firstOrNull() ?: return null
        return ResolvedTrack(
            trackId = "yt_$vid",
            title = vr.first.ifBlank { searchTitle.ifBlank { query } },
            source = "YT-AUDIO",
            url = first.first,
            userAgent = first.second,
            fallbacks = vr.second.drop(1)
        )
    }

    private fun searchYoutubeFirstVideo(query: String, isSpeculative: Boolean): Pair<String, String>? {
        val payload = JSONObject().apply {
            put("context", JSONObject().put("client", JSONObject().apply {
                put("clientName", "ANDROID")
                put("clientVersion", "19.29.37")
                put("androidSdkVersion", 34)
                put("hl", "en")
                put("gl", "IN")
            }))
            put("query", query)
            put("params", "EgIQAQ%3D%3D")
        }
        val req = Request.Builder()
            .url("https://youtubei.googleapis.com/youtubei/v1/search?prettyPrint=false")
            .header("User-Agent", UA_ANDROID)
            .header("X-YouTube-Client-Name", "3")
            .header("X-YouTube-Client-Version", "19.29.37")
            .post(payload.toString().toRequestBody(JSON_MEDIA))
            .build()
        val call = apiHttp.newCall(req)
        if (isSpeculative) activeSpecCall = call
        return runCatching {
            call.execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val root = JSONObject(resp.body?.string().orEmpty())
                val q = ArrayDeque<Any>()
                q.add(root)
                var visited = 0
                while (q.isNotEmpty() && visited < 3500) {
                    val cur = q.removeFirst()
                    visited++
                    when (cur) {
                        is JSONObject -> {
                            val vid = cur.optString("videoId", "")
                            if (vid.length == 11 && !cur.has("reelWatchEndpoint")) {
                                val tObj = cur.optJSONObject("title") ?: cur.optJSONObject("headline")
                                val title = tObj?.optString("simpleText", "").orEmpty().ifBlank {
                                    tObj?.optJSONArray("runs")?.optJSONObject(0)?.optString("text", "").orEmpty()
                                }
                                if (title.isNotEmpty() || cur.has("lengthText")) return@use vid to title
                            }
                            val keys = cur.keys()
                            while (keys.hasNext()) {
                                val k = keys.next()
                                if (k == "adSlotRenderer" || k == "reelShelfRenderer" || k == "shortsLockupViewModel") continue
                                val v = cur.opt(k)
                                if (v is JSONObject || v is JSONArray) q.addLast(v)
                            }
                        }
                        is JSONArray -> {
                            for (i in 0 until cur.length()) {
                                val v = cur.opt(i)
                                if (v is JSONObject || v is JSONArray) q.addLast(v)
                            }
                        }
                    }
                }
                null
            }
        }.getOrNull()
    }

    private fun fetchYoutubePlayer(
        videoId: String,
        clientObj: JSONObject,
        clientIdHeader: String,
        clientVerHeader: String,
        userAgent: String,
        isSpeculative: Boolean
    ): Pair<String, List<Pair<String, String>>>? {
        val body = JSONObject().apply {
            put("videoId", videoId)
            put("contentCheckOk", true)
            put("racyCheckOk", true)
            put("context", JSONObject().put("client", clientObj))
        }
        val req = Request.Builder()
            .url("https://youtubei.googleapis.com/youtubei/v1/player?prettyPrint=false")
            .header("User-Agent", userAgent)
            .header("X-YouTube-Client-Name", clientIdHeader)
            .header("X-YouTube-Client-Version", clientVerHeader)
            .post(body.toString().toRequestBody(JSON_MEDIA))
            .build()
        val call = apiHttp.newCall(req)
        if (isSpeculative) activeSpecCall = call
        return runCatching {
            call.execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val json = JSONObject(resp.body?.string().orEmpty())
                if (json.optJSONObject("playabilityStatus")?.optString("status", "") != "OK") return@use null
                val title = json.optJSONObject("videoDetails")?.optString("title", "").orEmpty().trim()
                val sd = json.optJSONObject("streamingData") ?: return@use null
                val urls = ArrayList<Pair<String, String>>()
                sd.optJSONArray("formats")?.let { arr ->
                    for (i in 0 until arr.length()) {
                        val f = arr.optJSONObject(i) ?: continue
                        val u = f.optString("url", "")
                        if (u.isNotBlank()) {
                            if (f.optInt("itag", 0) == 18) urls.add(0, u to userAgent)
                            else urls.add(u to userAgent)
                        }
                    }
                }
                sd.optJSONArray("adaptiveFormats")?.let { arr ->
                    for (i in 0 until arr.length()) {
                        val f = arr.optJSONObject(i) ?: continue
                        val u = f.optString("url", "")
                        if (u.isNotBlank() && f.optString("mimeType", "").startsWith("audio/")) {
                            urls.add(u to userAgent)
                        }
                    }
                }
                if (urls.isEmpty()) null else (title to urls)
            }
        }.getOrNull()
    }

    // ---- Background Tier-0 Disk Cache + 2.0s Hardware PCM Intro Pre-Decoder ----

    private fun cacheDir(ctx: Context): File = File(ctx.filesDir, CACHE_DIR).apply { mkdirs() }

    private fun scheduleBackgroundCache(ctx: Context, normQuery: String, track: ResolvedTrack) {
        if (byTrackId[track.trackId]?.file?.exists() == true) {
            val ex = byTrackId[track.trackId]!!
            registerAliasInCache(ctx, ex, normQuery)
            if (!introRamCache.containsKey(ex.trackId)) cachePool.execute { ensurePcmIntroBuilt(ctx, ex) }
            return
        }
        if (!cachingInFlight.add(track.trackId)) return
        cachePool.execute {
            try {
                val dir = cacheDir(ctx)
                val dest = File(dir, "${track.trackId}.m4a")
                val tmp = File(dir, "${track.trackId}.tmp")
                val req = Request.Builder().url(track.url).header("User-Agent", track.userAgent).get().build()
                var ok = false
                downloadHttp.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val inp = resp.body?.byteStream()
                        if (inp != null) {
                            FileOutputStream(tmp).use { fos ->
                                val buf = ByteArray(16384)
                                var written = 0L
                                while (true) {
                                    val r = inp.read(buf)
                                    if (r <= 0) break
                                    fos.write(buf, 0, r)
                                    written += r
                                    if (written > 30L * 1024L * 1024L) break
                                }
                                ok = written in 16_384L..(30L * 1024L * 1024L)
                            }
                        }
                    }
                }
                if (ok && tmp.length() >= 16_384L) {
                    if (dest.exists()) dest.delete()
                    if (!tmp.renameTo(dest)) {
                        tmp.copyTo(dest, overwrite = true)
                        tmp.delete()
                    }
                    val aliases = buildAliases(normQuery, track.title)
                    val cached = CachedTrack(track.trackId, track.title, normQuery, dest, aliases)
                    synchronized(indexLock) {
                        indexTrackInRam(cached)
                        evictIfNeededLocked()
                        persistIndexLocked(ctx)
                    }
                    Log.i(TAG, "TIER0-CACHED '${track.title}' (${dest.length() / 1024} KB, aliases=$aliases)")
                    ensurePcmIntroBuilt(ctx, cached)
                } else {
                    tmp.delete()
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Cache skipped (${track.trackId}): ${t.message}")
            } finally {
                cachingInFlight.remove(track.trackId)
            }
        }
    }

    private fun putRamIntro(trackId: String, intro: PcmIntro) {
        if (introRamCache.size >= MAX_RAM_INTROS) {
            introRamCache.keys.firstOrNull { it != trackId }?.let { introRamCache.remove(it) }
        }
        introRamCache[trackId] = intro
    }

    private fun ensurePcmIntroBuilt(ctx: Context, track: CachedTrack) {
        if (introRamCache.containsKey(track.trackId)) return
        val pcmFile = File(cacheDir(ctx), "${track.trackId}.pcm")
        if (pcmFile.exists() && pcmFile.length() > 16L) {
            readPcmIntroFile(pcmFile)?.let {
                putRamIntro(track.trackId, it)
                return
            }
        }
        val decoded = decodeIntroPcm(track.file, INTRO_MS) ?: return
        writePcmIntroFile(pcmFile, decoded)
        putRamIntro(track.trackId, decoded)
        Log.i(TAG, "TIER0-PCM READY '${track.title}' (${decoded.pcm.size / 1024} KB RAM, ${decoded.durationMs}ms)")
    }

    private fun decodeIntroPcm(audioFile: File, maxMs: Long): PcmIntro? {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        return runCatching {
            extractor.setDataSource(audioFile.absolutePath)
            var audioTrackIdx = -1
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("audio/")) {
                    audioTrackIdx = i
                    format = f
                    break
                }
            }
            if (audioTrackIdx < 0 || format == null) return@runCatching null
            extractor.selectTrack(audioTrackIdx)
            val mime = format.getString(MediaFormat.KEY_MIME) ?: return@runCatching null
            var sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            val targetBytes = ((sampleRate.toLong() * channels * 2L * maxMs) / 1000L).toInt()
            val out = ByteArrayOutputStream(targetBytes + 8192)

            codec = MediaCodec.createDecoderByType(mime).apply {
                configure(format, null, null, 0)
                start()
            }
            val dec = codec!!
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            while (out.size() < targetBytes) {
                if (!inputDone) {
                    val inIdx = dec.dequeueInputBuffer(5000L)
                    if (inIdx >= 0) {
                        val inBuf = dec.getInputBuffer(inIdx)!!
                        val sampleSize = extractor.readSampleData(inBuf, 0)
                        if (sampleSize < 0) {
                            dec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            dec.queueInputBuffer(inIdx, 0, sampleSize, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                val outIdx = dec.dequeueOutputBuffer(info, 5000L)
                if (outIdx >= 0) {
                    val outBuf = dec.getOutputBuffer(outIdx)
                    if (outBuf != null && info.size > 0) {
                        val copyLen = minOf(info.size, targetBytes - out.size())
                        if (copyLen > 0) {
                            val chunk = ByteArray(copyLen)
                            outBuf.position(info.offset)
                            outBuf.get(chunk, 0, copyLen)
                            out.write(chunk)
                        }
                    }
                    dec.releaseOutputBuffer(outIdx, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
                } else if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val of = dec.outputFormat
                    if (of.containsKey(MediaFormat.KEY_SAMPLE_RATE)) sampleRate = of.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    if (of.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) channels = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                }
            }
            val bytes = out.toByteArray()
            if (bytes.size < 4096) return@runCatching null
            val actualMs = (bytes.size.toLong() * 1000L) / (sampleRate.toLong() * channels * 2L).coerceAtLeast(1L)
            PcmIntro(sampleRate, channels, actualMs, bytes)
        }.also {
            runCatching { codec?.stop(); codec?.release() }
            runCatching { extractor.release() }
        }.getOrNull()
    }

    private fun writePcmIntroFile(f: File, intro: PcmIntro) {
        runCatching {
            DataOutputStream(f.outputStream().buffered()).use { out ->
                out.writeInt(intro.sampleRate)
                out.writeInt(intro.channels)
                out.writeLong(intro.durationMs)
                out.writeInt(intro.pcm.size)
                out.write(intro.pcm)
            }
        }
    }

    private fun readPcmIntroFile(f: File): PcmIntro? = runCatching {
        DataInputStream(f.inputStream().buffered()).use { inp ->
            val sr = inp.readInt()
            val ch = inp.readInt()
            val dur = inp.readLong()
            val len = inp.readInt()
            if (sr !in 8000..96000 || ch !in 1..2 || len !in 4096..(2 * 1024 * 1024)) return null
            val buf = ByteArray(len)
            inp.readFully(buf)
            PcmIntro(sr, ch, dur, buf)
        }
    }.getOrNull()

    private val badTrailingAliasWords = setOf(
        "of", "the", "to", "by", "in", "on", "for", "my", "a", "an", "and",
        "is", "be", "want", "can", "are", "t", "s", "fir", "phir", "ka", "ke", "ki", "ko", "se"
    )

    private fun cleanTitleNorm(title: String): String =
        TwoStepVoiceMatcher.normalizeSpoken(TITLE_CLEAN_RE.replace(title, ""))

    private fun isUsableAlias(alias: String, cleanTitle: String): Boolean {
        if (alias.length < 3) return false
        if (alias == cleanTitle) return true
        if (alias.substringAfterLast(' ') in badTrailingAliasWords) return false
        // Reject truncated prefixes of the title ("super"->"superstar", "brown"->"brown rang", "one of"->"one of the girls")
        if (cleanTitle.length > alias.length && cleanTitle.startsWith(alias)) return false
        return true
    }

    private fun buildAliases(normQuery: String, title: String): List<String> {
        val out = LinkedHashSet<String>()
        val cleanTitle = cleanTitleNorm(title)
        if (cleanTitle.length >= 3) out.add(cleanTitle)
        val fullTitle = TwoStepVoiceMatcher.normalizeSpoken(title)
        if (fullTitle.length >= 3) out.add(fullTitle)
        if (title.contains(" - ")) {
            val songPart = cleanTitleNorm(title.substringAfter(" - "))
            if (songPart.length >= 3) out.add(songPart)
        }
        if (isUsableAlias(normQuery, cleanTitle)) out.add(normQuery)
        if (out.isEmpty() && normQuery.length >= 3) out.add(normQuery)
        return out.toList()
    }

    private fun registerAliasInCache(ctx: Context, existing: CachedTrack, newAlias: String) {
        val cleanTitle = cleanTitleNorm(existing.title)
        if (!isUsableAlias(newAlias, cleanTitle) || existing.aliases.contains(newAlias)) return
        cachePool.execute {
            synchronized(indexLock) {
                val updated = existing.copy(aliases = (existing.aliases + newAlias).distinct())
                indexTrackInRam(updated)
                persistIndexLocked(ctx)
            }
        }
    }

    private fun indexTrackInRam(track: CachedTrack) {
        byTrackId[track.trackId] = track
        for (a in track.aliases) {
            if (a.length >= 3) exactCache[a] = track
        }
    }

    private fun evictIfNeededLocked() {
        val files = byTrackId.values.map { it.file }.filter { it.exists() }.sortedBy { it.lastModified() }.toMutableList()
        var total = files.sumOf { it.length() }
        while (total > MAX_CACHE_BYTES && files.size > 5) {
            val oldest = files.removeAt(0)
            total -= oldest.length()
            val tid = oldest.nameWithoutExtension
            oldest.delete()
            File(oldest.parentFile, "$tid.pcm").delete()
            introRamCache.remove(tid)
            byTrackId.remove(tid)?.let { removed ->
                exactCache.entries.removeIf { it.value.trackId == removed.trackId }
            }
        }
    }

    private fun loadCacheIndex(ctx: Context) {
        val dir = cacheDir(ctx)
        val f = File(dir, INDEX_FILE)
        if (!f.exists()) return
        runCatching {
            val arr = JSONArray(f.readText(Charsets.UTF_8))
            val loadedTracks = ArrayList<CachedTrack>()
            synchronized(indexLock) {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val tid = o.optString("trackId", "")
                    val title = o.optString("title", "")
                    val query = o.optString("query", "")
                    val file = File(dir, "$tid.m4a")
                    if (tid.isEmpty() || !file.exists() || file.length() < 8192L) continue
                    val cleanTitle = cleanTitleNorm(title)
                    val aArr = o.optJSONArray("aliases") ?: JSONArray()
                    val rawAliases = ArrayList<String>(aArr.length())
                    for (j in 0 until aArr.length()) {
                        val a = aArr.optString(j).trim()
                        if (a.length >= 2) rawAliases.add(a)
                    }
                    val cleaned = LinkedHashSet<String>()
                    if (cleanTitle.length >= 3) cleaned.add(cleanTitle)
                    for (a in rawAliases) {
                        if (isUsableAlias(a, cleanTitle)) cleaned.add(a)
                    }
                    if (cleaned.isEmpty() && rawAliases.isNotEmpty()) cleaned.add(rawAliases.last())
                    val finalAliases = cleaned.toList()
                    val safeQuery = if (isUsableAlias(query, cleanTitle)) query else cleanTitle.ifBlank { query }
                    val tr = CachedTrack(tid, title, safeQuery, file, finalAliases)
                    indexTrackInRam(tr)
                    loadedTracks.add(tr)
                }
                persistIndexLocked(ctx)
            }
            for (tr in loadedTracks.sortedByDescending { it.file.lastModified() }.take(MAX_RAM_INTROS)) {
                ensurePcmIntroBuilt(ctx, tr)
            }
            Log.i(TAG, "Loaded ${byTrackId.size} Tier-0 songs (${exactCache.size} triggers, ${introRamCache.size} RAM PCM intros)")
        }.onFailure { Log.w(TAG, "Cache load err: ${it.message}") }
    }

    private fun persistIndexLocked(ctx: Context) {
        runCatching {
            val dir = cacheDir(ctx)
            val arr = JSONArray()
            for (t in byTrackId.values) {
                if (!t.file.exists()) continue
                arr.put(JSONObject().apply {
                    put("trackId", t.trackId)
                    put("title", t.title)
                    put("query", t.query)
                    put("aliases", JSONArray().apply { t.aliases.forEach { put(it) } })
                })
            }
            val tmp = File(dir, "$INDEX_FILE.tmp")
            val dst = File(dir, INDEX_FILE)
            tmp.writeText(arr.toString(), Charsets.UTF_8)
            if (dst.exists()) dst.delete()
            if (!tmp.renameTo(dst)) {
                tmp.copyTo(dst, overwrite = true)
                tmp.delete()
            }
        }
    }
}
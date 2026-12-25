package com.q.app.fastvoice

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.q.app.MainActivity
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/**
 * Bare-metal 2-step voice trigger service:
 * - Zero-dead-zone continuous streaming (keeps SpeechRecognizer alive across back-to-back commands)
 * - Consumed-word cursor + O(1) HashMap lookup (<0.1ms match)
 * - Automatic fallback ladder if on-device language pack is unavailable (error=13)
 */
class FastVoiceService : Service() {

    private data class SrProfile(
        val label: String,
        val onDevice: Boolean,
        val preferOffline: Boolean,
        val langTag: String?
    )

    companion object {
        private const val TAG = "FastVoice"
        private const val CHANNEL_ID = "fastvoice_silent_v1"
        private const val NOTIF_ID = 7101
        private const val DUPLICATE_COOLDOWN_MS = 1100L
        private const val KEEP_STREAM_LIVE = true
        private const val STREAM_RESET_WORDS = 24

        const val ACTION_FORCE_TEST = "com.q.app.FORCE_VOICE_TEST"
        const val EXTRA_PHRASE = "phrase"

        @Volatile var isRunning: Boolean = false
            private set
        @Volatile var engineLabel: String = "stopped"
            private set
        @Volatile var lastHeard: String = "(listening...)"
            private set
        @Volatile var lastExecution: String = "Say any 2-step command (e.g. 'flash on', 'open camera')"
            private set
        @Volatile var lastError: String = ""
            private set
        val execSeq = AtomicLong(0L)

        @Volatile var onUiUpdate: (() -> Unit)? = null
        @Volatile private var activeInstance: FastVoiceService? = null

        fun startSafely(ctx: Context): Boolean {
            val appCtx = ctx.applicationContext
            if (ContextCompat.checkSelfPermission(appCtx, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                lastError = "RECORD_AUDIO permission missing"
                Log.w(TAG, lastError)
                return false
            }
            return runCatching {
                ContextCompat.startForegroundService(appCtx, Intent(appCtx, FastVoiceService::class.java))
                lastError = ""
                true
            }.getOrElse { err ->
                lastError = "FGS start blocked: ${err.javaClass.simpleName}: ${err.message}"
                Log.w(TAG, lastError)
                false
            }
        }

        fun stop(ctx: Context) {
            ctx.applicationContext.stopService(Intent(ctx.applicationContext, FastVoiceService::class.java))
        }

        fun refreshCommands() {
            activeInstance?.reloadIndex()
        }

        fun switchMode(fastest: Boolean) {
            // Unified AUTO mode: no manual toggle needed; keep helper for internal auto-return
            TeachOverlayController.syncModeBadge()
            activeInstance?.applyVoiceMode()
        }

        fun pauseForLiveSession() {
            activeInstance?.setLiveMicPaused(true)
        }

        fun resumeFromLiveSession() {
            activeInstance?.setLiveMicPaused(false)
        }

        fun runForcedBenchmarkNow(customPhrase: String? = null) {
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val execPool = HotPath.newExecPool()
    // Dedicated warm-up thread so registry load / index build / Shizuku warm never queue ahead of command execution.
    private val warmPool = Executors.newSingleThreadExecutor { r ->
        Thread(r, "TwoStepVoiceWarm").apply {
            priority = Thread.NORM_PRIORITY
            isDaemon = true
        }
    }

    private val profiles: List<SrProfile> by lazy {
        val defTag = Locale.getDefault().toLanguageTag().ifBlank { "en-IN" }
        buildList {
            // Old fast build (v175) used the system recognizer with PREFER_OFFLINE (Soda): lowest partial latency. Keep it first.
            add(SrProfile("sys-offline($defTag)", onDevice = false, preferOffline = true, langTag = defTag))
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                add(SrProfile("on-device($defTag)", onDevice = true, preferOffline = true, langTag = defTag))
                if (!defTag.equals("en-US", ignoreCase = true)) {
                    add(SrProfile("on-device(en-US)", onDevice = true, preferOffline = true, langTag = "en-US"))
                }
            }
            add(SrProfile("sys-live($defTag)", onDevice = false, preferOffline = false, langTag = defTag))
            add(SrProfile("sys-auto", onDevice = false, preferOffline = false, langTag = null))
        }
    }

    private var profileIdx = 0
    private var modelDownloadRequested = false
    private var loggedReadyForProfile = -1

    private var wakeLock: PowerManager.WakeLock? = null
    private var recognizer: SpeechRecognizer? = null
    private var listeningNow = false
    private var destroyed = false


    @Volatile private var voiceIndex: TwoStepVoiceIndex = TwoStepVoiceIndex(emptyList(), HashMap())
    private var consumedWordCount = 0
    private var lastConsumedTwoStep: TwoStepVoiceMatch? = null
    private var lastExecutedTaskPhrase: String = ""
    private var lastExecutedTaskAtMs: Long = 0L
    @Volatile private var liveMicPaused = false
    @Volatile private var partialHandled = false
    private var lastFireKey = ""
    private var lastFireAtMs = 0L
    private var lastUiNotifyAtMs = 0L
    private var pendingPrefixRunnable: Runnable? = null
    private var unmatchedStableRunnable: Runnable? = null
    private var lastUnmatchedPartialNorm: String = ""
    private var guidedStableRunnable: Runnable? = null
    private var lastGuidedPartialNorm: String = ""

    private val leadingTwoStepVerbs = setOf(
        "open", "close", "launch", "start", "stop", "exit", "kill",
        "turn", "switch", "enable", "disable"
    )
    private val danglingQueryWords = setOf(
        "search", "type", "write", "enter", "input", "find", "play", "call",
        "navigate", "route", "directions", "click", "tap", "press", "select",
        "to", "for", "from", "and", "aur", "on", "in", "at", "par", "pe", "ko", "se", "me", "mein"
    )
    private val queryStartVerbs = setOf(
        "search", "type", "write", "input", "play", "navigate", "directions", "route", "likho"
    )

    private val restartRunnable = Runnable {
        if (!destroyed && isRunning && !liveMicPaused && (!mediaHold || spotterFallbackActive)) startListeningInternal()
    }

    // MEDIA-HOLD: while a song plays (play-rule) every voice engine (recognizer, CNN, Gemini) is off.
    // Only the on-device Vosk spotter (SongWordListener, no audio focus) stays on while music plays.
    @Volatile private var mediaHold = false
    private var mediaHoldSinceMs = 0L
    private var mediaSeenActive = false
    private var mediaIdlePolls = 0
    @Volatile private var playPrefixUntilMs = 0L
    // Non-song targets after "play " so media controls & Play Store stay routed normally
    private val playNonSongTargets = setOf(
        "pause", "next", "previous", "prev", "stop",
        "song", "music", "the song", "the music", "store", "games", "books"
    )
    // Trailing connector words mean the user is still mid-title ("play one of [the girls]")
    private val playTrailingWords = setOf(
        "of", "the", "to", "by", "in", "on", "for", "my", "a", "an", "and",
        "is", "be", "want", "can", "are", "t", "fir", "phir", "ka", "ke", "ki", "ko", "se"
    )

    private fun coldSongSettleMs(q: String): Long {
        val last = q.substringAfterLast(' ')
        return when {
            q.length <= 3 || last in playTrailingWords -> 550L
            !q.contains(' ') -> 380L
            else -> 300L
        }
    }
    // Set by a voice stop: a bare "play" then resumes the same song
    @Volatile private var songPaused = false
    @Volatile private var songPausedAtMs = 0L
    private val songResumePhrases = setOf("play", "resume", "play song", "play the song", "play music")
    private val resumeSongRunnable: Runnable = Runnable { resumeSong() }

    private val mediaWatchRunnable = object : Runnable {
        override fun run() {
            if (destroyed || !isRunning || !mediaHold) return
            val active = FastMusicEngine.isPlaying || FastMusicEngine.isLoading ||
                (getSystemService(AudioManager::class.java)?.isMusicActive == true)
            val heldMs = SystemClock.elapsedRealtime() - mediaHoldSinceMs
            if (active) {
                if (!mediaSeenActive) Log.i(TAG, "MEDIA-HOLD music is active after ${heldMs}ms")
                mediaSeenActive = true
                mediaIdlePolls = 0
            } else {
                mediaIdlePolls++
            }
            val release = when {
                !mediaSeenActive && heldMs > 20_000L -> "music never started"
                mediaSeenActive && heldMs > 15_000L && mediaIdlePolls >= 10 -> "music stopped"
                else -> null
            }
            if (release != null) {
                exitMediaHold(release)
                return
            }
            mainHandler.postDelayed(this, 500L)
        }
    }

    @Volatile private var spotterStartedForHold = false
    @Volatile private var spotterFallbackActive = false
    private val deferredSpotterRunnable = Runnable {
        if (!destroyed && isRunning && mediaHold) startSongSpotterNow()
    }

    private fun startSongSpotterNow() {
        mainHandler.removeCallbacks(deferredSpotterRunnable)
        if (!mediaHold || spotterStartedForHold) return
        spotterStartedForHold = true
        val spotter = SongWordListener.start(applicationContext) { word ->
            mainHandler.post {
                if (!mediaHold) return@post
                if (word == "play") {
                    openPlayWindow()
                } else {
                    releaseMediaGate("$word heard")
                    stopSongByVoice()
                }
            }
        }
        if (!spotter) {
            spotterFallbackActive = true
            lastExecution = "PLAYING - stop fallback active (Vosk downloading)"
            Log.w(TAG, "SONG-WORDS unavailable -> SpeechRecognizer stop-only fallback armed")
            execSeq.incrementAndGet()
            scheduleRestart(80L)
            notifyUi(force = true)
        } else {
            spotterFallbackActive = false
        }
    }

    private fun enterMediaHold(reason: String, deferSpotter: Boolean = false) {
        mainHandler.post {
            if (destroyed || !isRunning) return@post
            mediaHold = true
            spotterStartedForHold = false
            songPaused = false
            mainHandler.removeCallbacks(resumeSongRunnable)
            mainHandler.removeCallbacks(deferredSpotterRunnable)
            playPrefixUntilMs = 0L
            mediaHoldSinceMs = SystemClock.elapsedRealtime()
            mediaSeenActive = false
            mediaIdlePolls = 0
            cancelPendingPrefix()
            cancelUnmatchedFastTrigger()
            cancelGuidedFastTrigger()
            consumedWordCount = 0
            lastConsumedTwoStep = null
            partialHandled = true
            listeningNow = false
            mainHandler.removeCallbacks(restartRunnable)
            destroyRecognizer()
            engineLabel = "media-hold"
            if (deferSpotter) {
                // Keep AudioFlinger + CPU 100% free until ExoPlayer emits AUDIO-FIRST-FRAME
                mainHandler.postDelayed(deferredSpotterRunnable, 3500L)
            } else {
                startSongSpotterNow()
            }
            Log.i(TAG, "MEDIA-GATE on ($reason) -> all voice engines off, deferSpotter=$deferSpotter")
            mainHandler.removeCallbacks(mediaWatchRunnable)
            mainHandler.postDelayed(mediaWatchRunnable, 1000L)
        }
    }

    private fun releaseMediaGate(why: String) {
        mediaHold = false
        spotterStartedForHold = false
        mainHandler.removeCallbacks(deferredSpotterRunnable)
        SongWordListener.stop()
        mainHandler.removeCallbacks(mediaWatchRunnable)
        Log.i(TAG, "MEDIA-HOLD off ($why) -> resuming mic")
    }

    private fun openPlayWindow() {
        FastMusicEngine.setDuck(true)
        releaseMediaGate("play heard")
        playPrefixUntilMs = SystemClock.elapsedRealtime() + 8000L
        lastExecution = "PLAY -> say song name or 'stop'"
        execSeq.incrementAndGet()
        mainHandler.removeCallbacks(restartRunnable)
        startListeningInternal()
        val since = mediaHoldSinceMs
        mainHandler.postDelayed({
            if (!destroyed && isRunning && !mediaHold && mediaHoldSinceMs == since) {
                FastMusicEngine.setDuck(false)
                if (!FastMusicEngine.isPlaying) {
                    val am = getSystemService(AudioManager::class.java)
                    if (am != null && !am.isMusicActive) {
                        val t = SystemClock.uptimeMillis()
                        am.dispatchMediaKeyEvent(android.view.KeyEvent(t, t, android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_MEDIA_PLAY, 0))
                        am.dispatchMediaKeyEvent(android.view.KeyEvent(t, t, android.view.KeyEvent.ACTION_UP, android.view.KeyEvent.KEYCODE_MEDIA_PLAY, 0))
                    }
                }
                enterMediaHold("re-sleep")
            }
        }, 7000L)
        notifyUi(force = true)
    }

    private val songStopPhrases = setOf("stop", "pause", "stop song", "stop the song", "stop music", "band karo")

    private fun pauseSong(): Boolean {
        if (FastMusicEngine.pauseIfActive()) return true
        val am = getSystemService(AudioManager::class.java) ?: return false
        val t = SystemClock.uptimeMillis()
        am.dispatchMediaKeyEvent(android.view.KeyEvent(t, t, android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_MEDIA_PAUSE, 0))
        am.dispatchMediaKeyEvent(android.view.KeyEvent(t, t, android.view.KeyEvent.ACTION_UP, android.view.KeyEvent.KEYCODE_MEDIA_PAUSE, 0))
        return false
    }

    private fun stopSongByVoice() {
        playPrefixUntilMs = 0L
        mediaHoldSinceMs = 0L // cancels the pending re-sleep that would resume the song
        partialHandled = true
        listeningNow = false
        runCatching { recognizer?.cancel() }
        val nativeHandled = FastMusicEngine.wasPausedNativelyRecently() || pauseSong()
        if (!nativeHandled) {
            for (d in longArrayOf(500L, 1500L)) {
                mainHandler.postDelayed({ if (!destroyed && !mediaHold) pauseSong() }, d)
            }
        }
        FastMusicEngine.setDuck(false)
        songPaused = true
        songPausedAtMs = SystemClock.elapsedRealtime()
        lastExecution = "SONG STOPPED -> say 'play' to resume"
        execSeq.incrementAndGet()
        Log.i(TAG, "MEDIA-HOLD voice stop -> normal mode")
        applyEngineMode()
        scheduleRestart(300L)
        notifyUi(force = true)
    }

    private fun resumeSong() {
        mainHandler.removeCallbacks(resumeSongRunnable)
        if (destroyed || !isRunning || mediaHold || liveMicPaused || !songPaused) return
        songPaused = false
        partialHandled = true
        listeningNow = false
        runCatching { recognizer?.cancel() }
        if (!FastMusicEngine.resume()) {
            val am = getSystemService(AudioManager::class.java)
            if (am != null) {
                val t = SystemClock.uptimeMillis()
                am.dispatchMediaKeyEvent(android.view.KeyEvent(t, t, android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_MEDIA_PLAY, 0))
                am.dispatchMediaKeyEvent(android.view.KeyEvent(t, t, android.view.KeyEvent.ACTION_UP, android.view.KeyEvent.KEYCODE_MEDIA_PLAY, 0))
            }
        }
        lastExecution = "SONG RESUMED"
        execSeq.incrementAndGet()
        Log.i(TAG, "MEDIA-HOLD voice play -> resume song")
        enterMediaHold("voice resume")
        notifyUi(force = true)
    }

    private fun exitMediaHold(why: String) {
        releaseMediaGate(why)
        if (!destroyed && isRunning && !liveMicPaused) {
            applyEngineMode()
            scheduleRestart(200L)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        destroyed = false
        val firstStart = !isRunning
        warmPool.execute {
            CommandRegistry.init(this)
            if (voiceIndex.items.isEmpty()) reloadIndex()
            mainHandler.post {
                TeachOverlayController.attach(applicationContext)
                applyVoiceMode()
            }
            if (firstStart) {
                val warmed = runCatching { TwoStepCommands.warmShizuku() }.getOrDefault(false)
                Log.i(TAG, "Persistent Shizuku pre-warm -> $warmed")
            }
            SongWordListener.prepare(applicationContext)
            FastMusicEngine.init(applicationContext)
            FastMusicEngine.onPlaybackEnded = {
                mainHandler.post { if (mediaHold) exitMediaHold("track ended") }
            }
            FastMusicEngine.onFirstAudioFrame = {
                mainHandler.postDelayed({ if (mediaHold) startSongSpotterNow() }, 120L)
            }
            FastMusicEngine.onTrackState = { msg ->
                lastExecution = msg
                execSeq.incrementAndGet()
                notifyUi(force = true)
            }
        }

        val notif = buildSilentNotification()
        val promoted = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            } else {
                startForeground(NOTIF_ID, notif)
            }
            true
        }.getOrElse { err ->
            lastError = "startForeground failed: ${err.message}"
            Log.e(TAG, lastError)
            false
        }

        if (!promoted) {
            stopSelf()
            return START_NOT_STICKY
        }

        acquireSafeWakeLock()
        activeInstance = this
        isRunning = true
        return START_STICKY
    }

    override fun onDestroy() {
        destroyed = true
        isRunning = false
        listeningNow = false
        engineLabel = "stopped"
        if (activeInstance === this) activeInstance = null
        cancelPendingPrefix()
        cancelUnmatchedFastTrigger()
        cancelGuidedFastTrigger()
        TeachOverlayController.detach()
        mainHandler.removeCallbacks(restartRunnable)
        mainHandler.removeCallbacks(mediaWatchRunnable)
        mediaHold = false
        SongWordListener.stop()
        FastMusicEngine.release()
        destroyRecognizer()
        releaseSafeWakeLock()
        notifyUi()
        super.onDestroy()
    }


    fun reloadIndex() {
        voiceIndex = TwoStepCommands.buildVoiceIndex(this)
    }

    private fun notifyUi(force: Boolean = true) {
        val now = SystemClock.elapsedRealtime()
        if (!force && now - lastUiNotifyAtMs < 140L) return
        lastUiNotifyAtMs = now
        TeachOverlayController.updateStatus(
            heard = lastHeard,
            status = lastExecution,
            isTeach = false
        )
        mainHandler.post { runCatching { onUiUpdate?.invoke() } }
    }

    private fun cancelPendingPrefix() {
        pendingPrefixRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingPrefixRunnable = null
    }

    private fun cancelUnmatchedFastTrigger() {
        unmatchedStableRunnable?.let { mainHandler.removeCallbacks(it) }
        unmatchedStableRunnable = null
        lastUnmatchedPartialNorm = ""
    }

    private fun cancelGuidedFastTrigger() {
        guidedStableRunnable?.let { mainHandler.removeCallbacks(it) }
        guidedStableRunnable = null
        lastGuidedPartialNorm = ""
    }

    private fun setLiveMicPaused(paused: Boolean) {
        mainHandler.post {
            if (destroyed) return@post
            liveMicPaused = paused
            if (paused) {
                cancelPendingPrefix()
                cancelUnmatchedFastTrigger()
                cancelGuidedFastTrigger()
                mainHandler.removeCallbacks(restartRunnable)
                listeningNow = false
                consumedWordCount = 0
                lastConsumedTwoStep = null
                destroyRecognizer()
                engineLabel = "paused"
                Log.i(TAG, "Local mic paused -> Gemini Teach owns audio")
                notifyUi(force = true)
            } else {
                warmPool.execute { reloadIndex() }
                if (isRunning) {
                    engineLabel = currentProfile().label
                    Log.i(TAG, "Gemini Teach yielded mic -> resuming bare-metal local mic")
                    applyEngineMode()
                    scheduleRestart(120L)
                    notifyUi(force = true)
                }
            }
        }
    }

    /**
     * Tier-0 CNN (AudioRecord -> VAD -> embedding -> HotCache -> CommandRouter) owns the mic whenever any
     * recorded spell vectors exist (~90-130ms). Otherwise the SpeechRecognizer 2-step engine runs as fallback.
     * Only one engine holds the mic at a time to avoid concurrent-capture silencing.
     */
    private fun applyVoiceMode() {
        mainHandler.post {
            if (destroyed || !isRunning) return@post
            liveMicPaused = false
            warmPool.execute { reloadIndex() }
            lastExecution = "BARE-METAL READY"
            applyEngineMode()
            scheduleRestart(80L)
            notifyUi(force = true)
        }
    }

    private fun applyEngineMode() {
        if (destroyed || !isRunning || liveMicPaused || mediaHold) return
        if (recognizer == null) scheduleRestart(0L)
    }

    private fun currentProfile(): SrProfile = profiles[profileIdx.coerceIn(0, profiles.lastIndex)]

    private fun buildSilentNotification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            val ch = NotificationChannel(CHANNEL_ID, "FastVoice Engine", NotificationManager.IMPORTANCE_MIN).apply {
                setSound(null, null)
                enableVibration(false)
                enableLights(false)
                setShowBadge(false)
            }
            nm.createNotificationChannel(ch)
        }
        val pi = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("2-Step Voice")
            .setContentText("Bare-metal listener active")
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setContentIntent(pi)
            .build()
    }

    private fun acquireSafeWakeLock() {
        runCatching {
            if (wakeLock?.isHeld == true) return
            val pm = getSystemService(PowerManager::class.java) ?: return
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "q:fastvoice_cpu").apply {
                setReferenceCounted(false)
                acquire(6L * 60L * 60L * 1000L)
            }
        }
    }

    private fun releaseSafeWakeLock() {
        runCatching {
            val wl = wakeLock
            wakeLock = null
            if (wl?.isHeld == true) wl.release()
        }
    }

    private fun buildRecognitionIntent(prof: SrProfile): Intent {
        return Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            if (!prof.langTag.isNullOrBlank()) {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, prof.langTag)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, prof.langTag)
            }
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 2)
            if (prof.preferOffline) {
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            }
        }
    }

    private fun ensureRecognizer() {
        if (recognizer != null) return

        while (profileIdx < profiles.size) {
            val prof = currentProfile()
            val canCreate = if (prof.onDevice) {
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && SpeechRecognizer.isOnDeviceRecognitionAvailable(this)
            } else {
                SpeechRecognizer.isRecognitionAvailable(this)
            }
            if (!canCreate) {
                if (profileIdx < profiles.lastIndex) {
                    profileIdx++
                    continue
                } else {
                    engineLabel = "sr-unavailable"
                    lastError = "No SpeechRecognizer service found"
                    Log.e(TAG, lastError)
                    notifyUi()
                    return
                }
            }

            val created = runCatching {
                if (prof.onDevice && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    SpeechRecognizer.createOnDeviceSpeechRecognizer(this)
                } else {
                    SpeechRecognizer.createSpeechRecognizer(this)
                }
            }.onFailure { err ->
                Log.w(TAG, "Init failed for ${prof.label}: ${err.message}")
            }.getOrNull()

            if (created != null) {
                engineLabel = prof.label
                created.setRecognitionListener(recListener)
                recognizer = created
                Log.i(TAG, "Voice recognizer armed -> ${prof.label} (phrases=${voiceIndex.exactMap.size})")
                notifyUi()
                return
            }

            if (profileIdx < profiles.lastIndex) profileIdx++ else break
        }
    }

    private fun destroyRecognizer() {
        val r = recognizer
        recognizer = null
        if (r != null) {
            runCatching { r.cancel() }
            runCatching { r.destroy() }
        }
    }

    private fun startListeningInternal() {
        if (destroyed || !isRunning || liveMicPaused || mediaHold) return
        ensureRecognizer()
        val r = recognizer ?: return
        val prof = currentProfile()
        consumedWordCount = 0
        lastConsumedTwoStep = null
        partialHandled = false
        cancelUnmatchedFastTrigger()
        cancelGuidedFastTrigger()

        runCatching {
            listeningNow = true
            r.startListening(buildRecognitionIntent(prof))
        }.onFailure { err ->
            listeningNow = false
            lastError = "startListening err: ${err.message}"
            Log.w(TAG, lastError)
            destroyRecognizer()
            scheduleRestart(400L)
        }
    }

    private fun scheduleRestart(delayMs: Long) {
        if (destroyed || !isRunning) return
        mainHandler.removeCallbacks(restartRunnable)
        mainHandler.postDelayed(restartRunnable, delayMs)
    }

    private fun handleHypotheses(
        candidates: List<String>,
        isPartial: Boolean
    ) {
        val primary = candidates.firstOrNull { it.isNotBlank() }?.trim() ?: return
        if (liveMicPaused) return
        if (mediaHold) {
            if (spotterFallbackActive) {
                val said = TwoStepCommands.normalizeSpoken(primary)
                val tokens = said.split(' ')
                if (said in songStopPhrases || tokens.any { it == "stop" || it == "pause" }) {
                    releaseMediaGate("fallback-stop '$said'")
                    stopSongByVoice()
                }
            }
            return
        }
        val playPending = SystemClock.elapsedRealtime() < playPrefixUntilMs
        if (playPending) {
            val said = TwoStepCommands.normalizeSpoken(primary)
            val cleanQ = said.removePrefix("play ").trim()
            if (said in songStopPhrases || (!isPartial && cleanQ in songStopPhrases)) {
                cancelUnmatchedFastTrigger()
                stopSongByVoice()
                return
            }
            if (said == "play" || cleanQ.length < 2) return
            val cachedSwitch = FastMusicEngine.matchCachedO1(cleanQ)
            if (cachedSwitch != null && (!isPartial || !FastMusicEngine.hasLongerCachedAlias(cleanQ))) {
                playPrefixUntilMs = 0L
                cancelUnmatchedFastTrigger()
                FastMusicEngine.playCachedImmediate(cachedSwitch)
                enterMediaHold("tier0-switch '${cachedSwitch.title}'", deferSpotter = true)
                HotPath.noteHit()
                return
            }
            if (isPartial && cleanQ == lastUnmatchedPartialNorm && unmatchedStableRunnable != null) return
            if (cachedSwitch == null) FastMusicEngine.speculateAndPrepare(cleanQ)
            val wait = when {
                !isPartial -> 0L
                cachedSwitch != null -> 280L
                else -> coldSongSettleMs(cleanQ)
            }
            cancelUnmatchedFastTrigger()
            val r = Runnable {
                unmatchedStableRunnable = null
                if (destroyed || !isRunning) return@Runnable
                playPrefixUntilMs = 0L
                enterMediaHold("saavn-switch '$cleanQ'", deferSpotter = true)
                execPool.execute { FastMusicEngine.playQuery(applicationContext, cleanQ) }
            }
            lastUnmatchedPartialNorm = cleanQ
            unmatchedStableRunnable = r
            if (wait == 0L) r.run() else mainHandler.postDelayed(r, wait)
            return
        }
        if (songPaused) {
            if (SystemClock.elapsedRealtime() - songPausedAtMs > 60_000L) {
                songPaused = false
            } else {
                // A partial "play" waits briefly so "play <song>" can still arrive
                mainHandler.removeCallbacks(resumeSongRunnable)
                if (TwoStepCommands.normalizeSpoken(primary) in songResumePhrases) {
                    lastHeard = primary
                    cancelUnmatchedFastTrigger()
                    if (isPartial) mainHandler.postDelayed(resumeSongRunnable, 900L) else resumeSong()
                    return
                }
            }
        }
        val effective = primary
        lastHeard = effective

        dispatchCommand(effective, isPartial)
        notifyUi(force = !isPartial)
    }

    private val chainWords = Regex("\\b(then|and|if|otherwise|calculate|after|phir|aur)\\b")
    private val commandVerbs = setOf(
        "open", "go", "set", "search", "play", "turn", "click", "tap", "scroll", "type",
        "send", "call", "find", "show", "take", "close", "check", "read", "calculate"
    )

    private fun dispatchCommand(text: String, isPartial: Boolean) {
        val words = TwoStepCommands.tokenizeSpoken(text)
        if (words.size < consumedWordCount) consumedWordCount = 0
        val seg = words.drop(consumedWordCount).dropWhile { it == "then" || it == "and" }.joinToString(" ")
        if (isPartial && seg == lastUnmatchedPartialNorm && unmatchedStableRunnable != null) return
        cancelUnmatchedFastTrigger()
        if (seg.length < 3) return

        // 0) Instant stop guard (0ms)
        if ((FastMusicEngine.isPlaying || FastMusicEngine.isLoading) && seg in songStopPhrases) {
            consumedWordCount = words.size
            stopSongByVoice()
            return
        }

        val chain = chainWords.containsMatchIn(seg)

        // 1) Play-only fast lane: ONLY "play <song>" triggers music (bypasses TwoStep/Chain/Reflex overhead)
        var deferredCachedSong: FastMusicEngine.CachedTrack? = null
        val coldSongQuery: String? = if (!chain && seg.startsWith("play ")) {
            val q = seg.removePrefix("play ").trim()
            if (q.length >= 2 && q !in playNonSongTargets) {
                val cachedSong = FastMusicEngine.matchCachedO1(q)
                if (cachedSong != null) {
                    if (!isPartial || !FastMusicEngine.hasLongerCachedAlias(q)) {
                        // Unambiguous Tier-0 O(1) RAM PCM hit -> 0ms debounce (~20ms audio)
                        consumedWordCount = words.size
                        FastMusicEngine.playCachedImmediate(cachedSong)
                        enterMediaHold("tier0-cache '${cachedSong.title}'", deferSpotter = true)
                        HotPath.noteHit()
                        return
                    }
                    deferredCachedSong = cachedSong
                    null
                } else q
            } else null
        } else null

        if (coldSongQuery != null && isPartial) {
            FastMusicEngine.speculateAndPrepare(coldSongQuery)
        }

        val songPending = coldSongQuery != null || deferredCachedSong != null
        val hit = if (chain || songPending) null
            else TwoStepCommands.matchTailO1(voiceIndex, seg.split(' '), 0, false)
                ?.takeIf { it.matchedPhrase == seg }
        val plan = if (hit != null || songPending) null
            else LocalChainPlanner.plan(seg)?.takeIf { it.mid.isEmpty() && it.head.isNotEmpty() }
        val appHint = if (consumedWordCount > 0) {
            lastConsumedTwoStep?.item?.let { it.pkgName.ifBlank { it.name } }.orEmpty()
        } else ""
        val reflex = if (chain || hit != null || plan != null || songPending) null
            else HotDomReflex.matchAction(seg, allowFuzzy = !isPartial, contextAppHint = appHint)
        val typing = reflex is HotDomReflex.ReflexAction.WriteOrSearch || reflex is HotDomReflex.ReflexAction.TypeText

        val waitMs = when {
            !isPartial -> 0L
            seg.endsWith(" then") || seg.endsWith(" and") -> 750L
            hit != null -> if (hit.item.kind == TwoStepKind.ON_OFF) 0L else 60L
            deferredCachedSong != null -> 280L
            coldSongQuery != null -> coldSongSettleMs(coldSongQuery)
            reflex != null && !typing -> 60L
            plan != null && plan.head.all { it == "H" || it == "B" } -> 40L
            else -> 320L
        }

        val r = Runnable {
            unmatchedStableRunnable = null
            if (destroyed || !isRunning || liveMicPaused) return@Runnable
            deferredCachedSong?.let { cached ->
                consumedWordCount = words.size
                FastMusicEngine.playCachedImmediate(cached)
                enterMediaHold("tier0-cache '${cached.title}'", deferSpotter = true)
                HotPath.noteHit()
                return@Runnable
            }
            if (coldSongQuery != null) {
                consumedWordCount = words.size
                Log.i(TAG, "PLAY-COLD '$coldSongQuery'")
                enterMediaHold("saavn '$coldSongQuery'", deferSpotter = true)
                execPool.execute { FastMusicEngine.playQuery(applicationContext, coldSongQuery) }
                return@Runnable
            }
            val stop = seg == "stop" || seg == "cancel"
            val hot = hit != null || plan != null || reflex != null
            if (!hot && !stop) return@Runnable
            val t0 = SystemClock.elapsedRealtimeNanos()
            when {
                hit != null -> fireTwoStepHit(hit, seg, words.size, t0, isPartial)
                plan != null -> {
                    consumedWordCount = words.size
                    Log.i(TAG, "HOT-CHAIN '$seg' ${plan.head}")
                    if (plan.head.any { it.startsWith("Q:brave youtube|") }) enterMediaHold("play-rule '$seg'", deferSpotter = true)
                    execPool.execute { kotlinx.coroutines.runBlocking { LocalChainPlanner.execute(plan.head) } }
                }
                reflex != null -> tryFireHotDomReflex(seg, seg, words.size, t0, !isPartial, appHint)
                else -> {
                    if (isPartial) {
                        partialHandled = true
                        listeningNow = false
                        runCatching { recognizer?.cancel() }
                        scheduleRestart(20L)
                    }
                }
            }
        }
        lastUnmatchedPartialNorm = seg
        unmatchedStableRunnable = r
        if (waitMs == 0L) r.run() else mainHandler.postDelayed(r, waitMs)
    }

    private fun tryFireHotDomReflex(
        segment: String,
        primary: String,
        wordsSize: Int,
        tEntryNs: Long,
        allowFuzzy: Boolean,
        contextAppHint: String = ""
    ): Boolean {
        val action = HotDomReflex.matchAction(segment, allowFuzzy = allowFuzzy, contextAppHint = contextAppHint) ?: return false
        cancelPendingPrefix()
        cancelUnmatchedFastTrigger()

        val (key, cooldownMs, cmdLabel, verb, detailTag) = when (action) {
            is HotDomReflex.ReflexAction.TapDom -> {
                val el = action.match.element
                listOf("hotdom:${el.cx}:${el.cy}:${action.match.query}", DUPLICATE_COOLDOWN_MS, el.shortCode, "TAP", el.codeName)
            }
            is HotDomReflex.ReflexAction.Scroll ->
                listOf("hotnav:scroll:${action.swipeDir}", 360L, action.label, "SCROLL", action.swipeDir)
            is HotDomReflex.ReflexAction.GlobalNav ->
                listOf("hotnav:global:${action.actionId}", 380L, action.label, "NAV", action.label)
            is HotDomReflex.ReflexAction.HardwareControl -> {
                val cd = when (action.op) {
                    SystemOp.VOLUME_UP, SystemOp.VOLUME_DOWN, SystemOp.BRIGHTNESS_UP, SystemOp.BRIGHTNESS_DOWN -> 260L
                    SystemOp.MEDIA_NEXT, SystemOp.MEDIA_PREVIOUS -> 450L
                    else -> 650L
                }
                listOf("hotctrl:${action.op.name}:${action.target}:${action.value}", cd, action.label, "CTRL", action.op.name)
            }
            is HotDomReflex.ReflexAction.ClipboardOp ->
                listOf("hotclip:${action.op}", 550L, action.label, "CLIP", action.op)
            is HotDomReflex.ReflexAction.WriteOrSearch ->
                listOf("hotwrite:${action.appHint}:${action.text}:${action.isSearch}", DUPLICATE_COOLDOWN_MS, action.label, if (action.isSearch) "SEARCH" else "TYPE", action.text)
            is HotDomReflex.ReflexAction.TypeText ->
                listOf("hottype:${action.text}:${action.submit}", DUPLICATE_COOLDOWN_MS, "Type(${action.text.take(18)})", "TYPE", action.text)
            HotDomReflex.ReflexAction.ClearText ->
                listOf("hotclear", 500L, "Clear text", "CLEAR", "clear")
            HotDomReflex.ReflexAction.PressEnter ->
                listOf("hotenter", 450L, "Enter", "KEY", "enter")
            HotDomReflex.ReflexAction.Backspace ->
                listOf("hotbs", 260L, "Backspace", "KEY", "backspace")
        }.let { FiveTuple(it[0] as String, it[1] as Long, it[2] as String, it[3] as String, it[4] as String) }

        val now = SystemClock.elapsedRealtime()
        if (key == lastFireKey && now - lastFireAtMs < cooldownMs) {
            consumedWordCount = wordsSize
            return true
        }

        lastFireKey = key
        lastFireAtMs = now
        lastExecutedTaskPhrase = primary
        lastExecutedTaskAtMs = now
        consumedWordCount = wordsSize
        val cursorSnapshot = consumedWordCount

        val tMatchDoneNs = SystemClock.elapsedRealtimeNanos()
        val matchUs = ((tMatchDoneNs - tEntryNs) / 1000L).coerceAtLeast(1L)

        execPool.execute {
            val tExecStartNs = SystemClock.elapsedRealtimeNanos()
            val queueDelayUs = ((tExecStartNs - tMatchDoneNs) / 1000L).coerceAtLeast(0L)
            val (ok, method) = when (action) {
                is HotDomReflex.ReflexAction.TapDom ->
                    FastAccessibilityActuator.executeDomElementReflex(action.match.element)
                is HotDomReflex.ReflexAction.Scroll ->
                    FastAccessibilityActuator.executeScrollReflex(action.swipeDir, action.label)
                is HotDomReflex.ReflexAction.GlobalNav ->
                    FastAccessibilityActuator.executeGlobalNavReflex(action.actionId, action.label)
                is HotDomReflex.ReflexAction.HardwareControl ->
                    FastAccessibilityActuator.executeHardwareControlReflex(
                        applicationContext, action.op, action.target, action.value, action.label
                    )
                is HotDomReflex.ReflexAction.ClipboardOp ->
                    FastAccessibilityActuator.executeClipboardReflex(action.op, action.label)
                is HotDomReflex.ReflexAction.WriteOrSearch ->
                    FastAccessibilityActuator.executeWriteOrSearchHotCache(
                        applicationContext, action.appHint, action.text, action.isSearch, action.submit
                    )
                is HotDomReflex.ReflexAction.TypeText ->
                    FastAccessibilityActuator.executeTypeTextReflex(action.text, action.submit)
                HotDomReflex.ReflexAction.ClearText ->
                    FastAccessibilityActuator.executeClearTextReflex()
                HotDomReflex.ReflexAction.PressEnter ->
                    FastAccessibilityActuator.executePressEnterReflex()
                HotDomReflex.ReflexAction.Backspace ->
                    FastAccessibilityActuator.executeBackspaceReflex()
            }
            val execMs = ((SystemClock.elapsedRealtimeNanos() - tExecStartNs) / 1_000_000L).coerceAtLeast(1L)
            val totalUs = ((SystemClock.elapsedRealtimeNanos() - tEntryNs) / 1000L).coerceAtLeast(1L)
            val status = if (ok) "OK" else "FAIL"
            lastExecution = "$status [$method, ${execMs}ms | match ${matchUs}us] $cmdLabel"
            Log.i(TAG, "HOT-REFLEX [q=${queueDelayUs}us match=${matchUs}us exec=${execMs}ms total=${totalUs}us] $cmdLabel ($method)")
            execSeq.incrementAndGet()
            notifyUi(force = true)

        }
        HotPath.noteHit()
        notifyUi(force = true)
        return true
    }

    private data class FiveTuple(
        val key: String,
        val cooldownMs: Long,
        val cmdLabel: String,
        val verb: String,
        val detailTag: String
    )

    private fun fireTwoStepHit(
        hit: TwoStepVoiceMatch,
        primary: String,
        wordsSize: Int,
        tEntryNs: Long,
        isPartial: Boolean
    ) {
        val key = "${hit.item.id}:${hit.turnOnOrOpen}"
        val now = SystemClock.elapsedRealtime()
        if (key == lastFireKey && now - lastFireAtMs < DUPLICATE_COOLDOWN_MS) {
            consumedWordCount = wordsSize
            return
        }

        lastFireKey = key
        lastFireAtMs = now
        lastExecutedTaskPhrase = hit.matchedPhrase
        lastExecutedTaskAtMs = now
        consumedWordCount = wordsSize
        lastConsumedTwoStep = hit
        val cursorSnapshot = consumedWordCount

        val tMatchDoneNs = SystemClock.elapsedRealtimeNanos()
        val matchUs = ((tMatchDoneNs - tEntryNs) / 1000L).coerceAtLeast(1L)
        val verb = if (hit.item.kind == TwoStepKind.ON_OFF) {
            if (hit.turnOnOrOpen) "ON" else "OFF"
        } else {
            if (hit.turnOnOrOpen) "OPEN" else "CLOSE"
        }

        execPool.execute {
            val tExecStartNs = SystemClock.elapsedRealtimeNanos()
            val queueDelayUs = ((tExecStartNs - tMatchDoneNs) / 1000L).coerceAtLeast(0L)
            val res = TwoStepCommands.execute(applicationContext, hit.item, hit.turnOnOrOpen)
            val totalUs = ((SystemClock.elapsedRealtimeNanos() - tEntryNs) / 1000L).coerceAtLeast(1L)
            val status = if (res.ok) "OK" else "FAIL"
            lastExecution = "$status [${res.method}, ${res.latencyMs}ms | match ${matchUs}us] ${hit.item.name} $verb -> ${res.detail}"
            Log.i(TAG, "HOT [q=${queueDelayUs}us match=${matchUs}us exec=${res.latencyMs}ms total=${totalUs}us] ${hit.item.name} $verb")
            execSeq.incrementAndGet()
            notifyUi()

        }
        HotPath.noteHit()
        TeachOverlayController.flashFastestTask("${hit.item.name} $verb", "Saved 2-step · ${matchUs}us")
        Log.i(TAG, "O(1) MATCH [${matchUs}us] -> ${hit.item.name} $verb (heard='${hit.matchedPhrase}', stream kept live)")
        notifyUi(force = true)
        if ((!KEEP_STREAM_LIVE || consumedWordCount >= STREAM_RESET_WORDS) && isPartial && recognizer != null && !destroyed) {
            partialHandled = true
            listeningNow = false
            consumedWordCount = 0
            runCatching { recognizer?.cancel() }
            scheduleRestart(60L)
        }
    }

    private val recListener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {
            lastError = ""
            consumedWordCount = 0
            if (loggedReadyForProfile != profileIdx) {
                loggedReadyForProfile = profileIdx
                Log.i(TAG, "MIC LIVE & READY (${currentProfile().label}) — 0ms continuous stream active")
            }
            notifyUi()
        }

        override fun onBeginningOfSpeech() {
            HotPath.arm(applicationContext, execPool)
            FastMusicEngine.warmAudioHal()
        }
        override fun onRmsChanged(rmsdB: Float) {
            VoiceLevelBus.pushRmsDb(rmsdB)
            TeachOverlayController.pushAudioLevel(((rmsdB + 2f) / 12f).coerceIn(0f, 1f))
        }
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {
            listeningNow = false
        }

        override fun onPartialResults(partialResults: Bundle?) {
            if (partialHandled) return
            val list = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION) ?: return
            if (list.isNotEmpty()) handleHypotheses(list, isPartial = true)
        }

        override fun onResults(results: Bundle?) {
            listeningNow = false
            cancelUnmatchedFastTrigger()
            cancelGuidedFastTrigger()
            if (partialHandled || liveMicPaused) return
            val list = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            if (!list.isNullOrEmpty()) handleHypotheses(list, isPartial = false)
            consumedWordCount = 0
            lastConsumedTwoStep = null
            if (!liveMicPaused) scheduleRestart(15L)
        }

        override fun onError(error: Int) {
            listeningNow = false
            if (partialHandled) return
            consumedWordCount = 0
            if (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
                scheduleRestart(25L)
                return
            }

            val prof = currentProfile()
            Log.w(TAG, "SpeechRecognizer error=$error on ${prof.label}")

            if (error == 12 || error == 13 || error == 14) {
                if (prof.onDevice && !modelDownloadRequested && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    modelDownloadRequested = true
                    runCatching {
                        recognizer?.triggerModelDownload(buildRecognitionIntent(prof))
                    }
                }
                if (profileIdx < profiles.lastIndex) {
                    profileIdx++
                    destroyRecognizer()
                    scheduleRestart(150L)
                    return
                }
            }

            if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY || error == SpeechRecognizer.ERROR_AUDIO) {
                destroyRecognizer()
                scheduleRestart(450L)
                return
            }

            lastError = "SR err $error"
            notifyUi()
            destroyRecognizer()
            scheduleRestart(800L)
        }

        override fun onEvent(eventType: Int, params: Bundle?) {}
    }
}
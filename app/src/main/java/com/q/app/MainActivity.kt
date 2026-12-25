package com.q.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.net.http.SslError
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.InputType
import android.text.TextUtils
import android.util.Base64
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONTokener
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs

class MainActivity : Activity() {

    companion object {
        private const val PREFS_NAME = "q_cutter_workspace_v1"
        private const val KEY_TOP_URL = "top_url"
        private const val KEY_TOP_ZOOM = "top_zoom_pct"
        private const val DEFAULT_TOP_URL = "https://fftbot-8edi.onrender.com/"

        const val DEFAULT_LIVE_MODEL = Gemini4LiveConfig.DEFAULT_MODEL

        private const val MIN_ZOOM_PCT = 40
        private const val MAX_ZOOM_PCT = 200
        private const val REQ_RECORD_AUDIO = 401

        @Volatile var isIdeModeActive: Boolean = false
            private set

        private val REPO_PALETTE = intArrayOf(
            Color.parseColor("#FF6B6B"),
            Color.parseColor("#FF9F43"),
            Color.parseColor("#FECA57"),
            Color.parseColor("#1DD1A1"),
            Color.parseColor("#48DBFB"),
            Color.parseColor("#54A0FF"),
            Color.parseColor("#A29BFE"),
            Color.parseColor("#F78FB3")
        )
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var isIdeMode = false
    private var topWebLoaded = false
    private var cachedRepoList: List<GitHubRepoEngine.RepoEntry> = emptyList()

    private lateinit var stageBox: FrameLayout
    private lateinit var normalStage: LinearLayout
    private lateinit var normalStatusBadge: TextView
    private lateinit var normalHeardText: TextView
    private lateinit var normalResultText: TextView
    private lateinit var normalMicToggleBtn: TextView

    private lateinit var globalBar: LinearLayout
    private lateinit var btnModeToggle: TextView
    private lateinit var normalBarGroup: LinearLayout
    private lateinit var normalBarTicker: TextView
    private lateinit var ideBarGroup: LinearLayout
    private lateinit var repoTabsRow: LinearLayout
    private lateinit var globalAiBtn: TextView
    private lateinit var fomoJumpBtn: TextView
    private lateinit var ideReposRow: android.widget.HorizontalScrollView
    private lateinit var bottomControlsRow: LinearLayout
    private lateinit var repoEndDivider: View
    private lateinit var eyeBtn: TextView
    private lateinit var globalMicBtn: TextView
    private var lastGlobalBarW = 0
    private var dp = 1f
    private var topZoomPct = 100

    private var micMode = false
    private var liveVoice: GeminiLiveVoice? = null
    private var topHadError = false
    @Volatile private var tickChartNormRects: List<RectF> = emptyList()
    @Volatile private var jsTouchInTickChart: Boolean = false
    private var flashHideRunnable: Runnable? = null
    private var topStatusHideRunnable: Runnable? = null
    private var autoTestRx: BroadcastReceiver? = null

    private lateinit var topWebView: WebView
    private lateinit var claudePane: QMiniClaudePane
    private lateinit var topStatusPill: TextView
    private lateinit var loopFill: View

    private lateinit var flashLayer: FrameLayout
    private lateinit var flashBox: LinearLayout
    private lateinit var flashTitle: TextView
    private lateinit var flashSub: TextView
    private var pausedTheme: Int? = null

    private fun themeSignature(): Int = with(com.q.app.projectq.QHotTheme) {
        listOf(bg, surface, rowAlt, accent, green, offBg, warn, danger, textPri, textSec, cardStroke,
            orbAccent, orbCoreLight, orbCoreMid, orbCoreDeep, orbHalo).hashCode()
    }

    private val hotThemeListener: (Boolean) -> Unit = { layoutChanged ->
        runOnUiThread {
            if (layoutChanged && !isFinishing && !isDestroyed) {
                window.decorView.post { recreate() }
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
    @Suppress("DEPRECATION")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        QKey.load(applicationContext)
        com.q.app.projectq.QHotTheme.init(applicationContext)
        dp = resources.displayMetrics.density

        window.statusBarColor = Color.parseColor("#000000")
        window.navigationBarColor = Color.parseColor("#000000")
        WebView.setWebContentsDebuggingEnabled(true)

        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        topZoomPct = prefs.getInt(KEY_TOP_ZOOM, 100).coerceIn(MIN_ZOOM_PCT, MAX_ZOOM_PCT)

        val rawTopUrl = prefs.getString(KEY_TOP_URL, DEFAULT_TOP_URL) ?: DEFAULT_TOP_URL
        val savedTopUrl = if (rawTopUrl.isBlank() || rawTopUrl.contains("fftbot-ofa6", true) || rawTopUrl.contains("drvbot-bridge", true)) {
            prefs.edit().putString(KEY_TOP_URL, DEFAULT_TOP_URL).apply()
            DEFAULT_TOP_URL
        } else {
            rawTopUrl
        }

        val root = FrameLayout(this).apply {
            setBackgroundColor(com.q.app.projectq.QHotTheme.bg)
            fitsSystemWindows = true
        }

        val shellCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        root.addView(shellCol)

        stageBox = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#000000"))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }
        shellCol.addView(stageBox)

        // 1. Repo Preview WebView (visible in IDE mode)
        topWebView = WebView(this).apply {
            setBackgroundColor(Color.parseColor("#000000"))
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            configureWebView(this)
            attachReflowPinchZoom(this)
        }
        stageBox.addView(topWebView)

        // 1A. Bare-Metal NORMAL Mode Stage (default on app open, zero startup prompt)
        normalStage = buildNormalModeStage()
        stageBox.addView(normalStage)

        // 1B. Hidden Universal AI Pane (toggled inside stageBox so Global Bar stays accessible)
        claudePane = QMiniClaudePane(
            activity = this,
            dp = dp,
            onVisibilityChanged = { visible ->
                syncPaneToggleBtn(visible)
                syncGlobalBarState()
            },
            onToggleMic = { toggleGeminiVoice() },
            onOpenMenu = { showQuickMenuDialog() },
            initialZoomPct = topZoomPct,
            onZoomChanged = { pct, persist, notifyResize ->
                applyReflowZoom(pct, persist = persist, notifyResize = notifyResize, syncAi = false)
                flash(
                    "ZOOM $pct%",
                    if (persist) (if (pct == 100) "Default fit" else "Synced Main + AI") else "",
                    "cyan",
                    durationMs = if (persist) 800L else 500L
                )
            }
        )
        stageBox.addView(claudePane.rootView)

        // 2. Hidden compatibility strip for PatchOrchestrator
        val loopStrip = FrameLayout(this).apply {
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, 1)
        }
        loopFill = View(this).apply {
            layoutParams = FrameLayout.LayoutParams(0, 1)
        }
        loopStrip.addView(loopFill)
        stageBox.addView(loopStrip)

        // 3. Auto-hiding Top Status Pill
        topStatusPill = TextView(this).apply {
            text = "NORMAL MODE ARMED"
            textSize = 10f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#00FF85"))
            background = roundedBg("#DD050814", "#00FF85", 99f)
            setPadding(px(12), px(4), px(12), px(4))
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL
            ).apply {
                topMargin = px(12)
                marginStart = px(10)
                marginEnd = px(10)
            }
            setOnClickListener { showTopUrlDialog() }
            setOnLongClickListener {
                showQuickMenuDialog()
                true
            }
        }
        stageBox.addView(topStatusPill)

        // 4. Live Gemini Brain Data-Point HUD Pill (top-left of stage)
        GeminiBrainInspector.attachHud(this, stageBox, dp) { onDone ->
            Thread {
                val web = captureWebViewDomBlocking()
                if (web.isNotBlank()) GeminiBrainInspector.onWebDomCaptured(web)
                val a11y = runCatching { HawkeyeDomCache.scrapeFullDom(maxElements = 100, buildDump = true) }.getOrNull()
                if (a11y != null) GeminiBrainInspector.onA11yCaptured(a11y)
                onDone()
            }.start()
        }

        // 5. Native Global Control Bar (docked permanently at bottom: [NORMAL | IDE] + Repo Tabs + Eye + AI + MIC + Menu)
        globalBar = buildGlobalControlBar()
        shellCol.addView(globalBar)

        // 6. Non-Blocking Top Flash Pill
        flashLayer = FrameLayout(this).apply {
            visibility = View.GONE
            isClickable = false
            isFocusable = false
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        flashBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(px(16), px(7), px(16), px(7))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL
            ).apply {
                topMargin = px(38)
            }
        }
        flashTitle = TextView(this).apply {
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
        }
        flashSub = TextView(this).apply {
            textSize = 10f
            setTextColor(Color.parseColor("#E2E8F0"))
            gravity = Gravity.CENTER
        }
        flashBox.addView(flashTitle)
        flashBox.addView(flashSub)
        flashLayer.addView(flashBox)
        stageBox.addView(flashLayer)

        // 7. 4-Edge Third Eye Segmented Perimeter wrapping the whole screen
        ThirdEyeLoopController.attach(this, root, dp)

        PatchOrchestrator.attach(
            activity = this,
            topWebView = topWebView,
            bottomWebView = null,
            loopFill = loopFill,
            barPrompt = null,
            btnPayload = null,
            dp = dp,
            onFlash = { t, s, c ->
                flash(t, s, c)
                syncPerimeterFromFlash(t, s, c)
            }
        )
        PatchOrchestrator.onActiveRepoChanged = {
            renderRepoTabs()
            syncGlobalBarState()
        }
        HawkeyeEngine.attachActivity(this) { _, _ -> }
        claudePane.start()
        PatchOrchestrator.attachClaudePane { claudePane.currentWebView() }

        setContentView(root)

        // Listen to live offline FastVoice updates for Normal mode UI
        com.q.app.fastvoice.FastVoiceService.onUiUpdate = {
            mainHandler.post { updateNormalVoiceUi() }
        }

        // Warm cached repo list & refresh from GitHub in background
        cachedRepoList = GitHubRepoEngine.getCachedRepos(this)
        renderRepoTabs()
        refreshGitHubRepoTabsAsync(silent = true)

        // Default startup mode = NORMAL (QFomo bare-metal armed, zero startup prompt, zero mic conflict)
        setAppMode(ide = false, silent = true)
        syncMicBtn()
        Thread({
            runCatching { com.q.app.fastvoice.CommandRegistry.init(applicationContext) }
            if (!isIdeModeActive) {
                runCatching { com.q.app.fastvoice.FastVoiceService.startSafely(applicationContext) }
            }
            mainHandler.post { updateNormalVoiceUi() }
        }, "QFomoWarm").start()

        val rx = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                val cmd = intent?.getStringExtra("cmd").orEmpty()
                runOnUiThread {
                    when (cmd) {
                        "init" -> PatchOrchestrator.triggerAutoInit()
                        "prompt" -> {
                            val txt = intent?.getStringExtra("text").orEmpty().trim()
                            if (txt.isNotEmpty()) PatchOrchestrator.triggerAutoPrompt(txt)
                        }
                        "brain" -> GeminiBrainInspector.showInspectorDialog(this@MainActivity)
                        "preview_ok" -> ThirdEyeLoopController.runPreview(-1)
                        "preview_err" -> {
                            val st = intent?.getIntExtra("stage", 2) ?: 2
                            ThirdEyeLoopController.runPreview(st)
                        }
                        "mode_ide" -> setAppMode(ide = true)
                        "mode_norm" -> setAppMode(ide = false)
                        "switch_repo" -> {
                            val r = intent?.getStringExtra("repo").orEmpty().trim()
                            if (r.isNotEmpty()) {
                                if (!isIdeMode) setAppMode(ide = true, silent = true)
                                topWebLoaded = true
                                PatchOrchestrator.switchActiveRepo(r)
                                renderRepoTabs()
                            }
                        }
                        "ota_kick" -> com.q.app.projectq.QAutoUpdater.kickNow(applicationContext)
                        "ota_status" -> {
                            val (vc, vn) = com.q.app.projectq.QAutoUpdater.getInstalledVersion(applicationContext)
                            android.util.Log.i(
                                "Q_OTA_STATE",
                                "verCode=$vc|verName=$vn|shizuku=${com.q.app.fastvoice.ShizukuShell.isReady()}|themeBg=${com.q.app.projectq.QHotTheme.bgHex()}|uiRules=${com.q.app.projectq.QHotUi.activeRuleCount()}"
                            )
                        }
                        "dump_state" -> {
                            val names = cachedRepoList.joinToString(",") { it.name }
                            android.util.Log.i(
                                "Q_STATE",
                                "ide=$isIdeMode|activeRepo=${PatchOrchestrator.getActiveRepo()}|fv=${com.q.app.fastvoice.FastVoiceService.isRunning}|aiVis=${if (::claudePane.isInitialized) claudePane.isVisible() else false}|repoCount=${cachedRepoList.size}|repos=$names"
                            )
                        }
                    }
                }
            }
        }
        autoTestRx = rx
        val filter = IntentFilter("com.q.app.AUTO_TEST")
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(rx, filter, Context.RECEIVER_EXPORTED)
        } else {
            registerReceiver(rx, filter)
        }

        com.q.app.projectq.QHotUi.attach(this)
        com.q.app.projectq.QAutoUpdater.start(applicationContext)
        if (intent?.getBooleanExtra("ota_reopened", false) == true) {
            com.q.app.projectq.QAutoUpdater.notifyReopened(applicationContext)
        }

        // Defer loading IDE WebView until IDE mode is selected so NORMAL mode launches bare-metal
        if (isIdeMode) {
            topWebLoaded = true
            showTopStatus("LOADING ${shortHost(savedTopUrl)}...", isError = false, autoHideMs = 0L)
            hardLoadTopUrl(savedTopUrl)
        }
    }

    private fun buildNormalModeStage(): LinearLayout {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(com.q.app.projectq.QHotTheme.bg)
            setPadding(px(20), px(28), px(20), px(20))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }

        val title = TextView(this).apply {
            text = "Q · NORMAL MODE"
            textSize = 20f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#00FF85"))
            gravity = Gravity.CENTER
        }
        box.addView(title)

        normalStatusBadge = TextView(this).apply {
            text = "BARE-METAL OFFLINE VOICE ARMED"
            textSize = 10f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#000432"))
            background = roundedBg("#00FF85", "#00FF85", 99f)
            setPadding(px(12), px(4), px(12), px(4))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = px(10) }
        }
        box.addView(normalStatusBadge)

        val feedCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg("#0B1045", "#1E2A78", 12f)
            setPadding(px(14), px(12), px(14), px(12))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = px(20) }
        }
        normalHeardText = TextView(this).apply {
            text = "Heard: (listening...)"
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor("#EEF4FF"))
        }
        normalResultText = TextView(this).apply {
            text = "Say any command (e.g. 'flash on', 'open camera', 'play <song>')"
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor("#93A6C8"))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = px(6) }
        }
        feedCard.addView(normalHeardText)
        feedCard.addView(normalResultText)
        box.addView(feedCard)

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = px(18) }
        }

        val btnDash = TextView(this).apply {
            text = "⚡ FOMO DASHBOARD & TASKS"
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#000432"))
            background = roundedBg("#00F5D4", "#00F5D4", 10f)
            gravity = Gravity.CENTER
            setPadding(px(14), px(11), px(14), px(11))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.3f).apply {
                marginEnd = px(8)
            }
            setOnClickListener {
                startActivity(Intent(this@MainActivity, FomoActivity::class.java))
            }
        }
        btnRow.addView(btnDash)

        normalMicToggleBtn = TextView(this).apply {
            text = "🎙 VOICE: ON"
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#00FF85"))
            background = roundedBg("#0B1045", "#00FF85", 10f)
            gravity = Gravity.CENTER
            setPadding(px(12), px(11), px(12), px(11))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                if (com.q.app.fastvoice.FastVoiceService.isRunning) {
                    com.q.app.fastvoice.FastVoiceService.stop(this@MainActivity)
                    flash("FASTVOICE OFF", "Offline mic paused", "amber")
                } else {
                    com.q.app.fastvoice.FastVoiceService.startSafely(this@MainActivity)
                    flash("FASTVOICE ON", "Offline bare-metal armed", "green")
                }
                mainHandler.postDelayed({ updateNormalVoiceUi() }, 200L)
            }
        }
        btnRow.addView(normalMicToggleBtn)
        box.addView(btnRow)

        val hint = TextView(this).apply {
            text = "Tap IDE in the bottom Global Control Bar anytime to switch to multi-repo patching (auto-disables Normal mic)."
            textSize = 10f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor("#64748B"))
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = px(18) }
        }
        box.addView(hint)
        return box
    }

    private data class GlobalBarMetrics(
        val rowH: Int,
        val padV: Int,
        val gap: Int,
        val divH: Int,
        val repoBtnW: Int,
        val ctrlBtnW: Int,
        val normalBtnW: Int,
        val scale: Float
    )

    private fun computeGlobalBarMetrics(repoCount: Int = 0): GlobalBarMetrics {
        val screenW = if (::globalBar.isInitialized && globalBar.width > 0) {
            globalBar.width
        } else {
            resources.displayMetrics.widthPixels
        }.coerceAtLeast(px(300))
        val s = (topZoomPct / 100f).coerceIn(0.65f, 1.50f)
        val rowH = (34f * dp * s).toInt().coerceIn(px(24), px(48))
        val padV = (2f * dp * s).toInt().coerceAtLeast(1)
        val gap = (2f * dp * s).toInt().coerceAtLeast(1)
        val divH = (2f * dp * s).toInt().coerceIn(px(1), px(3))

        val availW = (screenW - gap * 2).coerceAtLeast(px(240))
        // Row 2: 4 equal non-repo control buttons spanning the full screen width
        val ctrlBtnW = ((availW - gap * 3) / 4).coerceAtLeast(px(36))
        val normalBtnW = (ctrlBtnW * 0.52f).toInt().coerceIn(px(46), px(110))

        // Row 1: all visible repo buttons equal width across the full screen (scroll fallback only if >14 repos)
        val count = when {
            repoCount > 0 -> repoCount
            ::repoTabsRow.isInitialized && repoTabsRow.childCount > 0 -> {
                var c = 0
                for (i in 0 until repoTabsRow.childCount) {
                    if (repoTabsRow.getChildAt(i).tag == "repo_tab") c++
                }
                c.coerceAtLeast(1)
            }
            cachedRepoList.isNotEmpty() -> cachedRepoList.size
            else -> 1
        }
        val minRepoW = px(28)
        val repoBtnW = ((availW - gap * (count - 1)) / count).coerceAtLeast(minRepoW)
        return GlobalBarMetrics(rowH, padV, gap, divH, repoBtnW, ctrlBtnW, normalBtnW, s)
    }

    private fun styleUniformBarTextBtn(tv: TextView, m: GlobalBarMetrics) {
        tv.isSingleLine = true
        tv.maxLines = 1
        tv.ellipsize = TextUtils.TruncateAt.END
        tv.gravity = Gravity.CENTER
        tv.setPadding(px(2), 0, px(2), 0)
        val maxSp = (10f * m.scale).toInt().coerceIn(7, 13)
        if (Build.VERSION.SDK_INT >= 26) {
            tv.setAutoSizeTextTypeUniformWithConfiguration(
                6,
                maxSp.coerceAtLeast(7),
                1,
                android.util.TypedValue.COMPLEX_UNIT_SP
            )
        } else {
            tv.textSize = (9.5f * m.scale).coerceIn(7f, 12f)
        }
    }

    private fun applyGlobalBarZoom() {
        if (!::globalBar.isInitialized) return
        val m = computeGlobalBarMetrics()

        // Row 1 (Top): Repos row
        if (::ideReposRow.isInitialized) {
            ideReposRow.setPadding(0, m.padV, 0, m.padV)
            (ideReposRow.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
                lp.height = m.rowH + m.padV * 2
                ideReposRow.layoutParams = lp
            }
        }
        if (::repoTabsRow.isInitialized) {
            repoTabsRow.setPadding(m.gap, 0, m.gap, 0)
            var tabCount = 0
            for (i in 0 until repoTabsRow.childCount) {
                if (repoTabsRow.getChildAt(i).tag == "repo_tab") tabCount++
            }
            var seen = 0
            for (i in 0 until repoTabsRow.childCount) {
                val child = repoTabsRow.getChildAt(i) as? TextView ?: continue
                if (child.tag == "repo_tab") {
                    seen++
                    styleUniformBarTextBtn(child, m)
                    (child.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
                        lp.width = m.repoBtnW
                        lp.height = m.rowH
                        lp.marginEnd = if (seen == tabCount) 0 else m.gap
                        child.layoutParams = lp
                    }
                }
            }
        }

        // Divider between Row 1 (repos) and Row 2 (controls)
        if (::repoEndDivider.isInitialized) {
            (repoEndDivider.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
                lp.width = LinearLayout.LayoutParams.MATCH_PARENT
                lp.height = m.divH
                repoEndDivider.layoutParams = lp
            }
        }

        // Row 2 (Bottom): Non-repo controls row
        if (::bottomControlsRow.isInitialized) {
            bottomControlsRow.setPadding(m.gap, m.padV, m.gap, m.padV)
            (bottomControlsRow.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
                lp.height = m.rowH + m.padV * 2
                bottomControlsRow.layoutParams = lp
            }
        }

        if (::normalBarTicker.isInitialized) {
            normalBarTicker.textSize = (10f * m.scale).coerceIn(8f, 13f)
        }

        val iconSp = (13f * m.scale).coerceIn(9f, 18f)
        if (::eyeBtn.isInitialized) {
            eyeBtn.textSize = iconSp
            eyeBtn.setPadding(0, 0, 0, 0)
            (eyeBtn.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
                lp.width = m.ctrlBtnW
                lp.height = m.rowH
                lp.marginStart = 0
                eyeBtn.layoutParams = lp
            }
        }
        if (::globalAiBtn.isInitialized) {
            styleUniformBarTextBtn(globalAiBtn, m)
            (globalAiBtn.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
                lp.width = m.ctrlBtnW
                lp.height = m.rowH
                lp.marginStart = m.gap
                globalAiBtn.layoutParams = lp
            }
        }
        if (::globalMicBtn.isInitialized) {
            globalMicBtn.textSize = iconSp
            globalMicBtn.setPadding(0, 0, 0, 0)
            (globalMicBtn.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
                lp.width = m.ctrlBtnW
                lp.height = m.rowH
                lp.marginStart = m.gap
                globalMicBtn.layoutParams = lp
            }
        }
        if (::btnModeToggle.isInitialized) {
            styleUniformBarTextBtn(btnModeToggle, m)
            (btnModeToggle.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
                lp.width = if (isIdeMode) m.ctrlBtnW else m.normalBtnW
                lp.height = m.rowH
                lp.marginStart = m.gap
                btnModeToggle.layoutParams = lp
            }
        }
        if (::fomoJumpBtn.isInitialized) {
            styleUniformBarTextBtn(fomoJumpBtn, m)
            (fomoJumpBtn.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
                lp.width = m.normalBtnW
                lp.height = m.rowH
                lp.marginStart = m.gap
                fomoJumpBtn.layoutParams = lp
            }
        }
    }

    private fun buildGlobalControlBar(): LinearLayout {
        val m = computeGlobalBarMetrics()
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(com.q.app.projectq.QHotTheme.bg)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        // ROW 1 (ABOVE): All repo buttons full-width, uniform size (shown in IDE mode)
        ideReposRow = android.widget.HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            isFillViewport = true
            visibility = View.GONE
            setPadding(0, m.padV, 0, m.padV)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                m.rowH + m.padV * 2
            )
        }
        repoTabsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(m.gap, 0, m.gap, 0)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        ideReposRow.addView(repoTabsRow)
        bar.addView(ideReposRow)

        // Clear horizontal boundary between Row 1 (repos) and Row 2 (global controls)
        repoEndDivider = View(this).apply {
            contentDescription = "Repos Row Divider"
            visibility = View.GONE
            setBackgroundColor(com.q.app.projectq.QHotTheme.accent)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                m.divH
            )
        }
        bar.addView(repoEndDivider)

        // ROW 2 (BELOW): All non-repo global controls, uniform size
        bottomControlsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL or Gravity.CENTER_HORIZONTAL
            setPadding(m.gap, m.padV, m.gap, m.padV)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                m.rowH + m.padV * 2
            )
        }

        // NORMAL mode strip inside Row 2: live FastVoice status + FOMO jump button
        normalBarGroup = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
        }
        normalBarTicker = TextView(this).apply {
            text = "\u26A1 Bare-Metal Voice Ready"
            textSize = (10f * m.scale).coerceIn(8f, 13f)
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#EEF4FF"))
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER_VERTICAL
            setPadding(px(6), 0, px(6), 0)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
            setOnClickListener { startActivity(Intent(this@MainActivity, FomoActivity::class.java)) }
        }
        fomoJumpBtn = TextView(this).apply {
            text = "FOMO"
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#000432"))
            setBackgroundColor(Color.parseColor("#FFD166"))
            layoutParams = LinearLayout.LayoutParams(m.normalBtnW, m.rowH).apply { marginStart = m.gap }
            setOnClickListener { startActivity(Intent(this@MainActivity, FomoActivity::class.java)) }
        }
        styleUniformBarTextBtn(fomoJumpBtn, m)
        normalBarGroup.addView(normalBarTicker)
        normalBarGroup.addView(fomoJumpBtn)
        bottomControlsRow.addView(normalBarGroup)

        // IDE mode non-repo controls inside Row 2: [EYE] [AI/MAIN] [GLOBAL MIC] (+ [NORM] right next to it)
        ideBarGroup = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.MATCH_PARENT
            )
        }

        val iconSp = (13f * m.scale).coerceIn(9f, 18f)
        eyeBtn = TextView(this).apply {
            text = "\uD83D\uDC41"
            contentDescription = "Hide or Unhide Repos"
            textSize = iconSp
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#000432"))
            setBackgroundColor(Color.parseColor("#FFD166"))
            setPadding(0, 0, 0, 0)
            layoutParams = LinearLayout.LayoutParams(m.ctrlBtnW, m.rowH)
            setOnClickListener { showRepoVisibilityDialog() }
            setOnLongClickListener {
                PatchOrchestrator.showRepoPickerDialog(this@MainActivity)
                true
            }
        }
        ideBarGroup.addView(eyeBtn)

        globalAiBtn = TextView(this).apply {
            text = "AI"
            contentDescription = "Toggle AI Pane and Multi-Repo Main Page"
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#000432"))
            setBackgroundColor(Color.parseColor("#A29BFE"))
            layoutParams = LinearLayout.LayoutParams(m.ctrlBtnW, m.rowH).apply { marginStart = m.gap }
            setOnClickListener {
                if (::claudePane.isInitialized) claudePane.setPaneVisible(!claudePane.isVisible())
            }
            setOnLongClickListener {
                showQuickMenuDialog()
                true
            }
        }
        styleUniformBarTextBtn(globalAiBtn, m)
        ideBarGroup.addView(globalAiBtn)

        globalMicBtn = TextView(this).apply {
            text = "\uD83C\uDF99"
            contentDescription = "Global Patch Assist Mic"
            textSize = iconSp
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#000432"))
            setBackgroundColor(Color.parseColor("#FFF4E6"))
            setPadding(0, 0, 0, 0)
            layoutParams = LinearLayout.LayoutParams(m.ctrlBtnW, m.rowH).apply { marginStart = m.gap }
            setOnClickListener { toggleGeminiVoice() }
            setOnLongClickListener {
                showQuickMenuDialog()
                true
            }
        }
        ideBarGroup.addView(globalMicBtn)

        bottomControlsRow.addView(ideBarGroup)

        // Far-right single toggle: Normal <-> IDE (exact same size as row controls)
        btnModeToggle = TextView(this).apply {
            text = "IDE"
            contentDescription = "Toggle Normal and IDE Mode"
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(m.normalBtnW, m.rowH).apply { marginStart = m.gap }
            setOnClickListener { setAppMode(ide = !isIdeMode) }
        }
        styleUniformBarTextBtn(btnModeToggle, m)
        bottomControlsRow.addView(btnModeToggle)

        bar.addView(bottomControlsRow)

        bar.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
            if (v.width > 0 && v.width != lastGlobalBarW) {
                lastGlobalBarW = v.width
                v.post { applyGlobalBarZoom() }
            }
        }

        return bar
    }
    private fun setAppMode(ide: Boolean, silent: Boolean = false) {
        isIdeMode = ide
        isIdeModeActive = ide

        if (ide) {
            // IDE mode: auto-disable Normal offline voice so Gemini Live mic never conflicts
            runCatching { com.q.app.fastvoice.FastVoiceService.stop(this) }
            normalStage.visibility = View.GONE
            topWebView.visibility = View.VISIBLE
            normalBarGroup.visibility = View.GONE
            ideReposRow.visibility = View.VISIBLE
            repoEndDivider.visibility = View.VISIBLE
            ideBarGroup.visibility = View.VISIBLE
            if (!topWebLoaded) {
                topWebLoaded = true
                val url = PatchOrchestrator.getActivePreviewUrl()
                showTopStatus("LOADING ${PatchOrchestrator.getActiveRepo()}...", isError = false, autoHideMs = 0L)
                hardLoadTopUrl(url)
            }
            if (cachedRepoList.isEmpty()) refreshGitHubRepoTabsAsync(silent = true)
            renderRepoTabs()
            if (!silent) flash("IDE MODE", "Normal voice OFF · ${PatchOrchestrator.getActiveRepo()} armed", "cyan")
        } else {
            // NORMAL mode: stop Gemini Live mic & close AI pane, arm QFomo bare-metal voice
            runCatching { liveVoice?.stop() }
            if (::claudePane.isInitialized && claudePane.isVisible()) {
                claudePane.setPaneVisible(false)
            }
            topWebView.visibility = View.GONE
            topStatusPill.visibility = View.GONE
            normalStage.visibility = View.VISIBLE
            ideReposRow.visibility = View.GONE
            repoEndDivider.visibility = View.GONE
            ideBarGroup.visibility = View.GONE
            normalBarGroup.visibility = View.VISIBLE
            runCatching { com.q.app.fastvoice.FastVoiceService.startSafely(applicationContext) }
            mainHandler.postDelayed({ updateNormalVoiceUi() }, 250L)
            if (!silent) flash("NORMAL MODE", "Bare-metal FOMO voice armed", "green")
        }
        syncGlobalBarState()
        applyGlobalBarZoom()
    }

    private fun syncGlobalBarState() {
        if (!::btnModeToggle.isInitialized) return
        if (isIdeMode) {
            btnModeToggle.text = "NORM"
            btnModeToggle.contentDescription = "Switch to Normal Mode"
            btnModeToggle.setBackgroundColor(Color.parseColor("#00FF85"))
            btnModeToggle.setTextColor(Color.parseColor("#000432"))
        } else {
            btnModeToggle.text = "IDE"
            btnModeToggle.contentDescription = "Switch to IDE Mode"
            btnModeToggle.setBackgroundColor(Color.parseColor("#00F5D4"))
            btnModeToggle.setTextColor(Color.parseColor("#000432"))
        }
        if (::globalAiBtn.isInitialized) {
            val aiOpen = ::claudePane.isInitialized && claudePane.isVisible()
            globalAiBtn.text = if (aiOpen) "MAIN" else "AI"
            globalAiBtn.contentDescription = if (aiOpen) "Switch to Multi-Repo Main Page" else "Open AI Pane"
            globalAiBtn.setBackgroundColor(if (aiOpen) Color.parseColor("#FFFFFF") else Color.parseColor("#A29BFE"))
            globalAiBtn.setTextColor(Color.parseColor("#000432"))
        }
        if (::globalMicBtn.isInitialized) {
            if (micMode) {
                globalMicBtn.setBackgroundColor(Color.parseColor("#FF2E5B"))
                globalMicBtn.setTextColor(Color.parseColor("#FFFFFF"))
            } else {
                globalMicBtn.setBackgroundColor(Color.parseColor("#FFF4E6"))
                globalMicBtn.setTextColor(Color.parseColor("#000432"))
            }
        }
    }
    private fun updateNormalVoiceUi() {
        if (!::normalStatusBadge.isInitialized) return
        val running = com.q.app.fastvoice.FastVoiceService.isRunning
        val eng = com.q.app.fastvoice.FastVoiceService.engineLabel
        val heard = com.q.app.fastvoice.FastVoiceService.lastHeard
        val exec = com.q.app.fastvoice.FastVoiceService.lastExecution
        val err = com.q.app.fastvoice.FastVoiceService.lastError

        normalStatusBadge.text = if (running) "BARE-METAL ARMED ($eng)" else "OFFLINE VOICE STOPPED"
        normalStatusBadge.background = roundedBg(
            if (running) "#00FF85" else "#FFD166",
            if (running) "#00FF85" else "#FFD166",
            99f
        )
        normalHeardText.text = "Heard: $heard"
        normalResultText.text = if (err.isNotBlank()) "Err: $err" else exec
        normalMicToggleBtn.text = if (running) "🎙 VOICE: ON" else "🎙 VOICE: OFF"
        normalMicToggleBtn.setTextColor(Color.parseColor(if (running) "#00FF85" else "#FFD166"))
        normalMicToggleBtn.background = roundedBg("#0B1045", if (running) "#00FF85" else "#FFD166", 10f)
        normalBarTicker.text = if (running) "⚡ $heard" else "⏸ Voice paused (tap FOMO)"
    }

    private fun refreshGitHubRepoTabsAsync(silent: Boolean = false) {
        if (!silent) flash("SYNCING REPOS", "Fetching 888znq repositories...", "cyan")
        Thread({
            val list = runCatching { GitHubRepoEngine.listUserRepos(this) }
                .getOrElse { GitHubRepoEngine.getCachedRepos(this) }
            mainHandler.post {
                if (list.isNotEmpty()) {
                    cachedRepoList = list
                    renderRepoTabs()
                    if (!silent) flash("REPOS SYNCED", "${list.size} repositories loaded", "green")
                }
            }
        }, "QRepoSync").start()
    }

    private fun renderRepoTabs() {
        if (!::repoTabsRow.isInitialized) return
        repoTabsRow.removeAllViews()
        val activeKey = PatchOrchestrator.getActiveRepo()
        val hidden = GitHubRepoEngine.getHiddenRepoKeys(this)

        val entries = if (cachedRepoList.isNotEmpty()) {
            cachedRepoList
        } else {
            listOf(
                GitHubRepoEngine.RepoEntry("888znq/FFTBOT", "FFTBOT", "main", false, DevHubClient.FFTBOT_RENDER_URL, false),
                GitHubRepoEngine.RepoEntry("888znq/Q", "Q", "main", false, "", false)
            )
        }

        val visible = entries.filter { GitHubRepoEngine.shortRepoKey(it.fullName).lowercase() !in hidden }
        val m = computeGlobalBarMetrics(visible.size.coerceAtLeast(1))
        if (visible.isEmpty()) {
            val emptyLbl = TextView(this).apply {
                text = "Tap \uD83D\uDC41 to show repos"
                textSize = (10f * m.scale).coerceIn(8f, 13f)
                typeface = Typeface.MONOSPACE
                setTextColor(Color.parseColor("#FFD166"))
                gravity = Gravity.CENTER
                setPadding(px(8), 0, px(8), 0)
                setOnClickListener { showRepoVisibilityDialog() }
            }
            repoTabsRow.addView(emptyLbl)
            return
        }

        visible.forEachIndexed { idx, entry ->
            val key = GitHubRepoEngine.shortRepoKey(entry.fullName)
            val isCur = key.equals(activeKey, ignoreCase = true)
            val baseColor = REPO_PALETTE[idx % REPO_PALETTE.size]
            val tab = TextView(this).apply {
                tag = "repo_tab"
                text = entry.name
                typeface = Typeface.MONOSPACE
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(Color.parseColor("#000432"))
                background = GradientDrawable().apply {
                    setColor(baseColor)
                    if (isCur) {
                        setStroke(px(2), Color.WHITE)
                    }
                }
                alpha = if (isCur) 1.0f else 0.72f
                layoutParams = LinearLayout.LayoutParams(m.repoBtnW, m.rowH).apply {
                    marginEnd = if (idx == visible.lastIndex) 0 else m.gap
                }
                setOnClickListener {
                    if (!isIdeMode) setAppMode(ide = true, silent = true)
                    if (::claudePane.isInitialized && claudePane.isVisible()) {
                        claudePane.setPaneVisible(false)
                    }
                    topWebLoaded = true
                    PatchOrchestrator.switchActiveRepo(key)
                    renderRepoTabs()
                }
                setOnLongClickListener {
                    PatchOrchestrator.showRepoPickerDialog(this@MainActivity)
                    true
                }
            }
            styleUniformBarTextBtn(tab, m)
            repoTabsRow.addView(tab)
        }
        applyGlobalBarZoom()
    }
    private fun showRepoVisibilityDialog() {
        val list = if (cachedRepoList.isNotEmpty()) cachedRepoList else GitHubRepoEngine.getCachedRepos(this)
        if (list.isEmpty()) {
            refreshGitHubRepoTabsAsync(silent = false)
            PatchOrchestrator.showRepoPickerDialog(this)
            return
        }
        val names = list.map { GitHubRepoEngine.shortRepoKey(it.fullName) }.toTypedArray()
        val checked = BooleanArray(list.size) { i -> GitHubRepoEngine.isRepoVisible(this, names[i]) }
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("👁 Bottom Bar Repos (${list.size})")
            .setMultiChoiceItems(names, checked) { _, which, isChecked ->
                GitHubRepoEngine.setRepoVisible(this, names[which], isChecked)
                renderRepoTabs()
            }
            .setPositiveButton("🔄 Sync All") { _, _ ->
                GitHubRepoEngine.showAllRepos(this)
                refreshGitHubRepoTabsAsync(silent = false)
            }
            .setNeutralButton("⚙ PAT / Custom") { _, _ ->
                PatchOrchestrator.showRepoPickerDialog(this)
            }
            .setNegativeButton("Done", null)
            .show()
    }

    private fun hardLoadTopUrl(rawUrl: String? = null) {
        val fallback = PatchOrchestrator.getActivePreviewUrl().ifBlank { DevHubClient.FFTBOT_RENDER_URL }
        val src = (rawUrl ?: topWebView.url ?: fallback).ifBlank { fallback }
        val clean = src.replace(Regex("([?&])_r=\\d+&?"), "$1").trimEnd('?', '&')
        val sep = if (clean.contains("?")) "&" else "?"
        topWebView.clearCache(true)
        topWebView.loadUrl("$clean${sep}_r=${System.currentTimeMillis()}")
    }

    private fun syncPerimeterFromFlash(title: String, sub: String, tone: String) {
        val t = title.uppercase()
        val s = sub.uppercase()
        when (tone) {
            "red" -> {
                val stage = when {
                    t.contains("PUSH") || s.contains("GITHUB") -> 5
                    t.contains("APPLY") || t.contains("PATCH") || s.contains("SNIPPET") || s.contains("ANCHOR") -> 4
                    t.contains("API") || t.contains("GEMINI") -> 2
                    t.contains("SLICE") || t.contains("TRADE") -> 1
                    else -> -1
                }
                ThirdEyeLoopController.failLoop(stage, title, sub)
            }
            "green" -> {
                if (t.contains("PUSH") || s.contains("GITHUB") || t.contains("COMPLETE") || t.contains("LIVE")) {
                    if (ThirdEyeLoopController.isRunning()) {
                        ThirdEyeLoopController.completeLoop("$title $sub".trim())
                    }
                } else if (t.contains("HOT") || t.contains("PATCH") || t.contains("APPLIED") || s.contains("HOT-APPLY")) {
                    ThirdEyeLoopController.completeStage(4, 0L, "$title $sub".trim())
                    ThirdEyeLoopController.enterStage(5, "BG GitHub Sync")
                    ThirdEyeLoopController.schedulePushFinish(4200L)
                }
            }
        }
    }

    private fun captureTopWebViewJpegBlocking(): Pair<String, String>? {
        if (!::topWebView.isInitialized || isFinishing) return null
        val latch = CountDownLatch(1)
        var bmp: Bitmap? = null
        var resTag = ""
        mainHandler.post {
            runCatching {
                val target: WebView = if (::claudePane.isInitialized && claudePane.isVisible()) {
                    claudePane.currentWebView() ?: topWebView
                } else {
                    topWebView
                }
                val w = target.width
                val h = target.height
                if (w > 40 && h > 40) {
                    val targetW = 480
                    val scale = (targetW.toFloat() / w.toFloat()).coerceAtMost(1f)
                    val outW = (w * scale).toInt().coerceAtLeast(64)
                    val outH = (h * scale).toInt().coerceAtLeast(64)
                    val b = Bitmap.createBitmap(outW, outH, Bitmap.Config.RGB_565)
                    val c = Canvas(b)
                    c.scale(scale, scale)
                    target.draw(c)
                    bmp = b
                    resTag = "${outW}x${outH}"
                }
            }
            latch.countDown()
        }
        latch.await(1200L, TimeUnit.MILLISECONDS)
        val captured = bmp ?: return null
        return try {
            val out = ByteArrayOutputStream()
            captured.compress(Bitmap.CompressFormat.JPEG, 55, out)
            Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP) to resTag
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { captured.recycle() }
        }
    }

    private fun captureWebViewDomBlocking(): String {
        if (!::topWebView.isInitialized || isFinishing) return ""
        val js = """
            (function(){
              try {
                var cs = function(el){ return el ? getComputedStyle(el) : null; };
                var canvases = Array.from(document.querySelectorAll('canvas')).slice(0, 8).map(function(el, i){
                  var r = el.getBoundingClientRect();
                  var st = cs(el); var pst = cs(el.parentElement);
                  return {
                    i: i, id: el.id || '', cls: (el.className || '').toString().slice(0,40),
                    w: Math.round(r.width), h: Math.round(r.height),
                    bg: st ? st.backgroundColor : '', parentBg: pst ? pst.backgroundColor : ''
                  };
                });
                var interactive = Array.from(document.querySelectorAll('button,a,input,select,[role="button"],[data-pair],[data-tab]'))
                  .filter(function(el){ var r = el.getBoundingClientRect(); return r.width > 4 && r.height > 4 && r.top < window.innerHeight && r.bottom > 0; })
                  .slice(0, 32)
                  .map(function(el){
                    var st = cs(el);
                    return {
                      tag: el.tagName.toLowerCase(),
                      id: el.id || '',
                      txt: (el.innerText || el.value || el.getAttribute('aria-label') || '').replace(/\s+/g,' ').trim().slice(0,36),
                      bg: st ? st.backgroundColor : ''
                    };
                  });
                var bodySt = cs(document.body);
                return JSON.stringify({
                  url: location.href,
                  title: document.title,
                  viewport: window.innerWidth + 'x' + window.innerHeight,
                  bodyBg: bodySt ? bodySt.backgroundColor : '',
                  canvases: canvases,
                  controls: interactive,
                  visibleText: (document.body && document.body.innerText ? document.body.innerText.replace(/\s+/g,' ').trim().slice(0, 1200) : '')
                });
              } catch(e) { return JSON.stringify({error: String(e)}); }
            })();
        """.trimIndent()
        val latch = CountDownLatch(1)
        var result = ""
        mainHandler.post {
            runCatching {
                topWebView.evaluateJavascript(js) { raw ->
                    result = runCatching {
                        if (raw == null || raw == "null") ""
                        else JSONTokener(raw).nextValue()?.toString().orEmpty()
                    }.getOrDefault("")
                    latch.countDown()
                }
            }.onFailure { latch.countDown() }
        }
        latch.await(1500L, TimeUnit.MILLISECONDS)
        return result
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun wireDraggableMic(btn: TextView) {
        var downRawX = 0f; var downRawY = 0f
        var startTx = 0f; var startTy = 0f
        var moved = false; var longPressed = false
        val longPressRunnable = Runnable {
            longPressed = true
            showQuickMenuDialog()
        }
        btn.setOnTouchListener { v, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = ev.rawX; downRawY = ev.rawY
                    startTx = v.translationX; startTy = v.translationY
                    moved = false; longPressed = false
                    mainHandler.postDelayed(longPressRunnable, 550L)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (longPressed) return@setOnTouchListener true
                    val dx = ev.rawX - downRawX; val dy = ev.rawY - downRawY
                    if (!moved && (abs(dx) > px(8) || abs(dy) > px(8))) {
                        moved = true
                        mainHandler.removeCallbacks(longPressRunnable)
                    }
                    if (moved) {
                        v.translationX = startTx + dx
                        v.translationY = startTy + dy
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    mainHandler.removeCallbacks(longPressRunnable)
                    if (!moved && !longPressed) toggleGeminiVoice()
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    mainHandler.removeCallbacks(longPressRunnable)
                    true
                }
                else -> false
            }
        }
    }

    private fun toggleGeminiVoice() {
        if (!isIdeMode) setAppMode(ide = true, silent = true)
        val existing = liveVoice
        if (existing != null && existing.isActive()) {
            existing.stop()
            return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_RECORD_AUDIO)
            return
        }
        startGeminiVoice()
    }

    private fun startGeminiVoice() {
        flash("GEMINI 4 LIVE", "Connecting voice + screen vision...", "purple", 1200L)
        Thread {
            val resolvedKey = runCatching { GeminiApiClient.resolveApiKey() }.getOrElse { "" }
            runOnUiThread {
                if (resolvedKey.isBlank()) {
                    ThirdEyeLoopController.failLoop(0, "KEY MISSING", "Could not resolve Gemini API key from Firebase.")
                    flash("KEY MISSING", "Could not resolve Gemini API key", "red", 2500L)
                    return@runOnUiThread
                }
                val voice = liveVoice ?: GeminiLiveVoice(
                    apiKey = resolvedKey,
                    context = this@MainActivity,
                    onVoicePatch = { instruction ->
                        PatchOrchestrator.submitVoicePatch(instruction) { feedback ->
                            liveVoice?.sendSystemUpdate(feedback)
                        }
                    },
                    onReloadBot = {
                        topHadError = false
                        hardLoadTopUrl()
                    },
                    onCaptureScreenJpeg = { captureTopWebViewJpegBlocking() },
                    onCaptureWebDom = { captureWebViewDomBlocking() },
                    onStatus = { title, sub, tone -> flash(title, sub, tone) },
                    onStateChanged = { active ->
                        micMode = active
                        syncMicBtn()
                    },
                    onInspectClaudePane = {
                        val raw = ClaudeAskBridge.inspectStatusBlocking(
                            if (::claudePane.isInitialized) claudePane.currentWebView() else null
                        )
                        val obj = runCatching { org.json.JSONObject(raw) }.getOrElse { org.json.JSONObject().put("raw", raw) }
                        if (::claudePane.isInitialized) {
                            obj.put("paneVisible", claudePane.isVisible())
                            obj.put("sessionNumber", claudePane.currentSessionNumber())
                        }
                        obj.put("activeProvider", PatchOrchestrator.activeAiLabel())
                        obj.put("patchEngine", if (PatchOrchestrator.isUsingClaudePane()) "ai_pane" else "direct_gemini_api")
                        obj.put("orchestratorBusy", PatchOrchestrator.isBusy())
                        obj.toString()
                    },
                    onSwitchPane = { pane ->
                        val wantAi = pane == "claude" || pane == "sonnet" || pane == "ai" || pane == "gemini"
                        mainHandler.post {
                            if (::claudePane.isInitialized) claudePane.setPaneVisible(wantAi)
                        }
                        if (wantAi) "switched_to_ai_pane" else "switched_to_repo_main"
                    },
                    onCancelPatch = {
                        PatchOrchestrator.cancelActiveLoop("Cancelled by voice")
                    }
                ).also { liveVoice = it }
                voice.start()
            }
        }.start()
    }

    private fun syncMicBtn() {
        if (::claudePane.isInitialized) {
            claudePane.setMicActive(micMode)
        }
        syncGlobalBarState()
    }

    private fun syncPaneToggleBtn(claudeVisible: Boolean) {
        if (!claudeVisible && ::topWebView.isInitialized) {
            injectBotBarDockButtons(topWebView)
        }
    }

    inner class NativeDockBridge {
        @JavascriptInterface
        fun togglePane() {
            mainHandler.post {
                if (::claudePane.isInitialized) {
                    claudePane.setPaneVisible(!claudePane.isVisible())
                }
            }
        }

        @JavascriptInterface
        fun toggleMic() {
            mainHandler.post { toggleGeminiVoice() }
        }

        @JavascriptInterface
        fun openMenu() {
            mainHandler.post { showQuickMenuDialog() }
        }

        @JavascriptInterface
        fun pickRepo() {
            mainHandler.post { PatchOrchestrator.showRepoPickerDialog(this@MainActivity) }
        }
    }
    private fun showQuickMenuDialog() {
        val repoName = PatchOrchestrator.getActiveRepo()
        val aiName = PatchOrchestrator.activeAiLabel()
        val modeLabel = if (PatchOrchestrator.isUsingClaudePane()) "AI Pane ($aiName)" else "Direct Gemini API"
        val fvRunning = com.q.app.fastvoice.FastVoiceService.isRunning
        val items = arrayOf(
            "Switch Target Repo (now: $repoName)",
            "Bare-Metal FOMO Dashboard & 2-Step Tasks",
            "Offline FastVoice: ${if (fvRunning) "ON (tap to stop)" else "OFF (tap to start)"}",
            if (::claudePane.isInitialized && claudePane.isVisible()) "Switch to $repoName Pane" else "Open AI Pane ($aiName)",
            "Patch Engine: $modeLabel (tap to switch)",
            "Gemini Brain Data Inspector",
            "Toggle Shadow Workflow Strip",
            "Preview Perimeter: Full Green Sweep",
            "Preview Perimeter: Red Error Stop-Button",
            "Reset Perimeter Loop",
            "Toggle Visual DOM Boxes Overlay",
            "Text Prompt ($repoName)",
            "Hard Reload $repoName",
            "Patch Diagnostics & Rollback",
            "Edit Preview URL ($repoName)",
            "Extract / Save AI Chat ($aiName)"
        )
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Q Universal + Bare-Metal | $repoName")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> PatchOrchestrator.showRepoPickerDialog(this)
                    1 -> startActivity(android.content.Intent(this, FomoActivity::class.java))
                    2 -> {
                        if (com.q.app.fastvoice.FastVoiceService.isRunning) {
                            com.q.app.fastvoice.FastVoiceService.stop(this)
                            flash("FASTVOICE OFF", "Offline bare-metal voice stopped", "amber")
                        } else {
                            com.q.app.fastvoice.FastVoiceService.startSafely(this)
                            flash("FASTVOICE ON", "Offline 2-step reflex armed", "green")
                        }
                    }
                    3 -> if (::claudePane.isInitialized) claudePane.setPaneVisible(!claudePane.isVisible())
                    4 -> {
                        val next = !PatchOrchestrator.isUsingClaudePane()
                        PatchOrchestrator.setUseClaudePane(next)
                        flash("PATCH ENGINE", if (next) "AI Pane (${PatchOrchestrator.activeAiLabel()})" else "Direct Gemini API", "purple")
                    }
                    5 -> GeminiBrainInspector.showInspectorDialog(this)
                    6 -> {
                        val on = ThirdEyeLoopController.toggleShadowStrip()
                        flash("SHADOW WORKFLOW", if (on) "Visible in background" else "Hidden", "cyan")
                    }
                    7 -> ThirdEyeLoopController.runPreview(-1)
                    8 -> ThirdEyeLoopController.runPreview(2)
                    9 -> ThirdEyeLoopController.resetToIdle()
                    10 -> {
                        if (GeminiBrainInspector.domBoxesVisible) {
                            HawkeyeOverlay.hideDomBoxes()
                            GeminiBrainInspector.domBoxesVisible = false
                        } else {
                            HawkeyeDomCache.warmHotDomAsync(force = true)
                            HawkeyeOverlay.showDomBoxes(this)
                            GeminiBrainInspector.domBoxesVisible = true
                        }
                    }
                    11 -> showDirectPromptDialog()
                    12 -> {
                        topHadError = false
                        showTopStatus("RELOADING $repoName...", isError = false, autoHideMs = 0L)
                        hardLoadTopUrl(PatchOrchestrator.getActivePreviewUrl())
                    }
                    13 -> PatchOrchestrator.showDiagnostics()
                    14 -> showTopUrlDialog()
                    15 -> {
                        val wv = if (::claudePane.isInitialized) claudePane.currentWebView() else null
                        if (wv != null) ChatExtractor.extract(this, wv)
                        else flash("NO AI PANE", "Open AI pane first", "amber")
                    }
                }
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun showDirectPromptDialog() {
        val repoName = PatchOrchestrator.getActiveRepo()
        val input = EditText(this).apply {
            hint = "Describe patch for $repoName..."
            setTextColor(Color.parseColor("#F8FAFC"))
            setHintTextColor(Color.parseColor("#64748B"))
            setPadding(px(14), px(12), px(14), px(12))
        }
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Prompt ($repoName)")
            .setView(input)
            .setPositiveButton("Run") { _, _ ->
                val txt = input.text.toString().trim()
                if (txt.isNotEmpty()) PatchOrchestrator.triggerAutoPrompt(txt)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showTopUrlDialog() {
        val repoName = PatchOrchestrator.getActiveRepo()
        val cur = topWebView.url ?: PatchOrchestrator.getActivePreviewUrl()
        val input = EditText(this).apply {
            setText(cur)
            hint = PatchOrchestrator.getActivePreviewUrl()
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        }
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Preview URL ($repoName)")
            .setView(input)
            .setPositiveButton("Load") { _, _ ->
                val raw = input.text.toString().trim()
                if (raw.isNotEmpty()) {
                    val target = if (raw.startsWith("http://", true) || raw.startsWith("https://", true)) raw else "https://$raw"
                    GitHubRepoEngine.saveCustomPreviewUrl(this, repoName, target)
                    getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().putString(KEY_TOP_URL, target).apply()
                    topHadError = false
                    showTopStatus("LOADING ${shortHost(target)}...", isError = false, autoHideMs = 0L)
                    topWebView.clearCache(true)
                    topWebView.loadUrl(target)
                }
            }
            .setNeutralButton("Hard Reload") { _, _ ->
                topHadError = false
                hardLoadTopUrl()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private inner class ChartZoneBridge {
        @JavascriptInterface
        fun setRects(csv: String) {
            if (csv.isBlank()) {
                tickChartNormRects = emptyList()
                return
            }
            val parsed = ArrayList<RectF>()
            for (part in csv.split(';')) {
                val nums = part.split(',')
                if (nums.size == 4) {
                    val l = nums[0].toFloatOrNull() ?: continue
                    val t = nums[1].toFloatOrNull() ?: continue
                    val r = nums[2].toFloatOrNull() ?: continue
                    val b = nums[3].toFloatOrNull() ?: continue
                    if (r > l && b > t) parsed.add(RectF(l, t, r, b))
                }
            }
            tickChartNormRects = parsed
        }

        @JavascriptInterface
        fun setTouchInChart(inChart: Boolean) {
            jsTouchInTickChart = inChart
        }
    }

    private fun isPointInTickChart(wv: WebView, x: Float, y: Float): Boolean {
        val w = wv.width.toFloat()
        val h = wv.height.toFloat()
        if (w <= 1f || h <= 1f) return false
        val nx = x / w
        val ny = y / h
        val rects = tickChartNormRects
        for (r in rects) {
            if (nx >= r.left && nx <= r.right && ny >= r.top && ny <= r.bottom) return true
        }
        return false
    }

    private fun isEventInTickChart(wv: WebView, ev: MotionEvent): Boolean {
        if (jsTouchInTickChart) return true
        val count = ev.pointerCount
        for (i in 0 until count) {
            if (isPointInTickChart(wv, ev.getX(i), ev.getY(i))) return true
        }
        if (count >= 2) {
            val mx = (ev.getX(0) + ev.getX(1)) * 0.5f
            val my = (ev.getY(0) + ev.getY(1)) * 0.5f
            if (isPointInTickChart(wv, mx, my)) return true
        }
        return false
    }

    private fun injectBotBarDockButtons(wv: WebView) {
        // Controls now live in the native Global Control Bar below the WebView; strip any legacy injected dock.
        val js = "(function(){['qDockWrap','qFloatDock','q-dock-btns-css'].forEach(function(id){var el=document.getElementById(id);if(el&&el.parentNode)el.parentNode.removeChild(el);});})();"
        wv.evaluateJavascript(js, null)
    }

    private fun injectTickChartZoneTracker(wv: WebView) {
        val js = """
            (function(){
              if (window.__qChartZoneInstalled) {
                if (window.__qReportChartRects) window.__qReportChartRects();
                return;
              }
              window.__qChartZoneInstalled = true;
              var SEL = '#tcWrap,#tcCanvas,#canvas-viewport,.tick-chart,[data-tick-chart]';
              function report() {
                try {
                  if (!window.QChartZone) return;
                  var vw = Math.max(1, window.innerWidth || document.documentElement.clientWidth || 1);
                  var vh = Math.max(1, window.innerHeight || document.documentElement.clientHeight || 1);
                  var seen = new Set();
                  var out = [];
                  function addEl(el, minW, minH) {
                    if (!el || seen.has(el)) return;
                    seen.add(el);
                    var r = el.getBoundingClientRect();
                    if (r.width < minW || r.height < minH) return;
                    if (r.bottom <= 0 || r.top >= vh || r.right <= 0 || r.left >= vw) return;
                    out.push(
                      (Math.max(0, r.left) / vw).toFixed(4) + ',' +
                      (Math.max(0, r.top) / vh).toFixed(4) + ',' +
                      (Math.min(vw, r.right) / vw).toFixed(4) + ',' +
                      (Math.min(vh, r.bottom) / vh).toFixed(4)
                    );
                  }
                  document.querySelectorAll(SEL).forEach(function(el){ addEl(el, 24, 24); });
                  document.querySelectorAll('canvas').forEach(function(el){ addEl(el, 90, 60); });
                  window.QChartZone.setRects(out.join(';'));
                } catch(_) {}
              }
              window.__qReportChartRects = report;
              var tid = null;
              function sched() {
                if (tid) return;
                tid = setTimeout(function(){ tid = null; report(); }, 100);
              }
              document.addEventListener('touchstart', function(e){
                try {
                  var t = e.target;
                  var hit = false;
                  if (t && t.closest) {
                    if (t.closest(SEL)) {
                      hit = true;
                    } else {
                      var c = t.closest('canvas');
                      if (c) {
                        var cr = c.getBoundingClientRect();
                        if (cr.width >= 90 && cr.height >= 60) hit = true;
                      }
                    }
                  }
                  if (window.QChartZone) window.QChartZone.setTouchInChart(hit);
                  report();
                } catch(_) {}
              }, { passive: true, capture: true });
              document.addEventListener('touchend', function(e){
                if (!e.touches || e.touches.length === 0) {
                  if (window.QChartZone) window.QChartZone.setTouchInChart(false);
                }
              }, { passive: true, capture: true });
              window.addEventListener('scroll', sched, { passive: true, capture: true });
              window.addEventListener('resize', sched, { passive: true });
              if (window.MutationObserver && document.body) {
                new MutationObserver(sched).observe(document.body, { childList: true, subtree: true, attributes: true, attributeFilter: ['style', 'class', 'hidden'] });
              }
              report();
            })();
        """.trimIndent()
        wv.evaluateJavascript(js, null)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachReflowPinchZoom(wv: WebView) {
        var pinchActive = false; var ignoreUntilUp = false; var dispatchingCancel = false
        var blockPinchForGesture = false
        var floatZoom = topZoomPct.toFloat(); var lastApplyMs = 0L
        val detector = ScaleGestureDetector(
            this,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScaleBegin(d: ScaleGestureDetector): Boolean {
                    if (blockPinchForGesture) return false
                    pinchActive = true; ignoreUntilUp = true; floatZoom = topZoomPct.toFloat(); lastApplyMs = 0L
                    val now = SystemClock.uptimeMillis()
                    val cancelEv = MotionEvent.obtain(now, now, MotionEvent.ACTION_CANCEL, 0f, 0f, 0)
                    dispatchingCancel = true; wv.onTouchEvent(cancelEv); dispatchingCancel = false
                    cancelEv.recycle()
                    return true
                }
                override fun onScale(d: ScaleGestureDetector): Boolean {
                    if (blockPinchForGesture) return false
                    val factor = d.scaleFactor
                    if (!factor.isFinite() || factor <= 0f) return false
                    floatZoom = (floatZoom * factor).coerceIn(MIN_ZOOM_PCT.toFloat(), MAX_ZOOM_PCT.toFloat())
                    val pct = floatZoom.toInt()
                    val now = SystemClock.uptimeMillis()
                    if (now - lastApplyMs >= 28L) {
                        lastApplyMs = now
                        applyReflowZoom(pct, persist = false, notifyResize = false)
                        flash("ZOOM $pct%", "", "cyan", durationMs = 550L)
                    }
                    return true
                }
                override fun onScaleEnd(d: ScaleGestureDetector) {
                    if (blockPinchForGesture) {
                        pinchActive = false
                        return
                    }
                    val rawPct = floatZoom.toInt().coerceIn(MIN_ZOOM_PCT, MAX_ZOOM_PCT)
                    val finalPct = if (rawPct in 97..103) 100 else rawPct
                    applyReflowZoom(finalPct, persist = true, notifyResize = true)
                    flash("ZOOM $finalPct%", if (finalPct == 100) "Default fit" else "Reflow fit", "cyan", durationMs = 800L)
                    pinchActive = false
                }
            }
        )
        wv.setOnTouchListener { view, event ->
            if (dispatchingCancel) return@setOnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    pinchActive = false
                    ignoreUntilUp = false
                    blockPinchForGesture = isPointInTickChart(wv, event.x, event.y)
                }
                MotionEvent.ACTION_POINTER_DOWN -> {
                    if (!pinchActive && isEventInTickChart(wv, event)) {
                        blockPinchForGesture = true
                    }
                }
            }

            if (blockPinchForGesture) {
                if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
                    blockPinchForGesture = false
                    jsTouchInTickChart = false
                    pinchActive = false
                    ignoreUntilUp = false
                }
                return@setOnTouchListener false
            }

            if (event.pointerCount >= 2) view.parent?.requestDisallowInterceptTouchEvent(true)
            detector.onTouchEvent(event)
            val consume = pinchActive || ignoreUntilUp || event.pointerCount >= 2
            if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
                pinchActive = false; ignoreUntilUp = false; blockPinchForGesture = false
            }
            consume
        }
    }

    private fun applyReflowZoom(pct: Int, persist: Boolean, notifyResize: Boolean, syncAi: Boolean = true) {
        val clamped = pct.coerceIn(MIN_ZOOM_PCT, MAX_ZOOM_PCT)
        topZoomPct = clamped
        if (::topWebView.isInitialized) {
            val zoomVal = if (clamped == 100) "''" else "($clamped/100)"
            val overflowVal = if (clamped == 100) "''" else "'clip'"
            val resizeJs = if (notifyResize) "window.dispatchEvent(new Event('resize'));" else ""
            val js = "(function(){var r=document.documentElement;if(r){r.style.zoom=$zoomVal;r.style.overflowX=$overflowVal;}if(window.scrollX){window.scrollTo(0,window.scrollY);}$resizeJs if(window.__qReportChartRects){window.__qReportChartRects();}})();"
            topWebView.evaluateJavascript(js, null)
        }
        applyGlobalBarZoom()
        if (syncAi && ::claudePane.isInitialized) {
            claudePane.setExternalZoom(clamped, persist = persist, notifyResize = notifyResize)
        }
        if (persist) {
            getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().putInt(KEY_TOP_ZOOM, clamped).apply()
        }
    }
    @SuppressLint("SetJavaScriptEnabled")
    private fun configureWebView(wv: WebView) {
        wv.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            allowFileAccess = true
            mediaPlaybackRequiresUserGesture = false
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            cacheMode = WebSettings.LOAD_NO_CACHE
            useWideViewPort = true
            loadWithOverviewMode = true
            setSupportZoom(false)
            builtInZoomControls = false
            displayZoomControls = false
            javaScriptCanOpenWindowsAutomatically = true
            setSupportMultipleWindows(false)
            userAgentString = WebSettings.getDefaultUserAgent(this@MainActivity)
                .replace("; wv", "")
                .replace(Regex("Version/\\d+\\.\\d+\\s*"), "")
        }
        wv.addJavascriptInterface(ChartZoneBridge(), "QChartZone")
        wv.addJavascriptInterface(NativeDockBridge(), "QNativeDock")
        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(wv, true)
        }
        wv.webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: PermissionRequest?) {
                request?.let { mainHandler.post { runCatching { it.grant(it.resources) } } }
            }
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                super.onProgressChanged(view, newProgress)
                if (!topHadError && newProgress in 1..99) {
                    showTopStatus("LOADING $newProgress% \u00B7 ${shortHost(view?.url)}", isError = false, autoHideMs = 0L)
                }
            }
        }
        wv.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val url = request?.url?.toString() ?: return false
                return !(url.startsWith("http://") || url.startsWith("https://"))
            }
            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
                topHadError = false
                showTopStatus("CONNECTING ${shortHost(url)}...", isError = false, autoHideMs = 0L)
            }
            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                CookieManager.getInstance().flush()
                if (view != null) {
                    injectTickChartZoneTracker(view)
                    injectBotBarDockButtons(view)
                    mainHandler.postDelayed({
                        injectTickChartZoneTracker(view)
                        injectBotBarDockButtons(view)
                    }, 800L)
                }
                if (topZoomPct != 100) {
                    applyReflowZoom(topZoomPct, persist = false, notifyResize = true)
                    mainHandler.postDelayed({ applyReflowZoom(topZoomPct, persist = false, notifyResize = true) }, 700L)
                }
                if (!topHadError) {
                    showTopStatus("LIVE \u00B7 ${shortHost(url)}", isError = false, autoHideMs = 1400L)
                    PatchOrchestrator.onTopPageReloaded(url.orEmpty())
                }
            }
            override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
                super.onReceivedError(view, request, error)
                if (request?.isForMainFrame == true) {
                    topHadError = true
                    val desc = error?.description?.toString() ?: "Load failed"
                    showTopStatus("ERR: $desc \u00B7 TAP URL", isError = true, autoHideMs = 0L)
                    HawkeyeEngine.reportWebViewError("TOP", request.url?.toString(), desc)
                }
            }
            override fun onReceivedHttpError(view: WebView?, request: WebResourceRequest?, errorResponse: WebResourceResponse?) {
                super.onReceivedHttpError(view, request, errorResponse)
                if (request?.isForMainFrame == true) {
                    topHadError = true
                    val code = errorResponse?.statusCode ?: 0
                    showTopStatus("HTTP $code (${shortHost(request.url?.toString())})", isError = true, autoHideMs = 0L)
                    if (code >= 500) HawkeyeEngine.reportWebViewError("TOP_HTTP", request.url?.toString(), "HTTP $code")
                }
            }
            override fun onReceivedSslError(view: WebView?, handler: SslErrorHandler?, error: SslError?) {
                handler?.cancel()
                topHadError = true
                showTopStatus("SSL ERR \u00B7 TAP URL", isError = true, autoHideMs = 0L)
            }
        }
    }

    private fun showTopStatus(msg: String, isError: Boolean, autoHideMs: Long) {
        if (!::topStatusPill.isInitialized) return
        topStatusHideRunnable?.let { mainHandler.removeCallbacks(it) }
        val accent = if (isError) "#FF2E5B" else "#00F5D4"
        topStatusPill.text = msg
        topStatusPill.setTextColor(Color.parseColor(accent))
        topStatusPill.background = roundedBg("#E6050814", accent, 99f)
        topStatusPill.visibility = View.VISIBLE
        if (autoHideMs > 0L) {
            val hide = Runnable { topStatusPill.visibility = View.GONE }
            topStatusHideRunnable = hide
            mainHandler.postDelayed(hide, autoHideMs)
        }
    }

    private fun shortHost(url: String?): String {
        if (url.isNullOrBlank()) return "render"
        return runCatching { Uri.parse(url).host.orEmpty().ifBlank { url } }.getOrDefault(url)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_RECORD_AUDIO) {
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                startGeminiVoice()
            } else {
                flash("MIC DENIED", "Allow microphone permission for Gemini 4 Live", "red")
            }
        }
    }

    private fun flash(title: String, sub: String, tone: String = "cyan", durationMs: Long = 1600L) {
        val hex = when (tone) {
            "green" -> "#10B981"
            "purple" -> "#A855F7"
            "amber" -> "#F59E0B"
            "red" -> "#FF2E5B"
            else -> "#00F5D4"
        }
        flashBox.background = roundedBg("#EA050814", hex, 99f)
        flashTitle.setTextColor(Color.parseColor(hex))
        flashTitle.text = title
        flashSub.text = sub
        flashSub.visibility = if (sub.isBlank()) View.GONE else View.VISIBLE
        flashLayer.visibility = View.VISIBLE
        flashHideRunnable?.let { mainHandler.removeCallbacks(it) }
        val hide = Runnable { flashLayer.visibility = View.GONE }
        flashHideRunnable = hide
        mainHandler.postDelayed(hide, durationMs)
    }

    private fun roundedBg(fillHex: String, strokeHex: String? = null, radiusDp: Float = 10f, strokeDp: Int = 1): GradientDrawable =
        GradientDrawable().apply {
            setColor(Color.parseColor(fillHex))
            cornerRadius = radiusDp * dp
            if (strokeHex != null) setStroke(px(strokeDp), Color.parseColor(strokeHex))
        }

    private fun px(v: Int): Int = (v * dp).toInt().coerceAtLeast(1)

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (intent != null) setIntent(intent)
        if (intent?.getBooleanExtra("ota_reopened", false) == true) {
            com.q.app.projectq.QAutoUpdater.notifyReopened(applicationContext)
        }
    }

    override fun onPause() {
        pausedTheme = themeSignature()
        com.q.app.projectq.QHotTheme.removeListener(hotThemeListener)
        if (::claudePane.isInitialized) claudePane.saveAll()
        super.onPause()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (::claudePane.isInitialized && claudePane.isVisible()) {
            if (claudePane.canGoBack()) claudePane.goBack() else claudePane.setPaneVisible(false)
            return
        }
        if (::topWebView.isInitialized && topWebView.canGoBack()) {
            topWebView.goBack()
            return
        }
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }

    override fun onResume() {
        super.onResume()
        if (!QPerms.coreGranted(this)) {
            startActivity(Intent(this, PermGateActivity::class.java))
            finish()
            return
        }
        if (pausedTheme != null && pausedTheme != themeSignature()) {
            pausedTheme = null
            window.decorView.post { recreate() }
            return
        }
        pausedTheme = null
        com.q.app.projectq.QHotTheme.addListener(hotThemeListener)
        com.q.app.projectq.QAutoUpdater.kickNow(applicationContext)
    }
    override fun onDestroy() {
        flashHideRunnable?.let { mainHandler.removeCallbacks(it) }
        topStatusHideRunnable?.let { mainHandler.removeCallbacks(it) }
        ThirdEyeLoopController.detach()
        GeminiBrainInspector.detachHud()
        liveVoice?.stop()
        autoTestRx?.let { runCatching { unregisterReceiver(it) } }
        if (::claudePane.isInitialized) claudePane.destroy()
        if (::topWebView.isInitialized) topWebView.destroy()
        HawkeyeEngine.detachActivity(this)
        super.onDestroy()
    }
}
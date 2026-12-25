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
        private const val KEY_IDE_MIC_MODE = "ide_mic_mode"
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
    private var isIdeMode = true
    private var ideMicMode = false
    private var topWebLoaded = false
    private var cachedRepoList: List<GitHubRepoEngine.RepoEntry> = emptyList()

    private lateinit var stageBox: FrameLayout

    private lateinit var globalBar: LinearLayout
    private lateinit var repoTabsRow: LinearLayout
    private lateinit var globalAiBtn: TextView
    private lateinit var reposRowWrap: LinearLayout
    private lateinit var ideReposRow: android.widget.HorizontalScrollView
    private lateinit var bottomControlsRow: LinearLayout
    private lateinit var repoEndDivider: View
    private lateinit var eyeBtn: TextView
    private lateinit var globalMicBtn: TextView
    private lateinit var payloadInput: android.widget.EditText
    private lateinit var payloadSendBtn: TextView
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
            text = "IDE READY"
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
            publishThirdEyeDeviceHeartbeat(force = true)
        }
        HawkeyeEngine.attachActivity(this) { _, _ -> }
        claudePane.start()
        PatchOrchestrator.attachClaudePane { claudePane.currentWebView() }

        setContentView(root)

        // Listen to background FastVoice state so Universal Mic button reflects live status
        com.q.app.fastvoice.FastVoiceService.onUiUpdate = {
            mainHandler.post { syncGlobalBarState() }
        }

        // Warm cached repo list & refresh from GitHub in background
        cachedRepoList = GitHubRepoEngine.getCachedRepos(this)
        renderRepoTabs()
        refreshGitHubRepoTabsAsync(silent = true)

        // Homescreen is ALWAYS IDE; Universal Mic defaults to background NORM (persisted)
        isIdeMode = true
        topWebView.visibility = View.VISIBLE
        ideMicMode = prefs.getBoolean(KEY_IDE_MIC_MODE, false)
        setUniversalMicMode(ide = ideMicMode, silent = true)
        syncMicBtn()
        Thread({
            runCatching { com.q.app.fastvoice.CommandRegistry.init(applicationContext) }
            if (!ideMicMode) {
                runCatching { com.q.app.fastvoice.FastVoiceService.startSafely(applicationContext) }
            }
            mainHandler.post { syncGlobalBarState() }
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
                        "mode_ide", "mic_ide" -> setUniversalMicMode(ide = true)
                        "mode_norm", "mic_norm" -> setUniversalMicMode(ide = false)
                        "switch_repo" -> {
                            val r = intent?.getStringExtra("repo").orEmpty().trim()
                            if (r.isNotEmpty()) {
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
                        "set_payload" -> {
                            val txt = intent?.getStringExtra("text").orEmpty()
                            setPayloadDraft(txt, fromVoice = true)
                        }
                        "clear_payload" -> setPayloadDraft("", fromVoice = false)
                        "click_payload" -> firePayloadDraft(fromVoice = false)
                        "dump_state" -> {
                            val names = cachedRepoList.joinToString(",") { it.name }
                            android.util.Log.i(
                                "Q_STATE",
                                "ide=$isIdeMode|mic=${if (ideMicMode) "ide" else "norm"}|activeRepo=${PatchOrchestrator.getActiveRepo()}|fv=${com.q.app.fastvoice.FastVoiceService.isRunning}|aiVis=${if (::claudePane.isInitialized) claudePane.isVisible() else false}|repoCount=${cachedRepoList.size}|payloadLen=${if (::payloadInput.isInitialized) payloadInput.text?.length ?: 0 else -1}|payloadH=${if (::payloadInput.isInitialized) payloadInput.height else -1}|repos=$names"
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

        // Always load IDE active repo preview immediately on startup
        topWebLoaded = true
        val startUrl = PatchOrchestrator.getActivePreviewUrl().ifBlank { savedTopUrl }
        showTopStatus("LOADING ${PatchOrchestrator.getActiveRepo()}...", isError = false, autoHideMs = 0L)
        hardLoadTopUrl(startUrl)
    }
    private data class GlobalBarMetrics(
        val rowH: Int,
        val padV: Int,
        val gap: Int,
        val divH: Int,
        val repoBtnW: Int,
        val repoRem: Int,
        val repoCount: Int,
        val eyeW: Int,
        val ctrlBtnW: Int,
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
        val padV = (3f * dp * s).toInt().coerceAtLeast(2)
        val gap = (2f * dp * s).toInt().coerceAtLeast(2)
        val divH = (1f * dp).toInt().coerceAtLeast(1)

        val availW = (screenW - gap * 2).coerceAtLeast(px(240))
        // Row 2: [Flex Rounded Prompt Capsule] + 3 uniform rounded icon tiles [Triangle | NeuralNet | Orb]
        val maxCtrlW = (availW * 0.125f).toInt().coerceAtLeast(px(36))
        val ctrlBtnW = (rowH * 1.12f).toInt().coerceIn(px(36), maxCtrlW)

        // Row 1: exact zero-slack distribution across visible repos + Eye tile pinned at right edge
        val eyeW = rowH
        val reposAvailW = (availW - eyeW - gap).coerceAtLeast(px(160))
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
        val usableW = reposAvailW - gap * (count - 1)
        val repoBtnW: Int
        val repoRem: Int
        if (usableW >= count * minRepoW) {
            repoBtnW = usableW / count
            repoRem = usableW % count
        } else {
            repoBtnW = minRepoW
            repoRem = 0
        }
        return GlobalBarMetrics(rowH, padV, gap, divH, repoBtnW, repoRem, count, eyeW, ctrlBtnW, s)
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

        if (::reposRowWrap.isInitialized) {
            reposRowWrap.setPadding(m.gap, m.padV, m.gap, m.padV)
            (reposRowWrap.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
                lp.height = m.rowH + m.padV * 2
                reposRowWrap.layoutParams = lp
            }
        }
        if (::ideReposRow.isInitialized) {
            ideReposRow.setPadding(0, 0, 0, 0)
            (ideReposRow.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
                lp.width = 0
                lp.height = m.rowH
                lp.weight = 1f
                ideReposRow.layoutParams = lp
            }
        }
        if (::repoTabsRow.isInitialized) {
            repoTabsRow.setPadding(0, 0, 0, 0)
            var tabCount = 0
            for (i in 0 until repoTabsRow.childCount) {
                if (repoTabsRow.getChildAt(i).tag == "repo_tab") tabCount++
            }
            var seen = 0
            for (i in 0 until repoTabsRow.childCount) {
                val child = repoTabsRow.getChildAt(i) as? TextView ?: continue
                if (child.tag == "repo_tab") {
                    val idx = seen
                    seen++
                    styleUniformBarTextBtn(child, m)
                    (child.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
                        lp.width = m.repoBtnW + if (idx < m.repoRem) 1 else 0
                        lp.height = m.rowH
                        lp.marginEnd = if (seen == tabCount) 0 else m.gap
                        child.layoutParams = lp
                    }
                }
            }
        }

        if (::eyeBtn.isInitialized) {
            eyeBtn.text = ""
            eyeBtn.setPadding(0, 0, 0, 0)
            (eyeBtn.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
                lp.width = m.eyeW
                lp.height = m.rowH
                lp.marginStart = m.gap
                eyeBtn.layoutParams = lp
            }
            eyeBtn.invalidate()
        }

        if (::repoEndDivider.isInitialized) {
            (repoEndDivider.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
                lp.width = LinearLayout.LayoutParams.MATCH_PARENT
                lp.height = m.divH
                repoEndDivider.layoutParams = lp
            }
        }

        if (::bottomControlsRow.isInitialized) {
            bottomControlsRow.setPadding(m.gap, m.padV, m.gap, m.padV + px(1))
            (bottomControlsRow.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
                lp.height = LinearLayout.LayoutParams.WRAP_CONTENT
                bottomControlsRow.layoutParams = lp
            }
        }

        if (::payloadInput.isInitialized) {
            payloadInput.textSize = (11f * m.scale).coerceIn(8.5f, 15f)
            payloadInput.minHeight = m.rowH
        }
        if (::payloadSendBtn.isInitialized) {
            payloadSendBtn.text = ""
            payloadSendBtn.setPadding(0, 0, 0, 0)
            (payloadSendBtn.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
                lp.width = m.ctrlBtnW
                lp.height = m.rowH
                lp.marginStart = m.gap
                payloadSendBtn.layoutParams = lp
            }
            payloadSendBtn.invalidate()
        }
        if (::globalAiBtn.isInitialized) {
            globalAiBtn.text = ""
            globalAiBtn.setPadding(0, 0, 0, 0)
            (globalAiBtn.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
                lp.width = m.ctrlBtnW
                lp.height = m.rowH
                lp.marginStart = m.gap
                globalAiBtn.layoutParams = lp
            }
            globalAiBtn.invalidate()
        }
        if (::globalMicBtn.isInitialized) {
            globalMicBtn.text = ""
            globalMicBtn.setPadding(0, 0, 0, 0)
            (globalMicBtn.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
                lp.width = m.ctrlBtnW
                lp.height = m.rowH
                lp.marginStart = m.gap
                globalMicBtn.layoutParams = lp
            }
            globalMicBtn.invalidate()
        }
    }

    private fun buildGlobalControlBar(): LinearLayout {
        val m = computeGlobalBarMetrics()
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#070B16"))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        // Top subtle obsidian glass hairline separating stage from dock
        bar.addView(View(this).apply {
            setBackgroundColor(Color.parseColor("#243252"))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                px(1)
            )
        })

        // ROW 1 (ABOVE): [Zero-slack rounded repo pills ...] [Custom Eye icon tile at exact right edge]
        reposRowWrap = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(m.gap, m.padV, m.gap, m.padV)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                m.rowH + m.padV * 2
            )
        }

        ideReposRow = android.widget.HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            isFillViewport = true
            visibility = View.VISIBLE
            setPadding(0, 0, 0, 0)
            layoutParams = LinearLayout.LayoutParams(0, m.rowH, 1f)
        }
        repoTabsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, 0)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        ideReposRow.addView(repoTabsRow)
        reposRowWrap.addView(ideReposRow)

        eyeBtn = TextView(this).apply {
            text = ""
            contentDescription = "Hide or Unhide Repos"
            setPadding(0, 0, 0, 0)
            background = buildEyeIconDrawable()
            layoutParams = LinearLayout.LayoutParams(m.eyeW, m.rowH).apply { marginStart = m.gap }
            setOnClickListener { showRepoVisibilityDialog() }
            setOnLongClickListener {
                PatchOrchestrator.showRepoPickerDialog(this@MainActivity)
                true
            }
        }
        reposRowWrap.addView(eyeBtn)
        bar.addView(reposRowWrap)

        // Subtle 1dp inner hairline between Row 1 and Row 2
        repoEndDivider = View(this).apply {
            contentDescription = "Repos Row Divider"
            visibility = View.VISIBLE
            setBackgroundColor(Color.parseColor("#162038"))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                m.divH
            )
        }
        bar.addView(repoEndDivider)

        // ROW 2 (BOTTOM BAR): [Rounded Prompt Capsule] [Triangle] [NeuralNet] [AI Orb / Gemini]
        bottomControlsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM
            setPadding(m.gap, m.padV, m.gap, m.padV + px(1))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        // 1. Left edge: Auto-expanding Rounded Prompt Capsule
        payloadInput = android.widget.EditText(this).apply {
            hint = "Speak or type prompt..."
            contentDescription = "Payload Prompt Input Box"
            setHintTextColor(Color.parseColor("#607094"))
            setTextColor(Color.parseColor("#F1F5FF"))
            typeface = Typeface.MONOSPACE
            textSize = (11f * m.scale).coerceIn(8.5f, 15f)
            isSingleLine = false
            minLines = 1
            maxLines = 6
            gravity = Gravity.CENTER_VERTICAL or Gravity.START
            isVerticalScrollBarEnabled = true
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            imeOptions = android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI
            minHeight = m.rowH
            setPadding(px(10), px(6), px(10), px(6))
            background = roundedBg("#0E1528", "#233256", 10f, 1)
            layoutParams = LinearLayout.LayoutParams(
                0,
                LinearLayout.LayoutParams.WRAP_CONTENT,
                1f
            )
            addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: android.text.Editable?) {
                    syncPayloadBarState()
                }
            })
        }
        bottomControlsRow.addView(payloadInput)

        // 2. Payload Button (Rounded Triangle Tile)
        payloadSendBtn = TextView(this).apply {
            text = ""
            contentDescription = "Fire Payload Prompt"
            setPadding(0, 0, 0, 0)
            background = buildPayloadTriangleIconDrawable(active = false)
            layoutParams = LinearLayout.LayoutParams(m.ctrlBtnW, m.rowH).apply { marginStart = m.gap }
            setOnClickListener { firePayloadDraft(fromVoice = false) }
            setOnLongClickListener {
                setPayloadDraft("", fromVoice = false)
                flash("PAYLOAD CLEARED", "", "amber", 800L)
                true
            }
        }
        bottomControlsRow.addView(payloadSendBtn)

        // 3. AI Button (Rounded Neural Network Tile)
        globalAiBtn = TextView(this).apply {
            text = ""
            contentDescription = "Neural Network AI Pane Toggle"
            setPadding(0, 0, 0, 0)
            background = buildNeuralNetIconDrawable(active = false)
            layoutParams = LinearLayout.LayoutParams(m.ctrlBtnW, m.rowH).apply { marginStart = m.gap }
            setOnClickListener {
                if (::claudePane.isInitialized) claudePane.setPaneVisible(!claudePane.isVisible())
            }
            setOnLongClickListener {
                showQuickMenuDialog()
                true
            }
        }
        bottomControlsRow.addView(globalAiBtn)

        // 4. Right edge: Rounded Voice Orb (Normal) <-> Gemini Sparkle (IDE)
        globalMicBtn = TextView(this).apply {
            text = ""
            contentDescription = "Voice: Normal Mode AI Orb"
            setPadding(0, 0, 0, 0)
            background = buildAiOrbIconDrawable(armed = true)
            layoutParams = LinearLayout.LayoutParams(m.ctrlBtnW, m.rowH).apply { marginStart = m.gap }
            setOnClickListener { toggleGeminiVoice() }
            setOnLongClickListener {
                startActivity(Intent(this@MainActivity, FomoActivity::class.java))
                true
            }
        }
        bottomControlsRow.addView(globalMicBtn)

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
        setUniversalMicMode(ide = ide, silent = silent, startLive = false)
    }

    private fun setUniversalMicMode(ide: Boolean, silent: Boolean = false, startLive: Boolean = false) {
        isIdeMode = true
        ideMicMode = ide
        isIdeModeActive = ide
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_IDE_MIC_MODE, ide)
            .apply()

        if (ide) {
            // IDE Mic mode: stop background FastVoice immediately so Gemini Live owns the mic
            runCatching { com.q.app.fastvoice.FastVoiceService.stop(this) }
            if (startLive) {
                if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                    requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_RECORD_AUDIO)
                } else if (liveVoice?.isActive() != true) {
                    startGeminiVoice()
                }
            } else if (!silent) {
                flash("MIC: IDE", "Background voice OFF \u00B7 IDE mic active", "cyan")
            }
        } else {
            // Normal Mic mode: stop Gemini Live and arm background FastVoice
            runCatching { liveVoice?.stop() }
            runCatching { com.q.app.fastvoice.FastVoiceService.startSafely(applicationContext) }
            mainHandler.postDelayed({ syncGlobalBarState() }, 300L)
            if (!silent) flash("MIC: NORM", "Background bare-metal voice armed", "green")
        }
        syncGlobalBarState()
        DevHubClient.emitThirdEyeAsync(
            "OK", "L1", "P04", "E05", "S1", null,
            "Mic arbitration -> ${if (ide) "IDE (Gemini 4 Live)" else "NORMAL (FastVoice)"}"
        )
        mainHandler.postDelayed({ publishThirdEyeDeviceHeartbeat(force = true) }, 450L)
    }

    private fun publishThirdEyeDeviceHeartbeat(force: Boolean = false) {
        DevHubClient.publishDeviceHeartbeatAsync(
            context = applicationContext,
            activeRepo = PatchOrchestrator.getActiveRepo(),
            ideMicMode = ideMicMode,
            fastVoiceRunning = com.q.app.fastvoice.FastVoiceService.isRunning,
            aiPaneVisible = ::claudePane.isInitialized && claudePane.isVisible(),
            repoCount = cachedRepoList.size,
            force = force
        )
    }

    private fun blendColor(base: Int, overlay: Int, ratio: Float): Int {
        val inv = 1f - ratio
        val r = (Color.red(base) * inv + Color.red(overlay) * ratio).toInt().coerceIn(0, 255)
        val g = (Color.green(base) * inv + Color.green(overlay) * ratio).toInt().coerceIn(0, 255)
        val b = (Color.blue(base) * inv + Color.blue(overlay) * ratio).toInt().coerceIn(0, 255)
        return Color.rgb(r, g, b)
    }

    private fun buildEyeIconDrawable(): android.graphics.drawable.Drawable =
        object : android.graphics.drawable.Drawable() {
            private val fillPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.parseColor("#1D180E")
                style = android.graphics.Paint.Style.FILL
            }
            private val borderPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.parseColor("#F59E0B")
                alpha = 185
                style = android.graphics.Paint.Style.STROKE
                strokeWidth = 1.2f * dp
            }
            private val eyeStroke = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.parseColor("#FCD34D")
                style = android.graphics.Paint.Style.STROKE
                strokeCap = android.graphics.Paint.Cap.ROUND
                strokeJoin = android.graphics.Paint.Join.ROUND
            }
            private val pupilPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.parseColor("#FDE68A")
                style = android.graphics.Paint.Style.FILL
            }

            override fun draw(canvas: android.graphics.Canvas) {
                val b = bounds
                if (b.isEmpty) return
                val rad = 8f * dp
                val inset = borderPaint.strokeWidth * 0.5f
                val rect = android.graphics.RectF(b.left + inset, b.top + inset, b.right - inset, b.bottom - inset)
                canvas.drawRoundRect(rect, rad, rad, fillPaint)
                canvas.drawRoundRect(rect, rad, rad, borderPaint)

                val cx = b.exactCenterX()
                val cy = b.exactCenterY()
                val w = minOf(b.width(), b.height()) * 0.34f
                val h = w * 0.64f
                eyeStroke.strokeWidth = (minOf(b.width(), b.height()) * 0.062f).coerceAtLeast(2.0f)

                val path = android.graphics.Path().apply {
                    moveTo(cx - w, cy)
                    quadTo(cx, cy - h * 1.65f, cx + w, cy)
                    quadTo(cx, cy + h * 1.65f, cx - w, cy)
                    close()
                }
                canvas.drawPath(path, eyeStroke)
                canvas.drawCircle(cx, cy, h * 0.48f, pupilPaint)
            }

            override fun setAlpha(alpha: Int) { fillPaint.alpha = alpha }
            override fun setColorFilter(cf: android.graphics.ColorFilter?) {
                fillPaint.colorFilter = cf
                eyeStroke.colorFilter = cf
            }
            @Suppress("OVERRIDE_DEPRECATION")
            override fun getOpacity(): Int = android.graphics.PixelFormat.TRANSLUCENT
        }

    private fun buildNeuralNetIconDrawable(active: Boolean): android.graphics.drawable.Drawable =
        object : android.graphics.drawable.Drawable() {
            private val bgPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.parseColor(if (active) "#EEF2FF" else "#16142F")
                style = android.graphics.Paint.Style.FILL
            }
            private val borderPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.parseColor(if (active) "#818CF8" else "#7C6CF6")
                alpha = if (active) 240 else 175
                style = android.graphics.Paint.Style.STROKE
                strokeWidth = 1.2f * dp
            }
            private val fgColor = Color.parseColor(if (active) "#312E81" else "#C4B5FD")
            private val linePaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                color = fgColor
                alpha = if (active) 165 else 155
                style = android.graphics.Paint.Style.STROKE
                strokeCap = android.graphics.Paint.Cap.ROUND
            }
            private val nodePaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                color = if (active) Color.parseColor("#4338CA") else Color.parseColor("#DDD6FE")
                style = android.graphics.Paint.Style.FILL
            }

            override fun draw(canvas: android.graphics.Canvas) {
                val b = bounds
                if (b.isEmpty) return
                val rad = 9f * dp
                val inset = borderPaint.strokeWidth * 0.5f
                val rect = android.graphics.RectF(b.left + inset, b.top + inset, b.right - inset, b.bottom - inset)
                canvas.drawRoundRect(rect, rad, rad, bgPaint)
                canvas.drawRoundRect(rect, rad, rad, borderPaint)

                val cx = b.exactCenterX()
                val cy = b.exactCenterY()
                val h = minOf(b.width(), b.height()) * 0.62f
                val w = minOf(b.width() * 0.64f, h * 1.36f)

                val x0 = cx - w * 0.42f
                val x1 = cx
                val x2 = cx + w * 0.42f

                val leftY = floatArrayOf(cy - h * 0.36f, cy, cy + h * 0.36f)
                val midY = floatArrayOf(cy - h * 0.44f, cy - h * 0.15f, cy + h * 0.15f, cy + h * 0.44f)
                val rightY = floatArrayOf(cy - h * 0.36f, cy, cy + h * 0.36f)

                linePaint.strokeWidth = (h * 0.046f).coerceAtLeast(1.5f)
                for (ly in leftY) for (my in midY) canvas.drawLine(x0, ly, x1, my, linePaint)
                for (my in midY) for (ry in rightY) canvas.drawLine(x1, my, x2, ry, linePaint)

                val r = (h * 0.105f).coerceAtLeast(2.8f)
                for (ly in leftY) canvas.drawCircle(x0, ly, r, nodePaint)
                for (my in midY) canvas.drawCircle(x1, my, r, nodePaint)
                for (ry in rightY) canvas.drawCircle(x2, ry, r, nodePaint)
            }

            override fun setAlpha(alpha: Int) { bgPaint.alpha = alpha }
            override fun setColorFilter(cf: android.graphics.ColorFilter?) {
                bgPaint.colorFilter = cf
                linePaint.colorFilter = cf
                nodePaint.colorFilter = cf
            }
            @Suppress("OVERRIDE_DEPRECATION")
            override fun getOpacity(): Int = android.graphics.PixelFormat.TRANSLUCENT
        }

    private fun buildGeminiStarIconDrawable(live: Boolean): android.graphics.drawable.Drawable =
        object : android.graphics.drawable.Drawable() {
            private val bgPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.parseColor(if (live) "#E11D48" else "#092330")
                style = android.graphics.Paint.Style.FILL
            }
            private val borderPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.parseColor(if (live) "#FB7185" else "#00F5D4")
                alpha = if (live) 235 else 210
                style = android.graphics.Paint.Style.STROKE
                strokeWidth = 1.25f * dp
            }
            private val glowPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                style = android.graphics.Paint.Style.FILL
            }
            private val starPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.parseColor(if (live) "#FFFFFF" else "#5EEAD4")
                style = android.graphics.Paint.Style.FILL
            }

            private fun drawSparkle(canvas: android.graphics.Canvas, cx: Float, cy: Float, r: Float, p: android.graphics.Paint) {
                val path = android.graphics.Path().apply {
                    moveTo(cx, cy - r)
                    quadTo(cx, cy, cx + r, cy)
                    quadTo(cx, cy, cx, cy + r)
                    quadTo(cx, cy, cx - r, cy)
                    quadTo(cx, cy, cx, cy - r)
                    close()
                }
                canvas.drawPath(path, p)
            }

            override fun draw(canvas: android.graphics.Canvas) {
                val b = bounds
                if (b.isEmpty) return
                val rad = 9f * dp
                val inset = borderPaint.strokeWidth * 0.5f
                val rect = android.graphics.RectF(b.left + inset, b.top + inset, b.right - inset, b.bottom - inset)
                canvas.drawRoundRect(rect, rad, rad, bgPaint)
                canvas.drawRoundRect(rect, rad, rad, borderPaint)

                val cx = b.exactCenterX()
                val cy = b.exactCenterY()
                val r = minOf(b.width(), b.height()) * 0.34f

                glowPaint.shader = android.graphics.RadialGradient(
                    cx, cy, r * 1.45f,
                    intArrayOf(
                        Color.parseColor(if (live) "#88FFFFFF" else "#6600F5D4"),
                        Color.TRANSPARENT
                    ),
                    floatArrayOf(0f, 1f),
                    android.graphics.Shader.TileMode.CLAMP
                )
                canvas.drawCircle(cx, cy, r * 1.45f, glowPaint)

                drawSparkle(canvas, cx - r * 0.10f, cy + r * 0.04f, r, starPaint)
                drawSparkle(canvas, cx + r * 0.78f, cy - r * 0.56f, r * 0.35f, starPaint)
            }

            override fun setAlpha(alpha: Int) { bgPaint.alpha = alpha }
            override fun setColorFilter(cf: android.graphics.ColorFilter?) {
                bgPaint.colorFilter = cf
                starPaint.colorFilter = cf
            }
            @Suppress("OVERRIDE_DEPRECATION")
            override fun getOpacity(): Int = android.graphics.PixelFormat.TRANSLUCENT
        }

    private fun buildAiOrbIconDrawable(armed: Boolean): android.graphics.drawable.Drawable =
        object : android.graphics.drawable.Drawable() {
            private val bgPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.parseColor("#0A1527")
                style = android.graphics.Paint.Style.FILL
            }
            private val borderPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.parseColor(if (armed) "#00FF85" else "#FFD166")
                alpha = 180
                style = android.graphics.Paint.Style.STROKE
                strokeWidth = 1.2f * dp
            }
            private val haloPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
            private val corePaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
            private val specPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE
                alpha = 200
            }
            private val rimPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.parseColor(if (armed) "#A7FFEB" else "#FFF3BF")
                alpha = 170
                style = android.graphics.Paint.Style.STROKE
                strokeWidth = 1.5f
            }

            override fun draw(canvas: android.graphics.Canvas) {
                val b = bounds
                if (b.isEmpty) return
                val rad = 9f * dp
                val inset = borderPaint.strokeWidth * 0.5f
                val rect = android.graphics.RectF(b.left + inset, b.top + inset, b.right - inset, b.bottom - inset)
                canvas.drawRoundRect(rect, rad, rad, bgPaint)
                canvas.drawRoundRect(rect, rad, rad, borderPaint)

                val cx = b.exactCenterX()
                val cy = b.exactCenterY()
                val minD = minOf(b.width(), b.height()).toFloat()
                val haloR = minD * 0.44f
                val orbR = minD * 0.30f

                val haloCol = Color.parseColor(if (armed) "#9900FF85" else "#99FFD166")
                haloPaint.shader = android.graphics.RadialGradient(
                    cx, cy, haloR,
                    intArrayOf(haloCol, Color.TRANSPARENT),
                    floatArrayOf(0.25f, 1f),
                    android.graphics.Shader.TileMode.CLAMP
                )
                canvas.drawCircle(cx, cy, haloR, haloPaint)

                val coreColors = if (armed) {
                    intArrayOf(
                        Color.parseColor("#F0FFF9"),
                        Color.parseColor("#00FF85"),
                        Color.parseColor("#009E60"),
                        Color.parseColor("#022C22")
                    )
                } else {
                    intArrayOf(
                        Color.parseColor("#FFFBEB"),
                        Color.parseColor("#FFD166"),
                        Color.parseColor("#C57B14"),
                        Color.parseColor("#3B2204")
                    )
                }
                corePaint.shader = android.graphics.RadialGradient(
                    cx - orbR * 0.28f, cy - orbR * 0.28f, orbR * 1.25f,
                    coreColors,
                    floatArrayOf(0f, 0.38f, 0.78f, 1f),
                    android.graphics.Shader.TileMode.CLAMP
                )
                canvas.drawCircle(cx, cy, orbR, corePaint)
                canvas.drawCircle(cx, cy, orbR, rimPaint)
                canvas.drawCircle(cx - orbR * 0.30f, cy - orbR * 0.30f, orbR * 0.22f, specPaint)
            }

            override fun setAlpha(alpha: Int) { bgPaint.alpha = alpha }
            override fun setColorFilter(cf: android.graphics.ColorFilter?) {
                bgPaint.colorFilter = cf
                corePaint.colorFilter = cf
            }
            @Suppress("OVERRIDE_DEPRECATION")
            override fun getOpacity(): Int = android.graphics.PixelFormat.TRANSLUCENT
        }

    private fun buildPayloadTriangleIconDrawable(active: Boolean): android.graphics.drawable.Drawable =
        object : android.graphics.drawable.Drawable() {
            private val bgPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                style = android.graphics.Paint.Style.FILL
            }
            private val borderPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.parseColor(if (active) "#6EE7B7" else "#263559")
                alpha = if (active) 235 else 200
                style = android.graphics.Paint.Style.STROKE
                strokeWidth = 1.2f * dp
            }
            private val triPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.parseColor(if (active) "#041219" else "#7E90B5")
                style = android.graphics.Paint.Style.FILL
            }

            override fun draw(canvas: android.graphics.Canvas) {
                val b = bounds
                if (b.isEmpty) return
                val rad = 9f * dp
                val inset = borderPaint.strokeWidth * 0.5f
                val rect = android.graphics.RectF(b.left + inset, b.top + inset, b.right - inset, b.bottom - inset)
                if (active) {
                    bgPaint.shader = android.graphics.LinearGradient(
                        rect.left, rect.top, rect.right, rect.bottom,
                        Color.parseColor("#00FF85"), Color.parseColor("#00D4AA"),
                        android.graphics.Shader.TileMode.CLAMP
                    )
                } else {
                    bgPaint.shader = null
                    bgPaint.color = Color.parseColor("#111A30")
                }
                canvas.drawRoundRect(rect, rad, rad, bgPaint)
                canvas.drawRoundRect(rect, rad, rad, borderPaint)

                val cx = b.exactCenterX()
                val cy = b.exactCenterY()
                val r = minOf(b.width(), b.height()) * 0.28f
                triPaint.pathEffect = android.graphics.CornerPathEffect((r * 0.18f).coerceAtLeast(1.5f))

                val path = android.graphics.Path().apply {
                    moveTo(cx - r * 0.58f, cy - r * 0.84f)
                    lineTo(cx + r * 0.92f, cy)
                    lineTo(cx - r * 0.58f, cy + r * 0.84f)
                    close()
                }
                canvas.drawPath(path, triPaint)
            }

            override fun setAlpha(alpha: Int) { bgPaint.alpha = alpha }
            override fun setColorFilter(cf: android.graphics.ColorFilter?) {
                bgPaint.colorFilter = cf
                triPaint.colorFilter = cf
            }
            @Suppress("OVERRIDE_DEPRECATION")
            override fun getOpacity(): Int = android.graphics.PixelFormat.TRANSLUCENT
        }

    private fun setPayloadDraft(text: String, fromVoice: Boolean = true) {
        if (!::payloadInput.isInitialized) return
        val clean = text.trim()
        payloadInput.setText(clean)
        payloadInput.setSelection(clean.length)
        payloadInput.requestLayout()
        if (::bottomControlsRow.isInitialized) bottomControlsRow.requestLayout()
        syncPayloadBarState(highlightVoice = fromVoice && clean.isNotEmpty())
        if (fromVoice && clean.isNotEmpty()) {
            DevHubClient.emitThirdEyeAsync(
                "OK", "L4", "P16", "E05", "S1", null,
                "Voice set_prompt (${clean.length}c): ${clean.take(64)}"
            )
        }
    }

    private fun getPayloadDraft(): String {
        if (!::payloadInput.isInitialized) return ""
        return payloadInput.text?.toString()?.trim().orEmpty()
    }

    private fun syncPayloadBarState(highlightVoice: Boolean = false) {
        if (!::payloadInput.isInitialized || !::payloadSendBtn.isInitialized) return
        val hasText = !payloadInput.text.isNullOrBlank()
        val strokeHex = when {
            highlightVoice -> "#00F5D4"
            hasText -> "#00FF85"
            else -> "#233256"
        }
        payloadInput.background = roundedBg("#0E1528", strokeHex, 10f, if (hasText) 2 else 1)
        payloadSendBtn.text = ""
        payloadSendBtn.background = buildPayloadTriangleIconDrawable(active = hasText)
    }

    private fun firePayloadDraft(fromVoice: Boolean = false): String {
        val draft = getPayloadDraft()
        if (draft.isEmpty()) {
            flash("PAYLOAD EMPTY", "Speak or type a prompt first", "amber", 1400L)
            return "empty"
        }
        if (PatchOrchestrator.isBusy()) {
            flash("PATCH BUSY", "Wait or cancel active loop", "amber", 1400L)
            return "already_running"
        }
        runCatching {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager
            imm?.hideSoftInputFromWindow(payloadInput.windowToken, 0)
            payloadInput.clearFocus()
        }
        ThirdEyeLoopController.startLoop("PATCH: ${draft.take(32)}", 0)
        ThirdEyeLoopController.completeStage(0, 0L, draft.take(48))
        DevHubClient.emitThirdEyeAsync(
            "OK", "L4", "P16", "E05", "S1", null,
            "${if (fromVoice) "Voice" else "Tap"} click_payload [${PatchOrchestrator.getActiveRepo()}]: ${draft.take(64)}"
        )
        publishThirdEyeDeviceHeartbeat(force = true)
        flash(
            if (fromVoice) "VOICE -> PAYLOAD" else "PAYLOAD FIRED",
            draft.take(56),
            "purple",
            1600L
        )
        PatchOrchestrator.submitVoicePatch(draft) { feedback ->
            liveVoice?.sendSystemUpdate(feedback)
        }
        setPayloadDraft("", fromVoice = false)
        return "fired"
    }

    private fun syncGlobalBarState() {
        if (::globalAiBtn.isInitialized) {
            val aiOpen = ::claudePane.isInitialized && claudePane.isVisible()
            globalAiBtn.text = ""
            globalAiBtn.contentDescription = if (aiOpen) "AI Pane Open (Neural Network)" else "Open AI Pane (Neural Network)"
            globalAiBtn.background = buildNeuralNetIconDrawable(active = aiOpen)
        }
        if (::globalMicBtn.isInitialized) {
            globalMicBtn.text = ""
            when {
                micMode -> {
                    globalMicBtn.background = buildGeminiStarIconDrawable(live = true)
                    globalMicBtn.contentDescription = "Gemini IDE Live Active (tap for Normal AI Orb)"
                    globalMicBtn.alpha = 1.0f
                }
                ideMicMode -> {
                    globalMicBtn.background = buildGeminiStarIconDrawable(live = false)
                    globalMicBtn.contentDescription = "Gemini IDE Mode (tap for Normal AI Orb)"
                    globalMicBtn.alpha = 1.0f
                }
                else -> {
                    val fvRunning = com.q.app.fastvoice.FastVoiceService.isRunning
                    globalMicBtn.background = buildAiOrbIconDrawable(armed = fvRunning)
                    globalMicBtn.contentDescription = if (fvRunning) {
                        "Normal Mode AI Orb Active (tap for Gemini IDE)"
                    } else {
                        "Normal Mode AI Orb Paused (tap for Gemini IDE)"
                    }
                    globalMicBtn.alpha = 1.0f
                }
            }
        }
    }
    private fun updateNormalVoiceUi() {
        syncGlobalBarState()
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
                text = "Tap eye to show repos"
                textSize = (10f * m.scale).coerceIn(8f, 13f)
                typeface = Typeface.MONOSPACE
                setTextColor(Color.parseColor("#FCD34D"))
                gravity = Gravity.CENTER
                setPadding(px(8), 0, px(8), 0)
                setOnClickListener { showRepoVisibilityDialog() }
            }
            repoTabsRow.addView(emptyLbl)
            return
        }

        val darkBase = Color.parseColor("#0D1426")
        val lightText = Color.parseColor("#F8FAFC")
        visible.forEachIndexed { idx, entry ->
            val key = GitHubRepoEngine.shortRepoKey(entry.fullName)
            val isCur = key.equals(activeKey, ignoreCase = true)
            val baseColor = REPO_PALETTE[idx % REPO_PALETTE.size]
            val tabW = m.repoBtnW + if (idx < m.repoRem) 1 else 0

            val tab = TextView(this).apply {
                tag = "repo_tab"
                text = entry.name
                typeface = Typeface.MONOSPACE
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(
                    if (isCur) Color.parseColor("#050814")
                    else blendColor(baseColor, lightText, 0.42f)
                )
                background = GradientDrawable().apply {
                    cornerRadius = 8f * dp
                    if (isCur) {
                        setColor(baseColor)
                        setStroke(px(1).coerceAtLeast(2), blendColor(baseColor, Color.WHITE, 0.65f))
                    } else {
                        setColor(blendColor(darkBase, baseColor, 0.16f))
                        setStroke(px(1), blendColor(darkBase, baseColor, 0.48f))
                    }
                }
                alpha = 1.0f
                layoutParams = LinearLayout.LayoutParams(tabW, m.rowH).apply {
                    marginEnd = if (idx == visible.lastIndex) 0 else m.gap
                }
                setOnClickListener {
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
        val existing = liveVoice
        if (ideMicMode || (existing != null && existing.isActive())) {
            setUniversalMicMode(ide = false, silent = false, startLive = false)
            return
        }
        setUniversalMicMode(ide = true, silent = false, startLive = true)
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
                        val activeLbl = if (Looper.myLooper() == Looper.getMainLooper()) {
                            runCatching { PatchOrchestrator.activeAiLabel() }.getOrDefault("AI")
                        } else {
                            var lbl = "AI"
                            val latch = java.util.concurrent.CountDownLatch(1)
                            mainHandler.post {
                                lbl = runCatching { PatchOrchestrator.activeAiLabel() }.getOrDefault("AI")
                                latch.countDown()
                            }
                            runCatching { latch.await(400L, java.util.concurrent.TimeUnit.MILLISECONDS) }
                            lbl
                        }
                        obj.put("activeProvider", activeLbl)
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
                    },
                    onSetPayloadPrompt = { draft ->
                        setPayloadDraft(draft, fromVoice = true)
                    },
                    onGetPayloadPrompt = {
                        getPayloadDraft()
                    },
                    onClickPayload = {
                        firePayloadDraft(fromVoice = true)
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

        @JavascriptInterface
        fun injectRepairPacket(packet: String) {
            val clean = packet.trim()
            if (clean.isEmpty()) return
            mainHandler.post {
                setPayloadDraft(clean, fromVoice = false)
                flash("THIRD EYE -> PAYLOAD", "Repair packet drafted (${clean.length}c)", "cyan", 1800L)
                DevHubClient.emitThirdEyeAsync(
                    "OK", "L4", "P16", "E05", "S1", null,
                    "THIRD_EYE repair packet injected (${clean.length}c)"
                )
            }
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
        mainHandler.postDelayed({ publishThirdEyeDeviceHeartbeat(force = false) }, 900L)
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
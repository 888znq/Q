package com.q.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.net.http.SslError
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.CookieManager
import android.webkit.PermissionRequest
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.abs

class MainActivity : Activity() {

    companion object {
        private const val PREFS_NAME = "q_cutter_workspace_v1"
        private const val KEY_SPLIT_RATIO = "split_ratio"
        private const val KEY_TOP_URL = "top_url"
        private const val KEY_BOTTOM_URL = "bottom_url"
        private const val KEY_TOP_ZOOM = "top_zoom_pct"
        private const val KEY_BOTTOM_ZOOM = "bottom_zoom_pct"

        private const val DEFAULT_TOP_URL = "https://fftbot-8edi.onrender.com/"
        private const val ALT_TOP_URL = "https://fftbot-8edi.onrender.com/"
        private const val DEFAULT_BOTTOM_URL = "https://gemini.google.com"
        const val DEFAULT_LIVE_MODEL = Gemini4LiveConfig.DEFAULT_MODEL

        private const val MIN_ZOOM_PCT = 40
        private const val MAX_ZOOM_PCT = 200
        private const val REQ_RECORD_AUDIO = 401
        private val GEMINI_API_KEY: String get() = QKey.value
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var dp = 1f

    private var splitRatio = 46f
    private var topZoomPct = 100
    private var bottomZoomPct = 100

    private var sessionReady = false
    private var micMode = false
    private var liveVoice: GeminiLiveVoice? = null
    private var topHadError = false
    private var flashHideRunnable: Runnable? = null
    private var topStatusHideRunnable: Runnable? = null

    private lateinit var workspace: LinearLayout
    private lateinit var topPane: FrameLayout
    private lateinit var bottomPane: LinearLayout
    private lateinit var topWebView: WebView
    private lateinit var bottomWebView: WebView
    private lateinit var sessions: SessionCloner
    private lateinit var topStatusPill: TextView
    private lateinit var splitterHandle: View
    private lateinit var urlInput: EditText
    private lateinit var loopFill: View
    private lateinit var loopStatusBar: LinearLayout
    private lateinit var loopStatusText: TextView
    private lateinit var btnApplyLate: Button
    private lateinit var btnDismissStatus: TextView
    private lateinit var barPrompt: EditText
    private lateinit var btnMic: Button
    private lateinit var btnPayload: Button
    private lateinit var btnShot: Button

    private lateinit var flashLayer: FrameLayout
    private lateinit var flashBox: LinearLayout
    private lateinit var flashTitle: TextView
    private lateinit var flashSub: TextView

    @SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
    @Suppress("DEPRECATION")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        QKey.load(applicationContext)
        dp = resources.displayMetrics.density

        window.statusBarColor = Color.parseColor("#000000")
        window.navigationBarColor = Color.parseColor("#050811")
        WebView.setWebContentsDebuggingEnabled(true)

        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        splitRatio = prefs.getFloat(KEY_SPLIT_RATIO, 46f).coerceIn(12f, 88f)
        topZoomPct = prefs.getInt(KEY_TOP_ZOOM, 100).coerceIn(MIN_ZOOM_PCT, MAX_ZOOM_PCT)
        bottomZoomPct = prefs.getInt(KEY_BOTTOM_ZOOM, 100).coerceIn(MIN_ZOOM_PCT, MAX_ZOOM_PCT)

        val rawTopUrl = prefs.getString(KEY_TOP_URL, DEFAULT_TOP_URL) ?: DEFAULT_TOP_URL
        val savedTopUrl = if (rawTopUrl.contains("fftbot-8edi.onrender.com", ignoreCase = true)) {
            prefs.edit().putString(KEY_TOP_URL, DEFAULT_TOP_URL).apply()
            DEFAULT_TOP_URL
        } else {
            rawTopUrl
        }
        val root = ZoomObservingFrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#000000"))
            fitsSystemWindows = true
            isFocusableInTouchMode = true
        }

        val appCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }

        // ---- 1. Split Workspace (Top Render WebView + Splitter + Bottom AI WebView) ----
        workspace = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }

        // Top Pane: Live Render Bot WebView (wall-fitting reflow pinch zoom)
        topPane = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#000000"))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                splitRatio
            )
        }
        topWebView = WebView(this).apply {
            setBackgroundColor(Color.parseColor("#000000"))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            configureWebView(this, isBottomAi = false)
            attachReflowPinchZoom(this, isTop = true)
        }
        topPane.addView(topWebView)

        topStatusPill = TextView(this).apply {
            text = "LOADING RENDER..."
            textSize = 10f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#00F5D4"))
            background = roundedBg("#DD050814", "#00F5D4", 99f)
            setPadding(px(12), px(4), px(12), px(4))
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL
            ).apply {
                topMargin = px(6)
                marginStart = px(10)
                marginEnd = px(10)
            }
            setOnClickListener { showTopUrlDialog() }
        }
        topPane.addView(topStatusPill)
        workspace.addView(topPane)

        // Adjustable Edge-to-Edge Thin Line Splitter (2dp visual, 16dp invisible grab zone)
        val lineH = px(2)
        val hitPad = px(7)
        val splitterBar = FrameLayout(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
            translationZ = 12f * dp
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                lineH + hitPad * 2
            ).apply {
                topMargin = -hitPad
                bottomMargin = -hitPad
            }
        }
        splitterHandle = View(this).apply {
            setBackgroundColor(Color.parseColor("#334155"))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                lineH,
                Gravity.CENTER
            )
        }
        splitterBar.addView(splitterHandle)
        wireSplitterTouch(splitterBar)
        workspace.addView(splitterBar)

        // Bottom Pane: Real AI WebView (wall-fitting reflow pinch zoom) + URL/Logout Bar + 3dp Progress Strip
        bottomPane = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#05070D"))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                100f - splitRatio
            )
        }

        val aiHost = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }
        // Earlier builds kept a "locked site"; carry it over as the page new sessions open.
        val sessionPrefs = getSharedPreferences("q_sessions", Context.MODE_PRIVATE)
        sessionPrefs.getString("site", null)?.let {
            prefs.edit().putString(KEY_BOTTOM_URL, it).apply()
            sessionPrefs.edit().remove("site").apply()
        }
        sessions = SessionCloner(
            activity = this,
            host = aiHost,
            build = { buildAiWebView(it) },
            home = { prefs.getString(KEY_BOTTOM_URL, DEFAULT_BOTTOM_URL) ?: DEFAULT_BOTTOM_URL },
            canSwitch = { !PatchOrchestrator.isBusy() },
            onShow = { web ->
                bottomWebView = web
                urlInput.clearFocus()
                urlInput.setText(web.url.orEmpty())
                PatchOrchestrator.useAiView(web)
                applyReflowZoom(false, bottomZoomPct, persist = false, notifyResize = true)
            },
            onDrop = { PatchOrchestrator.forgetAiView(it) }
        )
        bottomWebView = sessions.initial()
        bottomPane.addView(aiHost)

        // AI URL Bar + Go (Long-press for AI presets) + Logout
        val urlBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#070A13"))
            setPadding(px(6), px(5), px(6), px(5))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        val savedBottomUrl = prefs.getString(KEY_BOTTOM_URL, DEFAULT_BOTTOM_URL) ?: DEFAULT_BOTTOM_URL
        urlInput = EditText(this).apply {
            setSelectAllOnFocus(true)
            setText(savedBottomUrl)
            hint = "https://gemini.google.com"
            setHintTextColor(Color.parseColor("#64748B"))
            setTextColor(Color.parseColor("#E2E8F0"))
            textSize = 11.5f
            typeface = Typeface.MONOSPACE
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            imeOptions = EditorInfo.IME_ACTION_GO
            background = roundedBg("#0B1020", "#1E293B", 8f)
            setPadding(px(10), px(6), px(10), px(6))
            layoutParams = LinearLayout.LayoutParams(0, px(34), 1f).apply {
                marginEnd = px(6)
            }
            setOnEditorActionListener { _, actionId, event ->
                if (actionId == EditorInfo.IME_ACTION_GO ||
                    actionId == EditorInfo.IME_ACTION_DONE ||
                    (event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
                ) {
                    loadBottomUrl(text.toString())
                    true
                } else false
            }
        }
        urlBar.addView(urlInput)

        val btnGo = makeBarActionBtn("Go", "#E9D5FF", "#241440", "#7C3AED", 12) {
            loadBottomUrl(urlInput.text.toString())
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                px(34)
            ).apply { marginEnd = px(6) }
            setOnLongClickListener {
                showAiPresetDialog()
                true
            }
        }
        urlBar.addView(btnGo)

        val btnReload = makeBarActionBtn("\u21BB", "#E9D5FF", "#241440", "#7C3AED", 12) {
            bottomWebView.reload()
        }.apply {
            textSize = 16f
            layoutParams = LinearLayout.LayoutParams(px(40), px(34))
        }
        urlBar.addView(btnReload)

        val btnHawkeye = makeBarActionBtn("\uD83D\uDC41", "#00F5D4", "#0B1020", "#00F5D4", 8) {
            HawkeyeUi.showInspector(this@MainActivity)
        }.apply {
            textSize = 13f
            minWidth = px(36)
            setPadding(px(6), 0, px(6), 0)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, px(34)).apply { marginStart = px(6) }
            setOnLongClickListener {
                startActivity(android.content.Intent(this@MainActivity, PermGateActivity::class.java).putExtra(PermGateActivity.EXTRA_MANUAL_INSPECT, true))
                true
            }
        }
        urlBar.addView(btnHawkeye)

        bottomPane.addView(urlBar)

        // Compact Patch Watcher Telemetry & Late-Arrival Recovery Strip (hidden when idle)
        loopStatusBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setBackgroundColor(Color.parseColor("#070B16"))
            setPadding(px(8), px(2), px(6), px(2))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        loopStatusText = TextView(this).apply {
            textSize = 10f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#00F5D4"))
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        btnApplyLate = Button(this).apply {
            text = "APPLY PATCH"
            isAllCaps = false
            visibility = View.GONE
            textSize = 9.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#020617"))
            background = roundedBg("#00F5D4", "#00F5D4", 6f)
            minWidth = 0; minimumWidth = 0; minHeight = 0; minimumHeight = 0
            setPadding(px(8), px(2), px(8), px(2))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                px(22)
            ).apply { marginStart = px(6) }
        }
        btnDismissStatus = TextView(this).apply {
            text = "\u2715"
            visibility = View.GONE
            textSize = 11f
            setTextColor(Color.parseColor("#94A3B8"))
            gravity = Gravity.CENTER
            setPadding(px(6), 0, px(4), 0)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                px(22)
            ).apply { marginStart = px(4) }
        }
        loopStatusBar.addView(loopStatusText)
        loopStatusBar.addView(btnApplyLate)
        loopStatusBar.addView(btnDismissStatus)
        bottomPane.addView(loopStatusBar)

        // 3dp Thin Patching Loop Progress Strip
        val loopStrip = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#0B1120"))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                px(3)
            )
        }
        loopFill = View(this).apply {
            setBackgroundColor(Color.parseColor("#00F5D4"))
            layoutParams = FrameLayout.LayoutParams(0, FrameLayout.LayoutParams.MATCH_PARENT)
        }
        loopStrip.addView(loopFill)
        bottomPane.addView(loopStrip)

        workspace.addView(bottomPane)
        appCol.addView(workspace)

        // ---- 2. Bottom Control Bar: [Prompt Box] [Pencil/Mic] [Red/Cyan â–²] [Leaf] ----
        val bottomBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#050811"))
            setPadding(px(6), px(5), px(6), px(5))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                px(44)
            )
        }

        barPrompt = EditText(this).apply {
            hint = "Write prompt..."
            setHintTextColor(Color.parseColor("#64748B"))
            setTextColor(Color.parseColor("#F8FAFC"))
            textSize = 12f
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_SEND
            background = roundedBg("#0D1322", "#334155", 10f)
            setPadding(px(12), px(4), px(12), px(4))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1.0f).apply {
                marginEnd = px(6)
                        }
            setOnTouchListener { _, event ->
                if (event.action == MotionEvent.ACTION_UP && micMode) {
                    liveVoice?.stop()
                    micMode = false
                                        syncMicBtn()
                            }
                            false
                        }
                    }
        bottomBar.addView(barPrompt)

        val btnGroup = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1.35f)
        }

        btnMic = makeEqualControlBtn("\u270E", "#E2E8F0", "#111827", "#334155") {
            toggleGeminiVoice()
        }
        btnPayload = makeEqualControlBtn("\u25B2", "#FFFFFF", "#FF2E5B", "#FF2E5B") {
            if (!sessionReady) {
                flash("STEP 1 GATE (RED \u25B2)", "Next patch wires DEV_HUB init -> READY", "red")
            } else {
                flash("PAYLOAD READY (CYAN \u25B2)", "Next patch injects 3-in-1 into AI WebView", "cyan")
            }
        }
        btnShot = makeEqualControlBtn("\uD83C\uDF43", "#E9D5FF", "#241440", "#7C3AED") {
            flash("SCREENSHOT HOOK", "Next patch captures live top pane bitmap", "purple")
        }.apply {
            (layoutParams as LinearLayout.LayoutParams).marginEnd = 0
        }

        btnGroup.addView(btnMic)
        btnGroup.addView(btnPayload)
        btnGroup.addView(btnShot)
        btnShot.tag = "q_shot"
        (btnShot.layoutParams as? LinearLayout.LayoutParams)?.marginEnd = px(4)

        val btnSwitch = makeEqualControlBtn("", "#FFFFFF", "#111827", "#334155") {}.apply {
            textSize = 18f; (layoutParams as LinearLayout.LayoutParams).marginEnd = 0
        }
        sessions.bindSwitch(btnSwitch)

        val btnChat = makeEqualControlBtn("\uD83D\uDCCB", "#E2E8F0", "#111827", "#334155") {
            if (PatchOrchestrator.isBusy()) flash("PATCH RUNNING", "Extract when it finishes", "amber")
            else ChatExtractor.extract(this@MainActivity, bottomWebView)
        }
        btnGroup.addView(btnChat)
        btnGroup.addView(btnSwitch)
        bottomBar.addView(btnGroup)

        appCol.addView(bottomBar)
        root.addView(appCol)

        // ---- 3. Non-Blocking Top Flash Confirmation Pill ----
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
                topMargin = px(12)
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
        root.addView(flashLayer)

        PatchOrchestrator.attach(
            activity = this,
            topWebView = topWebView,
            bottomWebView = bottomWebView,
            loopFill = loopFill,
            barPrompt = barPrompt,
            btnPayload = btnPayload,
            dp = dp,
            onFlash = { t, s, c -> flash(t, s, c) },
            loopStatusBar = loopStatusBar,
            loopStatusText = loopStatusText,
            btnApplyLate = btnApplyLate,
            btnDismissStatus = btnDismissStatus
        )
        HawkeyeEngine.attachActivity(this) { st, pending ->
            val hex = when {
                st == "B" -> "#FF2E5B"
                st == "D" || pending > 0 -> "#F59E0B"
                st == "O" -> "#10B981"
                else -> "#00F5D4"
            }
            val badge = if (pending > 0) (if (pending > 9) "9+" else "$pending") else ""
            btnHawkeye.text = "\uD83D\uDC41$badge"
            btnHawkeye.background = roundedBg(if (pending > 0) "#1F1218" else "#0B1020", hex, 8f)
            btnHawkeye.setTextColor(Color.parseColor(hex))
        }
        BarSizer.attach(bottomBar, urlInput.parent as android.view.ViewGroup) { bottomZoomPct }
        btnShot.visibility = android.view.View.GONE
        setContentView(root)
        syncMicBtn()
        syncPayloadBtn()

        val autoTestRx = object : android.content.BroadcastReceiver() {
            override fun onReceive(ctx: android.content.Context?, intent: android.content.Intent?) {
                val cmd = intent?.getStringExtra("cmd").orEmpty()
                runOnUiThread {
                    when (cmd) {
                        "init" -> btnPayload.performClick()
                        "prompt" -> {
                            val txt = intent?.getStringExtra("text").orEmpty().trim()
                            if (txt.isNotEmpty()) {
                                barPrompt.setText(txt)
                                barPrompt.setSelection(txt.length)
                                btnPayload.performClick()
                            }
                        }
                        "watcher_status" -> {
                            android.util.Log.i("QPatchWatcher", "DIAG " + PatchOrchestrator.getWatcherDiagnostics())
                        }
                        "sim_slow" -> {
                            PatchOrchestrator.simulateSlowWarningForTest()
                        }
                        "sim_late_patch" -> {
                            val raw = intent?.getStringExtra("patch").orEmpty()
                            if (raw.isNotBlank()) PatchOrchestrator.simulateLatePatchForTest(raw, "adb-sim")
                        }
                        "apply_late" -> {
                            PatchOrchestrator.applyPendingLatePatch()
                        }
                    }
                }
            }
        }
        val autoTestFilter = android.content.IntentFilter("com.q.app.AUTO_TEST")
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            registerReceiver(autoTestRx, autoTestFilter, android.content.Context.RECEIVER_EXPORTED)
        } else {
            registerReceiver(autoTestRx, autoTestFilter)
        }
        root.addOnAttachStateChangeListener(object : android.view.View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: android.view.View) {}
            override fun onViewDetachedFromWindow(v: android.view.View) {
                try { unregisterReceiver(autoTestRx) } catch (_: Exception) {}
            }
        })

        // Load real endpoints into Top and Bottom WebViews
        showTopStatus("LOADING ${shortHost(savedTopUrl)}...", isError = false, autoHideMs = 0L)
        topWebView.loadUrl(savedTopUrl)
        bottomWebView.loadUrl(savedBottomUrl)
    }

    private fun buildAiWebView(sessionId: Int): WebView = WebView(this).apply {
        SessionCloner.applyProfile(this, sessionId)
        setBackgroundColor(Color.parseColor("#05070D"))
        layoutParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        )
        configureWebView(this, isBottomAi = true)
        attachReflowPinchZoom(this, isTop = false)
        // The patch bridge has to be added before the first page load.
        PatchOrchestrator.prepareAiView(this)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachReflowPinchZoom(wv: WebView, isTop: Boolean) {
        var pinchActive = false
        var ignoreUntilUp = false
        var dispatchingCancel = false
        var floatZoom = (if (isTop) topZoomPct else bottomZoomPct).toFloat()
        var lastApplyMs = 0L

        val detector = ScaleGestureDetector(
            this,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScaleBegin(d: ScaleGestureDetector): Boolean {
                    pinchActive = true
                    ignoreUntilUp = true
                    floatZoom = (if (isTop) topZoomPct else bottomZoomPct).toFloat()
                    lastApplyMs = 0L

                    val now = SystemClock.uptimeMillis()
                    val cancelEv = MotionEvent.obtain(now, now, MotionEvent.ACTION_CANCEL, 0f, 0f, 0)
                    dispatchingCancel = true
                    wv.onTouchEvent(cancelEv)
                    dispatchingCancel = false
                    cancelEv.recycle()
                    return true
                }

                override fun onScale(d: ScaleGestureDetector): Boolean {
                    val factor = d.scaleFactor
                    if (!factor.isFinite() || factor <= 0f) return false

                    floatZoom = (floatZoom * factor).coerceIn(MIN_ZOOM_PCT.toFloat(), MAX_ZOOM_PCT.toFloat())
                    val pct = floatZoom.toInt()
                    val now = SystemClock.uptimeMillis()
                    if (now - lastApplyMs >= 28L) {
                        lastApplyMs = now
                        applyReflowZoom(isTop, pct, persist = false, notifyResize = false)
                        flash(
                            if (isTop) "TOP ZOOM $pct%" else "AI ZOOM $pct%",
                            "",
                            if (isTop) "cyan" else "purple",
                            durationMs = 550L
                        )
                    }
                    return true
                }

                override fun onScaleEnd(d: ScaleGestureDetector) {
                    val rawPct = floatZoom.toInt().coerceIn(MIN_ZOOM_PCT, MAX_ZOOM_PCT)
                    val finalPct = if (rawPct in 97..103) 100 else rawPct
                    applyReflowZoom(isTop, finalPct, persist = true, notifyResize = true)
                    flash(
                        if (isTop) "TOP ZOOM $finalPct%" else "AI ZOOM $finalPct%",
                        if (finalPct == 100) "Default fit" else "Auto-fit to pane width",
                        if (isTop) "cyan" else "purple",
                        durationMs = 800L
                    )
                    pinchActive = false
                }
            }
        )

        wv.setOnTouchListener { view, event ->
            if (dispatchingCancel) return@setOnTouchListener false
            if (event.pointerCount >= 2) {
                view.parent?.requestDisallowInterceptTouchEvent(true)
            }
            detector.onTouchEvent(event)
            val consume = pinchActive || ignoreUntilUp || event.pointerCount >= 2
            if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
                pinchActive = false
                ignoreUntilUp = false
            }
            consume
        }
    }

    private fun applyReflowZoom(isTop: Boolean, pct: Int, persist: Boolean, notifyResize: Boolean) {
        val clamped = pct.coerceIn(MIN_ZOOM_PCT, MAX_ZOOM_PCT)
        if (isTop) {
            topZoomPct = clamped
        } else {
            bottomZoomPct = clamped
        }

        val wv = if (isTop) topWebView else bottomWebView
        val zoomVal = if (clamped == 100) "''" else "($clamped/100)"
        val overflowVal = if (clamped == 100) "''" else "'clip'"
        val resizeJs = if (notifyResize) "window.dispatchEvent(new Event('resize'));" else ""
        val js = "(function(){" +
            "var r=document.documentElement;" +
            "if(r){r.style.zoom=$zoomVal;r.style.overflowX=$overflowVal;}" +
            "if(window.scrollX){window.scrollTo(0,window.scrollY);}" +
            resizeJs +
            "})();"
        wv.evaluateJavascript(js, null)

        if (persist) {
            getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putInt(if (isTop) KEY_TOP_ZOOM else KEY_BOTTOM_ZOOM, clamped)
                .apply()
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configureWebView(wv: WebView, isBottomAi: Boolean) {
        wv.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            allowFileAccess = true
            mediaPlaybackRequiresUserGesture = false
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            cacheMode = WebSettings.LOAD_DEFAULT
            useWideViewPort = true
            loadWithOverviewMode = true
            // Disable optical magnification so two-finger pinch drives layout reflow zoom cleanly
            setSupportZoom(false)
            builtInZoomControls = false
            displayZoomControls = false
            javaScriptCanOpenWindowsAutomatically = true
            setSupportMultipleWindows(false)
            userAgentString = cleanChromeUserAgent()
        }

        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(wv, true)
        }

        wv.webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: PermissionRequest?) {
                request?.let {
                    mainHandler.post { runCatching { it.grant(it.resources) } }
                }
            }

            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                super.onProgressChanged(view, newProgress)
                if (!isBottomAi && !topHadError && newProgress in 1..99) {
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
                if (!isBottomAi) {
                    topHadError = false
                    showTopStatus("CONNECTING ${shortHost(url)}...", isError = false, autoHideMs = 0L)
                } else if (view === bottomWebView && !url.isNullOrBlank() && !urlInput.hasFocus()) {
                    urlInput.setText(url)
                }
            }

            // Sites like ChatGPT change the address without loading a new page.
            override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                super.doUpdateVisitedHistory(view, url, isReload)
                if (isBottomAi && view === bottomWebView && !url.isNullOrBlank() && !urlInput.hasFocus()) {
                    urlInput.setText(url)
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                view?.let { SessionCloner.cookies(it).flush() }
                val isTop = !isBottomAi
                val savedZoom = if (isTop) topZoomPct else bottomZoomPct
                if (savedZoom != 100) {
                    applyReflowZoom(isTop, savedZoom, persist = false, notifyResize = true)
                    mainHandler.postDelayed({
                        applyReflowZoom(isTop, savedZoom, persist = false, notifyResize = true)
                    }, 700L)
                }

                if (isTop) {
                    if (!topHadError) {
                        showTopStatus("LIVE \u00B7 ${shortHost(url)}", isError = false, autoHideMs = 1400L)
                    }
                } else if (view === bottomWebView && !url.isNullOrBlank() && !urlInput.hasFocus()) {
                    urlInput.setText(url)
                }
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                super.onReceivedError(view, request, error)
                if (!isBottomAi && request?.isForMainFrame == true) {
                    topHadError = true
                    val desc = error?.description?.toString() ?: "Load failed"
                    showTopStatus("ERR: $desc \u00B7 TAP TO EDIT URL", isError = true, autoHideMs = 0L)
                    HawkeyeEngine.reportWebViewError("TOP", request.url?.toString(), desc)
                }
            }

            override fun onReceivedHttpError(
                view: WebView?,
                request: WebResourceRequest?,
                errorResponse: WebResourceResponse?
            ) {
                super.onReceivedHttpError(view, request, errorResponse)
                if (!isBottomAi && request?.isForMainFrame == true) {
                    topHadError = true
                    val code = errorResponse?.statusCode ?: 0
                    showTopStatus("HTTP $code (${shortHost(request.url?.toString())}) \u00B7 TAP URL", isError = true, autoHideMs = 0L)
                    if (code >= 500) HawkeyeEngine.reportWebViewError("TOP_HTTP", request.url?.toString(), "HTTP $code")
                }
            }

            override fun onReceivedSslError(
                view: WebView?,
                handler: SslErrorHandler?,
                error: SslError?
            ) {
                handler?.cancel()
                if (!isBottomAi) {
                    topHadError = true
                    showTopStatus("SSL ERR \u00B7 TAP TO EDIT URL", isError = true, autoHideMs = 0L)
                }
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

    private fun cleanChromeUserAgent(): String {
        val def = WebSettings.getDefaultUserAgent(this)
        return def
            .replace("; wv", "")
            .replace(Regex("Version/\\d+\\.\\d+\\s*"), "")
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun wireSplitterTouch(splitterBar: FrameLayout) {
        var lastTapMs = 0L
        var downRawY = 0f
        var moved = false
        var longPressed = false
        val longPressRunnable = Runnable {
            longPressed = true
            showTopUrlDialog()
        }

        splitterBar.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    val now = System.currentTimeMillis()
                    if (now - lastTapMs < 280L) {
                        lastTapMs = 0L
                        mainHandler.removeCallbacks(longPressRunnable)
                        applySplitRatio(50f, persist = true)
                        flash("SPLIT RESET", "50% / 50%", "cyan")
                        return@setOnTouchListener true
                    }
                    lastTapMs = now
                    downRawY = event.rawY
                    moved = false
                    longPressed = false
                    splitterHandle.setBackgroundColor(Color.parseColor("#00F5D4"))
                    mainHandler.postDelayed(longPressRunnable, 550L)
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    if (longPressed) return@setOnTouchListener true
                    if (!moved && abs(event.rawY - downRawY) > px(6)) {
                        moved = true
                        mainHandler.removeCallbacks(longPressRunnable)
                    }
                    if (moved) {
                        val loc = IntArray(2)
                        workspace.getLocationOnScreen(loc)
                        val h = workspace.height.toFloat().coerceAtLeast(1f)
                        val pct = (((event.rawY - loc[1]) / h) * 100f).coerceIn(12f, 88f)
                        applySplitRatio(pct, persist = false)
                    }
                    true
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    mainHandler.removeCallbacks(longPressRunnable)
                    splitterHandle.setBackgroundColor(Color.parseColor("#334155"))
                    if (moved) {
                        applySplitRatio(splitRatio, persist = true)
                    }
                    true
                }

                else -> false
            }
        }
    }

    private fun applySplitRatio(pct: Float, persist: Boolean) {
        splitRatio = pct.coerceIn(12f, 88f)
        (topPane.layoutParams as LinearLayout.LayoutParams).weight = splitRatio
        (bottomPane.layoutParams as LinearLayout.LayoutParams).weight = 100f - splitRatio
        topPane.requestLayout()
        bottomPane.requestLayout()
        if (persist) {
            getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putFloat(KEY_SPLIT_RATIO, splitRatio)
                .apply()
        }
    }

    private fun normalizeUrl(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        return if (trimmed.startsWith("http://", ignoreCase = true) ||
            trimmed.startsWith("https://", ignoreCase = true)
        ) trimmed else "https://$trimmed"
    }

    private fun loadBottomUrl(raw: String) {
        val text = raw.trim()
        val isSearch = !text.startsWith("http", ignoreCase = true) && (text.contains(' ') || !text.contains('.'))
        val target = if (isSearch && text.isNotEmpty()) {
            "https://www.google.com/search?q=" + Uri.encode(text)
        } else {
            normalizeUrl(text) ?: return
        }
        (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
            .hideSoftInputFromWindow(urlInput.windowToken, 0)
        urlInput.setText(target)
        urlInput.clearFocus()
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_BOTTOM_URL, target)
            .apply()
        sessionReady = false
        syncPayloadBtn()
        PatchOrchestrator.onAiProviderSwitched()
        bottomWebView.loadUrl(target)
        flash("AI PANE LOADING", target, "purple")
    }

    private fun loadTopUrl(raw: String) {
        val target = normalizeUrl(raw) ?: return
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_TOP_URL, target)
            .apply()
        topHadError = false
        showTopStatus("LOADING ${shortHost(target)}...", isError = false, autoHideMs = 0L)
        topWebView.clearCache(true)
        topWebView.loadUrl(target)
        flash("TOP PANE LOADING", target, "cyan")
    }

    private fun showAiPresetDialog() {
        val labels = arrayOf(
            "Gemini (Default)",
            "ChatGPT",
            "Claude",
            "Reload Current AI Page"
        )
        val urls = arrayOf(
            "https://gemini.google.com",
            "https://chatgpt.com",
            "https://claude.ai"
        )
        AlertDialog.Builder(this)
            .setTitle("Bottom AI Pane")
            .setItems(labels) { _, which ->
                if (which < urls.size) {
                    loadBottomUrl(urls[which])
                } else {
                    bottomWebView.reload()
                    flash("AI PANE RELOADED", bottomWebView.url ?: "", "purple")
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showTopUrlDialog() {
        val cur = topWebView.url ?: getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_TOP_URL, DEFAULT_TOP_URL) ?: DEFAULT_TOP_URL
        val input = EditText(this).apply {
            setText(cur)
            hint = "https://your-render-app.onrender.com/"
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        }
        AlertDialog.Builder(this)
            .setTitle("Top Pane Render URL")
            .setMessage("Presets:\n1) $DEFAULT_TOP_URL\n2) $ALT_TOP_URL")
            .setView(input)
            .setPositiveButton("Load") { _, _ -> loadTopUrl(input.text.toString()) }
            .setNeutralButton("Hard Reload") { _, _ ->
                topHadError = false
                showTopStatus("RELOADING ${shortHost(cur)}...", isError = false, autoHideMs = 0L)
                topWebView.clearCache(true)
                topWebView.reload()
            }
            .setNegativeButton("Switch DRV/FFT") { _, _ ->
                val next = if (cur.contains("fftbot", ignoreCase = true)) ALT_TOP_URL else DEFAULT_TOP_URL
                loadTopUrl(next)
            }
            .show()
    }

    private fun toggleGeminiVoice() {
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
        val voice = liveVoice ?: GeminiLiveVoice(
            apiKey = GEMINI_API_KEY,
                context = this@MainActivity,
            getCurrentPrompt = { barPrompt.text.toString() },
            onSetPrompt = { txt ->
                barPrompt.setText(txt)
                barPrompt.setSelection(txt.length)
            },
            onClickPayload = { PatchOrchestrator.triggerPayload() },
            onStatus = { title, sub, tone ->
                flash(title, sub, tone)
            },
            onStateChanged = { active ->
                micMode = active
                syncMicBtn()
            }
        ).also { liveVoice = it }
        voice.start()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_RECORD_AUDIO) {
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                startGeminiVoice()
            } else {
                flash("MIC DENIED", "Allow microphone permission to use Gemini Live", "red")
            }
        }
    }
    private fun syncMicBtn() {
        btnMic.text = if (micMode) "\uD83C\uDF99" else "\u270E"
        btnMic.background = if (micMode) {
            roundedBg("#3B174E", "#C084FC", 10f)
        } else {
            roundedBg("#111827", "#334155", 10f)
        }
        barPrompt.hint = if (micMode) "Mic Mode \u00B7 speak to write..." else "Write prompt..."
    }

    private fun syncPayloadBtn() {
        btnPayload.background = if (sessionReady) {
            roundedBg("#00F5D4", "#00F5D4", 10f)
        } else {
            roundedBg("#FF2E5B", "#FF2E5B", 10f)
        }
        btnPayload.setTextColor(Color.parseColor(if (sessionReady) "#020617" else "#FFFFFF"))
    }

    private fun flash(title: String, sub: String, tone: String = "cyan", durationMs: Long = 1500L) {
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

    private fun makeBarActionBtn(
        label: String,
        fgHex: String,
        bgHex: String,
        strokeHex: String,
        padHDp: Int,
        onClick: () -> Unit
    ): Button = Button(this).apply {
        text = label
        isAllCaps = false
        setTextColor(Color.parseColor(fgHex))
        textSize = 11f
        typeface = Typeface.DEFAULT_BOLD
        background = roundedBg(bgHex, strokeHex, 8f)
        minWidth = 0
        minimumWidth = 0
        minHeight = 0
        minimumHeight = 0
        setPadding(px(padHDp), 0, px(padHDp), 0)
        setOnClickListener { onClick() }
    }

    private fun makeEqualControlBtn(
        label: String,
        fgHex: String,
        bgHex: String,
        strokeHex: String,
        onClick: () -> Unit
    ): Button = Button(this).apply {
        text = label
        isAllCaps = false
        setTextColor(Color.parseColor(fgHex))
        textSize = 14f
        typeface = Typeface.DEFAULT_BOLD
        background = roundedBg(bgHex, strokeHex, 10f)
        minWidth = 0
        minimumWidth = 0
        minHeight = 0
        minimumHeight = 0
        setPadding(0, 0, 0, 0)
        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f).apply {
            marginEnd = px(5)
        }
        setOnClickListener { onClick() }
    }

    private fun roundedBg(fillHex: String, strokeHex: String? = null, radiusDp: Float = 10f): GradientDrawable =
        GradientDrawable().apply {
            setColor(Color.parseColor(fillHex))
            cornerRadius = radiusDp * dp
            if (strokeHex != null) setStroke(px(1), Color.parseColor(strokeHex))
        }

    private fun px(v: Int): Int = (v * dp).toInt().coerceAtLeast(1)

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (::bottomWebView.isInitialized && bottomWebView.canGoBack()) {
            bottomWebView.goBack()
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
        if (!QPerms.allGranted(this)) {
            startActivity(android.content.Intent(this, PermGateActivity::class.java))
            finish()
            return
        }
    }

    override fun onDestroy() {
        flashHideRunnable?.let { mainHandler.removeCallbacks(it) }
        topStatusHideRunnable?.let { mainHandler.removeCallbacks(it) }
        if (::topWebView.isInitialized) topWebView.destroy()
        if (::sessions.isInitialized) {
            sessions.all().forEach {
                PatchOrchestrator.forgetAiView(it)
                it.destroy()
            }
        }
        HawkeyeEngine.detachActivity(this)
        super.onDestroy()
    }
}
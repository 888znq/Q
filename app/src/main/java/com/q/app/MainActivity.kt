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
    }

    private val mainHandler = Handler(Looper.getMainLooper())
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

    @SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
    @Suppress("DEPRECATION")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        QKey.load(applicationContext)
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
            setBackgroundColor(Color.parseColor("#000000"))
            fitsSystemWindows = true
        }

        // 1. Single Full-Screen FFTBOT WebView
        topWebView = WebView(this).apply {
            setBackgroundColor(Color.parseColor("#000000"))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            configureWebView(this)
            attachReflowPinchZoom(this)
        }
        root.addView(topWebView)

        // 1B. Hidden Q Mini Claude Sonnet Pane (INVISIBLE by default so Sonnet stays alive in background)
        claudePane = QMiniClaudePane(
            activity = this,
            dp = dp,
            onVisibilityChanged = { visible -> syncPaneToggleBtn(visible) },
            onToggleMic = { toggleGeminiVoice() },
            onOpenMenu = { showQuickMenuDialog() }
        )
        root.addView(claudePane.rootView)

        // 2. Hidden compatibility strip for PatchOrchestrator (visualized by 4-Edge Perimeter instead)
        val loopStrip = FrameLayout(this).apply {
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, 1)
        }
        loopFill = View(this).apply {
            layoutParams = FrameLayout.LayoutParams(0, 1)
        }
        loopStrip.addView(loopFill)
        root.addView(loopStrip)

        // 3. Auto-hiding Top Status Pill
        topStatusPill = TextView(this).apply {
            text = "LOADING FFTBOT..."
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
                topMargin = px(34)
                marginStart = px(10)
                marginEnd = px(10)
            }
            setOnClickListener { showTopUrlDialog() }
            setOnLongClickListener {
                showQuickMenuDialog()
                true
            }
        }
        root.addView(topStatusPill)

        // 4. Live Gemini Brain Data-Point HUD Pill (top-left)
        GeminiBrainInspector.attachHud(this, root, dp) { onDone ->
            Thread {
                val web = captureWebViewDomBlocking()
                if (web.isNotBlank()) GeminiBrainInspector.onWebDomCaptured(web)
                val a11y = runCatching { HawkeyeDomCache.scrapeFullDom(maxElements = 100, buildDump = true) }.getOrNull()
                if (a11y != null) GeminiBrainInspector.onA11yCaptured(a11y)
                onDone()
            }.start()
        }

                // 5. Controls live inside each pane's own bottom bar (FFTBOT #tradePill + AI pane URL bar)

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
        root.addView(flashLayer)

        // 7. 4-Edge Third Eye Segmented Perimeter + Shadow Workflow Strip + Stop-Point Error Pill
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
        HawkeyeEngine.attachActivity(this) { _, _ -> }
        claudePane.start()
        PatchOrchestrator.attachClaudePane { claudePane.currentWebView() }

        setContentView(root)
        syncMicBtn()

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

        showTopStatus("LOADING ${shortHost(savedTopUrl)}...", isError = false, autoHideMs = 0L)
        hardLoadTopUrl(savedTopUrl)
    }

    private fun hardLoadTopUrl(rawUrl: String? = null) {
        val src = (rawUrl ?: topWebView.url ?: DevHubClient.FFTBOT_RENDER_URL).ifBlank { DevHubClient.FFTBOT_RENDER_URL }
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
                        if (wantAi) "switched_to_ai_pane" else "switched_to_fftbot"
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
        if (::topWebView.isInitialized) {
            val activeStr = if (micMode) "true" else "false"
            topWebView.evaluateJavascript("try{if(window.__qSyncDockMic)window.__qSyncDockMic($activeStr);}catch(e){}", null)
        }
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
    }
    private fun showQuickMenuDialog() {
        val aiName = PatchOrchestrator.activeAiLabel()
        val modeLabel = if (PatchOrchestrator.isUsingClaudePane()) "AI Pane ($aiName)" else "Direct Gemini API"
        val items = arrayOf(
            if (::claudePane.isInitialized && claudePane.isVisible()) "Switch to FFTBOT Pane" else "Open AI Pane ($aiName)",
            "Patch Engine: $modeLabel (tap to switch)",
            "Gemini Brain Data Inspector",
            "Toggle Shadow Workflow Strip",
            "Preview Perimeter: Full Green Sweep",
            "Preview Perimeter: Red Error Stop-Button",
            "Reset Perimeter Loop",
            "Toggle Visual DOM Boxes Overlay",
            "Text Prompt (uses active patch engine)",
            "Hard Reload FFTBOT",
            "Patch Diagnostics & Rollback",
            "Edit Bot URL",
            "Extract / Save AI Chat ($aiName)"
        )
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Q v6.0 + Universal AI Pane")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> if (::claudePane.isInitialized) claudePane.setPaneVisible(!claudePane.isVisible())
                    1 -> {
                        val next = !PatchOrchestrator.isUsingClaudePane()
                        PatchOrchestrator.setUseClaudePane(next)
                        flash("PATCH ENGINE", if (next) "AI Pane (${PatchOrchestrator.activeAiLabel()})" else "Direct Gemini API", "purple")
                    }
                    2 -> GeminiBrainInspector.showInspectorDialog(this)
                    3 -> {
                        val on = ThirdEyeLoopController.toggleShadowStrip()
                        flash("SHADOW WORKFLOW", if (on) "Visible in background" else "Hidden", "cyan")
                    }
                    4 -> ThirdEyeLoopController.runPreview(-1)
                    5 -> ThirdEyeLoopController.runPreview(2)
                    6 -> ThirdEyeLoopController.resetToIdle()
                    7 -> {
                        if (GeminiBrainInspector.domBoxesVisible) {
                            HawkeyeOverlay.hideDomBoxes()
                            GeminiBrainInspector.domBoxesVisible = false
                        } else {
                            HawkeyeDomCache.warmHotDomAsync(force = true)
                            HawkeyeOverlay.showDomBoxes(this)
                            GeminiBrainInspector.domBoxesVisible = true
                        }
                    }
                    8 -> showDirectPromptDialog()
                    9 -> {
                        topHadError = false
                        showTopStatus("RELOADING FFTBOT...", isError = false, autoHideMs = 0L)
                        hardLoadTopUrl()
                    }
                    10 -> PatchOrchestrator.showDiagnostics()
                    11 -> showTopUrlDialog()
                    12 -> {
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
        val input = EditText(this).apply {
            hint = "Ask winrate / PnL or describe FFTBOT patch..."
            setTextColor(Color.parseColor("#F8FAFC"))
            setHintTextColor(Color.parseColor("#64748B"))
            setPadding(px(14), px(12), px(14), px(12))
        }
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Direct Gemini 4 API")
            .setView(input)
            .setPositiveButton("Run") { _, _ ->
                val txt = input.text.toString().trim()
                if (txt.isNotEmpty()) PatchOrchestrator.triggerAutoPrompt(txt)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showTopUrlDialog() {
        val cur = topWebView.url ?: DEFAULT_TOP_URL
        val input = EditText(this).apply {
            setText(cur)
            hint = DEFAULT_TOP_URL
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        }
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Bot URL")
            .setView(input)
            .setPositiveButton("Load") { _, _ ->
                val raw = input.text.toString().trim()
                if (raw.isNotEmpty()) {
                    val target = if (raw.startsWith("http://", true) || raw.startsWith("https://", true)) raw else "https://$raw"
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
        val micInit = if (micMode) "true" else "false"
        val js = """
            (function(){
              try {
                var oldPad = document.getElementById('q-dock-pad');
                if (oldPad && oldPad.parentNode) oldPad.parentNode.removeChild(oldPad);

                var st = document.getElementById('q-dock-btns-css');
                if (!st) {
                  st = document.createElement('style');
                  st.id = 'q-dock-btns-css';
                }
                st.textContent =
                  'html body #tradePill, html body.trimUI #tradePill {' +
                    'padding-right:0!important;' +
                    'overflow-x:auto!important;' +
                    'overflow-y:hidden!important;' +
                  '}' +
                  'html body #qDockWrap, html body.trimUI #qDockWrap,' +
                  'html body #tradePill > #qDockWrap, html body.trimUI #tradePill > #qDockWrap {' +
                    'position:sticky!important;right:0!important;top:0!important;bottom:0!important;' +
                    'z-index:99!important;' +
                    'flex:0 0 64px!important;width:64px!important;min-width:64px!important;max-width:64px!important;' +
                    'height:100%!important;align-self:stretch!important;' +
                    'margin:0 0 0 auto!important;padding:0!important;border:none!important;' +
                    'border-left:1px solid var(--edge, rgba(255,255,255,.16))!important;' +
                    'display:inline-flex!important;flex-direction:row!important;flex-wrap:nowrap!important;' +
                    'align-items:stretch!important;justify-content:flex-end!important;' +
                    'box-sizing:border-box!important;' +
                    'background:var(--surf, #000432)!important;' +
                    'box-shadow:-6px 0 10px rgba(0,0,0,.45)!important;' +
                    'flex-shrink:0!important;' +
                  '}' +
                  'html body #qDockWrap > button[data-q-dock="1"],' +
                  'html body.trimUI #qDockWrap > button[data-q-dock="1"] {' +
                    'position:relative!important;flex:0 0 32px!important;width:32px!important;min-width:32px!important;max-width:32px!important;' +
                    'height:100%!important;margin:0!important;padding:0!important;border:none!important;border-radius:0!important;' +
                    'background:var(--surf, #000432)!important;color:#E2E8F0!important;' +
                    'display:inline-flex!important;align-items:center!important;justify-content:center!important;' +
                    'box-sizing:border-box!important;box-shadow:none!important;' +
                    'cursor:pointer!important;outline:none!important;line-height:0!important;font-size:0!important;' +
                    'appearance:none!important;-webkit-appearance:none!important;flex-shrink:0!important;' +
                  '}' +
                  'html body #qDockWrap > button[data-q-dock="1"]::before,' +
                  'html body #qDockWrap > button[data-q-dock="1"]::after {' +
                    'display:none!important;content:none!important;' +
                  '}' +
                  'html body #qDockWrap > button#qDockMicBtn {' +
                    'border-left:1px solid var(--edge, rgba(255,255,255,.14))!important;' +
                  '}' +
                  'html body #qDockWrap > button[data-q-dock="1"] svg {' +
                    'width:15px!important;height:15px!important;display:block!important;' +
                    'pointer-events:none!important;flex:0 0 auto!important;' +
                  '}' +
                  'html body #qDockWrap > button#qDockMicBtn.q-mic-on,' +
                  'html body.trimUI #qDockWrap > button#qDockMicBtn.q-mic-on {' +
                    'background:#2B0C17!important;color:#FF2E5B!important;' +
                    'box-shadow:inset 0 0 0 1.2px #FF2E5B!important;' +
                  '}';
                var cssTarget = document.body || document.head || document.documentElement;
                if (cssTarget && st.parentNode !== cssTarget) cssTarget.appendChild(st);

                var AI_SVG = '<svg viewBox="0 0 24 24" aria-hidden="true">' +
                  '<path d="M9.5 3.5v3.5M14.5 3.5v3.5M9.5 17v3.5M14.5 17v3.5M3.5 9.5h3.5M3.5 14.5h3.5M17 9.5h3.5M17 14.5h3.5" stroke="#94A3B8" stroke-width="1.7" stroke-linecap="round"/>' +
                  '<rect x="7" y="7" width="10" height="10" rx="2" fill="none" stroke="currentColor" stroke-width="1.8"/>' +
                  '<rect x="10" y="10" width="4" height="4" rx="0.8" fill="#00F5D4"/>' +
                  '</svg>';

                var MIC_SVG = '<svg viewBox="0 0 24 24" aria-hidden="true">' +
                  '<rect x="9" y="3" width="6" height="10" rx="3" fill="currentColor"/>' +
                  '<path d="M6.5 10.5a5.5 5.5 0 0 0 11 0M12 16v4M9 20h6" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round"/>' +
                  '</svg>';

                window.__qMicActive = $micInit;
                window.__qSyncDockMic = function(active){
                  window.__qMicActive = !!active;
                  var b = document.getElementById('qDockMicBtn');
                  if (!b) return;
                  if (active) {
                    b.classList.add('q-mic-on');
                    b.setAttribute('aria-label', 'Mic On');
                  } else {
                    b.classList.remove('q-mic-on');
                    b.setAttribute('aria-label', 'Mic Off');
                  }
                };

                function wireBtn(btn, onTap) {
                  if (btn.__qWired) return;
                  btn.__qWired = true;
                  var lpTimer = null, lpFired = false, sx = 0, sy = 0;
                  function clearLp(){ if (lpTimer) { clearTimeout(lpTimer); lpTimer = null; } }
                  btn.addEventListener('pointerdown', function(e){
                    e.stopPropagation();
                    lpFired = false;
                    sx = e.clientX || 0; sy = e.clientY || 0;
                    clearLp();
                    lpTimer = setTimeout(function(){
                      lpFired = true;
                      try { if (window.QNativeDock) window.QNativeDock.openMenu(); } catch(err){}
                    }, 550);
                  }, false);
                  btn.addEventListener('pointermove', function(e){
                    if (Math.abs((e.clientX || 0) - sx) > 10 || Math.abs((e.clientY || 0) - sy) > 10) clearLp();
                  }, false);
                  btn.addEventListener('pointerup', function(e){ e.stopPropagation(); clearLp(); }, false);
                  btn.addEventListener('pointercancel', clearLp, false);
                  btn.addEventListener('contextmenu', function(e){ e.preventDefault(); e.stopPropagation(); }, false);
                  btn.addEventListener('click', function(e){
                    e.preventDefault();
                    e.stopPropagation();
                    clearLp();
                    if (lpFired) { lpFired = false; return; }
                    onTap();
                  }, false);
                }

                function findDockHost(bar) {
                  var chosen = bar;
                  var el = bar.parentElement;
                  var depth = 0;
                  while (el && el !== document.body && el !== document.documentElement && depth < 3) {
                    var cs = getComputedStyle(el);
                    var r = el.getBoundingClientRect();
                    var isHorizFlex = (cs.display === 'flex' || cs.display === 'inline-flex') &&
                                      cs.flexDirection.indexOf('row') === 0 &&
                                      cs.flexWrap !== 'wrap';
                    if (isHorizFlex && r.height > 0 && r.height <= 64) {
                      chosen = el;
                    } else {
                      break;
                    }
                    el = el.parentElement;
                    depth++;
                  }
                  return chosen;
                }

                var dockLock = false;
                function ensureDock() {
                  if (dockLock) return;
                  var bar = document.getElementById('tradePill');
                  if (!bar) return;
                  dockLock = true;
                  try {
                    var host = findDockHost(bar);
                    var wrap = document.getElementById('qDockWrap');
                    if (!wrap) {
                      wrap = document.createElement('div');
                      wrap.id = 'qDockWrap';
                      wrap.setAttribute('data-q-dock-wrap', '1');
                    }

                    var aiBtn = document.getElementById('qDockAiBtn');
                    if (!aiBtn) {
                      aiBtn = document.createElement('button');
                      aiBtn.type = 'button';
                      aiBtn.id = 'qDockAiBtn';
                      aiBtn.setAttribute('data-q-dock', '1');
                      aiBtn.setAttribute('aria-label', 'Switch to AI Pane');
                      aiBtn.innerHTML = AI_SVG;
                    }
                    wireBtn(aiBtn, function(){
                      try { if (window.QNativeDock) window.QNativeDock.togglePane(); } catch(err){}
                    });

                    var micBtn = document.getElementById('qDockMicBtn');
                    if (!micBtn) {
                      micBtn = document.createElement('button');
                      micBtn.type = 'button';
                      micBtn.id = 'qDockMicBtn';
                      micBtn.setAttribute('data-q-dock', '1');
                      micBtn.setAttribute('aria-label', 'Mic Off');
                      micBtn.innerHTML = MIC_SVG;
                    }
                    wireBtn(micBtn, function(){
                      try { if (window.QNativeDock) window.QNativeDock.toggleMic(); } catch(err){}
                    });

                    if (wrap.firstElementChild !== aiBtn || wrap.lastElementChild !== micBtn || wrap.children.length !== 2) {
                      wrap.appendChild(aiBtn);
                      wrap.appendChild(micBtn);
                    }
                    if (wrap.parentNode !== host || host.lastElementChild !== wrap) {
                      host.appendChild(wrap);
                    }
                    if (cssTarget && st.parentNode !== cssTarget) {
                      cssTarget.appendChild(st);
                    }
                    window.__qSyncDockMic(window.__qMicActive);
                  } finally {
                    dockLock = false;
                  }
                }

                ensureDock();
                if (!window.__qDockWired) {
                  window.__qDockWired = true;
                  if (document.body) {
                    window.__qDockObs = new MutationObserver(function(){ ensureDock(); });
                    window.__qDockObs.observe(document.body, { childList: true, subtree: true });
                  }
                  window.addEventListener('resize', function(){ ensureDock(); });
                  setTimeout(ensureDock, 1500);
                }
              } catch(e) {}
            })();
        """.trimIndent()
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

    private fun applyReflowZoom(pct: Int, persist: Boolean, notifyResize: Boolean) {
        val clamped = pct.coerceIn(MIN_ZOOM_PCT, MAX_ZOOM_PCT)
        topZoomPct = clamped
        val zoomVal = if (clamped == 100) "''" else "($clamped/100)"
        val overflowVal = if (clamped == 100) "''" else "'clip'"
        val resizeJs = if (notifyResize) "window.dispatchEvent(new Event('resize'));" else ""
        val js = "(function(){var r=document.documentElement;if(r){r.style.zoom=$zoomVal;r.style.overflowX=$overflowVal;}if(window.scrollX){window.scrollTo(0,window.scrollY);}$resizeJs if(window.__qReportChartRects){window.__qReportChartRects();}})();"
        topWebView.evaluateJavascript(js, null)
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

    override fun onPause() {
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
        if (!QPerms.allGranted(this)) {
            startActivity(Intent(this, PermGateActivity::class.java))
            finish()
            return
        }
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
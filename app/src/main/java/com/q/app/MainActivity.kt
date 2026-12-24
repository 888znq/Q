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
    private lateinit var btnPaneToggle: TextView
    private lateinit var topStatusPill: TextView
    private lateinit var loopFill: View
    private lateinit var btnMic: TextView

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
        claudePane = QMiniClaudePane(this, dp) { visible ->
            syncPaneToggleBtn(visible)
        }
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

                // 5. Docked Bottom-Bar Controls (AI/Bot Toggle + Gemini 4 Live Mic, aligned inside both panes' bottom bar)
        val dockIconSize = px(32)
        btnPaneToggle = TextView(this).apply {
            text = ""
            contentDescription = "Switch to AI Pane"
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(dockIconSize, dockIconSize).apply {
                marginEnd = px(6)
            }
            setOnClickListener {
                claudePane.setPaneVisible(!claudePane.isVisible())
            }
            setOnLongClickListener {
                showQuickMenuDialog()
                true
            }
        }
        btnMic = TextView(this).apply {
            text = ""
            contentDescription = "Mic Off"
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(dockIconSize, dockIconSize)
            setOnClickListener { toggleGeminiVoice() }
            setOnLongClickListener {
                showQuickMenuDialog()
                true
            }
        }
        val bottomDock = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            elevation = 14f * dp
            setPadding(px(4), 0, px(6), 0)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                px(38),
                Gravity.BOTTOM or Gravity.END
            )
            addView(btnPaneToggle)
            addView(btnMic)
        }
        syncPaneToggleBtn(false)
        root.addView(bottomDock)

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
        btnMic.text = ""
        btnMic.contentDescription = if (micMode) "Mic On" else "Mic Off"
        btnMic.background = buildMicToggleDrawable(micMode)
    }

    private fun buildMicToggleDrawable(active: Boolean): android.graphics.drawable.Drawable {
        val d = dp
        return object : android.graphics.drawable.Drawable() {
            private val fillPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                style = android.graphics.Paint.Style.FILL
            }
            private val strokePaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                style = android.graphics.Paint.Style.STROKE
                strokeCap = android.graphics.Paint.Cap.ROUND
                strokeJoin = android.graphics.Paint.Join.ROUND
            }
            private val rect = android.graphics.RectF()

            override fun draw(canvas: android.graphics.Canvas) {
                val b = bounds
                val cx = b.exactCenterX()
                val cy = b.exactCenterY()
                val r = minOf(b.width(), b.height()) * 0.5f
                if (r <= 2f) return

                val borderW = 1.8f * d
                val bgCol = if (active) Color.parseColor("#EE10B981") else Color.parseColor("#E6000432")
                val fgCol = Color.parseColor("#FFFFFF")

                fillPaint.color = bgCol
                canvas.drawCircle(cx, cy, r - borderW * 0.5f, fillPaint)
                strokePaint.color = fgCol
                strokePaint.strokeWidth = borderW
                canvas.drawCircle(cx, cy, r - borderW * 0.5f, strokePaint)

                val u = r * 0.52f
                val lineW = 2.0f * d

                // Mic capsule
                fillPaint.color = fgCol
                rect.set(cx - 0.27f * u, cy - 0.86f * u, cx + 0.27f * u, cy + 0.14f * u)
                canvas.drawRoundRect(rect, 0.27f * u, 0.27f * u, fillPaint)

                // U-cradle arc
                strokePaint.color = fgCol
                strokePaint.strokeWidth = lineW
                rect.set(cx - 0.54f * u, cy - 0.58f * u, cx + 0.54f * u, cy + 0.42f * u)
                canvas.drawArc(rect, 0f, 180f, false, strokePaint)

                // Stem & base
                canvas.drawLine(cx, cy + 0.42f * u, cx, cy + 0.78f * u, strokePaint)
                canvas.drawLine(cx - 0.34f * u, cy + 0.78f * u, cx + 0.34f * u, cy + 0.78f * u, strokePaint)

                // Diagonal slash when OFF
                if (!active) {
                    val sx1 = cx - 0.76f * u
                    val sy1 = cy - 0.76f * u
                    val sx2 = cx + 0.76f * u
                    val sy2 = cy + 0.76f * u
                    strokePaint.color = bgCol
                    strokePaint.strokeWidth = 4.2f * d
                    canvas.drawLine(sx1, sy1, sx2, sy2, strokePaint)
                    strokePaint.color = fgCol
                    strokePaint.strokeWidth = lineW
                    canvas.drawLine(sx1, sy1, sx2, sy2, strokePaint)
                }
            }

            override fun setAlpha(alpha: Int) {
                fillPaint.alpha = alpha
                strokePaint.alpha = alpha
                invalidateSelf()
            }

            override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) {
                fillPaint.colorFilter = colorFilter
                strokePaint.colorFilter = colorFilter
                invalidateSelf()
            }

            @Deprecated("Deprecated in Java")
            override fun getOpacity(): Int = android.graphics.PixelFormat.TRANSLUCENT
        }
    }

    private fun syncPaneToggleBtn(claudeVisible: Boolean) {
        if (!::btnPaneToggle.isInitialized) return
        btnPaneToggle.text = ""
        btnPaneToggle.contentDescription = if (claudeVisible) "Switch to Trading Bot" else "Switch to AI Pane"
        btnPaneToggle.background = buildPaneToggleDrawable(claudeVisible)
    }

    private fun buildPaneToggleDrawable(aiVisible: Boolean): android.graphics.drawable.Drawable {
        val density = dp
        return object : android.graphics.drawable.Drawable() {
            private val fillPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                style = android.graphics.Paint.Style.FILL
                color = Color.parseColor("#E6050814")
            }
            private val ringPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                style = android.graphics.Paint.Style.STROKE
                strokeWidth = 1.4f * density
                color = Color.parseColor(if (aiVisible) "#10B981" else "#A855F7")
            }
            private val iconFillPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                style = android.graphics.Paint.Style.FILL
                color = Color.parseColor(if (aiVisible) "#10B981" else "#00F5D4")
            }
            private val iconStrokePaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                style = android.graphics.Paint.Style.STROKE
                strokeWidth = 1.4f * density
                strokeCap = android.graphics.Paint.Cap.ROUND
                strokeJoin = android.graphics.Paint.Join.ROUND
                color = Color.parseColor(if (aiVisible) "#10B981" else "#E2E8F0")
            }
            private val pinPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                style = android.graphics.Paint.Style.STROKE
                strokeWidth = 1.25f * density
                strokeCap = android.graphics.Paint.Cap.ROUND
                color = Color.parseColor("#94A3B8")
            }

            override fun draw(canvas: android.graphics.Canvas) {
                val b = bounds
                val cx = b.exactCenterX()
                val cy = b.exactCenterY()
                val r = (minOf(b.width(), b.height()) / 2f) - (1.0f * density)
                canvas.drawCircle(cx, cy, r, fillPaint)
                canvas.drawCircle(cx, cy, r, ringPaint)

                if (aiVisible) {
                    // Trading candlestick icon (tap to return to FFTBOT)
                    val s = r * 0.50f
                    val bw = 1.65f * density
                    val rad = 1.0f * density
                    val x1 = cx - s * 0.72f
                    canvas.drawLine(x1, cy - s * 0.75f, x1, cy + s * 0.85f, iconStrokePaint)
                    canvas.drawRoundRect(x1 - bw, cy - s * 0.22f, x1 + bw, cy + s * 0.44f, rad, rad, iconFillPaint)

                    val x2 = cx
                    canvas.drawLine(x2, cy - s * 0.92f, x2, cy + s * 0.65f, iconStrokePaint)
                    canvas.drawRoundRect(x2 - bw, cy - s * 0.52f, x2 + bw, cy + s * 0.18f, rad, rad, iconFillPaint)

                    val x3 = cx + s * 0.72f
                    canvas.drawLine(x3, cy - s * 0.65f, x3, cy + s * 0.88f, iconStrokePaint)
                    canvas.drawRoundRect(x3 - bw, cy - s * 0.32f, x3 + bw, cy + s * 0.48f, rad, rad, iconFillPaint)
                } else {
                    // Generic company-agnostic AI microchip icon (tap to open AI pane)
                    val s = r * 0.36f
                    val pin = r * 0.22f
                    val off = s * 0.45f
                    val core = s * 0.42f
                    // Top & bottom pins
                    canvas.drawLine(cx - off, cy - s, cx - off, cy - s - pin, pinPaint)
                    canvas.drawLine(cx + off, cy - s, cx + off, cy - s - pin, pinPaint)
                    canvas.drawLine(cx - off, cy + s, cx - off, cy + s + pin, pinPaint)
                    canvas.drawLine(cx + off, cy + s, cx + off, cy + s + pin, pinPaint)
                    // Left & right pins
                    canvas.drawLine(cx - s, cy - off, cx - s - pin, cy - off, pinPaint)
                    canvas.drawLine(cx - s, cy + off, cx - s - pin, cy + off, pinPaint)
                    canvas.drawLine(cx + s, cy - off, cx + s + pin, cy - off, pinPaint)
                    canvas.drawLine(cx + s, cy + off, cx + s + pin, cy + off, pinPaint)
                    // Chip frame + glowing neural core
                    canvas.drawRoundRect(cx - s, cy - s, cx + s, cy + s, 2.0f * density, 2.0f * density, iconStrokePaint)
                    canvas.drawRoundRect(cx - core, cy - core, cx + core, cy + core, 1.0f * density, 1.0f * density, iconFillPaint)
                }
            }

            override fun setAlpha(alpha: Int) {
                fillPaint.alpha = alpha
                ringPaint.alpha = alpha
                iconFillPaint.alpha = alpha
                iconStrokePaint.alpha = alpha
                pinPaint.alpha = alpha
            }

            override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) {
                fillPaint.colorFilter = colorFilter
                ringPaint.colorFilter = colorFilter
                iconFillPaint.colorFilter = colorFilter
                iconStrokePaint.colorFilter = colorFilter
                pinPaint.colorFilter = colorFilter
            }

            @Deprecated("Deprecated in Java")
            override fun getOpacity(): Int = android.graphics.PixelFormat.TRANSLUCENT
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
            "Edit Bot URL"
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

    private fun injectBottomBarDockPadding(wv: WebView) {
        val padPx = ((82f * 100f) / topZoomPct.coerceAtLeast(40)).toInt().coerceIn(48, 220)
        val js = "(function(){try{var s=document.getElementById('q-dock-pad');if(!s){s=document.createElement('style');s.id='q-dock-pad';(document.head||document.documentElement).appendChild(s);}s.textContent='#tradePill{box-sizing:border-box!important;padding-right:${padPx}px!important;}';}catch(e){}})();"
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
                    injectBottomBarDockPadding(view)
                    mainHandler.postDelayed({
                        injectTickChartZoneTracker(view)
                        injectBottomBarDockPadding(view)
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
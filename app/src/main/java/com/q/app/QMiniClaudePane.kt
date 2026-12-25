package com.q.app

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.CookieManager
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import kotlin.math.roundToInt

class QMiniClaudePane(
    private val activity: Activity,
    private val dp: Float,
    private val onVisibilityChanged: (Boolean) -> Unit,
    private val onToggleMic: () -> Unit,
    private val onOpenMenu: () -> Unit,
    private val initialZoomPct: Int = 100,
    private val onZoomChanged: (Int, Boolean, Boolean) -> Unit = { _, _, _ -> }
) {
    companion object {
        private const val DEFAULT_URL = "https://claude.ai"
        private const val DEFAULT_COUNT = 20
        private const val KEEP_LOADED = 4
        private const val PREFS = "q_claude_sessions"
        private const val KEY_AI_ZOOM = "ai_zoom_pct"
        private const val MIN_ZOOM_PCT = 40
        private const val MAX_ZOOM_PCT = 200

        private fun supported() = WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)

        private fun applyProfile(web: WebView, id: Int) {
            if (!supported()) return
            ProfileStore.getInstance().getOrCreateProfile("q$id")
            WebViewCompat.setProfile(web, "q$id")
        }

        private fun cookies(web: WebView): CookieManager =
            if (supported()) WebViewCompat.getProfile(web).cookieManager else CookieManager.getInstance()
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val prefs = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val views = LinkedHashMap<Int, WebView>()
    private var current: WebView? = null
    private var aiZoomPct: Int = initialZoomPct.coerceIn(MIN_ZOOM_PCT, MAX_ZOOM_PCT)

    private val host = FrameLayout(activity)
    private val grid = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(zpx(4), zpx(4), zpx(4), zpx(2))
        setBackgroundColor(Color.parseColor("#080C17"))
    }
    private val gridWrap = ScrollView(activity).apply {
        visibility = View.VISIBLE
        isVerticalScrollBarEnabled = false
        setBackgroundColor(Color.parseColor("#080C17"))
        addView(grid)
    }
    private val urlBar: EditText
    private val btnGo: TextView
    private val btnReload: TextView
    private val btnExtract: TextView
    private val btnBotToggle: TextView
    private val bottomBar: LinearLayout

    val rootView: LinearLayout

    init {
        urlBar = EditText(activity).apply {
            setSingleLine()
            textSize = 12f * barScale()
            hint = "Enter any AI URL..."
            setSelectAllOnFocus(true)
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#64748B"))
            setPadding(zpx(10), zpx(5), zpx(10), zpx(5))
            background = GradientDrawable().apply {
                cornerRadius = 8f * dp * barScale()
                setColor(Color.parseColor("#111827"))
                setStroke(px(1), Color.parseColor("#1E293B"))
            }
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI
            imeOptions = EditorInfo.IME_ACTION_GO
            setOnEditorActionListener { _, _, _ -> go(); true }
        }

        fun iconBtn(label: String, desc: String, tap: () -> Unit) = TextView(activity).apply {
            text = label
            contentDescription = desc
            textSize = 15f * barScale()
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(zpx(30), zpx(30))
            setOnClickListener { tap() }
        }

        btnGo = iconBtn("\u27A4", "Go") { go() }
        btnReload = iconBtn("\u21BB", "Reload") { current?.reload() }
        btnExtract = TextView(activity).apply {
            text = ""
            contentDescription = "Copy / Save AI chat"
            gravity = Gravity.CENTER
            background = buildDockExtractDrawable()
            layoutParams = LinearLayout.LayoutParams(zpx(30), zpx(30)).apply {
                marginStart = zpx(4)
            }
            setOnClickListener {
                val web = current
                if (web != null) ChatExtractor.extract(activity, web)
                else toast("Open an AI chat first")
            }
            setOnLongClickListener {
                onOpenMenu()
                true
            }
        }

        btnBotToggle = TextView(activity).apply {
            visibility = View.GONE
            text = ""
            contentDescription = "Switch to Multi-Repo Main Page"
            gravity = Gravity.CENTER
            background = buildDockBotDrawable()
            layoutParams = LinearLayout.LayoutParams(zpx(30), zpx(30)).apply {
                marginStart = zpx(4)
            }
            setOnClickListener { setPaneVisible(false) }
            setOnLongClickListener {
                onOpenMenu()
                true
            }
        }

        val divider = View(activity).apply {
            setBackgroundColor(Color.parseColor("#1E293B"))
        }

        bottomBar = LinearLayout(activity).apply {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = zpx(38)
            setPadding(zpx(6), zpx(4), zpx(6), zpx(4))
            setBackgroundColor(Color.parseColor("#0B1020"))
            addView(urlBar, LinearLayout.LayoutParams(0, zpx(30), 1f).apply {
                marginEnd = zpx(2)
            })
            addView(btnGo)
            addView(btnReload)
            addView(btnExtract)
        }

        rootView = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#05070D"))
            visibility = View.INVISIBLE
            isClickable = true
            isFocusable = true
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            addView(host, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
            addView(divider, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, px(1)))
            addView(gridWrap, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            addView(bottomBar, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
    }

    private fun px(v: Int): Int = (v * dp).toInt().coerceAtLeast(1)
    private fun barScale(): Float = (aiZoomPct / 100f).coerceIn(0.65f, 1.55f)
    private fun zpx(v: Int): Int = (v * dp * barScale()).roundToInt().coerceAtLeast(1)

    fun setMicActive(@Suppress("UNUSED_PARAMETER") active: Boolean) { }

    private fun applyBottomBarZoom() {
        val s = barScale()
        val screenW = activity.resources.displayMetrics.widthPixels.coerceAtLeast(px(320))
        val maxBtnSz = ((screenW * 0.44f - zpx(18)) / 4f).roundToInt().coerceAtLeast(px(24))
        val btnSz = zpx(30).coerceIn(px(24), maxBtnSz)
        val gap = zpx(4).coerceIn(px(2), px(6))

        grid.setPadding(zpx(4), zpx(4), zpx(4), zpx(2))
        bottomBar.minimumHeight = (btnSz + zpx(8)).coerceAtLeast(px(32))
        bottomBar.setPadding(zpx(5), zpx(4), zpx(5), zpx(4))

        urlBar.textSize = (12f * s).coerceIn(9f, 16f)
        urlBar.setPadding(zpx(8), zpx(4), zpx(8), zpx(4))
        (urlBar.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
            lp.height = btnSz
            lp.marginEnd = px(2)
            urlBar.layoutParams = lp
        }

        listOf(btnGo, btnReload).forEach { b ->
            b.textSize = (15f * s).coerceIn(11f, 20f)
            (b.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
                lp.width = btnSz
                lp.height = btnSz
                lp.marginStart = px(2)
                b.layoutParams = lp
            }
        }
        (btnExtract.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
            lp.width = btnSz
            lp.height = btnSz
            lp.marginStart = gap
            btnExtract.layoutParams = lp
        }
        (btnBotToggle.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
            lp.width = btnSz
            lp.height = btnSz
            lp.marginStart = gap
            btnBotToggle.layoutParams = lp
        }
        renderGrid()
    }

    private fun applyWebReflowZoom(wv: WebView, pct: Int, notifyResize: Boolean) {
        val zoomVal = if (pct == 100) "''" else "'${pct}%'"
        val resizeJs = if (notifyResize) "window.dispatchEvent(new Event('resize'));" else ""
        val js = "(function(){try{document.documentElement.style.zoom=$zoomVal;$resizeJs}catch(e){}})();"
        wv.evaluateJavascript(js, null)
    }

    fun setExternalZoom(pct: Int, persist: Boolean, notifyResize: Boolean) {
        val clamped = pct.coerceIn(MIN_ZOOM_PCT, MAX_ZOOM_PCT)
        aiZoomPct = clamped
        if (persist) {
            prefs.edit().putInt(KEY_AI_ZOOM, aiZoomPct).apply()
        }
        views.values.forEach { applyWebReflowZoom(it, aiZoomPct, notifyResize) }
        applyBottomBarZoom()
    }

    private fun applyAiReflowZoom(pct: Int, persist: Boolean, notifyResize: Boolean) {
        setExternalZoom(pct, persist, notifyResize)
        onZoomChanged(aiZoomPct, persist, notifyResize)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachReflowPinchZoom(wv: WebView) {
        var scaling = false
        var floatZoom = aiZoomPct.toFloat()
        var lastApplyMs = 0L
        val detector = ScaleGestureDetector(
            activity,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScaleBegin(d: ScaleGestureDetector): Boolean {
                    scaling = true
                    floatZoom = aiZoomPct.toFloat()
                    lastApplyMs = 0L
                    return true
                }

                override fun onScale(d: ScaleGestureDetector): Boolean {
                    val f = d.scaleFactor
                    if (!f.isFinite() || f <= 0f) return false
                    floatZoom = (floatZoom * f).coerceIn(MIN_ZOOM_PCT.toFloat(), MAX_ZOOM_PCT.toFloat())
                    val next = floatZoom.roundToInt().coerceIn(MIN_ZOOM_PCT, MAX_ZOOM_PCT)
                    val now = android.os.SystemClock.elapsedRealtime()
                    if (next != aiZoomPct && now - lastApplyMs >= 24L) {
                        lastApplyMs = now
                        applyAiReflowZoom(next, persist = false, notifyResize = false)
                    }
                    return true
                }

                override fun onScaleEnd(d: ScaleGestureDetector) {
                    scaling = false
                    val raw = floatZoom.roundToInt().coerceIn(MIN_ZOOM_PCT, MAX_ZOOM_PCT)
                    val finalPct = if (raw in 97..103) 100 else raw
                    applyAiReflowZoom(finalPct, persist = true, notifyResize = true)
                }
            }
        )
        wv.setOnTouchListener { view, ev ->
            if (ev.pointerCount >= 2) view.parent?.requestDisallowInterceptTouchEvent(true)
            detector.onTouchEvent(ev)
            if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) {
                scaling = false
            }
            scaling || ev.pointerCount >= 2
        }
    }
    private fun buildDockExtractDrawable(): Drawable {
        val density = dp
        return object : Drawable() {
            private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                color = Color.parseColor("#111827")
            }
            private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = 1.25f * density
                color = Color.parseColor("#38BDF8")
            }
            private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = 1.25f * density
                strokeCap = Paint.Cap.ROUND
                strokeJoin = Paint.Join.ROUND
                color = Color.parseColor("#E2E8F0")
            }
            private val accentPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = 1.1f * density
                strokeCap = Paint.Cap.ROUND
                color = Color.parseColor("#38BDF8")
            }

            override fun draw(canvas: Canvas) {
                val b = bounds
                val cx = b.exactCenterX()
                val cy = b.exactCenterY()
                val r = (minOf(b.width(), b.height()) / 2f) - (0.9f * density)
                canvas.drawCircle(cx, cy, r, fillPaint)
                canvas.drawCircle(cx, cy, r, ringPaint)

                val rad = 1.1f * density
                val backLeft = cx - r * 0.36f
                val backTop = cy - r * 0.42f
                val backRight = cx + r * 0.16f
                val backBottom = cy + r * 0.22f
                canvas.drawLine(backLeft, backBottom, backLeft, backTop, accentPaint)
                canvas.drawLine(backLeft, backTop, backRight, backTop, accentPaint)

                val frontRect = RectF(
                    cx - r * 0.18f,
                    cy - r * 0.22f,
                    cx + r * 0.36f,
                    cy + r * 0.44f
                )
                canvas.drawRoundRect(frontRect, rad, rad, fillPaint)
                canvas.drawRoundRect(frontRect, rad, rad, strokePaint)

                val lineLeft = frontRect.left + r * 0.12f
                val lineRight = frontRect.right - r * 0.12f
                canvas.drawLine(lineLeft, cy - r * 0.02f, lineRight, cy - r * 0.02f, accentPaint)
                canvas.drawLine(lineLeft, cy + r * 0.18f, lineRight - r * 0.10f, cy + r * 0.18f, accentPaint)
            }

            override fun setAlpha(alpha: Int) {
                fillPaint.alpha = alpha
                ringPaint.alpha = alpha
                strokePaint.alpha = alpha
                accentPaint.alpha = alpha
            }

            override fun setColorFilter(cf: ColorFilter?) {
                fillPaint.colorFilter = cf
                ringPaint.colorFilter = cf
                strokePaint.colorFilter = cf
                accentPaint.colorFilter = cf
            }

            @Deprecated("Deprecated in Java")
            override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
        }
    }

    private fun buildDockBotDrawable(): Drawable {
        val density = dp
        return object : Drawable() {
            private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                color = Color.parseColor("#111827")
            }
            private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = 1.25f * density
                color = Color.parseColor("#10B981")
            }
            private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                color = Color.parseColor("#10B981")
            }
            private val wickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = 1.2f * density
                strokeCap = Paint.Cap.ROUND
                color = Color.parseColor("#34D399")
            }

            override fun draw(canvas: Canvas) {
                val b = bounds
                val cx = b.exactCenterX()
                val cy = b.exactCenterY()
                val r = (minOf(b.width(), b.height()) / 2f) - (0.9f * density)
                canvas.drawCircle(cx, cy, r, fillPaint)
                canvas.drawCircle(cx, cy, r, ringPaint)

                val s = r * 0.46f
                val bw = r * 0.105f
                val rad = 0.8f * density

                val x1 = cx - s * 0.72f
                canvas.drawLine(x1, cy - s * 0.72f, x1, cy + s * 0.82f, wickPaint)
                canvas.drawRoundRect(x1 - bw, cy - s * 0.22f, x1 + bw, cy + s * 0.42f, rad, rad, barPaint)

                val x2 = cx
                canvas.drawLine(x2, cy - s * 0.88f, x2, cy + s * 0.62f, wickPaint)
                canvas.drawRoundRect(x2 - bw, cy - s * 0.50f, x2 + bw, cy + s * 0.16f, rad, rad, barPaint)

                val x3 = cx + s * 0.72f
                canvas.drawLine(x3, cy - s * 0.62f, x3, cy + s * 0.84f, wickPaint)
                canvas.drawRoundRect(x3 - bw, cy - s * 0.30f, x3 + bw, cy + s * 0.46f, rad, rad, barPaint)
            }

            override fun setAlpha(alpha: Int) {
                fillPaint.alpha = alpha; ringPaint.alpha = alpha; barPaint.alpha = alpha; wickPaint.alpha = alpha
            }

            override fun setColorFilter(cf: ColorFilter?) {
                fillPaint.colorFilter = cf; ringPaint.colorFilter = cf; barPaint.colorFilter = cf; wickPaint.colorFilter = cf
            }

            @Deprecated("Deprecated in Java")
            override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
        }
    }

    private fun buildDockMicDrawable(active: Boolean): Drawable {
        val density = dp
        return object : Drawable() {
            private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                color = Color.parseColor(if (active) "#2B0C17" else "#111827")
            }
            private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = 1.25f * density
                color = Color.parseColor(if (active) "#FF2E5B" else "#64748B")
            }
            private val micFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                color = Color.parseColor(if (active) "#FF2E5B" else "#E2E8F0")
            }
            private val micStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = 1.3f * density
                strokeCap = Paint.Cap.ROUND
                strokeJoin = Paint.Join.ROUND
                color = Color.parseColor(if (active) "#FF2E5B" else "#E2E8F0")
            }

            override fun draw(canvas: Canvas) {
                val b = bounds
                val cx = b.exactCenterX()
                val cy = b.exactCenterY()
                val r = (minOf(b.width(), b.height()) / 2f) - (0.9f * density)
                canvas.drawCircle(cx, cy, r, fillPaint)
                canvas.drawCircle(cx, cy, r, ringPaint)

                val capW = r * 0.18f
                val capTop = cy - r * 0.48f
                val capBot = cy + r * 0.08f
                canvas.drawRoundRect(cx - capW, capTop, cx + capW, capBot, capW, capW, micFill)

                val arcR = r * 0.34f
                val arcCenterY = cy - r * 0.08f
                val arcRect = RectF(cx - arcR, arcCenterY - arcR, cx + arcR, arcCenterY + arcR)
                canvas.drawArc(arcRect, 15f, 150f, false, micStroke)

                val stemTop = arcCenterY + arcR
                val stemBot = cy + r * 0.48f
                canvas.drawLine(cx, stemTop, cx, stemBot, micStroke)
                canvas.drawLine(cx - r * 0.22f, stemBot, cx + r * 0.22f, stemBot, micStroke)
            }

            override fun setAlpha(alpha: Int) {
                fillPaint.alpha = alpha; ringPaint.alpha = alpha; micFill.alpha = alpha; micStroke.alpha = alpha
            }

            override fun setColorFilter(cf: ColorFilter?) {
                fillPaint.colorFilter = cf; ringPaint.colorFilter = cf; micFill.colorFilter = cf; micStroke.colorFilter = cf
            }

            @Deprecated("Deprecated in Java")
            override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
        }
    }

    private fun ids() = prefs.getString("ids", "0")!!.split(",").mapNotNull { it.toIntOrNull() }.ifEmpty { listOf(0) }
    private fun currentId() = prefs.getInt("current", 0).let { if (it in ids()) it else ids().first() }
    private fun toast(text: String) = Toast.makeText(activity, text, Toast.LENGTH_SHORT).show()

    fun start() {
        if (supported() && !prefs.getBoolean("seeded", false)) {
            while (ids().size < DEFAULT_COUNT) create()
            prefs.edit().putBoolean("seeded", true).apply()
        }
        show(currentId())
        applyBottomBarZoom()
    }

    fun currentWebView(): WebView? = current
    fun currentSessionNumber(): Int = number(currentId())
    fun isVisible(): Boolean = rootView.visibility == View.VISIBLE

    fun setPaneVisible(visible: Boolean) {
        rootView.visibility = if (visible) View.VISIBLE else View.INVISIBLE
        if (!visible) {
            activity.getSystemService(InputMethodManager::class.java)
                ?.hideSoftInputFromWindow(rootView.windowToken, 0)
        }
        onVisibilityChanged(visible)
    }

    fun canGoBack(): Boolean = current?.canGoBack() == true
    fun goBack() { current?.goBack() }

    private fun showAiSwitcher() {
        val curUrl = current?.url.orEmpty()
        val newChatUrl = when {
            curUrl.contains("gemini.google", true) -> "https://gemini.google.com/app"
            curUrl.contains("chatgpt.com", true) -> "https://chatgpt.com/"
            curUrl.contains("deepseek.com", true) -> "https://chat.deepseek.com/"
            curUrl.contains("grok.com", true) -> "https://grok.com/"
            else -> "https://claude.ai/new"
        }
        val labels = arrayOf(
            "New Chat (current AI)",
            "Gemini (gemini.google.com)",
            "Claude (claude.ai)",
            "ChatGPT (chatgpt.com)",
            "DeepSeek (chat.deepseek.com)",
            "Grok (grok.com)"
        )
        val urls = arrayOf(
            newChatUrl,
            "https://gemini.google.com/app",
            "https://claude.ai/new",
            "https://chatgpt.com/",
            "https://chat.deepseek.com/",
            "https://grok.com/"
        )
        AlertDialog.Builder(activity)
            .setTitle("AI Pane - Switch / New Chat")
            .setItems(labels) { _, which -> current?.loadUrl(urls[which]) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun go() {
        val typed = urlBar.text.toString().trim()
        if (typed.isEmpty()) return
        current?.loadUrl(if ("://" in typed) typed else "https://$typed")
        urlBar.clearFocus()
        activity.getSystemService(InputMethodManager::class.java)
            ?.hideSoftInputFromWindow(urlBar.windowToken, 0)
    }

    private fun create(): Int {
        val list = ids()
        val id = maxOf(prefs.getInt("next", 1), (list.maxOrNull() ?: 0) + 1)
        prefs.edit().putInt("next", id + 1)
            .putString("ids", (list + id).joinToString(",")).apply()
        return id
    }

    private fun show(id: Int) {
        val old = views.remove(id)
        val web = old ?: buildWeb(id).also { host.addView(it) }
        views[id] = web
        views.values.forEach { it.visibility = if (it === web) View.VISIBLE else View.INVISIBLE }
        prefs.edit().putInt("current", id).apply()
        current = web
        urlBar.clearFocus()
        urlBar.setText(web.url.orEmpty())
        if (old == null) web.loadUrl(prefs.getString("url_$id", DEFAULT_URL) ?: DEFAULT_URL)
        else if (aiZoomPct != 100) applyWebReflowZoom(web, aiZoomPct, notifyResize = true)
        while (views.size > KEEP_LOADED) unload(views.keys.first())
        renderGrid()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun buildWeb(id: Int): WebView = WebView(activity).apply {
        applyProfile(this, id)
        layoutParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        )
        setBackgroundColor(Color.parseColor("#05070D"))
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.databaseEnabled = true
        settings.useWideViewPort = true
        settings.loadWithOverviewMode = true
        settings.setSupportZoom(false)
        settings.builtInZoomControls = false
        settings.displayZoomControls = false
        settings.userAgentString = WebSettings.getDefaultUserAgent(activity)
            .replace("; wv", "")
            .replace(Regex("Version/\\d+\\.\\d+\\s*"), "")
        cookies(this).setAcceptCookie(true)
        cookies(this).setAcceptThirdPartyCookies(this, true)
        webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: PermissionRequest?) {
                request?.let { runCatching { it.grant(it.resources) } }
            }
        }
        ClaudeAskBridge.attach(this)
        attachReflowPinchZoom(this)
        webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) =
                request.url.scheme !in listOf("http", "https")

            override fun doUpdateVisitedHistory(view: WebView, url: String, isReload: Boolean) {
                if (view === current && !urlBar.hasFocus()) urlBar.setText(url)
            }

            override fun onPageFinished(view: WebView, url: String) {
                cookies(view).flush()
                if (view === current && !urlBar.hasFocus()) urlBar.setText(url)
                if (aiZoomPct != 100) {
                    applyWebReflowZoom(view, aiZoomPct, notifyResize = true)
                    mainHandler.postDelayed({ applyWebReflowZoom(view, aiZoomPct, notifyResize = true) }, 600L)
                }
            }
        }
    }

    private fun remember(id: Int, web: WebView) {
        runCatching { cookies(web).flush() }
        web.url?.takeIf { it.startsWith("http") }?.let { prefs.edit().putString("url_$id", it).apply() }
    }

    fun saveAll() = views.forEach { (id, web) -> remember(id, web) }

    fun destroy() {
        saveAll()
        views.values.forEach { runCatching { it.destroy() } }
        views.clear()
        current = null
    }

    private fun unload(id: Int) {
        views.remove(id)?.let {
            remember(id, it)
            host.removeView(it)
            it.destroy()
        }
    }

    private fun delete(id: Int) {
        if (ids().size == 1) return toast("Add another session first")
        val wasCurrent = id == currentId()
        unload(id)
        if (supported()) {
            val profile = ProfileStore.getInstance().getOrCreateProfile("q$id")
            profile.cookieManager.removeAllCookies(null)
            profile.cookieManager.flush()
            profile.webStorage.deleteAllData()
        }
        prefs.edit().putString("ids", (ids() - id).joinToString(","))
            .remove("url_$id").remove("num_$id").apply()
        if (wasCurrent) show(ids().first()) else renderGrid()
    }

    private fun number(id: Int): Int {
        val saved = prefs.getInt("num_$id", 0)
        if (saved > 0) return saved
        val used = ids().map { prefs.getInt("num_$it", 0) }
        val free = generateSequence(1) { it + 1 }.first { it !in used }
        prefs.edit().putInt("num_$id", free).apply()
        return free
    }

    private fun menu() {
        AlertDialog.Builder(activity)
            .setTitle("AI Sessions (Zoom $aiZoomPct%)")
            .setItems(arrayOf(
                "Add new session",
                "Delete any session",
                "Switch AI / New Chat",
                "Reset AI Zoom (100%)"
            )) { _, choice ->
                when (choice) {
                    0 -> if (supported()) show(create()) else toast("Update Android System WebView")
                    1 -> pickDelete()
                    2 -> showAiSwitcher()
                    3 -> applyAiReflowZoom(100, persist = true, notifyResize = true)
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun pickDelete() {
        val list = ids().sortedBy { number(it) }
        if (list.size == 1) return toast("Add another session first")
        AlertDialog.Builder(activity)
            .setTitle("Delete which session?")
            .setItems(list.map { "Session #${number(it)}" }.toTypedArray()) { _, choice ->
                val id = list[choice]
                AlertDialog.Builder(activity)
                    .setMessage("Delete session #${number(id)}? Its login will be removed from this phone.")
                    .setPositiveButton("Delete") { _, _ -> delete(id) }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun renderGrid() {
        val cur = currentId()
        val sorted = ids().onEach { number(it) }.sortedBy { number(it) }
        val managerSlotId = sorted.firstOrNull { number(it) == 20 } ?: sorted.lastOrNull()
        val s = barScale()

        val wrapLp = gridWrap.layoutParams
        wrapLp.height = if (sorted.size > 20) zpx(92) else LinearLayout.LayoutParams.WRAP_CONTENT
        gridWrap.layoutParams = wrapLp

        grid.removeAllViews()
        sorted.chunked(10).forEach { line ->
            val row = LinearLayout(activity).apply { weightSum = 10f }
            line.forEach { id ->
                val num = number(id)
                val isCur = (id == cur)
                row.addView(TextView(activity).apply {
                    text = num.toString()
                    textSize = 11f * s
                    typeface = Typeface.MONOSPACE
                    setTypeface(typeface, if (isCur) Typeface.BOLD else Typeface.NORMAL)
                    setTextColor(if (isCur) Color.parseColor("#00F5D4") else Color.parseColor("#CBD5E1"))
                    gravity = Gravity.CENTER
                    background = GradientDrawable().apply {
                        cornerRadius = 6f * dp * s
                        setColor(if (isCur) Color.parseColor("#132036") else Color.parseColor("#0D1322"))
                        if (isCur) setStroke(px(1), Color.parseColor("#00F5D4"))
                    }
                    setOnClickListener { show(id) }
                    if (id == managerSlotId) {
                        setOnLongClickListener {
                            menu()
                            true
                        }
                    }
                }, LinearLayout.LayoutParams(0, zpx(28), 1f).apply {
                    setMargins(px(1), px(1), px(1), px(1))
                })
            }
            grid.addView(row)
        }
    }
}
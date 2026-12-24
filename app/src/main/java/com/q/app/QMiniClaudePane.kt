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
import android.view.Gravity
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

class QMiniClaudePane(
    private val activity: Activity,
    private val dp: Float,
    private val onVisibilityChanged: (Boolean) -> Unit,
    private val onToggleMic: () -> Unit,
    private val onOpenMenu: () -> Unit
) {
    companion object {
        private const val DEFAULT_URL = "https://claude.ai"
        private const val DEFAULT_COUNT = 20
        private const val KEEP_LOADED = 4
        private const val PREFS = "q_claude_sessions"

        private fun supported() = WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)

        private fun applyProfile(web: WebView, id: Int) {
            if (!supported()) return
            ProfileStore.getInstance().getOrCreateProfile("q$id")
            WebViewCompat.setProfile(web, "q$id")
        }

        private fun cookies(web: WebView): CookieManager =
            if (supported()) WebViewCompat.getProfile(web).cookieManager else CookieManager.getInstance()
    }

    private val prefs = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val views = LinkedHashMap<Int, WebView>()
    private var current: WebView? = null

    private val host = FrameLayout(activity)
    private val grid = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(px(4), px(4), px(4), px(2))
        setBackgroundColor(Color.parseColor("#080C17"))
    }
    private val gridWrap = ScrollView(activity).apply {
        visibility = View.VISIBLE
        isVerticalScrollBarEnabled = false
        setBackgroundColor(Color.parseColor("#080C17"))
        addView(grid)
    }
    private val urlBar: EditText
    private val btnBotToggle: TextView
    private val btnBarMic: TextView

    val rootView: LinearLayout

    init {
        urlBar = EditText(activity).apply {
            setSingleLine()
            textSize = 12f
            hint = "Enter any AI URL..."
            setSelectAllOnFocus(true)
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#64748B"))
            setPadding(px(10), px(5), px(10), px(5))
            background = GradientDrawable().apply {
                cornerRadius = 8f * dp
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
            textSize = 15f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(px(30), px(30))
            setOnClickListener { tap() }
        }

        btnBotToggle = TextView(activity).apply {
            text = ""
            contentDescription = "Switch to Trading Bot"
            gravity = Gravity.CENTER
            background = buildDockBotDrawable()
            layoutParams = LinearLayout.LayoutParams(px(30), px(30)).apply {
                marginStart = px(4)
            }
            setOnClickListener { setPaneVisible(false) }
            setOnLongClickListener {
                onOpenMenu()
                true
            }
        }

        btnBarMic = TextView(activity).apply {
            text = ""
            contentDescription = "Mic Off"
            gravity = Gravity.CENTER
            background = buildDockMicDrawable(false)
            layoutParams = LinearLayout.LayoutParams(px(30), px(30)).apply {
                marginStart = px(5)
            }
            setOnClickListener { onToggleMic() }
            setOnLongClickListener {
                onOpenMenu()
                true
            }
        }

        val divider = View(activity).apply {
            setBackgroundColor(Color.parseColor("#1E293B"))
        }

        val bottomBar = LinearLayout(activity).apply {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = px(38)
            setPadding(px(6), px(4), px(6), px(4))
            setBackgroundColor(Color.parseColor("#0B1020"))
            addView(urlBar, LinearLayout.LayoutParams(0, px(30), 1f).apply {
                marginEnd = px(2)
            })
            addView(iconBtn("\u27A4", "Go") { go() })
            addView(iconBtn("\u21BB", "Reload") { current?.reload() })
            addView(btnBotToggle)
            addView(btnBarMic)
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

    fun setMicActive(active: Boolean) {
        btnBarMic.contentDescription = if (active) "Mic On" else "Mic Off"
        btnBarMic.background = buildDockMicDrawable(active)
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

                // Proportionally scaled microphone glyph inside 30dp circle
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

    private fun px(v: Int): Int = (v * dp).toInt().coerceAtLeast(1)
    private fun ids() = prefs.getString("ids", "0")!!.split(",").mapNotNull { it.toIntOrNull() }.ifEmpty { listOf(0) }
    private fun currentId() = prefs.getInt("current", 0).let { if (it in ids()) it else ids().first() }
    private fun toast(text: String) = Toast.makeText(activity, text, Toast.LENGTH_SHORT).show()

    fun start() {
        if (supported() && !prefs.getBoolean("seeded", false)) {
            while (ids().size < DEFAULT_COUNT) create()
            prefs.edit().putBoolean("seeded", true).apply()
        }
        show(currentId())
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
        webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) =
                request.url.scheme !in listOf("http", "https")

            override fun doUpdateVisitedHistory(view: WebView, url: String, isReload: Boolean) {
                if (view === current && !urlBar.hasFocus()) urlBar.setText(url)
            }

            override fun onPageFinished(view: WebView, url: String) {
                cookies(view).flush()
                if (view === current && !urlBar.hasFocus()) urlBar.setText(url)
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
            .setTitle("AI Sessions")
            .setItems(arrayOf(
                "Add new session",
                "Delete any session",
                "Switch AI / New Chat"
            )) { _, choice ->
                when (choice) {
                    0 -> if (supported()) show(create()) else toast("Update Android System WebView")
                    1 -> pickDelete()
                    2 -> showAiSwitcher()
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

        val wrapLp = gridWrap.layoutParams
        wrapLp.height = if (sorted.size > 20) px(92) else LinearLayout.LayoutParams.WRAP_CONTENT
        gridWrap.layoutParams = wrapLp

        grid.removeAllViews()
        sorted.chunked(10).forEach { line ->
            val row = LinearLayout(activity).apply { weightSum = 10f }
            line.forEach { id ->
                val num = number(id)
                val isCur = (id == cur)
                row.addView(TextView(activity).apply {
                    text = num.toString()
                    textSize = 11f
                    typeface = Typeface.MONOSPACE
                    setTypeface(typeface, if (isCur) Typeface.BOLD else Typeface.NORMAL)
                    setTextColor(if (isCur) Color.parseColor("#00F5D4") else Color.parseColor("#CBD5E1"))
                    gravity = Gravity.CENTER
                    background = GradientDrawable().apply {
                        cornerRadius = 6f * dp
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
                }, LinearLayout.LayoutParams(0, px(28), 1f).apply {
                    setMargins(px(1), px(1), px(1), px(1))
                })
            }
            grid.addView(row)
        }
    }
}
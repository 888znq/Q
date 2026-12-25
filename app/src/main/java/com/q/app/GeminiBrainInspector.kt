package com.q.app

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object GeminiBrainInspector {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    @Volatile var micActive: Boolean = false
    @Volatile var voiceModel: String = Gemini4LiveConfig.DEFAULT_MODEL
    @Volatile var systemInstruction: String = ""
    @Volatile var hotCacheSnapshot: String = ""
    @Volatile var hotCacheUpdatedAt: String = "never"
    @Volatile var lastWebDomJson: String = ""
    @Volatile var lastWebDomAt: String = "never"
    @Volatile var lastA11yDump: String = ""
    @Volatile var lastA11yNodes: Int = 0
    @Volatile var lastA11yPkg: String = "offline"
    @Volatile var visionFramesSent: Int = 0
    @Volatile var lastFrameKb: Int = 0
    @Volatile var lastFrameRes: String = "-"
    @Volatile var lastFrameAt: String = "never"
    @Volatile var domBoxesVisible: Boolean = false

    private val timeline = ArrayDeque<String>()
    private var hudBadge: TextView? = null
    private var refreshRunnable: Runnable? = null

    private fun nowStr(): String = synchronized(timeFmt) { timeFmt.format(Date()) }

    fun recordEvent(tag: String, detail: String) {
        val line = "[${nowStr()}] $tag: ${detail.replace('\n', ' ').take(220)}"
        synchronized(timeline) {
            timeline.addFirst(line)
            while (timeline.size > 45) timeline.removeLast()
        }
        refreshHudNow()
    }

    fun onSessionSetup(model: String, sysPrompt: String, hotCache: String) {
        voiceModel = model
        systemInstruction = sysPrompt
        hotCacheSnapshot = hotCache
        hotCacheUpdatedAt = nowStr()
        visionFramesSent = 0
        recordEvent("SETUP", "model=$model sys=${sysPrompt.length}c hotCache=${hotCache.length}c")
    }

    fun onMicState(active: Boolean) {
        micActive = active
        recordEvent("MIC", if (active) "LIVE ON" else "OFF")
    }

    fun onHotCacheUpdated(snapshot: String) {
        hotCacheSnapshot = snapshot
        hotCacheUpdatedAt = nowStr()
        recordEvent("HOTCACHE", "${snapshot.length}c synced")
    }

    fun onWebDomCaptured(json: String) {
        lastWebDomJson = json
        lastWebDomAt = nowStr()
        recordEvent("WEBDOM", "${json.length}c captured")
    }

    fun onA11yCaptured(snap: HawkeyeDomCache.DomSnapshot) {
        lastA11yNodes = snap.elements.size
        lastA11yPkg = snap.activePkg
        lastA11yDump = snap.neuralDump
        recordEvent("A11Y_DOM", "pkg=${snap.activePkg} nodes=${snap.elements.size} (${snap.neuralDump.length}c)")
    }

    fun onVisionFrameSent(kb: Int, res: String) {
        visionFramesSent++
        lastFrameKb = kb
        lastFrameRes = res
        lastFrameAt = nowStr()
        if (visionFramesSent == 1 || visionFramesSent % 5 == 0) {
            recordEvent("VISION", "frame #$visionFramesSent (${kb}KB $res)")
        } else {
            refreshHudNow()
        }
    }

    fun attachHud(
        activity: Activity,
        root: FrameLayout,
        dp: Float,
        onRequestFreshCapture: (onDone: () -> Unit) -> Unit
    ) {
        val px = { v: Int -> (v * dp).toInt().coerceAtLeast(1) }
        val badge = TextView(activity).apply {
            text = "BRAIN"
            textSize = 9.5f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#00F5D4"))
            setPadding(px(9), px(4), px(9), px(4))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#CC050814"))
                cornerRadius = 99f * dp
                setStroke(px(1), Color.parseColor("#00F5D4"))
            }
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.START
            ).apply {
                topMargin = px(8)
                marginStart = px(8)
            }
            visibility = View.GONE
            setOnClickListener {
                onRequestFreshCapture {
                    mainHandler.post { showInspectorDialog(activity) }
                }
            }
        }
        hudBadge = badge
        root.addView(badge)

        val ticker = object : Runnable {
            override fun run() {
                updateHudText(activity)
                mainHandler.postDelayed(this, 1200L)
            }
        }
        refreshRunnable?.let { mainHandler.removeCallbacks(it) }
        refreshRunnable = ticker
        mainHandler.post(ticker)
    }

    fun detachHud() {
        refreshRunnable?.let { mainHandler.removeCallbacks(it) }
        refreshRunnable = null
        hudBadge = null
    }

    private fun refreshHudNow() {
        val b = hudBadge ?: return
        mainHandler.post { updateHudText(b.context) }
    }

    private fun updateHudText(ctx: Context) {
        val b = hudBadge ?: return
        if (b.visibility != View.VISIBLE) return
        val a11ySnap = HawkeyeDomCache.lastDomSnapshot
        if (a11ySnap != null) {
            lastA11yNodes = a11ySnap.elements.size
            lastA11yPkg = a11ySnap.activePkg
            lastA11yDump = a11ySnap.neuralDump
        }
        val a11yOk = MyAccessibilityService.isRunning
        val ramOk = LocalRepoCache.isHydrated(PatchOrchestrator.getActiveRepo())
        val stateTag = if (micActive) "LIVE" else "IDLE"
        val hcLen = hotCacheSnapshot.length.takeIf { it > 0 } ?: HotCacheStore.buildContextSnapshot(ctx).length
        b.text = "$stateTag | HC:${hcLen}c | A11Y:${if (a11yOk) lastA11yNodes else 0} | VIS:${visionFramesSent}f | RAM:${if (ramOk) "OK" else ".."}"
        val accent = when {
            micActive && a11yOk -> "#10B981"
            micActive -> "#A855F7"
            a11yOk -> "#00F5D4"
            else -> "#F59E0B"
        }
        b.setTextColor(Color.parseColor(accent))
        (b.background as? GradientDrawable)?.setStroke(2, Color.parseColor(accent))
    }

    fun buildFullReport(ctx: Context): String {
        val liveHc = HotCacheStore.buildContextSnapshot(ctx)
        val a11ySnap = HawkeyeDomCache.lastDomSnapshot
        val a11yAge = if (HawkeyeDomCache.lastDomUpdatedAtMs > 0L) {
            "${SystemClock.elapsedRealtime() - HawkeyeDomCache.lastDomUpdatedAtMs}ms ago"
        } else "never"
        val events = synchronized(timeline) { timeline.joinToString("\n") }

        return buildString {
            append("=== GEMINI 4 LIVE BRAIN DATA POINTS ===\n")
            append("Mic Session   : ").append(if (micActive) "ACTIVE ($voiceModel)" else "OFF").append("\n")
            append("Coder Models  : PRO=").append(GeminiApiClient.MODEL_PRO)
                .append(" | FALLBACK=").append(GeminiApiClient.MODEL_FALLBACK)
                .append(" | FLASH=").append(GeminiApiClient.MODEL_FLASH).append("\n")
            append("System Prompt : ").append(systemInstruction.length).append(" chars\n")
            append("HotCache      : ").append(liveHc.length).append(" chars (last sync: ").append(hotCacheUpdatedAt).append(")\n")
            append("Accessibility : running=").append(MyAccessibilityService.isRunning)
                .append(" | pkg=").append(a11ySnap?.activePkg ?: "none")
                .append(" | nodes=").append(a11ySnap?.elements?.size ?: 0)
                .append(" (").append(a11yAge).append(")\n")
            append("WebView DOM   : ").append(lastWebDomJson.length).append(" chars (at ").append(lastWebDomAt).append(")\n")
            append("Live Vision   : ").append(visionFramesSent).append(" JPEG frames sent (last: ")
                .append(lastFrameKb).append("KB ").append(lastFrameRes).append(" @ ").append(lastFrameAt).append(")\n")
            append("RAM Repo      : ").append(PatchOrchestrator.getActiveRepo()).append(" hydrated=").append(LocalRepoCache.isHydrated(PatchOrchestrator.getActiveRepo())).append("\n")
            append("DOM Boxes HUD : ").append(if (domBoxesVisible) "ON" else "OFF").append("\n\n")
            append("=== LIVE EVENT / TOOL / TRANSCRIPT FEED ===\n")
            append(events.ifBlank { "(No voice events yet - tap MIC OFF to start Gemini 4 Live)" })
        }
    }

    fun showInspectorDialog(activity: Activity) {
        if (activity.isFinishing) return
        val dp = activity.resources.displayMetrics.density
        val px = { v: Int -> (v * dp).toInt().coerceAtLeast(1) }

        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#050811"))
            setPadding(px(12), px(10), px(12), px(10))
        }

        val tabRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = px(8) }
        }

        val bodyTv = TextView(activity).apply {
            text = buildFullReport(activity)
            setTextColor(Color.parseColor("#E6EDF7"))
            setBackgroundColor(Color.parseColor("#000000"))
            typeface = Typeface.MONOSPACE
            textSize = 10.5f
            setPadding(px(10), px(10), px(10), px(10))
            setTextIsSelectable(true)
        }

        fun makeTab(label: String, onClick: () -> Unit): Button = Button(activity).apply {
            text = label
            isAllCaps = false
            textSize = 10f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor("#00F5D4"))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#0D1322"))
                cornerRadius = 8f * dp
                setStroke(px(1), Color.parseColor("#334155"))
            }
            minWidth = 0; minimumWidth = 0; minHeight = 0; minimumHeight = 0
            setPadding(px(6), px(6), px(6), px(6))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = px(4)
            }
            setOnClickListener { onClick() }
        }

        tabRow.addView(makeTab("ALL") { bodyTv.text = buildFullReport(activity) })
        tabRow.addView(makeTab("HOTCACHE") {
            bodyTv.text = HotCacheStore.buildContextSnapshot(activity)
        })
        tabRow.addView(makeTab("DOM") {
            val a11y = HawkeyeDomCache.lastDomSnapshot?.neuralDump ?: "ACCESSIBILITY_NOT_CONNECTED"
            val web = lastWebDomJson.ifBlank { "(Tap BRAIN again after FFTBOT loads)" }
            bodyTv.text = "=== WEBVIEW DOM & COMPUTED STYLES ($lastWebDomAt) ===\n$web\n\n=== ANDROID ACCESSIBILITY DOM ===\n$a11y"
        })
        tabRow.addView(makeTab("PROMPT") {
            bodyTv.text = systemInstruction.ifBlank {
                HardcoreRulesStore.buildFullSystemInstruction(activity)
            }
        })

        val scroll = ScrollView(activity).apply {
            setBackgroundColor(Color.parseColor("#000000"))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                px(380)
            )
            addView(bodyTv)
        }

        container.addView(tabRow)
        container.addView(scroll)

        AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("GEMINI 4 LIVE BRAIN INSPECTOR")
            .setView(container)
            .setNeutralButton(if (domBoxesVisible) "HIDE DOM BOXES" else "SHOW DOM BOXES") { _, _ ->
                if (domBoxesVisible) {
                    HawkeyeOverlay.hideDomBoxes()
                    domBoxesVisible = false
                } else {
                    HawkeyeDomCache.warmHotDomAsync(force = true)
                    HawkeyeOverlay.showDomBoxes(activity)
                    domBoxesVisible = true
                }
                refreshHudNow()
            }
            .setPositiveButton("CLOSE", null)
            .show()
    }
}
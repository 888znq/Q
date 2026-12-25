package com.q.app

import android.Manifest
import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.animation.ValueAnimator
import android.app.Activity
import android.app.ActivityManager
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.StatFs
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.q.app.fastvoice.ActionSpec
import com.q.app.fastvoice.CommandRecord
import com.q.app.fastvoice.CommandRegistry
import com.q.app.fastvoice.CommandRouter
import com.q.app.fastvoice.FastVoiceService
import com.q.app.fastvoice.TeachOverlayController
import com.q.app.fastvoice.TwoStepCommands
import com.q.app.fastvoice.TwoStepItem
import com.q.app.fastvoice.TwoStepKind
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.Executors

/**
 * 2-Step Commands control surface with live zero-training voice triggering.
 */
class FomoActivity : Activity() {

    companion object {
        private val BG = android.graphics.Color.parseColor("#000432")
        private val SURFACE = android.graphics.Color.parseColor("#0B1045")
        private val ROW_ALT = android.graphics.Color.parseColor("#060A3A")
        private val ACCENT = android.graphics.Color.parseColor("#00F5D4")
        private val GREEN = android.graphics.Color.parseColor("#00FF85")
        private val OFF_BG = android.graphics.Color.parseColor("#181E52")
        private val WARN = android.graphics.Color.parseColor("#FFD166")
        private val DANGER = android.graphics.Color.parseColor("#FF3D5A")
        private val TEXT_PRI = android.graphics.Color.parseColor("#EEF4FF")
        private val TEXT_SEC = android.graphics.Color.parseColor("#93A6C8")
        private val CARD_STROKE = android.graphics.Color.parseColor("#182266")
    }

    private var dp = 1f
    private val execPool = Executors.newSingleThreadExecutor { r ->
        Thread(r, "AllTasksExec").apply { isDaemon = true }
    }

    private data class RoutineEntry(val key: String, val label: String)

    private val routineItems = listOf(
        RoutineEntry("hydrate", "Hydrate"),
        RoutineEntry("face_wash", "Face wash"),
        RoutineEntry("face_wipe", "Face wipe"),
        RoutineEntry("cook", "Cooking"),
        RoutineEntry("trade", "Trading"),
        RoutineEntry("sleep", "Sleep")
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private val istZone = TimeZone.getTimeZone("Asia/Kolkata")
    private val timeFmt = SimpleDateFormat("HHmmss", Locale.US)
    private val dayFmt = SimpleDateFormat("EEEE", Locale.ENGLISH)
    private val dateFmt = SimpleDateFormat("dd - MMMM - yyyy", Locale.ENGLISH)
    private val dayKeyFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)

    private var twoStepItems: List<TwoStepItem> = emptyList()
    private var multiStepTasks: List<CommandRecord> = emptyList()
    private var searchQuery = ""
    private var lastSeenExecSeq = -1L
    private var showingSettings = false
    private var routineLocked = false
    private val routineDone = LinkedHashMap<String, Boolean>()
    @Volatile private var cachedShizukuReady = false
    private var askedShizuku = false

    private fun askShizukuPermission() {
        runCatching {
            if (!askedShizuku && rikka.shizuku.Shizuku.pingBinder() &&
                rikka.shizuku.Shizuku.checkSelfPermission() != android.content.pm.PackageManager.PERMISSION_GRANTED
            ) {
                askedShizuku = true
                rikka.shizuku.Shizuku.requestPermission(104)
            }
        }
    }



    private val clockTicker = object : Runnable {
        override fun run() {
            updateClockAndTelemetry()
            val delayMs = (1000L - (System.currentTimeMillis() % 1000L)).coerceIn(80L, 1000L)
            mainHandler.postDelayed(this, delayMs)
        }
    }

    private lateinit var homeView: LinearLayout
    private lateinit var settingsView: LinearLayout
    private lateinit var dashTimeView: TextView
    private lateinit var dashDayView: TextView
    private lateinit var dashDateView: TextView
    private lateinit var dashBatValue: TextView
    private lateinit var dashBatSub: TextView
    private lateinit var dashBatFillGreen: View
    private lateinit var dashBatFillRed: View
    private lateinit var dashNetValue: TextView
    private lateinit var dashNetSub: TextView
    private lateinit var dashEngineBadge: TextView
    private lateinit var dashTasksCount: TextView
    private lateinit var dashRamValue: TextView
    private lateinit var dashRamSub: TextView
    private lateinit var dashRamFillGreen: View
    private lateinit var dashRamFillRed: View
    private lateinit var dashCpuValue: TextView
    private lateinit var dashCpuSub: TextView
    private lateinit var dashCpuFillGreen: View
    private lateinit var dashCpuFillRed: View
    private lateinit var dashTradeState: TextView
    private lateinit var dashTradeCountdown: TextView
    private lateinit var dashTradeSub: TextView
    private lateinit var dashTradeFillGreen: View
    private lateinit var dashTradeFillRed: View
    private lateinit var dashRoutineCount: TextView
    private lateinit var dashRoutineLockBtn: Button
    private lateinit var dashRoutineFillGreen: View
    private lateinit var dashRoutineFillRed: View
    private lateinit var dashRoutineGrid: LinearLayout
    private lateinit var dashHeardLine: TextView
    private lateinit var dashResultLine: TextView

    private lateinit var btnVoiceToggle: Button
    private lateinit var summaryLine: TextView
    private lateinit var heardLine: TextView
    private lateinit var resultLine: TextView
    private lateinit var listContainer: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Permissions already granted by Q PermGateActivity
        dp = resources.displayMetrics.density

        buildLayout()
        ensureMicAndStartVoice()

        execPool.execute {
            CommandRegistry.init(this)
            val loaded = TwoStepCommands.fetchAll(this)
            val shiz = TwoStepCommands.isShizukuReady()
            runOnUiThread {
                twoStepItems = loaded
                refreshSavedMultiStepList()
                cachedShizukuReady = shiz
                TeachOverlayController.attach(this)
                updateSummary()
                if (showingSettings) renderList()
            }
        }

        lastSeenExecSeq = FastVoiceService.execSeq.get()
        FastVoiceService.onUiUpdate = {
            runOnUiThread {
                updateLiveStatus()
                val curSeq = FastVoiceService.execSeq.get()
                if (curSeq != lastSeenExecSeq) {
                    lastSeenExecSeq = curSeq
                    if (showingSettings) {
                        window.decorView.postDelayed({ renderList() }, 200L)
                    }
                }
            }
        }
    }

    override fun onResume() {
    super.onResume()
    // Permissions already granted by Q PermGateActivity
    // Redraw if a hot push changed colours while Q was in the background.
    askShizukuPermission()
    refreshSystemBadgesAsync()
        
        
        refreshSavedMultiStepList()
        TeachOverlayController.attach(this)
        updateLiveStatus()
        if (showingSettings) renderList()
    }

    override fun onPause() {
        super.onPause()
        mainHandler.removeCallbacks(clockTicker)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (showingSettings) {
            setSettingsVisible(false)
            return
        }
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(clockTicker)
        FastVoiceService.onUiUpdate = null
        super.onDestroy()
    }

    private fun px(v: Int): Int = (v * dp).toInt().coerceAtLeast(1)

    private fun refreshSavedMultiStepList() {
        multiStepTasks = emptyList()
    }

    private fun setSettingsVisible(show: Boolean) {
        showingSettings = show
        homeView.visibility = if (show) View.GONE else View.VISIBLE
        settingsView.visibility = if (show) View.VISIBLE else View.GONE
        if (show) {
            refreshSavedMultiStepList()
            renderList()
        }
        updateSummary()
    }

    private fun toggleVoiceEngine() {
        if (FastVoiceService.isRunning) {
            FastVoiceService.stop(this)
        } else {
            ensureMicAndStartVoice()
        }
        window.decorView.postDelayed({ updateSummary() }, 250L)
    }

    private fun cardBackground(fill: Int = SURFACE, stroke: Int = CARD_STROKE): GradientDrawable =
        GradientDrawable().apply {
            setColor(fill)
            setStroke(px(1).coerceAtLeast(2), stroke)
            cornerRadius = 4f * dp
        }

    private fun buildLayout() {
        val gap = px(2).coerceAtLeast(2)
        val root = FrameLayout(this).apply {
            setBackgroundColor(BG)
        }

        // ---- 1. Home Screen: Zero-Animation Glanceable Information Dashboard ----
        homeView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(BG)
            setPadding(gap * 2, px(34), gap * 2, gap * 3)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }

        // Top thin utility header
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(px(4), px(2), px(4), px(4))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = gap }
        }
        dashEngineBadge = TextView(this).apply {
            text = "AUTO Â· FASTEST O(1)"
            setTextColor(GREEN)
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            letterSpacing = 0.08f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val btnAllTasks = makeBtn("ALL TASKS", TEXT_PRI, SURFACE) { setSettingsVisible(true) }
        topBar.addView(dashEngineBadge)
        topBar.addView(btnAllTasks)

        val dashCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val dashScroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            addView(dashCol)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }
        // Home screen = armed orb only (tap: fire animation, no settings entry)
        window.statusBarColor = android.graphics.Color.BLACK
        window.navigationBarColor = android.graphics.Color.BLACK
        homeView.setPadding(0, 0, 0, 0)
        homeView.setBackgroundColor(android.graphics.Color.BLACK)
        homeView.addView(buildOrb())

        // 1) Hero Clock & Date Card (HHMMSS + Full Day + DD - Month - YYYY)
        val heroCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = cardBackground(SURFACE, ACCENT)
            setPadding(px(10), px(16), px(10), px(16))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = gap }
        }
        dashTimeView = TextView(this).apply {
            text = "000000"
            setTextColor(TEXT_PRI)
            textSize = 54f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            letterSpacing = 0.12f
            gravity = Gravity.CENTER
        }
        dashDayView = TextView(this).apply {
            text = "Saturday"
            setTextColor(GREEN)
            textSize = 21f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            letterSpacing = 0.06f
            gravity = Gravity.CENTER
            setPadding(0, px(6), 0, px(3))
        }
        dashDateView = TextView(this).apply {
            text = "12 - December - 2026"
            setTextColor(ACCENT)
            textSize = 17f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
        }
        heroCard.addView(dashTimeView)
        heroCard.addView(dashDayView)
        heroCard.addView(dashDateView)
        dashCol.addView(heroCard)

        // 2) Telemetry Row 1: Battery + Network & Core
        val teleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = gap }
        }

        val batCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBackground()
            setPadding(px(9), px(8), px(9), px(7))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = gap
            }
        }
        batCard.addView(TextView(this).apply {
            text = "BATTERY"
            setTextColor(TEXT_SEC)
            textSize = 9f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
        })
        dashBatValue = TextView(this).apply {
            text = "--%"
            setTextColor(GREEN)
            textSize = 19f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            setPadding(0, px(1), 0, px(1))
        }
        dashBatSub = TextView(this).apply {
            text = "READING..."
            setTextColor(TEXT_SEC)
            textSize = 9f
            typeface = Typeface.MONOSPACE
            setPadding(0, 0, 0, px(5))
        }
        val batBarRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, px(5))
        }
        dashBatFillGreen = View(this).apply {
            setBackgroundColor(GREEN)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 50f)
        }
        dashBatFillRed = View(this).apply {
            setBackgroundColor(DANGER)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 50f)
        }
        batBarRow.addView(dashBatFillGreen)
        batBarRow.addView(dashBatFillRed)
        batCard.addView(dashBatValue)
        batCard.addView(dashBatSub)
        batCard.addView(batBarRow)

        val netCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBackground()
            setPadding(px(9), px(8), px(9), px(7))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
        }
        netCard.addView(TextView(this).apply {
            text = "SYSTEM & NET"
            setTextColor(TEXT_SEC)
            textSize = 9f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
        })
        dashNetValue = TextView(this).apply {
            text = "ONLINE"
            setTextColor(GREEN)
            textSize = 18f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            setPadding(0, px(1), 0, px(1))
        }
        dashNetSub = TextView(this).apply {
            text = "A11Y:-- SHIZ:--"
            setTextColor(TEXT_SEC)
            textSize = 9f
            typeface = Typeface.MONOSPACE
        }
        dashTasksCount = TextView(this).apply {
            text = "TASKS: --"
            setTextColor(ACCENT)
            textSize = 9f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            setPadding(0, px(3), 0, 0)
        }
        netCard.addView(dashNetValue)
        netCard.addView(dashNetSub)
        netCard.addView(dashTasksCount)

        teleRow.addView(batCard)
        teleRow.addView(netCard)
        dashCol.addView(teleRow)

        // 3) Telemetry Row 2: Live RAM + CPU / Storage
        val hwRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = gap }
        }

        val ramCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBackground()
            setPadding(px(9), px(8), px(9), px(7))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = gap
            }
        }
        ramCard.addView(TextView(this).apply {
            text = "RAM"
            setTextColor(TEXT_SEC)
            textSize = 9f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
        })
        dashRamValue = TextView(this).apply {
            text = "--%"
            setTextColor(GREEN)
            textSize = 19f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            setPadding(0, px(1), 0, px(1))
        }
        dashRamSub = TextView(this).apply {
            text = "-- / -- GB"
            setTextColor(TEXT_SEC)
            textSize = 9f
            typeface = Typeface.MONOSPACE
            setPadding(0, 0, 0, px(5))
        }
        val ramBarRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, px(5))
        }
        dashRamFillGreen = View(this).apply {
            setBackgroundColor(GREEN)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 50f)
        }
        dashRamFillRed = View(this).apply {
            setBackgroundColor(DANGER)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 50f)
        }
        ramBarRow.addView(dashRamFillGreen)
        ramBarRow.addView(dashRamFillRed)
        ramCard.addView(dashRamValue)
        ramCard.addView(dashRamSub)
        ramCard.addView(ramBarRow)

        val cpuCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBackground()
            setPadding(px(9), px(8), px(9), px(7))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        cpuCard.addView(TextView(this).apply {
            text = "CPU & DISK"
            setTextColor(TEXT_SEC)
            textSize = 9f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
        })
        dashCpuValue = TextView(this).apply {
            text = "--%"
            setTextColor(ACCENT)
            textSize = 19f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            setPadding(0, px(1), 0, px(1))
        }
        dashCpuSub = TextView(this).apply {
            text = "DISK -- GB FREE"
            setTextColor(TEXT_SEC)
            textSize = 9f
            typeface = Typeface.MONOSPACE
            setPadding(0, 0, 0, px(5))
        }
        val cpuBarRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, px(5))
        }
        dashCpuFillGreen = View(this).apply {
            setBackgroundColor(GREEN)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 50f)
        }
        dashCpuFillRed = View(this).apply {
            setBackgroundColor(DANGER)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 50f)
        }
        cpuBarRow.addView(dashCpuFillGreen)
        cpuBarRow.addView(dashCpuFillRed)
        cpuCard.addView(dashCpuValue)
        cpuCard.addView(dashCpuSub)
        cpuCard.addView(cpuBarRow)

        hwRow.addView(ramCard)
        hwRow.addView(cpuCard)
        dashCol.addView(hwRow)

        // 4) Trading Session Timer Card (Mon 05:30 IST -> Sat 05:30 IST active; Sat/Sun OFF)
        val tradeCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBackground()
            setPadding(px(9), px(8), px(9), px(7))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = gap }
        }
        val tradeHead = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        dashTradeState = TextView(this).apply {
            text = "TRADING Â· READING"
            setTextColor(GREEN)
            textSize = 10.5f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        dashTradeCountdown = TextView(this).apply {
            text = "00:00:00"
            setTextColor(TEXT_PRI)
            textSize = 14f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
        }
        tradeHead.addView(dashTradeState)
        tradeHead.addView(dashTradeCountdown)

        dashTradeSub = TextView(this).apply {
            text = "MON 05:30 â†’ SAT 05:30 IST"
            setTextColor(TEXT_SEC)
            textSize = 9f
            typeface = Typeface.MONOSPACE
            setPadding(0, px(2), 0, px(5))
        }
        val tradeBarRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, px(5))
        }
        dashTradeFillGreen = View(this).apply {
            setBackgroundColor(GREEN)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 50f)
        }
        dashTradeFillRed = View(this).apply {
            setBackgroundColor(DANGER)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 50f)
        }
        tradeBarRow.addView(dashTradeFillGreen)
        tradeBarRow.addView(dashTradeFillRed)
        tradeCard.addView(tradeHead)
        tradeCard.addView(dashTradeSub)
        tradeCard.addView(tradeBarRow)
        dashCol.addView(tradeCard)

        // 5) Lockable Daily Routine Tracker Card (with joint green/red completion bar)
        val routineCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBackground()
            setPadding(px(9), px(8), px(9), px(8))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = gap }
        }
        val routineHead = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = px(4) }
        }
        dashRoutineCount = TextView(this).apply {
            text = "DAILY ROUTINE Â· 0/${routineItems.size}"
            setTextColor(ACCENT)
            textSize = 10f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        dashRoutineLockBtn = makeBtn("UNLOCKED", BG, GREEN) {
            routineLocked = !routineLocked
            persistRoutineState()
            renderRoutineGrid()
        }
        routineHead.addView(dashRoutineCount)
        routineHead.addView(dashRoutineLockBtn)

        val routineBarRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, px(5)).apply {
                bottomMargin = px(6)
            }
        }
        dashRoutineFillGreen = View(this).apply {
            setBackgroundColor(GREEN)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
        }
        dashRoutineFillRed = View(this).apply {
            setBackgroundColor(DANGER)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 99f)
        }
        routineBarRow.addView(dashRoutineFillGreen)
        routineBarRow.addView(dashRoutineFillRed)

        dashRoutineGrid = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        routineCard.addView(routineHead)
        routineCard.addView(routineBarRow)
        routineCard.addView(dashRoutineGrid)
        dashCol.addView(routineCard)

        loadRoutineState()
        renderRoutineGrid()

        // 6) Bottom Live Voice Telemetry Strip (glanceable last heard + last action)
        val voiceCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBackground()
            setPadding(px(9), px(7), px(9), px(7))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        dashHeardLine = TextView(this).apply {
            text = "HEARD: (listening)"
            setTextColor(ACCENT)
            textSize = 10f
            typeface = Typeface.MONOSPACE
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
        }
        dashResultLine = TextView(this).apply {
            text = "AUTO Â· FASTEST O(1) READY"
            setTextColor(TEXT_SEC)
            textSize = 9.5f
            typeface = Typeface.MONOSPACE
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, px(2), 0, 0)
        }
        voiceCard.addView(dashHeardLine)
        voiceCard.addView(dashResultLine)
        dashCol.addView(voiceCard)

        // ---- 2. Unified All-in-One Tasks Screen (single flat list, zero category filters, zero mode toggles) ----
        settingsView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(BG)
            setPadding(px(8), px(34), px(8), px(8))
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }

        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val btnBack = makeBtn("â† DASH", TEXT_PRI, SURFACE) {
            setSettingsVisible(false)
        }.apply {
            (layoutParams as LinearLayout.LayoutParams).apply {
                marginStart = 0
                marginEnd = px(4)
            }
        }
        val title = TextView(this).apply {
            text = "ALL TASKS"
            setTextColor(ACCENT)
            textSize = 13.5f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        btnVoiceToggle = makeBtn("MIC:ON", BG, ACCENT) { toggleVoiceEngine() }
        val btnRefresh = makeBtn("SYNC", TEXT_PRI, SURFACE) {
            CommandRegistry.refreshPreWarmedApps(this)
            reloadCommands()
            FastVoiceService.refreshCommands()
            resultLine.text = "Synced all multi-step tasks, settings & apps"
        }
        head.addView(btnBack)
        head.addView(title)
        head.addView(btnVoiceToggle)
        head.addView(btnRefresh)
        settingsView.addView(head)

        val statusBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = px(4)
                bottomMargin = px(3)
            }
        }
        summaryLine = TextView(this).apply {
            setTextColor(TEXT_SEC)
            textSize = 9.5f
            typeface = Typeface.MONOSPACE
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        statusBar.addView(summaryLine)

        heardLine = TextView(this).apply {
            setTextColor(ACCENT)
            setBackgroundColor(ROW_ALT)
            textSize = 10.5f
            typeface = Typeface.MONOSPACE
            setPadding(px(8), px(4), px(8), px(4))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = px(3) }
        }
        resultLine = TextView(this).apply {
            text = "Say any command or new multi-step phrase to teach Gemini live"
            setTextColor(TEXT_PRI)
            setBackgroundColor(SURFACE)
            textSize = 10f
            typeface = Typeface.MONOSPACE
            setPadding(px(8), px(4), px(8), px(4))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = px(5) }
        }
        settingsView.addView(statusBar)
        settingsView.addView(heardLine)
        settingsView.addView(resultLine)

        val searchBox = EditText(this).apply {
            hint = "Search all tasks, phrases, apps, toggles..."
            setHintTextColor(TEXT_SEC)
            setTextColor(TEXT_PRI)
            setBackgroundColor(SURFACE)
            textSize = 11.5f
            typeface = Typeface.MONOSPACE
            setSingleLine(true)
            setPadding(px(9), px(7), px(9), px(7))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                px(36)
            ).apply { bottomMargin = px(4) }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    searchQuery = s?.toString()?.trim()?.lowercase(Locale.US).orEmpty()
                    renderList()
                }
                override fun afterTextChanged(s: Editable?) {}
            })
        }
        settingsView.addView(searchBox)

        listContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(this).apply {
            addView(listContainer)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        settingsView.addView(scroll)

        root.addView(homeView)
        root.addView(settingsView)
        setContentView(root)
    }

    private fun buildOrb(): View {
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = android.view.Gravity.CENTER_HORIZONTAL
            setBackgroundColor(android.graphics.Color.BLACK)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
            setPadding(0, 0, 0, 0)
        }

        // Single small compact FEATURES button on Home screen (nothing else outside)
        var featuresOpen = false
        val btnFeatures = TextView(this).apply {
            visibility = View.GONE
            text = "FEATURES ▾"
            setTextColor(BG)
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            gravity = android.view.Gravity.CENTER
            background = cardBackground(ACCENT, ACCENT)
            setPadding(px(14), px(6), px(14), px(6))
            isClickable = true
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        // Everything lives inside this panel when FEATURES is tapped
        val insidePanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            background = cardBackground(SURFACE, CARD_STROKE)
            setPadding(px(8), px(8), px(8), px(8))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            ).apply { topMargin = px(10) }
        }

        val gridBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        val listTitleTv = TextView(this).apply {
            visibility = View.GONE
            setTextColor(ACCENT)
            textSize = 10.5f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            setPadding(px(4), px(8), px(4), px(4))
        }

        val listScroll = ScrollView(this).apply {
            visibility = View.GONE
            isVerticalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }
        val listBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBackground(ROW_ALT, CARD_STROKE)
            setPadding(px(8), px(6), px(8), px(8))
        }
        listScroll.addView(listBox)

        insidePanel.addView(gridBox)
        insidePanel.addView(listTitleTv)
        insidePanel.addView(listScroll)

        btnFeatures.setOnClickListener {
            featuresOpen = !featuresOpen
            if (featuresOpen) {
                btnFeatures.text = "FEATURES ▴"
                populateInsideFeatures(gridBox, listTitleTv, listScroll, listBox)
                insidePanel.visibility = View.VISIBLE
            } else {
                btnFeatures.text = "FEATURES ▾"
                insidePanel.visibility = View.GONE
            }
        }

        wrap.addView(btnFeatures)
        wrap.addView(insidePanel)
        return wrap
    }

    private fun populateInsideFeatures(
        gridBox: LinearLayout,
        listTitleTv: TextView,
        listScroll: ScrollView,
        listBox: LinearLayout
    ) {
        gridBox.removeAllViews()
        listBox.removeAllViews()
        listTitleTv.visibility = View.GONE
        listScroll.visibility = View.GONE

        val liveItems = if (twoStepItems.isNotEmpty()) twoStepItems else TwoStepCommands.fetchAll(this)

        val onOffRows = liveItems
            .filter { it.kind == TwoStepKind.ON_OFF }
            .map { item ->
                val trig = item.aliases.firstOrNull()?.takeIf { it.isNotBlank() }
                    ?: item.name.lowercase(Locale.US)
                "$trig on / off" to "${item.name} — ${item.subtitle}"
            }

        val openCloseRows = liveItems
            .filter { it.kind == TwoStepKind.OPEN_CLOSE }
            .sortedWith(
                compareBy<TwoStepItem> { it.category != com.q.app.fastvoice.TwoStepCategory.PANEL }
                    .thenBy { it.name.lowercase(Locale.US) }
            )
            .map { item ->
                val trig = item.aliases.firstOrNull()?.takeIf { it.isNotBlank() }
                    ?: item.name.lowercase(Locale.US)
                val tag = if (item.category == com.q.app.fastvoice.TwoStepCategory.PANEL) "Panel" else "App"
                "open $trig / close $trig" to "${item.name} ($tag)"
            }

        val cachedSongs = com.q.app.fastvoice.FastMusicEngine.cachedTrackTitles()
        val audioRows = ArrayList<Pair<String, String>>().apply {
            add("play <song>" to "Instant play (~18ms RAM PCM / ~317ms JioSaavn)")
            add("stop / pause / band karo" to "Instant silence (~25–40ms)")
            add("play  (while playing)" to "Ducks to 15% -> say next song to switch")
            add("play / resume  (60s)" to "Resumes last paused song")
            add("next track / previous track" to "Skip system media track")
            add("play media / pause media" to "System media play/pause")
            if (cachedSongs.isEmpty()) {
                add("Tier-0 Cache (0)" to "Say 'play <song>' once to auto-cache in RAM")
            } else {
                cachedSongs.forEach { title ->
                    add("play ${title.lowercase(Locale.US)}" to "Cached Tier-0 (~18ms): $title")
                }
            }
        }

        val volBrightRows = listOf(
            "volume up / down" to "Step media volume +/-",
            "volume max / half / low" to "Set volume to 100% / 50% / 15%",
            "volume <0-100>" to "Exact volume % (e.g. 'volume 30')",
            "mute / unmute" to "Mute or restore media volume",
            "brightness up / down" to "Step screen brightness +/-",
            "brightness max / half / low" to "Set brightness to 100% / 50% / 8%",
            "brightness <5-100>" to "Exact brightness % (e.g. 'brightness 40')"
        )

        val domTapRows = listOf(
            "<visible button text>" to "Direct click on screen label (~17ms, 0 AI)",
            "tap <label> / click <label>" to "Explicit tap on any button, tab or icon",
            "clear all / skip / allow" to "Instant reflex click on system/app controls",
            "send / done / next / reply" to "Direct action trigger on current screen"
        )

        val scrollNavRows = listOf(
            "scroll down / scroll up" to "Vertical swipe on current screen",
            "swipe left / swipe right" to "Horizontal swipe on current screen",
            "go back / go home" to "System Back or Home action",
            "recents" to "Open Recent Apps switcher",
            "screenshot" to "Capture instant screenshot",
            "power menu / close shade" to "Power dialog or dismiss notification shade"
        )

        val typeEditRows = listOf(
            "type <text> / write <text>" to "Inject text into focused input field",
            "search <query>" to "Type query into search box and submit",
            "press enter / backspace" to "Submit input or delete last character",
            "clear text" to "Clear entire active input field",
            "copy / paste / cut" to "Clipboard actions on active text",
            "select all" to "Select all text in active field"
        )

        val callJumpRows = listOf(
            "call <number>" to "Direct phone call to spoken number",
            "open <domain.com>" to "Direct website URL launch",
            "<app> search <query>" to "Direct in-app search jump",
            "navigate <place>" to "Direct Maps navigation jump"
        )

        val chainRows = listOf(
            "<cmd 1> and <cmd 2>" to "Run multiple local commands in one breath",
            "<cmd 1> then <cmd 2>" to "Sequential bare-metal execution (0 AI)",
            "flash on and open camera" to "Example: toggle + app launch",
            "wifi off and bluetooth on" to "Example: dual system toggle",
            "open chrome then scroll down" to "Example: app launch + DOM scroll"
        )

        val categories = listOf(
            Triple("ON/OFF (${onOffRows.size})", "ON / OFF — <name> on / off", onOffRows),
            Triple("OPEN (${openCloseRows.size})", "OPEN / CLOSE — open / close <app>", openCloseRows),
            Triple("AUDIO (${cachedSongs.size})", "PLAY AUDIO — play <song> · stop", audioRows),
            Triple("VOL/BRT", "VOLUME & BRIGHTNESS — level / %", volBrightRows),
            Triple("DOM TAP", "SCREEN TAP (DOM) — <label> (0 AI)", domTapRows),
            Triple("SCROLL", "SCROLL & NAV — swipe · back · home", scrollNavRows),
            Triple("TYPE", "TYPE & EDIT — type · search · clip", typeEditRows),
            Triple("CALL/URL", "CALL & JUMP — call · url · maps", callJumpRows),
            Triple("CHAINS", "MULTI-CHAINS — <cmd> and / then <cmd>", chainRows)
        )

        val catButtons = ArrayList<TextView>(categories.size)
        var activeIdx = -1

        fun renderCategory(idx: Int) {
            if (activeIdx == idx) {
                activeIdx = -1
                catButtons.forEach { b ->
                    b.background = cardBackground(BG, CARD_STROKE)
                    b.setTextColor(TEXT_PRI)
                }
                listTitleTv.visibility = View.GONE
                listScroll.visibility = View.GONE
                return
            }
            activeIdx = idx
            catButtons.forEachIndexed { i, b ->
                val sel = i == idx
                b.background = cardBackground(if (sel) ACCENT else BG, if (sel) ACCENT else CARD_STROKE)
                b.setTextColor(if (sel) BG else TEXT_PRI)
            }
            val (_, heading, rows) = categories[idx]
            listTitleTv.text = heading
            listTitleTv.visibility = View.VISIBLE
            listBox.removeAllViews()
            for ((cmd, task) in rows) {
                val itemCol = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(px(4), px(4), px(4), px(5))
                }
                val cmdTv = TextView(this).apply {
                    text = "› $cmd"
                    setTextColor(GREEN)
                    textSize = 11f
                    typeface = Typeface.MONOSPACE
                    setTypeface(typeface, Typeface.BOLD)
                }
                val taskTv = TextView(this).apply {
                    text = "  $task"
                    setTextColor(TEXT_SEC)
                    textSize = 10f
                    setPadding(0, px(1), 0, 0)
                }
                itemCol.addView(cmdTv)
                itemCol.addView(taskTv)
                listBox.addView(itemCol)
            }
            listScroll.scrollTo(0, 0)
            listScroll.visibility = View.VISIBLE
        }

        // Build compact 3-button-per-row grid inside panel
        val cols = 3
        for (rowStart in categories.indices step cols) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = px(4) }
            }
            for (c in 0 until cols) {
                val idx = rowStart + c
                if (idx < categories.size) {
                    val btn = TextView(this).apply {
                        text = categories[idx].first
                        setTextColor(TEXT_PRI)
                        textSize = 9.5f
                        typeface = Typeface.MONOSPACE
                        setTypeface(typeface, Typeface.BOLD)
                        gravity = android.view.Gravity.CENTER
                        maxLines = 1
                        background = cardBackground(BG, CARD_STROKE)
                        setPadding(px(4), px(6), px(4), px(6))
                        isClickable = true
                        isFocusable = true
                        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                            if (c > 0) leftMargin = px(4)
                        }
                        setOnClickListener { renderCategory(idx) }
                    }
                    catButtons.add(btn)
                    row.addView(btn)
                }
            }
            gridBox.addView(row)
        }

        // Compact utility strip tucked inside panel (MIC toggle + ALL TASKS)
        val utilRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = px(2) }
        }
        val btnMic = TextView(this).apply {
            text = if (FastVoiceService.isRunning) "MIC: ON" else "MIC: OFF"
            setTextColor(if (FastVoiceService.isRunning) GREEN else DANGER)
            textSize = 9.5f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            gravity = android.view.Gravity.CENTER
            background = cardBackground(ROW_ALT, CARD_STROKE)
            setPadding(px(6), px(5), px(6), px(5))
            isClickable = true
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                toggleVoiceEngine()
                text = if (!FastVoiceService.isRunning) "MIC: ON" else "MIC: OFF"
            }
        }
        val btnAllTasksIn = TextView(this).apply {
            text = "ALL TASKS ▸"
            setTextColor(TEXT_SEC)
            textSize = 9.5f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            gravity = android.view.Gravity.CENTER
            background = cardBackground(ROW_ALT, CARD_STROKE)
            setPadding(px(6), px(5), px(6), px(5))
            isClickable = true
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                leftMargin = px(4)
            }
            setOnClickListener { setSettingsVisible(true) }
        }
        utilRow.addView(btnMic)
        utilRow.addView(btnAllTasksIn)
        gridBox.addView(utilRow)
    }
    private fun ensureMicAndStartVoice() {
        val missing = mutableListOf<String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            missing.add(Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            missing.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (missing.isNotEmpty()) {
            requestPermissions(missing.toTypedArray(), 301)
            return
        }
        FastVoiceService.startSafely(this)
        window.decorView.postDelayed({ updateSummary() }, 250L)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 301) {
            FastVoiceService.startSafely(this)
            updateSummary()
        }
    }

    private fun refreshSystemBadgesAsync() {
        execPool.execute {
            cachedShizukuReady = TwoStepCommands.isShizukuReady()
            runOnUiThread { updateSummary() }
        }
    }

    private fun reloadCommands() {
        execPool.execute {
            val loaded = TwoStepCommands.fetchAll(this)
            cachedShizukuReady = TwoStepCommands.isShizukuReady()
            runOnUiThread {
                twoStepItems = loaded
                refreshSavedMultiStepList()
                updateSummary()
                if (showingSettings) renderList()
            }
        }
    }

    private fun updateClockAndTelemetry() {
        val now = Date()
        val hhmmss = timeFmt.format(now)
        val dayStr = dayFmt.format(now)
        val dateStr = dateFmt.format(now)
        if (dashTimeView.text != hhmmss) dashTimeView.text = hhmmss
        if (dashDayView.text != dayStr) dashDayView.text = dayStr
        if (dashDateView.text != dateStr) dashDateView.text = dateStr

        val batIntent = runCatching { registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) }.getOrNull()
        if (batIntent != null) {
            val lvl = batIntent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = batIntent.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
            val pct = if (lvl >= 0) (lvl * 100 / scale).coerceIn(0, 100) else 0
            val status = batIntent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
            val charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
            val tempC = batIntent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) / 10f
            dashBatValue.text = "$pct%"
            dashBatValue.setTextColor(if (pct >= 25 || charging) GREEN else DANGER)
            val chgTag = if (charging) "CHARGING" else "BATTERY"
            dashBatSub.text = "$chgTag Â· ${"%.1f".format(Locale.US, tempC)}Â°C"
            (dashBatFillGreen.layoutParams as LinearLayout.LayoutParams).weight = pct.toFloat().coerceAtLeast(0.5f)
            (dashBatFillRed.layoutParams as LinearLayout.LayoutParams).weight = (100 - pct).toFloat().coerceAtLeast(0.5f)
            dashBatFillGreen.requestLayout()
        }

        val netLabel = readNetworkLabel()
        dashNetValue.text = netLabel
        dashNetValue.setTextColor(if (netLabel == "OFFLINE") DANGER else GREEN)

        updateHardwareCards()
        updateTradingTimerCard()
    }

    private fun updateHardwareCards() {
        // RAM telemetry
        runCatching {
            val am = getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return@runCatching
            val mi = ActivityManager.MemoryInfo()
            am.getMemoryInfo(mi)
            val totalGb = mi.totalMem / 1_073_741_824.0
            val availGb = mi.availMem / 1_073_741_824.0
            val usedGb = (totalGb - availGb).coerceAtLeast(0.0)
            val freePct = ((availGb / totalGb.coerceAtLeast(0.1)) * 100.0).toInt().coerceIn(0, 100)
            val usedPct = (100 - freePct).coerceIn(0, 100)
            dashRamValue.text = "$usedPct% USED"
            dashRamValue.setTextColor(if (usedPct <= 80) GREEN else DANGER)
            dashRamSub.text = "${"%.1f".format(Locale.US, usedGb)} / ${"%.1f".format(Locale.US, totalGb)} GB"
            (dashRamFillGreen.layoutParams as LinearLayout.LayoutParams).weight = freePct.toFloat().coerceAtLeast(0.5f)
            (dashRamFillRed.layoutParams as LinearLayout.LayoutParams).weight = usedPct.toFloat().coerceAtLeast(0.5f)
            dashRamFillGreen.requestLayout()
        }

        // CPU frequency scale + Storage free
        val cpuPct = readCpuFreqLoadPct()
        val freeDiskGb = runCatching {
            val st = StatFs(Environment.getDataDirectory().path)
            st.availableBytes / 1_073_741_824.0
        }.getOrDefault(0.0)
        val idlePct = (100 - cpuPct).coerceIn(0, 100)
        dashCpuValue.text = "$cpuPct% CPU"
        dashCpuValue.setTextColor(if (cpuPct <= 75) ACCENT else DANGER)
        dashCpuSub.text = "DISK ${"%.1f".format(Locale.US, freeDiskGb)} GB FREE"
        (dashCpuFillGreen.layoutParams as LinearLayout.LayoutParams).weight = idlePct.toFloat().coerceAtLeast(0.5f)
        (dashCpuFillRed.layoutParams as LinearLayout.LayoutParams).weight = cpuPct.toFloat().coerceAtLeast(0.5f)
        dashCpuFillGreen.requestLayout()
    }

    private fun readCpuFreqLoadPct(): Int {
        return runCatching {
            val cores = Runtime.getRuntime().availableProcessors().coerceIn(1, 16)
            var sumRatio = 0.0
            var counted = 0
            for (i in 0 until cores) {
                val curFile = File("/sys/devices/system/cpu/cpu$i/cpufreq/scaling_cur_freq")
                val maxFile = File("/sys/devices/system/cpu/cpu$i/cpufreq/cpuinfo_max_freq")
                if (!curFile.canRead() || !maxFile.canRead()) continue
                val cur = curFile.readText().trim().toLongOrNull() ?: continue
                val max = maxFile.readText().trim().toLongOrNull() ?: continue
                if (max > 0L) {
                    sumRatio += (cur.toDouble() / max.toDouble()).coerceIn(0.0, 1.0)
                    counted++
                }
            }
            if (counted > 0) ((sumRatio / counted) * 100.0).toInt().coerceIn(1, 100) else 25
        }.getOrDefault(25)
    }

    private fun updateTradingTimerCard() {
        val cal = Calendar.getInstance(istZone)
        val dow = cal.get(Calendar.DAY_OF_WEEK) // Sun=1, Mon=2 .. Sat=7
        val dayFromMon = (dow - Calendar.MONDAY + 7) % 7 // Mon=0 .. Fri=4, Sat=5, Sun=6
        val secInDay = cal.get(Calendar.HOUR_OF_DAY) * 3600L + cal.get(Calendar.MINUTE) * 60L + cal.get(Calendar.SECOND)
        val weekSec = dayFromMon * 86400L + secInDay

        val openSec = 5L * 3600L + 30L * 60L                // Mon 05:30 IST
        val closeSec = 5L * 86400L + 5L * 3600L + 30L * 60L // Sat 05:30 IST
        val totalWeekSec = 7L * 86400L

        val isActive = weekSec in openSec until closeSec
        val remainingSec: Long
        val progressPct: Int

        if (isActive) {
            remainingSec = closeSec - weekSec
            val activeTotal = closeSec - openSec // 120h
            progressPct = (((weekSec - openSec) * 100L) / activeTotal).toInt().coerceIn(1, 99)
            val hrMin = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
            val fxDesk = when {
                hrMin in 330 until 750 -> "TOKYO / ASIA"
                hrMin in 750 until 1050 -> "LONDON OPEN"
                hrMin in 1050 until 1320 -> "LONDON + NY PEAK"
                else -> "NEW YORK"
            }
            dashTradeState.text = "ACTIVE Â· $fxDesk"
            dashTradeState.setTextColor(GREEN)
            dashTradeSub.text = "ENDS SAT 05:30 IST Â· $progressPct% WEEK DONE"
        } else {
            remainingSec = if (weekSec >= closeSec) (totalWeekSec - weekSec) + openSec else (openSec - weekSec)
            val offTotal = totalWeekSec - (closeSec - openSec) // 48h weekend
            val offElapsed = (offTotal - remainingSec).coerceAtLeast(0L)
            progressPct = ((offElapsed * 100L) / offTotal.coerceAtLeast(1L)).toInt().coerceIn(1, 99)
            dashTradeState.text = "WEEKEND OFF Â· REST"
            dashTradeState.setTextColor(DANGER)
            dashTradeSub.text = "RESUMES MON 05:30 IST Â· NO TRADE/CODE"
        }

        val d = remainingSec / 86400L
        val h = (remainingSec % 86400L) / 3600L
        val m = (remainingSec % 3600L) / 60L
        val s = remainingSec % 60L
        dashTradeCountdown.text = if (d > 0L) {
            "${d}d %02d:%02d:%02d".format(Locale.US, h, m, s)
        } else {
            "%02d:%02d:%02d".format(Locale.US, h, m, s)
        }

        val greenW = if (isActive) (100 - progressPct).toFloat() else progressPct.toFloat()
        val redW = (100f - greenW)
        (dashTradeFillGreen.layoutParams as LinearLayout.LayoutParams).weight = greenW.coerceAtLeast(0.5f)
        (dashTradeFillRed.layoutParams as LinearLayout.LayoutParams).weight = redW.coerceAtLeast(0.5f)
        dashTradeFillGreen.requestLayout()
    }

    private fun loadRoutineState() {
        val prefs = getSharedPreferences("vani_routine_v1", Context.MODE_PRIVATE)
        val todayKey = dayKeyFmt.format(Date())
        val savedDay = prefs.getString("day_key", "")
        routineDone.clear()
        if (savedDay != todayKey) {
            routineLocked = false
            routineItems.forEach { routineDone[it.key] = false }
            persistRoutineState()
        } else {
            routineLocked = prefs.getBoolean("locked", false)
            routineItems.forEach { routineDone[it.key] = prefs.getBoolean("item_${it.key}", false) }
        }
    }

    private fun persistRoutineState() {
        val prefs = getSharedPreferences("vani_routine_v1", Context.MODE_PRIVATE)
        prefs.edit().apply {
            putString("day_key", dayKeyFmt.format(Date()))
            putBoolean("locked", routineLocked)
            routineItems.forEach { putBoolean("item_${it.key}", routineDone[it.key] == true) }
        }.apply()
    }

    private fun renderRoutineGrid() {
        dashRoutineGrid.removeAllViews()
        val gap = px(2).coerceAtLeast(2)
        val doneCount = routineItems.count { routineDone[it.key] == true }
        val total = routineItems.size.coerceAtLeast(1)
        val pct = (doneCount * 100) / total

        dashRoutineCount.text = "DAILY ROUTINE Â· $doneCount/$total ($pct%)"
        dashRoutineLockBtn.text = if (routineLocked) "LOCKED" else "UNLOCKED"
        dashRoutineLockBtn.setBackgroundColor(if (routineLocked) DANGER else GREEN)
        dashRoutineLockBtn.setTextColor(if (routineLocked) TEXT_PRI else BG)

        (dashRoutineFillGreen.layoutParams as LinearLayout.LayoutParams).weight = pct.toFloat().coerceAtLeast(0.5f)
        (dashRoutineFillRed.layoutParams as LinearLayout.LayoutParams).weight = (100 - pct).toFloat().coerceAtLeast(0.5f)
        dashRoutineFillGreen.requestLayout()

        // Render compact 3-column x 2-row grid with 2px uniform spacing
        var idx = 0
        while (idx < routineItems.size) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = gap }
            }
            for (c in 0 until 3) {
                val entry = routineItems.getOrNull(idx + c) ?: continue
                val isDone = routineDone[entry.key] == true
                val chip = Button(this).apply {
                    text = if (isDone) "âœ“ ${entry.label}" else entry.label
                    setTextColor(if (isDone) BG else TEXT_PRI)
                    setBackgroundColor(if (isDone) GREEN else ROW_ALT)
                    textSize = 9.5f
                    typeface = Typeface.MONOSPACE
                    setTypeface(typeface, Typeface.BOLD)
                    minHeight = 0
                    minimumHeight = 0
                    minWidth = 0
                    minimumWidth = 0
                    setPadding(px(4), px(6), px(4), px(6))
                    layoutParams = LinearLayout.LayoutParams(0, px(30), 1f).apply {
                        if (c < 2) marginEnd = gap
                    }
                    setOnClickListener {
                        if (routineLocked) return@setOnClickListener
                        routineDone[entry.key] = !isDone
                        persistRoutineState()
                        renderRoutineGrid()
                    }
                }
                row.addView(chip)
            }
            dashRoutineGrid.addView(row)
            idx += 3
        }
    }

    private fun readNetworkLabel(): String {
        return runCatching {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return "OFFLINE"
            val net = cm.activeNetwork ?: return "OFFLINE"
            val caps = cm.getNetworkCapabilities(net) ?: return "OFFLINE"
            when {
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "WI-FI"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "MOBILE DATA"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ETHERNET"
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) -> "ONLINE"
                else -> "OFFLINE"
            }
        }.getOrDefault("OFFLINE")
    }

    private fun updateLiveStatus() {
        val voiceOn = FastVoiceService.isRunning
        val hasErr = FastVoiceService.lastError.isNotBlank()
        val badgeTxt = when {
            hasErr -> "ERR | ${FastVoiceService.lastError}"
            !voiceOn -> "VOICE OFF"
            else -> "BARE-METAL O(1)"
        }
        if (dashEngineBadge.text != badgeTxt) {
            dashEngineBadge.text = badgeTxt
            dashEngineBadge.setTextColor(if (hasErr || !voiceOn) DANGER else GREEN)
        }

        val hTxt = "HEARD: ${FastVoiceService.lastHeard}"
        if (dashHeardLine.text != hTxt) dashHeardLine.text = hTxt
        val execTxt = FastVoiceService.lastExecution
        if (dashResultLine.text != execTxt) dashResultLine.text = execTxt

        if (showingSettings) {
            val errPart = if (hasErr) " [${FastVoiceService.lastError}]" else ""
            val hLine = "HEARD (${FastVoiceService.engineLabel}): \"${FastVoiceService.lastHeard}\"$errPart"
            if (heardLine.text != hLine) heardLine.text = hLine
            if (resultLine.text != execTxt) resultLine.text = execTxt
        }
    }

    private fun updateSummary() {
        updateLiveStatus()
        val voiceOn = FastVoiceService.isRunning
        val a11y = if (MyAccessibilityService.isRunning) "OK" else "OFF"
        val shizuku = if (cachedShizukuReady) "OK" else "OFF"
        val total = multiStepTasks.size + twoStepItems.size

        dashNetSub.text = "A11Y:$a11y Â· SHIZ:$shizuku"
        dashTasksCount.text = "TASKS:$total (${multiStepTasks.size} MULTI Â· ${twoStepItems.size} FAST)"

        btnVoiceToggle.text = if (voiceOn) "MIC:ON" else "MIC:OFF"
        btnVoiceToggle.setBackgroundColor(if (voiceOn) GREEN else DANGER)
        btnVoiceToggle.setTextColor(if (voiceOn) BG else TEXT_PRI)

        summaryLine.text = "ALL:$total (${multiStepTasks.size} MULTI Â· ${twoStepItems.size} 2-STEP) | A11Y:$a11y SHIZ:$shizuku"
    }

    private fun renderList() {
        listContainer.removeAllViews()
        var rowIndex = 0

        val filteredMulti = multiStepTasks.filter { rec ->
            if (searchQuery.isEmpty()) true
            else rec.allPhrases().any { it.contains(searchQuery) } ||
                rec.preWarmedAction.compactLabel().lowercase(Locale.US).contains(searchQuery)
        }
        for (rec in filteredMulti) {
            listContainer.addView(buildMultiStepRow(rec, rowIndex++))
        }

        val filteredTwoStep = twoStepItems.filter { item ->
            searchQuery.isEmpty() ||
                item.name.lowercase(Locale.US).contains(searchQuery) ||
                item.subtitle.lowercase(Locale.US).contains(searchQuery) ||
                item.aliases.any { it.lowercase(Locale.US).contains(searchQuery) }
        }
        for (item in filteredTwoStep) {
            listContainer.addView(buildTwoStepRow(item, rowIndex++))
        }

        if (rowIndex == 0) {
            listContainer.addView(TextView(this).apply {
                text = "No matching tasks â€” speak any new command to teach Gemini"
                setTextColor(TEXT_SEC)
                typeface = Typeface.MONOSPACE
                textSize = 11f
                setPadding(px(8), px(16), px(8), px(16))
            })
        }
    }

    private fun buildMultiStepRow(rec: CommandRecord, idx: Int): View {
        val steps = (rec.preWarmedAction as? ActionSpec.RecordedMacroAction)?.steps.orEmpty()
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(if (idx % 2 == 0) BG else ROW_ALT)
            setPadding(px(8), px(7), px(4), px(7))
        }

        val infoCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        infoCol.addView(TextView(this).apply {
            text = "âš¡ ${rec.triggerName}  [${steps.size} steps]"
            setTextColor(GREEN)
            textSize = 11.5f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
        })
        infoCol.addView(TextView(this).apply {
            text = steps.joinToString(" â†’ ") { it.summary() }.ifBlank { rec.preWarmedAction.compactLabel() }
            setTextColor(TEXT_PRI)
            textSize = 9.5f
            typeface = Typeface.MONOSPACE
        })
        val phrases = rec.allPhrases()
        infoCol.addView(TextView(this).apply {
            text = "VOICES(${phrases.size}): ${phrases.joinToString(" Â· ")}"
            setTextColor(TEXT_SEC)
            textSize = 9f
            typeface = Typeface.MONOSPACE
        })
        row.addView(infoCol)

        row.addView(makeBtn("RUN", BG, GREEN) {
            resultLine.text = "Running multi-step: ${rec.triggerName} ..."
            CommandRouter.dispatchSavedCommandFast(this, rec, rec.triggerName) { ok, detail, ms ->
                runOnUiThread {
                    resultLine.text = "${if (ok) "OK" else "FAIL"} [MULTI ${ms}ms] ${rec.triggerName} -> $detail"
                }
            }
        })
        row.addView(makeBtn("+VOX", ACCENT, SURFACE) { showManageVoicesDialog(rec) })
        row.addView(makeBtn("âœ•", DANGER, SURFACE) {
            FastVoiceService.refreshCommands()
        })
        return row
    }

    private fun buildTwoStepRow(item: TwoStepItem, idx: Int): View {
        val state = runCatching { item.readState(this) }.getOrNull()
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(if (idx % 2 == 0) BG else ROW_ALT)
            setPadding(px(8), px(7), px(4), px(7))
        }

        val infoCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val stateSuffix = when (state) {
            true -> " [ON]"
            false -> " [OFF]"
            null -> ""
        }
        infoCol.addView(TextView(this).apply {
            text = "${item.name}$stateSuffix"
            setTextColor(if (state == true) ACCENT else TEXT_PRI)
            textSize = 11.5f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
        })
        infoCol.addView(TextView(this).apply {
            text = item.subtitle
            setTextColor(TEXT_SEC)
            textSize = 9.5f
            typeface = Typeface.MONOSPACE
        })
        row.addView(infoCol)

        val posLabel = if (item.kind == TwoStepKind.ON_OFF) "ON" else "OPEN"
        val negLabel = if (item.kind == TwoStepKind.ON_OFF) "OFF" else "CLOSE"

        val posBg = if (state == true) GREEN else SURFACE
        val posFg = if (state == true) BG else GREEN
        val negBg = if (state == false) OFF_BG else SURFACE
        val negFg = if (state == false) DANGER else TEXT_PRI

        row.addView(makeBtn(posLabel, posFg, posBg) { runItem(item, true) })
        row.addView(makeBtn(negLabel, negFg, negBg) { runItem(item, false) })
        return row
    }

    private fun showBenchReport(report: String) {
        val body = report.ifBlank { "No bench report yet. Tap COMPLEX first." }
        val tv = TextView(this).apply {
            text = body
            setTextColor(TEXT_PRI)
            textSize = 9.5f
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
            setPadding(px(10), px(8), px(10), px(8))
        }
        val sv = ScrollView(this).apply {
            setBackgroundColor(BG)
            addView(tv)
        }
        AlertDialog.Builder(this)
            .setTitle("Bench Report")
            .setView(sv)
            .setPositiveButton("Copy") { _, _ ->
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                cm.setPrimaryClip(android.content.ClipData.newPlainText("bench_report", body))
                resultLine.text = "Bench report copied (${body.length} chars)"
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun showTeachPromptDialog() {
        val input = EditText(this).apply {
            hint = "Voice phrase (e.g. open camera click picture)"
            setSingleLine(true)
        }
        AlertDialog.Builder(this)
            .setTitle("Teach New Multi-Step Task")
            .setMessage("Start Gemini Voice Live guide. Gemini executes only what you guide, then saves it to bare-metal O(1) list.")
            .setView(input)
            .setPositiveButton("Start Teach") { _, _ ->
                val phrase = input.text?.toString()?.trim().orEmpty()
                if (phrase.isNotEmpty()) {
                    moveTaskToBack(true)
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showManageVoicesDialog(rec: CommandRecord) {
        val input = EditText(this).apply {
            hint = "Add voice phrases (comma separated)"
            setSingleLine(true)
        }
        val existing = rec.allPhrases().joinToString("\nâ€¢ ", prefix = "â€¢ ")
        AlertDialog.Builder(this)
            .setTitle("Voice Commands: ${rec.triggerName}")
            .setMessage("Bound voice phrases (all trigger at O(1) speed):\n$existing\n\nAdd more phrases separated by commas:")
            .setView(input)
            .setPositiveButton("Bind Phrases") { _, _ ->
                val raw = input.text?.toString().orEmpty()
                val extras = raw.split(",").map { it.trim() }.filter { it.isNotEmpty() }
                if (extras.isNotEmpty()) {
                    FastVoiceService.refreshCommands()
                    resultLine.text = "Bound ${extras.size} new voice phrase(s) to '${rec.triggerName}'"
                }
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun runItem(item: TwoStepItem, turnOnOrOpen: Boolean) {
        val verb = if (item.kind == TwoStepKind.ON_OFF) {
            if (turnOnOrOpen) "ON" else "OFF"
        } else {
            if (turnOnOrOpen) "OPEN" else "CLOSE"
        }
        resultLine.text = "Running: ${item.name} $verb ..."
        execPool.execute {
            val res = TwoStepCommands.execute(this, item, turnOnOrOpen)
            runOnUiThread {
                val status = if (res.ok) "OK" else "FAIL"
                resultLine.text = "$status [${res.method}, ${res.latencyMs}ms] ${item.name} $verb -> ${res.detail}"
                window.decorView.postDelayed({ renderList() }, 250L)
            }
        }
    }

    private fun makeBtn(
        label: String,
        fg: Int,
        bg: Int,
        weight: Float = 0f,
        onClick: () -> Unit
    ): Button = Button(this).apply {
        text = label
        setTextColor(fg)
        setBackgroundColor(bg)
        textSize = 10f
        typeface = Typeface.MONOSPACE
        setTypeface(typeface, Typeface.BOLD)
        minHeight = 0
        minimumHeight = 0
        minWidth = 0
        minimumWidth = 0
        setPadding(px(8), px(6), px(8), px(6))
        layoutParams = if (weight > 0f) {
            LinearLayout.LayoutParams(0, px(34), weight).apply { marginEnd = px(4) }
        } else {
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, px(30)).apply { marginStart = px(4) }
        }
        setOnClickListener { onClick() }
    }
}

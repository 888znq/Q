package com.q.app

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.lang.ref.WeakReference
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.sin

object ThirdEyeLoopController {
    enum class LoopState { IDLE, RUNNING, SUCCESS, ERROR }

    data class SegmentMeta(
        val index: Int,
        val shortLabel: String,
        val quantumId: String,
        val edgeId: String
    )

    val SEGMENTS = listOf(
        SegmentMeta(0, "VOICE", "P08/P16", "E05"),
        SegmentMeta(1, "SLICE", "P11/P15", "E06"),
        SegmentMeta(2, "G4 API", "P09/P17", "E05"),
        SegmentMeta(3, "DIFF", "P18", "E06"),
        SegmentMeta(4, "APPLY", "P19/P20", "E06"),
        SegmentMeta(5, "PUSH", "P21", "E07")
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    private var activityRef: WeakReference<Activity>? = null
    private var rootRef: WeakReference<FrameLayout>? = null
    private var perimeterView: ThirdEyeEdgeLoopView? = null
    private var shadowStrip: TextView? = null
    private var errStopBtn: TextView? = null
    private var dpVal: Float = 1f

    @Volatile var state: LoopState = LoopState.IDLE
        private set
    @Volatile var activeStage: Int = -1
        private set
    @Volatile var completedUpTo: Int = -1
        private set
    @Volatile var errorStage: Int = -1
        private set
    @Volatile var activeStageProgress: Float = 0f
        private set
    @Volatile var errorProgress: Float = 0.5f
        private set
    @Volatile var shadowVisible: Boolean = false
        private set

    private var currentTask: String = ""
    private var errorTitle: String = ""
    private var errorDetail: String = ""
    private var stageEnteredMs: Long = 0L
    private var successFadeRunnable: Runnable? = null
    private var autoFinishPushRunnable: Runnable? = null
    private val runTrace = ArrayList<String>()

    private val animTick = object : Runnable {
        override fun run() {
            val v = perimeterView ?: return
            when (state) {
                LoopState.RUNNING -> {
                    val elapsed = (SystemClock.elapsedRealtime() - stageEnteredMs).coerceAtLeast(0L)
                    activeStageProgress = (1f - 1f / (1f + elapsed / 1100f)).coerceIn(0.08f, 0.94f)
                    v.invalidate()
                    mainHandler.postDelayed(this, 33L)
                }
                LoopState.ERROR, LoopState.SUCCESS -> {
                    v.invalidate()
                    mainHandler.postDelayed(this, 45L)
                }
                LoopState.IDLE -> {
                    v.invalidate()
                }
            }
        }
    }

    private fun nowStr(): String = synchronized(timeFmt) { timeFmt.format(Date()) }
    private fun px(v: Int): Int = (v * dpVal).toInt().coerceAtLeast(1)

    fun isRunning(): Boolean = state == LoopState.RUNNING

    fun attach(activity: Activity, root: FrameLayout, dp: Float) {
        detach()
        activityRef = WeakReference(activity)
        rootRef = WeakReference(root)
        dpVal = dp

        val pv = ThirdEyeEdgeLoopView(activity, dp).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            elevation = 16f * dp
        }
        perimeterView = pv
        root.addView(pv)

        val shadow = TextView(activity).apply {
            textSize = 9f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#88FACC15"))
            setPadding(px(10), px(3), px(10), px(3))
            isClickable = false
            isFocusable = false
            alpha = 0.45f
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#55050811"))
                cornerRadius = 99f * dp
            }
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            ).apply {
                bottomMargin = px(8)
            }
            visibility = if (shadowVisible) View.VISIBLE else View.GONE
        }
        shadowStrip = shadow
        root.addView(shadow)

        val btn = TextView(activity).apply {
            text = "! ERR"
            textSize = 10f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#FFFFFF"))
            gravity = Gravity.CENTER
            elevation = 20f * dp
            setPadding(px(9), px(5), px(9), px(5))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#F02B0914"))
                cornerRadius = 99f * dp
                setStroke(px(2), Color.parseColor("#FF2E5B"))
            }
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.START
            )
            visibility = View.GONE
            setOnClickListener {
                activityRef?.get()?.let { act -> showFaultDialog(act) }
            }
        }
        errStopBtn = btn
        root.addView(btn)

        refreshShadowText()
        pv.invalidate()
    }

    fun detach() {
        mainHandler.removeCallbacks(animTick)
        successFadeRunnable?.let { mainHandler.removeCallbacks(it) }
        autoFinishPushRunnable?.let { mainHandler.removeCallbacks(it) }
        successFadeRunnable = null
        autoFinishPushRunnable = null
        val root = rootRef?.get()
        if (root != null) {
            perimeterView?.let { runCatching { root.removeView(it) } }
            shadowStrip?.let { runCatching { root.removeView(it) } }
            errStopBtn?.let { runCatching { root.removeView(it) } }
        }
        perimeterView = null
        shadowStrip = null
        errStopBtn = null
        activityRef = null
        rootRef = null
    }

    fun startLoop(taskLabel: String, startStage: Int = 0) {
        mainHandler.post {
            cancelTimers()
            val idx = startStage.coerceIn(0, SEGMENTS.lastIndex)
            currentTask = taskLabel.take(64)
            state = LoopState.RUNNING
            activeStage = idx
            completedUpTo = idx - 1
            errorStage = -1
            errorTitle = ""
            errorDetail = ""
            activeStageProgress = 0.1f
            errorProgress = 0.5f
            stageEnteredMs = SystemClock.elapsedRealtime()
            synchronized(runTrace) {
                runTrace.clear()
                runTrace.add("[${nowStr()}] START -> $currentTask")
            }
            errStopBtn?.visibility = View.GONE
            refreshShadowText()
            startAnim()
        }
    }

    fun enterStage(stage: Int, detail: String = "") {
        mainHandler.post {
            val idx = stage.coerceIn(0, SEGMENTS.lastIndex)
            if (state == LoopState.IDLE || state == LoopState.SUCCESS) {
                state = LoopState.RUNNING
                errStopBtn?.visibility = View.GONE
            }
            if (state == LoopState.ERROR) return@post
            completedUpTo = maxOf(completedUpTo, idx - 1)
            activeStage = idx
            activeStageProgress = 0.08f
            stageEnteredMs = SystemClock.elapsedRealtime()
            val seg = SEGMENTS[idx]
            synchronized(runTrace) {
                runTrace.add("[${nowStr()}] ${seg.shortLabel} (${seg.quantumId}) -> ${detail.ifBlank { "running" }}")
            }
            refreshShadowText()
            startAnim()
        }
    }

    fun completeStage(stage: Int, ms: Long = 0L, detail: String = "") {
        mainHandler.post {
            if (state == LoopState.ERROR) return@post
            val idx = stage.coerceIn(0, SEGMENTS.lastIndex)
            completedUpTo = maxOf(completedUpTo, idx)
            if (activeStage <= idx && idx < SEGMENTS.lastIndex) {
                activeStage = idx + 1
                activeStageProgress = 0.08f
                stageEnteredMs = SystemClock.elapsedRealtime()
            }
            val seg = SEGMENTS[idx]
            val msTag = if (ms > 0L) " (${ms}ms)" else ""
            synchronized(runTrace) {
                runTrace.add("[${nowStr()}] OK ${seg.shortLabel}$msTag ${detail.take(60)}")
            }
            refreshShadowText()
            perimeterView?.invalidate()
        }
    }

    fun schedulePushFinish(delayMs: Long = 4200L) {
        mainHandler.post {
            autoFinishPushRunnable?.let { mainHandler.removeCallbacks(it) }
            val r = Runnable {
                if (state == LoopState.RUNNING && activeStage >= 4) {
                    completeLoop("HOT-APPLY + BG SYNC OK")
                }
            }
            autoFinishPushRunnable = r
            mainHandler.postDelayed(r, delayMs)
        }
    }

    fun completeLoop(summary: String = "LOOP COMPLETE") {
        mainHandler.post {
            cancelTimers()
            state = LoopState.SUCCESS
            completedUpTo = SEGMENTS.lastIndex
            activeStage = SEGMENTS.lastIndex
            activeStageProgress = 1f
            errorStage = -1
            errStopBtn?.visibility = View.GONE
            synchronized(runTrace) {
                runTrace.add("[${nowStr()}] DONE -> $summary")
            }
            refreshShadowText(summary)
            startAnim()

            val fade = Runnable {
                if (state == LoopState.SUCCESS) {
                    state = LoopState.IDLE
                    activeStage = -1
                    completedUpTo = -1
                    activeStageProgress = 0f
                    refreshShadowText()
                    mainHandler.removeCallbacks(animTick)
                    perimeterView?.invalidate()
                }
            }
            successFadeRunnable = fade
            mainHandler.postDelayed(fade, 3500L)
        }
    }

    fun failLoop(stage: Int = -1, title: String, detail: String) {
        mainHandler.post {
            cancelTimers()
            val stopIdx = (if (stage in 0..SEGMENTS.lastIndex) stage else activeStage.coerceIn(0, SEGMENTS.lastIndex))
            val stopProg = if (stage == activeStage || stage < 0) activeStageProgress.coerceIn(0.22f, 0.85f) else 0.5f
            state = LoopState.ERROR
            errorStage = stopIdx
            activeStage = stopIdx
            errorProgress = stopProg
            errorTitle = title.ifBlank { "LOOP ERROR" }
            errorDetail = detail.ifBlank { "Unknown failure" }
            val seg = SEGMENTS[stopIdx]
            synchronized(runTrace) {
                runTrace.add("[${nowStr()}] ERR @ ${seg.shortLabel} (${seg.quantumId}): $errorTitle - ${errorDetail.take(120)}")
            }
            refreshShadowText("ERR @ ${seg.shortLabel}")
            positionErrorButtonAt(stopIdx, stopProg)
            startAnim()
        }
    }

    fun resetToIdle() {
        mainHandler.post {
            cancelTimers()
            state = LoopState.IDLE
            activeStage = -1
            completedUpTo = -1
            errorStage = -1
            activeStageProgress = 0f
            errStopBtn?.visibility = View.GONE
            refreshShadowText()
            mainHandler.removeCallbacks(animTick)
            perimeterView?.invalidate()
        }
    }

    fun toggleShadowStrip(): Boolean {
        shadowVisible = !shadowVisible
        mainHandler.post {
            shadowStrip?.visibility = if (shadowVisible) View.VISIBLE else View.GONE
        }
        return shadowVisible
    }

    fun runPreview(failAtStage: Int = -1) {
        startLoop(if (failAtStage >= 0) "TEST ERROR @ SEG ${failAtStage + 1}" else "TEST FULL GREEN SWEEP", 0)
        val steps = listOf(
            0 to "Gemini 4 Live command",
            1 to "0ms RAM_AUTO_SLICE (14ms)",
            2 to "gemini-4-hydrogen diff gen",
            3 to "===SPLIT=== verified",
            4 to "Render HOT-APPLY (210ms)",
            5 to "BG GitHub push OK"
        )
        steps.forEachIndexed { idx, (st, msg) ->
            mainHandler.postDelayed({
                if (state != LoopState.RUNNING) return@postDelayed
                if (failAtStage == st) {
                    enterStage(st, msg)
                    mainHandler.postDelayed({
                        if (state == LoopState.RUNNING) {
                            failLoop(st, "PREVIEW FAULT (${SEGMENTS[st].quantumId})", "Simulated stop at ${SEGMENTS[st].shortLabel} to verify red loop & edge stop button.")
                        }
                    }, 360L)
                } else {
                    enterStage(st, msg)
                    mainHandler.postDelayed({
                        if (state != LoopState.RUNNING) return@postDelayed
                        if (st == SEGMENTS.lastIndex) {
                            completeLoop("ALL 6 SEGMENTS GREEN")
                        } else {
                            completeStage(st, 120L, msg)
                        }
                    }, 520L)
                }
            }, idx * 620L)
        }
    }

    private fun cancelTimers() {
        successFadeRunnable?.let { mainHandler.removeCallbacks(it) }
        autoFinishPushRunnable?.let { mainHandler.removeCallbacks(it) }
        successFadeRunnable = null
        autoFinishPushRunnable = null
    }

    private fun startAnim() {
        mainHandler.removeCallbacks(animTick)
        mainHandler.post(animTick)
    }

    private fun positionErrorButtonAt(stageIdx: Int, prog: Float) {
        val btn = errStopBtn ?: return
        val pv = perimeterView ?: return
        val seg = SEGMENTS[stageIdx.coerceIn(0, SEGMENTS.lastIndex)]
        btn.text = "! ${seg.shortLabel}"
        btn.visibility = View.VISIBLE

        btn.post {
            val w = pv.width.coerceAtLeast(360)
            val h = pv.height.coerceAtLeast(640)
            val bw = btn.width.coerceAtLeast(px(74))
            val bh = btn.height.coerceAtLeast(px(28))
            val margin = px(10)
            val pt = pv.pointOnSegment(stageIdx, prog, w.toFloat(), h.toFloat())
            val sx = pt[0]
            val sy = pt[1]

            val (rawX, rawY) = when (stageIdx) {
                0, 1 -> (sx - bw / 2f).toInt() to px(34)                  // Just below top edge stop point
                2 -> (w - bw - margin) to (sy - bh / 2f).toInt()          // Just inside right edge stop point
                3, 4 -> (sx - bw / 2f).toInt() to (h - bh - px(36))       // Just above bottom edge stop point
                else -> margin to (sy - bh / 2f).toInt()                  // Just inside left edge stop point
            }

            val lp = btn.layoutParams as FrameLayout.LayoutParams
            lp.gravity = Gravity.TOP or Gravity.START
            lp.leftMargin = rawX.coerceIn(margin, (w - bw - margin).coerceAtLeast(margin))
            lp.topMargin = rawY.coerceIn(px(32), (h - bh - px(28)).coerceAtLeast(px(32)))
            btn.layoutParams = lp
        }
    }

    private fun refreshShadowText(overrideNote: String = "") {
        val tv = shadowStrip ?: return
        val line = SEGMENTS.joinToString(" \u25B8 ") { seg ->
            val mark = when {
                state == LoopState.ERROR && seg.index == errorStage -> "\u2716"
                state == LoopState.SUCCESS -> "\u2713"
                seg.index <= completedUpTo -> "\u2713"
                state == LoopState.RUNNING && seg.index == activeStage -> "\u25CF"
                else -> ""
            }
            if (mark.isEmpty()) seg.shortLabel else "$mark${seg.shortLabel}"
        }
        tv.text = if (overrideNote.isNotBlank()) "$line  |  ${overrideNote.take(28)}" else line
        when (state) {
            LoopState.IDLE -> {
                tv.alpha = 0.42f
                tv.setTextColor(Color.parseColor("#FACC15"))
            }
            LoopState.RUNNING -> {
                tv.alpha = 0.88f
                tv.setTextColor(Color.parseColor("#10B981"))
            }
            LoopState.SUCCESS -> {
                tv.alpha = 0.94f
                tv.setTextColor(Color.parseColor("#10B981"))
            }
            LoopState.ERROR -> {
                tv.alpha = 0.96f
                tv.setTextColor(Color.parseColor("#FF2E5B"))
            }
        }
    }

    private fun fixHintFor(seg: SegmentMeta, err: String): String {
        val m = err.lowercase(Locale.US)
        return when {
            m.contains("429") ->
                "Rate limit hit (HTTP 429): wait ~10s or let GeminiApiClient fall back to gemini-3.5-flash-lite / gemini-3.1-flash-lite."
            m.contains("404") || m.contains("model") ->
                "Invalid model ID (HTTP 404): verify MODEL_PRO=gemini-4-hydrogen and MODEL_FLASH=gemini-3.1-flash-lite in GeminiApiClient.kt."
            m.contains("key") || m.contains("401") || m.contains("403") ->
                "API key issue: check /splitView/keys/geminiKey.json in Firebase RTDB and restart Q."
            m.contains("ws") || m.contains("mic") || seg.index == 0 ->
                "Voice/WS fault: tap MIC OFF -> LIVE ON to reconnect models/gemini-4-live and verify RECORD_AUDIO permission."
            seg.index == 1 ->
                "RAM slice or /trade fetch failed: check Render /ping (HTTP 200) and verify LocalRepoCache 24/24 RAM mirror."
            seg.index == 3 || seg.index == 4 || m.contains("snippet") || m.contains("anchor") ->
                "Patch diff/apply mismatch: reload FFTBOT RAM mirror or re-speak the exact target element/value to patch public/index.html."
            else ->
                "BG GitHub push drift: check Render /dev/api/state autoPush=true and ghToken hydration in Firebase."
        }
    }

    private fun showFaultDialog(activity: Activity) {
        if (activity.isFinishing) return
        val idx = errorStage.coerceIn(0, SEGMENTS.lastIndex)
        val seg = SEGMENTS[idx]
        val traceStr = synchronized(runTrace) { runTrace.joinToString("\n") }
        val report = buildString {
            append("STOPPED AT : SEG #").append(idx + 1).append(" ").append(seg.shortLabel)
                .append(" [").append(seg.quantumId).append(" · ").append(seg.edgeId).append("]\n")
            append("TASK       : ").append(currentTask.ifBlank { "(none)" }).append("\n\n")
            append("ERROR:\n").append(errorTitle).append(" — ").append(errorDetail).append("\n\n")
            append("FIX NEEDED:\n").append(fixHintFor(seg, "$errorTitle $errorDetail")).append("\n\n")
            append("LOOP TRACE:\n").append(traceStr.ifBlank { "(empty)" })
        }

        val tv = TextView(activity).apply {
            text = report
            setTextColor(Color.parseColor("#F8FAFC"))
            setBackgroundColor(Color.parseColor("#000000"))
            typeface = Typeface.MONOSPACE
            textSize = 11f
            setPadding(px(14), px(12), px(14), px(12))
            setTextIsSelectable(true)
        }
        val sc = ScrollView(activity).apply {
            setBackgroundColor(Color.parseColor("#000000"))
            addView(tv)
        }

        AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("LOOP STOPPED · ${seg.shortLabel} (${seg.quantumId})")
            .setView(sc)
            .setPositiveButton("RESET LOOP") { _, _ -> resetToIdle() }
            .setNeutralButton("COPY PACKET") { _, _ ->
                val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText("third_eye_fault", report))
                Toast.makeText(activity, "Fault packet copied", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("CLOSE", null)
            .show()
    }
}

class ThirdEyeEdgeLoopView(ctx: Context, private val dp: Float) : View(ctx) {
    private val yellowColor = Color.parseColor("#FACC15")
    private val greenColor = Color.parseColor("#10B981")
    private val redColor = Color.parseColor("#FF2E5B")

    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.SQUARE
        strokeJoin = Paint.Join.MITER
        strokeWidth = 3.2f * dp
    }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.SQUARE
        strokeJoin = Paint.Join.MITER
        strokeWidth = 7.2f * dp
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    init {
        isClickable = false
        isFocusable = false
    }

    override fun onTouchEvent(event: MotionEvent?): Boolean = false

    // Connected seamless perimeter endpoints (gap = 0 -> segments stick together around all 4 edges)
    private fun segmentEndpoints(idx: Int, w: Float, h: Float): FloatArray {
        val pad = 1.8f * dp
        val midX = w * 0.5f
        return when (idx) {
            0 -> floatArrayOf(pad, pad, midX, pad)                 // Top-Left -> Top-Mid
            1 -> floatArrayOf(midX, pad, w - pad, pad)             // Top-Mid -> Top-Right
            2 -> floatArrayOf(w - pad, pad, w - pad, h - pad)      // Right Edge Top -> Bottom
            3 -> floatArrayOf(w - pad, h - pad, midX, h - pad)     // Bottom-Right -> Bottom-Mid
            4 -> floatArrayOf(midX, h - pad, pad, h - pad)         // Bottom-Mid -> Bottom-Left
            else -> floatArrayOf(pad, h - pad, pad, pad)           // Left Edge Bottom -> Top
        }
    }

    fun pointOnSegment(idx: Int, prog: Float, w: Float, h: Float): FloatArray {
        val p = prog.coerceIn(0f, 1f)
        val pts = segmentEndpoints(idx, w, h)
        return floatArrayOf(
            pts[0] + (pts[2] - pts[0]) * p,
            pts[1] + (pts[3] - pts[1]) * p
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w < 40f || h < 40f) return

        val st = ThirdEyeLoopController.state
        val activeIdx = ThirdEyeLoopController.activeStage
        val doneUpTo = ThirdEyeLoopController.completedUpTo
        val errIdx = ThirdEyeLoopController.errorStage
        val prog = ThirdEyeLoopController.activeStageProgress
        val errProg = ThirdEyeLoopController.errorProgress
        val pulse = (0.55f + 0.45f * sin(SystemClock.elapsedRealtime() / 220.0).toFloat())

        for (seg in ThirdEyeLoopController.SEGMENTS) {
            val pts = segmentEndpoints(seg.index, w, h)
            val x1 = pts[0]; val y1 = pts[1]; val x2 = pts[2]; val y2 = pts[3]

            when (st) {
                ThirdEyeLoopController.LoopState.IDLE -> {
                    // Seamless connected Yellow perimeter
                    glowPaint.color = withAlpha(yellowColor, 34)
                    canvas.drawLine(x1, y1, x2, y2, glowPaint)
                    strokePaint.color = withAlpha(yellowColor, 180)
                    canvas.drawLine(x1, y1, x2, y2, strokePaint)
                }

                ThirdEyeLoopController.LoopState.SUCCESS -> {
                    glowPaint.color = withAlpha(greenColor, (125 * pulse).toInt().coerceIn(45, 145))
                    canvas.drawLine(x1, y1, x2, y2, glowPaint)
                    strokePaint.color = greenColor
                    canvas.drawLine(x1, y1, x2, y2, strokePaint)
                }

                ThirdEyeLoopController.LoopState.ERROR -> {
                    val isStopped = seg.index == errIdx
                    val glowA = if (isStopped) (175 * pulse).toInt().coerceIn(70, 200) else 65
                    glowPaint.color = withAlpha(redColor, glowA)
                    canvas.drawLine(x1, y1, x2, y2, glowPaint)
                    strokePaint.color = if (isStopped) redColor else withAlpha(redColor, 195)
                    canvas.drawLine(x1, y1, x2, y2, strokePaint)

                    if (isStopped) {
                        val sx = x1 + (x2 - x1) * errProg
                        val sy = y1 + (y2 - y1) * errProg
                        dotPaint.color = withAlpha(redColor, (165 * pulse).toInt().coerceIn(60, 195))
                        canvas.drawCircle(sx, sy, 9.5f * dp, dotPaint)
                        dotPaint.color = Color.WHITE
                        canvas.drawCircle(sx, sy, 3.8f * dp, dotPaint)
                    }
                }

                ThirdEyeLoopController.LoopState.RUNNING -> {
                    if (seg.index <= doneUpTo) {
                        // Already passed -> solid Emerald Green
                        glowPaint.color = withAlpha(greenColor, 95)
                        canvas.drawLine(x1, y1, x2, y2, glowPaint)
                        strokePaint.color = greenColor
                        canvas.drawLine(x1, y1, x2, y2, strokePaint)
                    } else if (seg.index == activeIdx) {
                        // Yellow ahead + Green painting progressively behind
                        strokePaint.color = withAlpha(yellowColor, 150)
                        canvas.drawLine(x1, y1, x2, y2, strokePaint)

                        val px = x1 + (x2 - x1) * prog
                        val py = y1 + (y2 - y1) * prog
                        glowPaint.color = withAlpha(greenColor, 140)
                        canvas.drawLine(x1, y1, px, py, glowPaint)
                        strokePaint.color = greenColor
                        canvas.drawLine(x1, y1, px, py, strokePaint)

                        dotPaint.color = Color.WHITE
                        canvas.drawCircle(px, py, 3.6f * dp, dotPaint)
                    } else {
                        // Upcoming segment -> connected Yellow waiting to paint green
                        glowPaint.color = withAlpha(yellowColor, 26)
                        canvas.drawLine(x1, y1, x2, y2, glowPaint)
                        strokePaint.color = withAlpha(yellowColor, 140)
                        canvas.drawLine(x1, y1, x2, y2, strokePaint)
                    }
                }
            }
        }
    }

    private fun withAlpha(color: Int, alpha: Int): Int =
        Color.argb(alpha.coerceIn(0, 255), Color.red(color), Color.green(color), Color.blue(color))
}
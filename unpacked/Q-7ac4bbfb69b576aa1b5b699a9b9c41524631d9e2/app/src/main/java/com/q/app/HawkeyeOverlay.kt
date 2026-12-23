package com.q.app

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import kotlin.math.abs

object HawkeyeOverlay {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var wm: WindowManager? = null
    private var dotView: TextView? = null
    private var dotLp: WindowManager.LayoutParams? = null
    private var domBoxesView: DomBoxesView? = null

    @SuppressLint("ClickableViewAccessibility")
    fun showDot(ctx: Context) {
        mainHandler.post {
            if (dotView != null) return@post
            if (!Settings.canDrawOverlays(ctx)) return@post
            val appCtx = ctx.applicationContext
            val manager = appCtx.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return@post
            val dp = appCtx.resources.displayMetrics.density
            val sizePx = (36 * dp).toInt()

            val lp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                sizePx,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = (10 * dp).toInt()
                y = (120 * dp).toInt()
            }

            val v = TextView(appCtx).apply {
                minWidth = sizePx
                text = "\uD83D\uDC41"
                textSize = 13f
                gravity = Gravity.CENTER
                typeface = Typeface.DEFAULT_BOLD
                setPadding((8 * dp).toInt(), 0, (8 * dp).toInt(), 0)
                setTextColor(Color.WHITE)
                background = makeBg("#00F5D4", dp)
            }

            var startX = 0; var startY = 0
            var downX = 0f; var downY = 0f
            var moved = false
            v.setOnTouchListener { _, ev ->
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        startX = lp.x; startY = lp.y
                        downX = ev.rawX; downY = ev.rawY
                        moved = false
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = (ev.rawX - downX).toInt()
                        val dy = (ev.rawY - downY).toInt()
                        if (abs(dx) > 6 || abs(dy) > 6) moved = true
                        if (moved) {
                            lp.x = startX + dx; lp.y = startY + dy
                            runCatching { manager.updateViewLayout(v, lp) }
                        }
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        if (!moved) HawkeyeEngine.openFromDot()
                        true
                    }
                    else -> false
                }
            }

            runCatching {
                manager.addView(v, lp)
                wm = manager
                dotView = v
                dotLp = lp
                updateDotState(HawkeyeEngine.overallState, HawkeyeEngine.pendingCount())
            }
        }
    }

    fun hideDot() {
        mainHandler.post {
            val v = dotView ?: return@post
            runCatching { wm?.removeView(v) }
            dotView = null
            dotLp = null
        }
    }

    fun updateDotState(st: String, pendingCount: Int = 0) {
        mainHandler.post {
            val v = dotView ?: return@post
            val dp = v.resources.displayMetrics.density
            val hex = when {
                st == "B" -> "#FF2E5B"
                st == "D" || pendingCount > 0 -> "#F59E0B"
                st == "O" -> "#10B981"
                else -> "#00F5D4"
            }
            val badge = if (pendingCount > 0) (if (pendingCount > 9) "9+" else "$pendingCount") else ""
            v.text = "\uD83D\uDC41$badge"
            v.setTextColor(Color.parseColor(if (pendingCount > 0) hex else "#FFFFFF"))
            v.background = makeBg(hex, dp)
            dotLp?.let { runCatching { wm?.updateViewLayout(v, it) } }
        }
    }

    fun showDomBoxes(ctx: Context) {
        mainHandler.post {
            if (domBoxesView != null) return@post
            if (!Settings.canDrawOverlays(ctx)) return@post
            val appCtx = ctx.applicationContext
            val manager = wm ?: (appCtx.getSystemService(Context.WINDOW_SERVICE) as? WindowManager) ?: return@post
            val lp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            )
            val view = DomBoxesView(appCtx)
            runCatching {
                manager.addView(view, lp)
                wm = manager
                domBoxesView = view
                HawkeyeDomCache.lastDomSnapshot?.elements?.let { view.setElements(it) }
            }
        }
    }

    fun hideDomBoxes() {
        mainHandler.post {
            val v = domBoxesView ?: return@post
            runCatching { wm?.removeView(v) }
            domBoxesView = null
        }
    }

    fun updateDomElements(elements: List<HawkeyeDomCache.DomElement>) {
        if (domBoxesView == null) return
        mainHandler.post { domBoxesView?.setElements(elements) }
    }

    private fun makeBg(strokeHex: String, dp: Float): GradientDrawable = GradientDrawable().apply {
        cornerRadius = 18f * dp
        setColor(Color.parseColor("#DD050811"))
        setStroke((2 * dp).toInt().coerceAtLeast(2), Color.parseColor(strokeHex))
    }

    private class DomBoxesView(ctx: Context) : View(ctx) {
        private var items: List<HawkeyeDomCache.DomElement> = emptyList()
        private val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2f
            color = Color.parseColor("#8800F5D4")
        }
        private val editPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2.5f
            color = Color.parseColor("#AAFFB703")
        }
        private val badgeBg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.parseColor("#CC050811")
        }
        private val txtPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#00F5D4")
            textSize = 22f
            typeface = Typeface.MONOSPACE
        }

        fun setElements(list: List<HawkeyeDomCache.DomElement>) {
            items = list.take(55)
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            for (el in items) {
                if (!el.clickable && !el.editable) continue
                val r = el.bounds
                canvas.drawRect(r, if (el.editable) editPaint else boxPaint)
                val tag = "#${el.index}"
                val tw = txtPaint.measureText(tag)
                val lx = r.left.toFloat().coerceAtLeast(2f)
                val ly = (r.top + 22f).coerceAtMost(height - 4f)
                canvas.drawRect(lx, ly - 20f, lx + tw + 8f, ly + 4f, badgeBg)
                canvas.drawText(tag, lx + 4f, ly, txtPaint)
            }
        }
    }
}

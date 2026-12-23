package com.q.app

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.abs
import kotlin.math.roundToInt

class ZoomObservingFrameLayout(context: Context) : FrameLayout(context) {
    var onAfterDispatchTouch: ((MotionEvent) -> Unit)? = null

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        val copy = MotionEvent.obtain(ev)
        val handled = super.dispatchTouchEvent(ev)
        try {
            onAfterDispatchTouch?.invoke(copy)
        } finally {
            copy.recycle()
        }
        return handled
    }
}

object BottomBarZoomSync {
    private const val PREFS_NAME = "q_cutter_workspace_v1"
    private const val KEY_BAR_ZOOM = "bottom_bar_zoom_scale"
    private const val MIN_SCALE = 0.60f
    private const val MAX_SCALE = 1.75f

    private data class ChildMetric(
        val view: View,
        val padL: Int,
        val padT: Int,
        val padR: Int,
        val padB: Int,
        val marginStart: Int,
        val marginEnd: Int,
        val textSizePx: Float
    )

    fun attach(
        context: Context,
        root: ZoomObservingFrameLayout,
        bottomWebView: () -> WebView,
        bottomBar: LinearLayout,
        dp: Float
    ) {
        val handler = Handler(Looper.getMainLooper())
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

        val baseBarHeight = (bottomBar.layoutParams?.height ?: 0).let {
            if (it > 0) it else (44f * dp).roundToInt()
        }
        val baseBarPadL = bottomBar.paddingLeft
        val baseBarPadT = bottomBar.paddingTop
        val baseBarPadR = bottomBar.paddingRight
        val baseBarPadB = bottomBar.paddingBottom

        val metrics = mutableListOf<ChildMetric>()
        fun collect(vg: ViewGroup) {
            for (i in 0 until vg.childCount) {
                val child = vg.getChildAt(i)
                child.minimumHeight = 0
                child.minimumWidth = 0
                if (child is Button) {
                    child.minHeight = 0
                    child.minWidth = 0
                }
                val mlp = child.layoutParams as? ViewGroup.MarginLayoutParams
                val txtPx = if (child is TextView) child.textSize else -1f
                metrics.add(
                    ChildMetric(
                        view = child,
                        padL = child.paddingLeft,
                        padT = child.paddingTop,
                        padR = child.paddingRight,
                        padB = child.paddingBottom,
                        marginStart = mlp?.marginStart ?: 0,
                        marginEnd = mlp?.marginEnd ?: 0,
                        textSizePx = txtPx
                    )
                )
                if (child is ViewGroup) collect(child)
            }
        }
        collect(bottomBar)

        fun applyScale(rawScale: Float, persist: Boolean): Float {
            val s = rawScale.coerceIn(MIN_SCALE, MAX_SCALE)
            val barLp = bottomBar.layoutParams
            if (barLp != null) {
                barLp.height = (baseBarHeight * s).roundToInt()
                    .coerceIn((24f * dp).roundToInt(), (84f * dp).roundToInt())
                bottomBar.layoutParams = barLp
            }
            bottomBar.setPadding(
                (baseBarPadL * s).roundToInt(),
                (baseBarPadT * s).roundToInt(),
                (baseBarPadR * s).roundToInt(),
                (baseBarPadB * s).roundToInt()
            )

            for (m in metrics) {
                val v = m.view
                v.setPadding(
                    (m.padL * s).roundToInt(),
                    (m.padT * s).roundToInt(),
                    (m.padR * s).roundToInt(),
                    (m.padB * s).roundToInt()
                )
                val mlp = v.layoutParams as? ViewGroup.MarginLayoutParams
                if (mlp != null && (m.marginStart > 0 || m.marginEnd > 0)) {
                    mlp.marginStart = (m.marginStart * s).roundToInt()
                    mlp.marginEnd = (m.marginEnd * s).roundToInt()
                    v.layoutParams = mlp
                }
                if (v is TextView && m.textSizePx > 0f) {
                    val pxSize = (m.textSizePx * s).coerceIn(7.5f * dp, 28f * dp)
                    v.setTextSize(TypedValue.COMPLEX_UNIT_PX, pxSize)
                }
                val bg = v.background
                if (bg is GradientDrawable) {
                    bg.cornerRadius = (10f * dp * s).coerceIn(5f * dp, 18f * dp)
                }
            }
            bottomBar.requestLayout()

            if (persist) {
                prefs.edit().putFloat(KEY_BAR_ZOOM, s).apply()
            }
            return s
        }

        @Suppress("DEPRECATION")
        fun readWebScale(): Float {
            val sc = bottomWebView().scale
            return if (sc > 0.05f) sc else dp
        }

        var lastTextZoom = bottomWebView().settings.textZoom
        var baseWebScale = readWebScale()
        var lastWebScale = baseWebScale
        var usedTextZoom = false
        var usedWebScale = false

        var currentScale = if (lastTextZoom != 100) {
            usedTextZoom = true
            (lastTextZoom / 100f).coerceIn(MIN_SCALE, MAX_SCALE)
        } else {
            prefs.getFloat(KEY_BAR_ZOOM, 1.0f).coerceIn(MIN_SCALE, MAX_SCALE)
        }
        currentScale = applyScale(currentScale, persist = false)

        val rootLoc = IntArray(2)
        val wvLoc = IntArray(2)
        var inBottomGesture = false
        var pinchActive = false

        fun isScreenPtInBottom(sx: Float, sy: Float): Boolean {
            if (bottomWebView().visibility != View.VISIBLE || bottomWebView().width <= 0 || bottomWebView().height <= 0) {
                return false
            }
            bottomWebView().getLocationOnScreen(wvLoc)
            return sx >= wvLoc[0] && sx <= wvLoc[0] + bottomWebView().width &&
                sy >= wvLoc[1] && sy <= wvLoc[1] + bottomWebView().height
        }

        fun syncFromWebViewIfChanged(persist: Boolean): Boolean {
            val tz = bottomWebView().settings.textZoom
            if (tz != lastTextZoom) {
                lastTextZoom = tz
                usedTextZoom = true
                currentScale = applyScale(tz / 100f, persist)
                return true
            }
            if (!usedTextZoom) {
                val ws = readWebScale()
                if (abs(ws - lastWebScale) > 0.015f) {
                    lastWebScale = ws
                    usedWebScale = true
                    currentScale = applyScale(ws / baseWebScale.coerceAtLeast(0.25f), persist)
                    return true
                }
            }
            return false
        }

        val scaleDetector = ScaleGestureDetector(
            context,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                    if (!usedWebScale) {
                        val ws = readWebScale()
                        if (ws > 0.1f) {
                            baseWebScale = ws / currentScale.coerceAtLeast(MIN_SCALE)
                            lastWebScale = ws
                        }
                    }
                    pinchActive = true
                    return true
                }

                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    if (!syncFromWebViewIfChanged(persist = false)) {
                        val factor = detector.scaleFactor.coerceIn(0.85f, 1.18f)
                        if (abs(factor - 1f) > 0.002f) {
                            currentScale = applyScale(currentScale * factor, persist = false)
                        }
                    }
                    return true
                }

                override fun onScaleEnd(detector: ScaleGestureDetector) {
                    if (!syncFromWebViewIfChanged(persist = true)) {
                        currentScale = applyScale(currentScale, persist = true)
                    }
                }
            }
        )

        root.onAfterDispatchTouch = { ev ->
            root.getLocationOnScreen(rootLoc)
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    inBottomGesture = isScreenPtInBottom(rootLoc[0] + ev.x, rootLoc[1] + ev.y)
                    pinchActive = false
                }
                MotionEvent.ACTION_POINTER_DOWN -> {
                    if (ev.pointerCount >= 2) {
                        val mx = rootLoc[0] + (ev.getX(0) + ev.getX(1)) * 0.5f
                        val my = rootLoc[1] + (ev.getY(0) + ev.getY(1)) * 0.5f
                        if (isScreenPtInBottom(mx, my)) {
                            inBottomGesture = true
                            pinchActive = true
                        }
                    }
                }
            }

            if (inBottomGesture) {
                scaleDetector.onTouchEvent(ev)
                if (ev.actionMasked == MotionEvent.ACTION_MOVE && ev.pointerCount >= 2) {
                    syncFromWebViewIfChanged(persist = false)
                }
            }

            if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) {
                val wasBottom = inBottomGesture
                val wasPinch = pinchActive
                inBottomGesture = false
                pinchActive = false
                if (wasPinch) {
                    applyScale(currentScale, persist = true)
                }
                if (wasBottom) {
                    handler.postDelayed({ syncFromWebViewIfChanged(persist = true) }, 90L)
                    handler.postDelayed({ syncFromWebViewIfChanged(persist = true) }, 240L)
                }
            }
        }
    }
}
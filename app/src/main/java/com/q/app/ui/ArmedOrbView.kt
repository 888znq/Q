package com.q.app.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import com.q.app.projectq.QHotTheme
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin

/** Full-screen armed orb: breathing core, rotating lock rings, touch charge and fire shockwave. */
class ArmedOrbView(context: Context) : View(context) {

    enum class Mode { OFF, ARMED, LIVE }

    var mode = Mode.OFF
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    private val density = resources.displayMetrics.density
    private val halo = Paint(Paint.ANTI_ALIAS_FLAG)
    private val core = Paint(Paint.ANTI_ALIAS_FLAG)
    private val flash = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        color = QHotTheme.orbAccent
    }
        private val oval = RectF()

    private val rim = Paint(Paint.ANTI_ALIAS_FLAG)
    private val spec = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ambient = Paint(Paint.ANTI_ALIAS_FLAG)
    private val pool = Paint(Paint.ANTI_ALIAS_FLAG)
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG)

        private var floatT = 0f
    private var orbit = 0f
    private val orbitTilt = floatArrayOf(-1.0471976f, 0f, 1.0471976f)
    private val orbitSpin = floatArrayOf(1.6f, -1.9f, 2.2f)

    private val starCount = 40
    private val seed = java.util.Random(7L)
    private val starX = FloatArray(starCount) { seed.nextFloat() }
    private val starY = FloatArray(starCount) { seed.nextFloat() }
    private val starZ = FloatArray(starCount) { seed.nextFloat() }

    private var cx = 0f
    private var cy = 0f
    private var r = 0f
    private var lastFrame = 0L
    private var spin = 0f
    private var breath = 0f
    private var charge = 0f
    private var charging = false
    private var burstStart = 0L

    private val themeListener: (Boolean) -> Unit = { _ ->
        post { applyHotTheme() }
    }

    init {
        QHotTheme.init(context.applicationContext)
        ring.color = QHotTheme.orbAccent
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        QHotTheme.addListener(themeListener)
        applyHotTheme()
    }

    override fun onDetachedFromWindow() {
        QHotTheme.removeListener(themeListener)
        super.onDetachedFromWindow()
    }

    fun applyHotTheme() {
        ring.color = QHotTheme.orbAccent
        rebuildShaders()
        invalidate()
    }

    private fun rebuildShaders() {
        if (r <= 0f) return
        val haloRgb = QHotTheme.orbHalo and 0x00FFFFFF
        halo.shader = RadialGradient(
            cx, cy, r * 1.8f,
            intArrayOf((0x66 shl 24) or haloRgb, (0x22 shl 24) or haloRgb, haloRgb),
            floatArrayOf(0.45f, 0.7f, 1f),
            Shader.TileMode.CLAMP
        )
        core.shader = RadialGradient(
            cx - r * 0.25f, cy - r * 0.35f, r * 1.45f,
            intArrayOf(QHotTheme.orbCoreLight, QHotTheme.orbAccent, QHotTheme.orbCoreMid, QHotTheme.orbCoreDeep),
                        floatArrayOf(0f, 0.3f, 0.75f, 1f),
                    Shader.TileMode.CLAMP
                )
                rim.shader = RadialGradient(
                    cx, cy, r,
                    intArrayOf(haloRgb, haloRgb, (0xB0 shl 24) or haloRgb),
                    floatArrayOf(0f, 0.68f, 1f),
                    Shader.TileMode.CLAMP
                )
                spec.shader = RadialGradient(
                    cx - r * 0.35f, cy - r * 0.42f, r * 0.38f,
                    intArrayOf(Color.argb(210, 255, 255, 255), Color.argb(0, 255, 255, 255)),
                    null,
                    Shader.TileMode.CLAMP
                )
                val midRgb = QHotTheme.orbCoreMid and 0x00FFFFFF
                ambient.shader = RadialGradient(
                    cx, cy, min(width, height) * 0.5f,
                    intArrayOf((0x70 shl 24) or midRgb, (0x30 shl 24) or midRgb, midRgb),
                    floatArrayOf(0f, 0.55f, 1f),
                    Shader.TileMode.CLAMP
                )
                pool.shader = RadialGradient(
                    0f, 0f, r,
                    intArrayOf((0x77 shl 24) or haloRgb, haloRgb),
                    null,
                    Shader.TileMode.CLAMP
                )
            }

    fun fire() {
        burstStart = SystemClock.uptimeMillis()
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
                cx = w / 2f
        cy = h / 2f
        r = min(w, h) * 0.32f
        rebuildShaders()
    }

    override fun onDraw(canvas: Canvas) {
        val now = SystemClock.uptimeMillis()
        val dt = if (lastFrame == 0L) 16L else (now - lastFrame).coerceAtMost(48L)
        lastFrame = now

        val p = if (burstStart == 0L) 1f else ((now - burstStart) / BURST_MS).coerceIn(0f, 1f)
        if (p >= 1f) burstStart = 0L
        val burst = 1f - p
        charge += ((if (charging) 1f else 0f) - charge) * (dt / 90f).coerceAtMost(1f)

        val speed = when (mode) {
            Mode.OFF -> 0f
            Mode.ARMED -> 1f
            Mode.LIVE -> 2.6f
        }
        spin = (spin + dt * 0.03f * (speed + charge * 5f + burst * 7f)) % 3600f
        breath = (breath + dt * 0.002f * speed) % TAU
        val wave = sin(breath)
        val dim = if (mode == Mode.OFF) 0.35f else 1f

                floatT = (floatT + dt * 0.001f) % (TAU * 10f)
        orbit = (orbit + dt * 0.0004f * (1f + speed + burst * 6f)) % TAU
        val bob = sin(floatT * 1.4f)
        val dx = r * 0.04f * sin(floatT * 0.7f)
        val dy = r * 0.09f * bob

        // Background depth: soft nebula that fades out before the view edges
        val minSide = min(width, height).toFloat()
        if (minSide > 0f) {
            ambient.alpha = (255f * dim).toInt()
            canvas.save()
            canvas.scale(width / minSide, height / minSide, cx, cy)
            canvas.drawCircle(cx, cy, minSide * 0.5f, ambient)
            canvas.restore()
        }

        // Parallax stars: nearer ones are bigger, brighter and faster
        dot.color = Color.WHITE
        for (i in 0 until starCount) {
            val z = starZ[i]
            starY[i] -= dt * (0.000004f + 0.000018f * z) * (1f + burst * 8f)
            if (starY[i] < 0f) starY[i] += 1f
            dot.alpha = ((30f + 120f * z) * dim).toInt()
            canvas.drawCircle(starX[i] * width, starY[i] * height, (0.5f + 1.3f * z) * density, dot)
        }

        // Light pool under the orb, reacts to float height
        pool.alpha = ((190f + 50f * bob) * dim).toInt().coerceIn(0, 255)
        canvas.save()
        canvas.translate(cx + dx, cy + r * 1.85f)
        canvas.scale(1f + 0.15f * bob, 0.16f)
        canvas.drawCircle(0f, 0f, r, pool)
        canvas.restore()

        canvas.save()
        canvas.translate(dx, dy)

        halo.alpha = (255f * dim * (0.75f + 0.25f * wave + charge * 0.25f)).toInt().coerceIn(0, 255)
        canvas.drawCircle(cx, cy, r * 1.8f, halo)

        if (burst > 0f) {
            ring.strokeWidth = (1f + 4f * burst) * density
            ring.alpha = (220f * burst).toInt()
            canvas.drawCircle(cx, cy, r + r * 1.4f * p, ring)
            ring.alpha = (120f * burst).toInt()
            canvas.drawCircle(cx, cy, r + r * 0.85f * p, ring)
        }

                        val squeeze = 1f - 0.12f * charge + 0.1f * burst
                    drawArcs(canvas, r * 1.56f * squeeze, spin * 0.35f, 36, 1.5f, 2f * density, 90f * dim)

                    val coreR = r * 0.36f * (1f + 0.06f * wave - 0.08f * charge + 0.16f * burst * burst)

                    drawOrbits(canvas, false, dim, squeeze)

                    canvas.save()
                    canvas.scale(coreR / r, coreR / r, cx, cy)
                    core.alpha = (255f * dim).toInt()
                    canvas.drawCircle(cx, cy, r, core)
                    rim.alpha = (255f * dim).toInt()
                    canvas.drawCircle(cx, cy, r, rim)
                    spec.alpha = (255f * dim).toInt()
                    canvas.drawCircle(cx - r * 0.35f, cy - r * 0.42f, r * 0.38f, spec)
                    canvas.restore()

                    dot.color = QHotTheme.orbCoreLight
                    for (n in 0 until 3) {
                        val na = orbit * 2.4f + n * (TAU / 3f)
                        dot.alpha = (195f * dim).toInt()
                        canvas.drawCircle(cx + cos(na) * coreR * 0.24f, cy + sin(na) * coreR * 0.24f, 3.2f * density, dot)
                    }

                    flash.alpha = (165f * burst * burst + 60f * charge).toInt().coerceIn(0, 255)
                    if (flash.alpha > 0) canvas.drawCircle(cx, cy, coreR, flash)

                    drawOrbits(canvas, true, dim, squeeze)
                    canvas.restore()

                    if (mode != Mode.OFF || burst > 0f || charging || charge > 0.01f) {
                        postInvalidateOnAnimation()
                    } else {
                        postInvalidateDelayed(33L)
                    }
                }

                /** Tilted atomic electron shells and luminous orbiting electrons with motion trails. */
                private fun drawOrbits(canvas: Canvas, front: Boolean, dim: Float, squeeze: Float) {
                    val rx = r * 1.42f * squeeze
                    val ry = rx * 0.34f
                    if (!front) {
                        ring.strokeWidth = 2.2f * density
                        ring.alpha = (155f * dim).toInt().coerceIn(0, 255)
                        oval.set(-rx, -ry, rx, ry)
                        for (k in 0 until 3) {
                            canvas.save()
                            canvas.translate(cx, cy)
                            canvas.rotate(Math.toDegrees(orbitTilt[k].toDouble()).toFloat())
                            canvas.drawOval(oval, ring)
                            canvas.restore()
                        }
                    }
                    for (k in 0 until 3) {
                        val ct = cos(orbitTilt[k])
                        val st = sin(orbitTilt[k])
                        val dir = if (orbitSpin[k] >= 0f) 1f else -1f
                        for (e in 0 until 2) {
                            val baseA = orbit * orbitSpin[k] + e * 3.1415927f + k * 0.7f
                            val depth = sin(baseA)
                            if ((depth >= 0f) != front) continue
                            val near = (depth + 1f) * 0.5f
                            for (t in 6 downTo 1) {
                                val ta = baseA - dir * t * 0.09f
                                val tx = rx * cos(ta)
                                val ty = ry * sin(ta)
                                dot.color = QHotTheme.orbAccent
                                dot.alpha = (((7 - t) / 7f) * (70f + 120f * near) * dim).toInt().coerceIn(0, 255)
                                canvas.drawCircle(cx + tx * ct - ty * st, cy + tx * st + ty * ct, (1.4f + 2.2f * near) * density * ((8 - t) / 8f), dot)
                            }
                            val ex = rx * cos(baseA)
                            val ey = ry * sin(baseA)
                            val px = cx + ex * ct - ey * st
                            val py = cy + ex * st + ey * ct
                            val er = (3.4f + 3.2f * near) * density
                            dot.color = QHotTheme.orbHalo
                            dot.alpha = ((95f + 115f * near) * dim).toInt().coerceIn(0, 255)
                            canvas.drawCircle(px, py, er * 2.1f, dot)
                            dot.color = QHotTheme.orbCoreLight
                            dot.alpha = ((175f + 80f * near) * dim).toInt().coerceIn(0, 255)
                            canvas.drawCircle(px, py, er, dot)
                        }
                    }
                }

    private fun drawArcs(canvas: Canvas, radius: Float, start: Float, count: Int, sweep: Float, width: Float, alphaValue: Float) {
        ring.strokeWidth = width
        ring.alpha = alphaValue.toInt().coerceIn(0, 255)
        oval.set(cx - radius, cy - radius, cx + radius, cy + radius)
        val step = 360f / count
        for (i in 0 until count) canvas.drawArc(oval, start + i * step, sweep, false, ring)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (hypot(event.x - cx, event.y - cy) > r * 1.6f) return false
                charging = true
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                invalidate()
            }
            MotionEvent.ACTION_UP -> {
                charging = false
                performClick()
            }
            MotionEvent.ACTION_CANCEL -> {
                charging = false
                invalidate()
            }
        }
        return true
    }

    override fun performClick(): Boolean {
        fire()
        return super.performClick()
    }

    private companion object {
        const val TAU = 6.2831855f
        const val BURST_MS = 700f
    }
}
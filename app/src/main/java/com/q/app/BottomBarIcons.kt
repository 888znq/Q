package com.q.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

object BottomBarIcons {

    data class AiProvider(
        val name: String,
        val url: String,
        val tone: String,
        val iconColor: String,
        val bgColor: String,
        val strokeColor: String
    )

    // Exact cycle order: 1st Gemini (default), 2nd Claude, 3rd ChatGPT
    val PROVIDERS = listOf(
        AiProvider("Gemini", "https://gemini.google.com", "cyan", "#38BDF8", "#0A1D30", "#38BDF8"),
        AiProvider("Claude", "https://claude.ai", "amber", "#FB923C", "#2B1608", "#F59E0B"),
        AiProvider("ChatGPT", "https://chatgpt.com", "green", "#10B981", "#07241B", "#10B981")
    )

    fun indexForUrl(url: String?): Int {
        val u = (url ?: "").lowercase()
        return when {
            u.contains("claude.ai") -> 1
            u.contains("chatgpt.com") || u.contains("openai.com") -> 2
            else -> 0
        }
    }

    private fun px(v: Int, dp: Float): Int = (v * dp + 0.5f).toInt()

    private fun pillBg(bgHex: String, strokeHex: String, dp: Float): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 10f * dp
            setColor(Color.parseColor(bgHex))
            setStroke(px(1, dp).coerceAtLeast(1), Color.parseColor(strokeHex))
        }

    fun makeAiToggleButton(
        context: Context,
        dp: Float,
        initialIdx: Int,
        onClick: (ImageButton) -> Unit
    ): ImageButton {
        val btn = ImageButton(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            setPadding(px(7, dp), px(7, dp), px(7, dp), px(7, dp))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f).apply {
                marginEnd = px(4, dp)
            }
            setOnClickListener { onClick(this) }
        }
        applyAiVisual(btn, initialIdx, dp)
        return btn
    }

    fun applyAiVisual(btn: ImageButton, idx: Int, dp: Float) {
        val safeIdx = ((idx % PROVIDERS.size) + PROVIDERS.size) % PROVIDERS.size
        val p = PROVIDERS[safeIdx]
        btn.contentDescription = p.name
        btn.background = pillBg(p.bgColor, p.strokeColor, dp)
        btn.setImageDrawable(AiIconDrawable(safeIdx, Color.parseColor(p.iconColor), dp))
    }

    fun makeLogoutIconButton(
        context: Context,
        dp: Float,
        onTap: () -> Unit,
        onHold: () -> Unit
    ): ImageButton {
        return ImageButton(context).apply {
            contentDescription = "Logout"
            scaleType = ImageView.ScaleType.FIT_CENTER
            setPadding(px(7, dp), px(7, dp), px(7, dp), px(7, dp))
            background = pillBg("#241440", "#7C3AED", dp)
            setImageDrawable(LogoutIconDrawable(Color.parseColor("#E9D5FF"), dp))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f).apply {
                marginEnd = 0
            }
            setOnClickListener { onTap() }
            setOnLongClickListener {
                onHold()
                true
            }
        }
    }

    private class AiIconDrawable(
        private val idx: Int,
        color: Int,
        private val dp: Float
    ) : Drawable() {
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            style = Paint.Style.FILL
        }
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            style = Paint.Style.STROKE
            strokeWidth = (1.9f * dp).coerceAtLeast(2.2f)
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val thinPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            style = Paint.Style.STROKE
            strokeWidth = (1.35f * dp).coerceAtLeast(1.8f)
        }

        override fun draw(canvas: Canvas) {
            val b = bounds
            val cx = b.exactCenterX()
            val cy = b.exactCenterY()
            val r = min(b.width(), b.height()) * 0.42f
            if (r <= 1f) return

            when (idx) {
                0 -> {
                    // Gemini 4-point sparkle
                    val path = Path().apply {
                        moveTo(cx, cy - r)
                        quadTo(cx, cy, cx + r, cy)
                        quadTo(cx, cy, cx, cy + r)
                        quadTo(cx, cy, cx - r, cy)
                        quadTo(cx, cy, cx, cy - r)
                        close()
                    }
                    canvas.drawPath(path, fillPaint)
                }
                1 -> {
                    // Claude 8-ray starburst
                    for (i in 0 until 8) {
                        val rad = Math.toRadians(i * 45.0)
                        val inner = r * 0.24f
                        val outer = if (i % 2 == 0) r else r * 0.80f
                        canvas.drawLine(
                            cx + (cos(rad) * inner).toFloat(),
                            cy + (sin(rad) * inner).toFloat(),
                            cx + (cos(rad) * outer).toFloat(),
                            cy + (sin(rad) * outer).toFloat(),
                            strokePaint
                        )
                    }
                    canvas.drawCircle(cx, cy, r * 0.16f, fillPaint)
                }
                else -> {
                    // ChatGPT 6-petal rosette
                    val orbit = r * 0.35f
                    val petal = r * 0.42f
                    for (i in 0 until 6) {
                        val rad = Math.toRadians(i * 60.0 - 90.0)
                        val px = cx + (cos(rad) * orbit).toFloat()
                        val py = cy + (sin(rad) * orbit).toFloat()
                        canvas.drawCircle(px, py, petal, thinPaint)
                    }
                }
            }
        }

        override fun setAlpha(alpha: Int) {
            fillPaint.alpha = alpha
            strokePaint.alpha = alpha
            thinPaint.alpha = alpha
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            fillPaint.colorFilter = colorFilter
            strokePaint.colorFilter = colorFilter
            thinPaint.colorFilter = colorFilter
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    private class LogoutIconDrawable(
        color: Int,
        private val dp: Float
    ) : Drawable() {
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            style = Paint.Style.STROKE
            strokeWidth = (1.85f * dp).coerceAtLeast(2.2f)
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }

        override fun draw(canvas: Canvas) {
            val b = bounds
            val cx = b.exactCenterX()
            val cy = b.exactCenterY()
            val r = min(b.width(), b.height()) * 0.42f
            if (r <= 1f) return

            // Left door frame [
            val left = cx - r * 0.82f
            val doorRight = cx - r * 0.05f
            val top = cy - r * 0.78f
            val bottom = cy + r * 0.78f
            val doorPath = Path().apply {
                moveTo(doorRight, top)
                lineTo(left, top)
                lineTo(left, bottom)
                lineTo(doorRight, bottom)
            }
            canvas.drawPath(doorPath, strokePaint)

            // Right-pointing exit arrow ->
            val arrowStart = cx - r * 0.16f
            val arrowEnd = cx + r * 0.86f
            val head = r * 0.36f
            canvas.drawLine(arrowStart, cy, arrowEnd, cy, strokePaint)
            val arrowHead = Path().apply {
                moveTo(arrowEnd - head, cy - head)
                lineTo(arrowEnd, cy)
                lineTo(arrowEnd - head, cy + head)
            }
            canvas.drawPath(arrowHead, strokePaint)
        }

        override fun setAlpha(alpha: Int) { strokePaint.alpha = alpha }
        override fun setColorFilter(colorFilter: ColorFilter?) { strokePaint.colorFilter = colorFilter }
        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }
}
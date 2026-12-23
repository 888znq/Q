package com.q.app
import android.util.TypedValue
import android.view.Gravity
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.EditText
import android.widget.TextView
import kotlin.math.roundToInt
object BarSizer {
    fun attach(bottom: ViewGroup, ai: ViewGroup, zoom: () -> Int) {
        var last = ""
        bottom.viewTreeObserver.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                val scale = (zoom() / 100f).coerceIn(0.7f, 1.5f)
                val width = (bottom.getChildAt(1) as? ViewGroup)?.getChildAt(0)?.width ?: 0
                val key = "$scale/$width"
                if (key != last) {
                    last = key
                    size(bottom, scale, 0)
                    size(ai, scale, if (width > 0) width else px(ai, 40f * scale))
                }
                return true
            }
        })
    }
    private fun px(view: ViewGroup, dp: Float) = (dp * view.resources.displayMetrics.density).roundToInt()
    private fun size(bar: ViewGroup, scale: Float, buttonWidth: Int) {
        val lp = bar.layoutParams
        lp.height = px(bar, 44f * scale)
        bar.layoutParams = lp
        val x = px(bar, 6f * scale)
        val y = px(bar, 5f * scale)
        bar.setPadding(x, y, x, y)
        style(bar, scale, buttonWidth)
    }
    private fun style(group: ViewGroup, scale: Float, buttonWidth: Int) {
        for (i in 0 until group.childCount) {
            val v = group.getChildAt(i)
            val lp = v.layoutParams as ViewGroup.MarginLayoutParams
            lp.height = ViewGroup.LayoutParams.MATCH_PARENT
            lp.marginStart = 0
            lp.marginEnd = if (i == group.childCount - 1) 0 else px(group, 5f * scale)
            v.minimumHeight = 0
            v.minimumWidth = 0
            if (buttonWidth > 0 && v !is EditText) lp.width = buttonWidth
            if (v is TextView) {
                v.minHeight = 0
                v.minWidth = 0
                val side = if (v is EditText) px(group, 10f * scale) else 0
                v.setPadding(side, 0, side, 0)
                v.setTextSize(TypedValue.COMPLEX_UNIT_SP, (if (v is EditText) 12f else 14f) * scale)
                if (v is EditText) v.gravity = Gravity.CENTER_VERTICAL
            }
            v.layoutParams = lp
            if (v is ViewGroup) style(v, scale, 0)
        }
    }
}
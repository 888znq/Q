package com.q.app

import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView

object PaneSwitcher {
    fun attach(activity: Activity, bot: View, ai: View) {
        val content = activity.findViewById<FrameLayout>(android.R.id.content)
        content.post { setup(activity, content, bot, ai) }
    }

    private fun setup(activity: Activity, content: FrameLayout, bot: View, ai: View) {
        val botChain = generateSequence(bot) { it.parent as? View }.toList()
        var aiBox: View = ai
        while (true) {
            val up = aiBox.parent as? ViewGroup ?: return
            if (botChain.any { it === up }) break
            aiBox = up
        }
        val parent = aiBox.parent as ViewGroup
        val botIndex = botChain.indexOfFirst { it === parent } - 1
        if (botIndex < 0) return
        val botBox = botChain[botIndex]
        AiUrlBar.attach(activity, parent, aiBox, ai)

        // Hide the split divider (anything sitting between the two panes).
        val a = parent.indexOfChild(botBox)
        val b = parent.indexOfChild(aiBox)
        for (i in minOf(a, b) + 1 until maxOf(a, b)) parent.getChildAt(i).visibility = View.GONE

        fun fill(v: View) {
            val lp = v.layoutParams
            if (parent is LinearLayout && lp is LinearLayout.LayoutParams) {
                if (parent.orientation == LinearLayout.VERTICAL) lp.height = 0 else lp.width = 0
                lp.weight = 1f
            } else {
                lp.height = ViewGroup.LayoutParams.MATCH_PARENT
            }
            v.layoutParams = lp
        }

        val dp = activity.resources.displayMetrics.density
        val prefs = activity.getSharedPreferences("q_tabs", Context.MODE_PRIVATE)
        var showAi = prefs.getBoolean("show_ai", false)
        val button = TextView(activity).apply {
            setTextColor(Color.WHITE)
            textSize = 13f
            gravity = Gravity.CENTER
            elevation = 20f * dp
            background = GradientDrawable().apply {
                cornerRadius = 10f * dp
                setColor(Color.parseColor("#241440"))
                setStroke(dp.toInt().coerceAtLeast(1), Color.parseColor("#7C3AED"))
            }
        }

        fun render() {
            botBox.visibility = if (showAi) View.GONE else View.VISIBLE
            aiBox.visibility = if (showAi) View.VISIBLE else View.GONE
            fill(if (showAi) aiBox else botBox)
            button.text = if (showAi) "BOT" else "AI"
        }

        button.setOnClickListener {
            showAi = !showAi
            prefs.edit().putBoolean("show_ai", showAi).apply()
            render()
        }
        val shot = content.findViewWithTag<View>("q_shot")
        val group = shot?.parent as? ViewGroup
        if (shot != null && group != null) {
            keepBarVisible(shot, ai, aiBox, parent, maxOf(a, b) + 1)
            val old = shot.layoutParams
            val lp = if (old is LinearLayout.LayoutParams) LinearLayout.LayoutParams(old)
                     else ViewGroup.LayoutParams(old)
            shot.visibility = View.GONE
            group.addView(button, group.indexOfChild(shot), lp)
        } else {
            // Screenshot button not found: keep the floating button so you can still switch.
            val size = (44 * dp).toInt()
            content.addView(button, FrameLayout.LayoutParams(size, size, Gravity.END or Gravity.CENTER_VERTICAL))
        }
        render()
    }

    // If the bottom bar sits inside the AI pane, move it out so it stays on the bot page too.
    private fun keepBarVisible(shot: View, ai: View, aiBox: View, parent: ViewGroup, index: Int) {
        val aiChain = generateSequence(ai) { it.parent as? View }.toList()
        var bar: View = shot
        while (true) {
            val up = bar.parent as? ViewGroup ?: return
            if (aiChain.any { it === up }) break
            bar = up
        }
        val insideAi = generateSequence(bar.parent as? View) { it.parent as? View }.any { it === aiBox }
        if (!insideAi) return
        val old = bar.layoutParams
        val height = if (old.height == 0) ViewGroup.LayoutParams.WRAP_CONTENT else old.height
        val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, height)
        if (old is ViewGroup.MarginLayoutParams) lp.setMargins(old.leftMargin, old.topMargin, old.rightMargin, old.bottomMargin)
        (bar.parent as ViewGroup).removeView(bar)
        parent.addView(bar, index, lp)
    }
}
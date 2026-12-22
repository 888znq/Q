package com.q.app

import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.WebView
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView

object AiUrlBar {
    fun attach(activity: Activity, parent: ViewGroup, aiBox: View, ai: View) {
        val web = ai as? WebView ?: return
        parent.post { add(activity, parent, aiBox, web) }
    }

    private fun add(activity: Activity, parent: ViewGroup, aiBox: View, web: WebView) {
        val dp = activity.resources.displayMetrics.density
        fun px(v: Int) = (v * dp).toInt()
        fun pill() = GradientDrawable().apply {
            cornerRadius = 10f * dp
            setColor(Color.parseColor("#241440"))
            setStroke(px(1).coerceAtLeast(1), Color.parseColor("#7C3AED"))
        }

        val field = EditText(activity).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setSingleLine(true)
            imeOptions = EditorInfo.IME_ACTION_GO
            setSelectAllOnFocus(true)
            textSize = 13f
            setTextColor(Color.WHITE)
            hint = "Enter address"
            setHintTextColor(Color.GRAY)
            setPadding(px(10), 0, px(10), 0)
            background = pill()
        }

        fun go() {
            val text = field.text.toString().trim()
            if (text.isEmpty()) return
            val url = when {
                text.startsWith("https://") || text.startsWith("http://") -> text
                text.contains('.') && !text.contains(' ') -> "https://$text"
                else -> "https://www.google.com/search?q=" + Uri.encode(text)
            }
            val keyboard = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            keyboard.hideSoftInputFromWindow(field.windowToken, 0)
            field.clearFocus()
            web.requestFocus()
            web.loadUrl(url)
        }

        field.setOnEditorActionListener { _, action, _ ->
            if (action == EditorInfo.IME_ACTION_GO) { go(); true } else false
        }

        fun button(label: String, onTap: () -> Unit) = TextView(activity).apply {
            text = label
            textSize = 15f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = pill()
            setOnClickListener { onTap() }
        }

        val bar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(px(4), px(4), px(4), px(4))
            setBackgroundColor(Color.BLACK)
        }
        val side = LinearLayout.LayoutParams(px(48), LinearLayout.LayoutParams.MATCH_PARENT)
        side.marginStart = px(4)
        bar.addView(field, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f))
        bar.addView(button("Go") { go() }, LinearLayout.LayoutParams(side))
        bar.addView(button("\u21BB") { web.reload() }, LinearLayout.LayoutParams(side))
        bar.addView(SessionCloner.button(activity, web, button("") {}), LinearLayout.LayoutParams(side))

        val size = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, px(46))
        if (parent is LinearLayout && parent.orientation == LinearLayout.VERTICAL) {
            var bottom: View? = parent.findViewWithTag<View>("q_shot")
            while (bottom != null && bottom.parent !== parent) bottom = bottom.parent as? View
            val index = if (bottom != null && bottom !== aiBox) parent.indexOfChild(bottom)
                        else parent.indexOfChild(aiBox) + 1
            parent.addView(bar, index, size)
        } else if (aiBox is LinearLayout && aiBox.orientation == LinearLayout.VERTICAL) {
            aiBox.addView(bar, size)
        } else {
            return
        }

        // Show the bar only while the AI pane is showing.
        parent.viewTreeObserver.addOnGlobalLayoutListener {
            if (bar.visibility != aiBox.visibility) bar.visibility = aiBox.visibility
        }

        // Keep the address up to date unless you are typing in it.
        bar.post(object : Runnable {
            override fun run() {
                val current = web.url.orEmpty()
                if (!field.hasFocus() && field.text.toString() != current) field.setText(current)
                bar.postDelayed(this, 800)
            }
        })
    }
}
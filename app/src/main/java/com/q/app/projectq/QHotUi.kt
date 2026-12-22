package com.q.app.projectq

import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.os.SystemClock
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.lang.ref.WeakReference
import java.net.HttpURLConnection
import java.net.URL

/** Hot rules for native views: assets/q_ui.json, replaced at runtime from this repo's main branch. */
object QHotUi {
    private const val REPO = "888znq/Q"
    private const val PATH = "app/src/main/assets/q_ui.json"
    private var screen = WeakReference<Activity>(null)
    private var retryAt = 0L

    private fun cache(c: Context) = File(c.filesDir, "q_hot/q_ui.json")

    private fun rules(c: Context): JSONArray = runCatching {
        val f = cache(c)
        val raw = if (f.exists()) f.readText() else c.assets.open("q_ui.json").bufferedReader().use { it.readText() }
        JSONObject(raw).getJSONArray("rules")
    }.getOrDefault(JSONArray())

    fun attach(activity: Activity) {
        screen = WeakReference(activity)
        val rules = rules(activity)
        val root = activity.window.decorView
        root.viewTreeObserver.addOnGlobalLayoutListener { walk(root, rules) }
    }

    private fun walk(v: View, rules: JSONArray) {
        for (i in 0 until rules.length()) {
            val r = rules.optJSONObject(i) ?: continue
            val m = r.optString("match")
            if (m != v.javaClass.simpleName && m != (v as? TextView)?.text?.toString()) continue
            runCatching {
                if (r.optBoolean("hide")) v.visibility = View.GONE
                if (r.has("scale")) {
                    v.scaleX = r.getDouble("scale").toFloat()
                    v.scaleY = v.scaleX
                }
                if (r.has("bg")) {
                    val c = Color.parseColor(r.getString("bg"))
                    v.background?.mutate()?.setTint(c) ?: v.setBackgroundColor(c)
                }
                if (v is TextView) {
                    if (r.has("color")) v.setTextColor(Color.parseColor(r.getString("color")))
                    if (r.has("size")) v.setTextSize(TypedValue.COMPLEX_UNIT_SP, r.getDouble("size").toFloat())
                    if (r.has("text") && v.text.toString() != r.getString("text")) v.text = r.getString("text")
                }
            }
        }
        if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i), rules)
    }

    /** The Firebase value is only a ping. Content is fetched from GitHub, and only for commits on main. */
    fun pull(context: Context, sha: String) {
        if (!Regex("[0-9a-f]{40}").matches(sha) || SystemClock.elapsedRealtime() < retryAt) return
        val prefs = context.getSharedPreferences("q_hot_ui", Context.MODE_PRIVATE)
        if (prefs.getString("sha", "") == sha) return
        retryAt = SystemClock.elapsedRealtime() + 60_000L
        val status = JSONObject(get("https://api.github.com/repos/$REPO/compare/$sha...main?per_page=1")).optString("status")
        if (status != "ahead" && status != "identical") return
        val raw = get("https://raw.githubusercontent.com/$REPO/$sha/$PATH")
        JSONObject(raw).getJSONArray("rules")
        cache(context).apply { parentFile?.mkdirs() }.writeText(raw)
        prefs.edit().putString("sha", sha).apply()
        retryAt = 0L
        screen.get()?.let { a -> a.runOnUiThread { a.recreate() } }
    }

    private fun get(url: String): String = (URL(url).openConnection() as HttpURLConnection).run {
        connectTimeout = 8000
        readTimeout = 8000
        setRequestProperty("User-Agent", "Q")
        inputStream.bufferedReader().use { it.readText() }
    }
}

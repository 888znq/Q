package com.q.app.projectq

import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.os.SystemClock
import android.util.Log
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

object QHotUi {
    private const val TAG = "QHotUi"
    private const val REPO = "888znq/Q"
    private const val PATH = "app/src/main/assets/q_ui.json"
    private var screen = WeakReference<Activity>(null)
    @Volatile private var retryAt = 0L
    @Volatile private var liveRules: JSONArray = JSONArray()

    private fun cache(c: Context) = File(c.applicationContext.filesDir, "q_hot/q_ui.json")

    fun activeRuleCount(): Int = liveRules.length()

    private fun loadRules(c: Context): JSONArray = runCatching {
        val f = cache(c)
        val raw = if (f.exists()) f.readText(Charsets.UTF_8) else c.assets.open("q_ui.json").bufferedReader(Charsets.UTF_8).use { it.readText() }
        JSONObject(raw).getJSONArray("rules")
    }.getOrDefault(JSONArray())

    fun attach(activity: Activity) {
        screen = WeakReference(activity)
        liveRules = loadRules(activity)
        val root = activity.window.decorView
        root.post { walk(root, liveRules) }
        root.viewTreeObserver.addOnGlobalLayoutListener { walk(root, liveRules) }
    }

    private fun walk(v: View, rules: JSONArray) {
        if (rules.length() == 0) return
        for (i in 0 until rules.length()) {
            val r = rules.optJSONObject(i) ?: continue
            val m = r.optString("match")
            if (m.isBlank()) continue
            val hit = m == v.javaClass.simpleName ||
                m == (v as? TextView)?.text?.toString() ||
                m == v.contentDescription?.toString()
            if (!hit) continue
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
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) walk(v.getChildAt(i), rules)
        }
    }

    fun pull(context: Context, sha: String) {
        if (!Regex("[0-9a-f]{40}").matches(sha) || SystemClock.elapsedRealtime() < retryAt) return
        val prefs = context.applicationContext.getSharedPreferences("q_hot_ui", Context.MODE_PRIVATE)
        if (prefs.getString("sha", "") == sha) return
        retryAt = SystemClock.elapsedRealtime() + 30_000L
        val status = JSONObject(get("https://api.github.com/repos/$REPO/compare/$sha...main?per_page=1")).optString("status")
        if (status != "ahead" && status != "identical") {
            Log.w(TAG, "Ignoring non-main cfg sha=$sha status=$status")
            return
        }
        val raw = get("https://raw.githubusercontent.com/$REPO/$sha/$PATH")
        val parsed = JSONObject(raw).getJSONArray("rules")
        cache(context).apply { parentFile?.mkdirs() }.writeText(raw, Charsets.UTF_8)
        prefs.edit().putString("sha", sha).apply()
        liveRules = parsed
        retryAt = 0L
        Log.i(TAG, "Applied hot-UI rules (${parsed.length()}) from sha=${sha.take(7)}")
        screen.get()?.let { a -> a.runOnUiThread { a.recreate() } }
    }

    private fun get(url: String): String = (URL(url).openConnection() as HttpURLConnection).run {
        connectTimeout = 8000
        readTimeout = 8000
        setRequestProperty("User-Agent", "Q")
        inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
    }
}
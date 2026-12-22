package com.q.app

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.net.Uri
import android.webkit.WebView
import android.widget.TextView
import android.widget.Toast
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature

object SessionCloner {
    private fun prefs(c: Context) = c.getSharedPreferences("q_sessions", Context.MODE_PRIVATE)
    private fun supported() = WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)
    private fun ids(c: Context) = prefs(c).getString("ids", "0")!!.split(",").map { it.toInt() }
    private fun current(c: Context) = prefs(c).getInt("current", 0)

    fun site(c: Context): String? = prefs(c).getString("site", null)

    fun use(web: WebView) {
        val id = current(web.context)
        if (id == 0 || !supported()) return
        ProfileStore.getInstance().getOrCreateProfile("q$id")
        WebViewCompat.setProfile(web, "q$id")
    }

    fun button(activity: Activity, web: WebView, view: TextView): TextView {
        fun toast(text: String) = Toast.makeText(activity, text, Toast.LENGTH_SHORT).show()
        fun label() {
            val all = ids(activity)
            view.text = if (site(activity) == null) "\uD83D\uDD13" else "${all.indexOf(current(activity)) + 1}/${all.size}"
        }
        fun lock() {
            val host = Uri.parse(web.url.orEmpty()).host ?: return toast("Open a site first")
            prefs(activity).edit().putString("site", "https://$host/").apply()
            label()
            toast("Locked $host")
        }
        fun open(id: Int) {
            WebViewCompat.getProfile(web).cookieManager.flush()
            prefs(activity).edit().putInt("current", id).apply()
            activity.recreate()
        }
        fun add() {
            if (site(activity) == null) lock()
            if (site(activity) == null) return
            val id = prefs(activity).getInt("next", 1)
            prefs(activity).edit().putInt("next", id + 1).putString("ids", (ids(activity) + id).joinToString(",")).apply()
            open(id)
        }
        fun remove() {
            val id = current(activity)
            if (id == 0) return toast("The first account can't be removed")
            val profile = WebViewCompat.getProfile(web)
            profile.cookieManager.removeAllCookies(null)
            profile.webStorage.deleteAllData()
            prefs(activity).edit().putString("ids", (ids(activity) - id).joinToString(",")).apply()
            open(0)
        }

        label()
        view.setOnClickListener {
            val all = ids(activity)
            when {
                !supported() -> toast("Update Android System WebView")
                site(activity) == null -> lock()
                all.size == 1 -> toast("Long-press to add an account")
                else -> open(all[(all.indexOf(current(activity)) + 1) % all.size])
            }
        }
        view.setOnLongClickListener {
            if (!supported()) toast("Update Android System WebView")
            else AlertDialog.Builder(activity)
                .setItems(arrayOf("Add account", "Lock this site", "Remove this account", "Unlock")) { _, choice ->
                    when (choice) {
                        0 -> add()
                        1 -> lock()
                        2 -> remove()
                        else -> { prefs(activity).edit().remove("site").apply(); label() }
                    }
                }.show()
            true
        }
        return view
    }
}
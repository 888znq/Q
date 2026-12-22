package com.q.app

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.webkit.CookieManager
import android.webkit.WebStorage
import android.webkit.WebView
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature

/**
 * One AI WebView per session, each with its own cookies (WebView profile).
 * Opened sessions stay loaded, so switching only changes which one is visible.
 */
class SessionCloner(
    private val activity: Activity,
    private val host: FrameLayout,
    private val build: (Int) -> WebView,
    private val home: () -> String,
    private val canSwitch: () -> Boolean,
    private val onShow: (WebView) -> Unit,
    private val onDrop: (WebView) -> Unit
) {
    private class Icon(val emoji: String, val name: String, val color: String)

    companion object {
        private val ICONS = listOf(
            Icon("\uD83E\uDD8A", "Fox", "#F97316"),
            Icon("\uD83D\uDC3C", "Panda", "#E2E8F0"),
            Icon("\uD83D\uDC19", "Octopus", "#EC4899"),
            Icon("\uD83D\uDC38", "Frog", "#22C55E"),
            Icon("\uD83D\uDC33", "Whale", "#38BDF8"),
            Icon("\uD83D\uDC1D", "Bee", "#FACC15"),
            Icon("\uD83E\uDD84", "Unicorn", "#A855F7"),
            Icon("\uD83D\uDC1E", "Ladybug", "#EF4444")
        )

        private fun supported() = WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)

        /** Must be the first call on a new WebView. Session 0 is the original login. */
        fun applyProfile(web: WebView, id: Int) {
            if (id == 0 || !supported()) return
            ProfileStore.getInstance().getOrCreateProfile("q$id")
            WebViewCompat.setProfile(web, "q$id")
        }

        fun cookies(web: WebView): CookieManager =
            if (supported()) WebViewCompat.getProfile(web).cookieManager else CookieManager.getInstance()

        fun storage(web: WebView): WebStorage =
            if (supported()) WebViewCompat.getProfile(web).webStorage else WebStorage.getInstance()
    }

    private val prefs = activity.getSharedPreferences("q_sessions", Context.MODE_PRIVATE)
    private val views = mutableMapOf<Int, WebView>()
    private val buttons = mutableListOf<TextView>()

    private fun ids() = prefs.getString("ids", "0")!!.split(",").map { it.toInt() }
    private fun currentId() = prefs.getInt("current", 0).let { if (it in ids()) it else ids().first() }
    private fun iconIndex(id: Int) = prefs.getInt("icon_$id", id % ICONS.size)
    private fun icon(id: Int) = ICONS[iconIndex(id)]
    private fun label(id: Int) = "${icon(id).emoji}  ${icon(id).name}"
    private fun toast(text: String) = Toast.makeText(activity, text, Toast.LENGTH_SHORT).show()

    private fun view(id: Int): WebView = views[id] ?: build(id).also {
        views[id] = it
        host.addView(it)
    }

    /** The WebView for the session used last time. The caller loads its first page. */
    fun initial(): WebView = view(currentId())

    fun all(): Collection<WebView> = views.values

    /** Global button: tap goes to the next session, hold shows the list. */
    fun bindSwitch(button: TextView) {
        button.setOnClickListener {
            val all = ids()
            if (all.size == 1) showMenu() else switchTo(all[(all.indexOf(currentId()) + 1) % all.size])
        }
        button.setOnLongClickListener { showMenu(); true }
        buttons.add(button)
        refresh()
    }

    /** AI bar button: tap shows the list with add and delete. */
    fun bindMenu(button: TextView) {
        button.setOnClickListener { showMenu() }
        buttons.add(button)
        refresh()
    }

    private fun refresh() {
        val icon = icon(currentId())
        val dp = activity.resources.displayMetrics.density
        buttons.forEach { button ->
            button.text = icon.emoji
            button.contentDescription = "Session ${icon.name}"
            button.background = GradientDrawable().apply {
                cornerRadius = 10f * dp
                setColor(Color.parseColor("#111827"))
                setStroke((2 * dp).toInt(), Color.parseColor(icon.color))
            }
        }
    }

    private fun switchTo(id: Int): Boolean {
        if (id == currentId()) return true
        if (!canSwitch()) {
            toast("Patch is running. Switch when it finishes.")
            return false
        }
        val fresh = id !in views
        val web = view(id)
        views.values.forEach { it.visibility = if (it === web) View.VISIBLE else View.INVISIBLE }
        prefs.edit().putInt("current", id).apply()
        onShow(web)
        if (fresh) web.loadUrl(home())
        refresh()
        toast(label(id))
        return true
    }

    private fun showMenu() {
        val all = ids()
        val current = currentId()
        val items = all.map { label(it) + if (it == current) "   \u2713" else "" } +
            listOf("\u2795  Add session", "\uD83D\uDDD1  Delete a session")
        AlertDialog.Builder(activity)
            .setTitle("Sessions")
            .setItems(items.toTypedArray()) { _, choice ->
                when {
                    choice < all.size -> switchTo(all[choice])
                    choice == all.size -> add()
                    else -> pickDelete()
                }
            }
            .show()
    }

    private fun add() {
        if (!supported()) return toast("Update Android System WebView")
        if (!canSwitch()) return toast("Patch is running. Add when it finishes.")
        val id = prefs.getInt("next", 1)
        val used = ids().map { iconIndex(it) }
        val free = ICONS.indices.firstOrNull { it !in used } ?: (id % ICONS.size)
        prefs.edit()
            .putInt("next", id + 1)
            .putInt("icon_$id", free)
            .putString("ids", (ids() + id).joinToString(","))
            .apply()
        switchTo(id)
    }

    private fun pickDelete() {
        val all = ids()
        if (all.size == 1) return toast("Add another session first")
        AlertDialog.Builder(activity)
            .setTitle("Delete which session?")
            .setItems(all.map { label(it) }.toTypedArray()) { _, choice ->
                val id = all[choice]
                AlertDialog.Builder(activity)
                    .setMessage("Delete ${label(id)}? Its login is removed from this phone.")
                    .setPositiveButton("Delete") { _, _ -> delete(id) }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
            .show()
    }

    private fun delete(id: Int) {
        if (id == currentId() && !switchTo(ids().first { it != id })) return
        prefs.edit().putString("ids", (ids() - id).joinToString(",")).remove("icon_$id").apply()
        if (id == 0) {
            // The first session shares storage with the top pane, so only its cookies are cleared.
            CookieManager.getInstance().removeAllCookies(null)
        } else if (supported()) {
            val profile = ProfileStore.getInstance().getOrCreateProfile("q$id")
            profile.cookieManager.removeAllCookies(null)
            profile.webStorage.deleteAllData()
        }
        views.remove(id)?.let {
            host.removeView(it)
            onDrop(it)
            it.destroy()
        }
        refresh()
    }
}

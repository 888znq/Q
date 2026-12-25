package com.q.app.projectq

import android.content.Context
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

object QHotTheme {

    private const val HOT_DIR = "q_hot"
    private const val HOT_FILE = "q_theme.json"
    private const val ASSET_FILE = "q_theme.json"

    @Volatile var bg: Int = Color.parseColor("#000432"); private set
    @Volatile var surface: Int = Color.parseColor("#0B1045"); private set
    @Volatile var rowAlt: Int = Color.parseColor("#060A3A"); private set
    @Volatile var accent: Int = Color.parseColor("#00F5D4"); private set
    @Volatile var green: Int = Color.parseColor("#00FF85"); private set
    @Volatile var offBg: Int = Color.parseColor("#181E52"); private set
    @Volatile var warn: Int = Color.parseColor("#FFD166"); private set
    @Volatile var danger: Int = Color.parseColor("#FF3D5A"); private set
    @Volatile var textPri: Int = Color.parseColor("#EEF4FF"); private set
    @Volatile var textSec: Int = Color.parseColor("#93A6C8"); private set
    @Volatile var cardStroke: Int = Color.parseColor("#182266"); private set

    @Volatile var orbAccent: Int = Color.parseColor("#10B981"); private set
    @Volatile var orbCoreLight: Int = Color.parseColor("#D1FAE5"); private set
    @Volatile var orbCoreMid: Int = Color.parseColor("#047857"); private set
    @Volatile var orbCoreDeep: Int = Color.parseColor("#022C22"); private set
    @Volatile var orbHalo: Int = Color.parseColor("#34D399"); private set

    @Volatile private var initialized = false
    private val mainHandler = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArrayList<(Boolean) -> Unit>()

    fun addListener(listener: (Boolean) -> Unit) {
        if (!listeners.contains(listener)) listeners.add(listener)
    }

    fun removeListener(listener: (Boolean) -> Unit) {
        listeners.remove(listener)
    }

    fun bgHex(): String = String.format("#%06X", 0xFFFFFF and bg)

    fun init(context: Context) {
        if (initialized) return
        initialized = true
        val appCtx = context.applicationContext
        val cached = File(File(appCtx.filesDir, HOT_DIR), HOT_FILE)
        val raw = runCatching {
            if (cached.exists() && cached.length() > 2L) {
                cached.readText(Charsets.UTF_8)
            } else {
                appCtx.assets.open(ASSET_FILE).bufferedReader(Charsets.UTF_8).use { it.readText() }
            }
        }.getOrNull()
        if (!raw.isNullOrBlank()) {
            applyJson(raw, notify = false)
        }
    }

    fun saveAndApply(context: Context, rawJson: String): Boolean {
        val ok = applyJson(rawJson, notify = true)
        if (!ok) return false
        runCatching {
            val dir = File(context.applicationContext.filesDir, HOT_DIR)
            dir.mkdirs()
            val tmp = File(dir, "$HOT_FILE.tmp")
            val dst = File(dir, HOT_FILE)
            tmp.writeText(rawJson, Charsets.UTF_8)
            if (!tmp.renameTo(dst)) {
                dst.writeText(rawJson, Charsets.UTF_8)
                tmp.delete()
            }
        }
        return true
    }

    private fun parseColor(raw: String?, fallback: Int): Int {
        if (raw.isNullOrBlank()) return fallback
        return runCatching { Color.parseColor(raw.trim()) }.getOrDefault(fallback)
    }

    private fun applyJson(rawJson: String, notify: Boolean): Boolean {
        val json = runCatching { JSONObject(rawJson) }.getOrNull() ?: return false
        val oldLayout = intArrayOf(bg, surface, rowAlt, accent, green, offBg, warn, danger, textPri, textSec, cardStroke)

        bg = parseColor(json.optString("bg", ""), bg)
        surface = parseColor(json.optString("surface", ""), surface)
        rowAlt = parseColor(json.optString("row_alt", ""), rowAlt)
        accent = parseColor(json.optString("accent", ""), accent)
        green = parseColor(json.optString("green", ""), green)
        offBg = parseColor(json.optString("off_bg", ""), offBg)
        warn = parseColor(json.optString("warn", ""), warn)
        danger = parseColor(json.optString("danger", ""), danger)
        textPri = parseColor(json.optString("text_pri", ""), textPri)
        textSec = parseColor(json.optString("text_sec", ""), textSec)
        cardStroke = parseColor(json.optString("card_stroke", ""), cardStroke)

        val nextOrbAccent = parseColor(json.optString("orb_accent", ""), orbAccent)
        orbAccent = nextOrbAccent
        orbCoreLight = parseColor(json.optString("orb_core_light", ""), nextOrbAccent)
        orbCoreMid = parseColor(json.optString("orb_core_mid", ""), nextOrbAccent)
        orbCoreDeep = parseColor(json.optString("orb_core_deep", ""), nextOrbAccent)
        orbHalo = parseColor(json.optString("orb_halo", ""), nextOrbAccent)

        val newLayout = intArrayOf(bg, surface, rowAlt, accent, green, offBg, warn, danger, textPri, textSec, cardStroke)
        val layoutChanged = !oldLayout.contentEquals(newLayout)

        if (notify) {
            mainHandler.post {
                for (l in listeners) {
                    runCatching { l(layoutChanged) }
                }
            }
        }
        return true
    }
}
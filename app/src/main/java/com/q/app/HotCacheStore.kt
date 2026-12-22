package com.q.app

import android.content.Context
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit

object HotCacheStore {
    private const val TAG = "FFTBOTHotCache"
    private const val PREFS = "fftbot_hot_cache_v1"

    private const val KEY_TODAY_DATE = "today_date_ist"
    private const val KEY_TODAY_TRADES = "today_trades_breakdown"
    private const val KEY_TODAY_UPDATED = "today_updated_ist"
    private const val KEY_HISTORY = "history_trades_cache"
    private const val KEY_PATCH_STATE = "patch_loop_state"
    private const val KEY_PATCH_ERROR = "patch_loop_error"
    private const val KEY_ENDPOINT_TODAY = "endpoint_today_url"
    private const val KEY_ENDPOINT_HISTORY = "endpoint_history_url"

    private val http = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .build()

    private fun istDateNow(): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        fmt.timeZone = TimeZone.getTimeZone("Asia/Kolkata")
        return fmt.format(Date())
    }

    private fun istTimeNow(): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss 'IST'", Locale.US)
        fmt.timeZone = TimeZone.getTimeZone("Asia/Kolkata")
        return fmt.format(Date())
    }

    fun setEndpoints(context: Context, todayUrl: String, historyUrl: String = "") {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_ENDPOINT_TODAY, todayUrl.trim())
            .putString(KEY_ENDPOINT_HISTORY, historyUrl.trim())
            .apply()
    }

    fun updateTodayTrades(context: Context, breakdownText: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_TODAY_DATE, istDateNow())
            .putString(KEY_TODAY_TRADES, breakdownText.trim().take(6000))
            .putString(KEY_TODAY_UPDATED, istTimeNow())
            .apply()
    }

    fun updateHistory(context: Context, historyText: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_HISTORY, historyText.trim().take(6000))
            .apply()
    }

    fun updatePatchLoop(context: Context, stateText: String, errorText: String = "") {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_PATCH_STATE, stateText.trim().take(1200))
            .putString(KEY_PATCH_ERROR, errorText.trim().take(2500))
            .apply()
    }

    private fun fetchUrlText(url: String): String? {
        if (url.isBlank()) return null
        return try {
            val req = Request.Builder().url(url).get().build()
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    Log.w(TAG, "HotCache HTTP ${resp.code} from $url")
                    return null
                }
                resp.body?.string()?.trim()?.take(6000)
            }
        } catch (e: Throwable) {
            Log.e(TAG, "HotCache fetch error ($url): ${e.message}")
            null
        }
    }

    fun queryScope(context: Context?, scopeRaw: String): JSONObject {
        val scope = scopeRaw.trim().lowercase().ifBlank { "today" }
        val todayIst = istDateNow()
        if (context == null) {
            return JSONObject().put("date_ist", todayIst).put("error", "Missing Android context")
        }

        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val savedDate = prefs.getString(KEY_TODAY_DATE, "") ?: ""
        if (savedDate.isNotEmpty() && savedDate != todayIst) {
            prefs.edit()
                .putString(KEY_TODAY_DATE, todayIst)
                .putString(KEY_TODAY_TRADES, "")
                .putString(KEY_TODAY_UPDATED, "Reset at $todayIst 00:00 IST")
                .apply()
        }

        if (scope == "today" || scope == "all") {
            val url = prefs.getString(KEY_ENDPOINT_TODAY, "") ?: ""
            fetchUrlText(url)?.let { updateTodayTrades(context, it) }
        }
        if (scope == "history" || scope == "all") {
            val url = prefs.getString(KEY_ENDPOINT_HISTORY, "") ?: ""
            fetchUrlText(url)?.let { updateHistory(context, it) }
        }

        val todayData = prefs.getString(KEY_TODAY_TRADES, "") ?: ""
        val todayUpdated = prefs.getString(KEY_TODAY_UPDATED, "Not synced yet") ?: "Not synced yet"
        val historyData = prefs.getString(KEY_HISTORY, "") ?: ""
        val patchState = prefs.getString(KEY_PATCH_STATE, "Idle / Ready") ?: "Idle / Ready"
        val patchError = prefs.getString(KEY_PATCH_ERROR, "None") ?: "None"

        val out = JSONObject()
            .put("bot", "FFTBOT")
            .put("scope", scope)
            .put("date_ist", todayIst)
            .put("today_start_ist", "$todayIst 00:00:00 IST")
            .put("last_sync_ist", todayUpdated)

        if (scope == "today" || scope == "all") {
            out.put(
                "today_trade_breakdown",
                todayData.ifBlank {
                    "FFTBOT live trades not yet pushed into HotCache for $todayIst (00:00 IST onward)."
                }
            )
        }
        if (scope == "history" || scope == "all") {
            out.put(
                "history_records",
                historyData.ifBlank {
                    "No FFTBOT historical records cached yet. Wire FFTBOT/DEV_HUB history endpoint to pull older days."
                }
            )
        }
        if (scope == "patch_loop" || scope == "all") {
            out.put("patch_loop_state", patchState)
            out.put("patch_loop_last_error", patchError.ifBlank { "None" })
        }
        return out
    }

    fun buildContextSnapshot(context: Context?): String {
        val todayIst = istDateNow()
        if (context == null) {
            return "=== FFTBOT HOT CACHE ($todayIst, since 00:00 IST) ===\nStatus: Waiting for live sync."
        }
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val savedDate = prefs.getString(KEY_TODAY_DATE, todayIst) ?: todayIst
        val todayData = if (savedDate == todayIst) (prefs.getString(KEY_TODAY_TRADES, "") ?: "") else ""
        val updated = prefs.getString(KEY_TODAY_UPDATED, "Not synced yet") ?: "Not synced yet"
        val patchState = prefs.getString(KEY_PATCH_STATE, "Idle / Ready") ?: "Idle / Ready"
        val patchErr = prefs.getString(KEY_PATCH_ERROR, "") ?: ""

        return buildString {
            append("=== FFTBOT HOT CACHE LIVE SNAPSHOT (DATE: ").append(todayIst).append(" | WINDOW: 00:00 IST -> NOW) ===\n")
            append("Last Sync: ").append(updated).append("\n")
            append("Today FFTBOT Trade Breakdown:\n")
            append(
                todayData.ifBlank {
                    "(Awaiting live FFTBOT trade sync for today $todayIst 00:00 IST onward; call get_hot_cache('today') for live check.)"
                }
            )
            append("\n\nPatching Loop Status: ").append(patchState).append("\n")
            append("Latest Patching Loop Error: ").append(patchErr.ifBlank { "None" }).append("\n")
            append("=== END FFTBOT HOT CACHE ===")
        }
    }
}
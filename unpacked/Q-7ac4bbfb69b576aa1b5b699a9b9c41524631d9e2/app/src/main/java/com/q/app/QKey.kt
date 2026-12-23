package com.q.app

import android.content.Context
import java.net.URL
import kotlin.concurrent.thread

object QKey {
    @Volatile
    var value = ""
        private set

    fun load(context: Context) {
        val prefs = context.getSharedPreferences("qkey", Context.MODE_PRIVATE)
        value = prefs.getString("gemini", "").orEmpty()
        thread {
            runCatching {
                val fresh = URL(BuildConfig.KEY_URL).readText().trim().removeSurrounding("\"")
                if (fresh.isNotEmpty() && fresh != "null") {
                    value = fresh
                    prefs.edit().putString("gemini", fresh).apply()
                }
            }
        }
    }
}
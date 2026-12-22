package com.q.app

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

object HardcoreRulesStore {
    private const val TAG = "GeminiLiveRules"
    private const val ASSET_PATH = "gemini_hardcore_rules.txt"
    private const val REPO_REL_PATH = "app/src/main/assets/gemini_hardcore_rules.txt"
    private const val ANCHOR = "# === APPEND NEW HARDCORE RULES ABOVE THIS LINE ==="
    private const val PREFS = "q_hardcore_rules_v1"
    private const val KEY_PENDING_JSON = "pending_rules_json"

    fun loadBakedRules(context: Context?): String {
        if (context == null) return fallbackRules()
        return try {
            context.assets.open(ASSET_PATH).bufferedReader().use { it.readText() }.trim()
        } catch (e: Throwable) {
            Log.e(TAG, "Failed to read $ASSET_PATH", e)
            fallbackRules()
        }
    }

    fun loadPendingRules(context: Context?): List<Pair<String, String>> {
        if (context == null) return emptyList()
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_PENDING_JSON, "[]") ?: "[]"
        val out = mutableListOf<Pair<String, String>>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val title = obj.optString("title", "CUSTOM RULE").trim()
                val text = obj.optString("text", "").trim()
                if (text.isNotEmpty()) out.add(title to text)
            }
        } catch (_: Throwable) {}
        return out
    }

    fun clearPendingRules(context: Context?) {
        if (context == null) return
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_PENDING_JSON, "[]")
            .apply()
        runCatching { File(context.getExternalFilesDir(null), "pending_hardcore_rules.txt").delete() }
        runCatching { File(context.getExternalFilesDir(null), "pending_hardcore_rule.patch").delete() }
    }

    fun addPendingRule(context: Context?, rawTitle: String, rawRuleText: String): JSONObject {
        val ruleText = rawRuleText.trim()
        val title = rawTitle.trim().ifBlank { "CUSTOM HARDCORE RULE" }.uppercase()
        if (context == null || ruleText.isEmpty()) {
            return JSONObject().put("status", "error").put("reason", "Empty rule or missing context")
        }

        val baked = loadBakedRules(context)
        val existingRuleCount = Regex("""\[RULE\s+(\d+)""").findAll(baked)
            .mapNotNull { it.groupValues.getOrNull(1)?.toIntOrNull() }
            .maxOrNull() ?: 12

        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val arr = try {
            JSONArray(prefs.getString(KEY_PENDING_JSON, "[]") ?: "[]")
        } catch (_: Throwable) {
            JSONArray()
        }

        val nextNum = existingRuleCount + arr.length() + 1
        arr.put(JSONObject().put("num", nextNum).put("title", title).put("text", ruleText))
        prefs.edit().putString(KEY_PENDING_JSON, arr.toString()).apply()

        val block = "[RULE $nextNum - $title]\n- $ruleText"
        val patchText = buildRepoPatch(arr, existingRuleCount)
        var savedPath = ""
        try {
            val dir = context.getExternalFilesDir(null)
            if (dir != null) {
                File(dir, "pending_hardcore_rules.txt").appendText("$title|||$ruleText\n")
                val patchFile = File(dir, "pending_hardcore_rule.patch")
                patchFile.writeText(patchText)
                savedPath = patchFile.absolutePath
            }
        } catch (e: Throwable) {
            Log.e(TAG, "Failed writing pending patch file", e)
        }

        Log.d(TAG, "Staged permanent hardcore rule #$nextNum -> $savedPath")
        return JSONObject()
            .put("status", "staged_and_active")
            .put("rule_number", nextNum)
            .put("rule_block", block)
            .put("repo_file", REPO_REL_PATH)
            .put("staged_patch_path", savedPath)
            .put("sync_hint", "Run q-rule.ps1 -SyncFromPhone on PC to commit permanently to 888znq/Q")
    }

    private fun buildRepoPatch(pending: JSONArray, baseNum: Int): String {
        val sb = StringBuilder()
        sb.append("==== FILE: ").append(REPO_REL_PATH).append(" ====\n")
        sb.append(ANCHOR).append("\n")
        sb.append("===SPLIT===\n")
        for (i in 0 until pending.length()) {
            val o = pending.optJSONObject(i) ?: continue
            val n = o.optInt("num", baseNum + i + 1)
            val t = o.optString("title", "CUSTOM HARDCORE RULE")
            val txt = o.optString("text", "")
            sb.append("[RULE ").append(n).append(" - ").append(t).append("]\n")
            sb.append("- ").append(txt).append("\n\n")
        }
        sb.append(ANCHOR).append("\n")
        sb.append("===END_PATCH===\n")
        return sb.toString()
    }

    fun buildFullSystemInstruction(context: Context?): String {
        val baked = loadBakedRules(context)
        val pending = loadPendingRules(context)
        val hotCache = HotCacheStore.buildContextSnapshot(context)

        val sb = StringBuilder()
        sb.append(baked)

        if (pending.isNotEmpty()) {
            val baseNum = Regex("""\[RULE\s+(\d+)""").findAll(baked)
                .mapNotNull { it.groupValues.getOrNull(1)?.toIntOrNull() }
                .maxOrNull() ?: 12
            val unbaked = pending.filter { (_, txt) -> !baked.contains(txt) }
            if (unbaked.isNotEmpty()) {
                sb.append("\n\n# LIVE-ADDED HARDCORE RULES (ACTIVE NOW - PENDING REPO SYNC)\n")
                unbaked.forEachIndexed { idx, (title, txt) ->
                    sb.append("[RULE ").append(baseNum + idx + 1).append(" - ").append(title).append("]\n")
                    sb.append("- ").append(txt).append("\n\n")
                }
            } else if (context != null) {
                clearPendingRules(context)
            }
        }

        sb.append("\n\n")
        sb.append(hotCache)
        return sb.toString()
    }

    private fun fallbackRules(): String = """
        You are Chandan's embedded Gemini 4 Live co-pilot for FFTBOT. Always speak crisp Hindi by default, write clean English prompts via set_prompt(text), click_payload() only when asked, assist on patching loop errors, use Hot Cache for today's FFTBOT trades since 00:00 IST, and stage permanent rules via add_hardcore_rule.
    """.trimIndent()
}
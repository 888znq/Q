package com.q.app

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URL
import java.util.concurrent.TimeUnit

object GeminiApiClient {
    const val MODEL_PRO = "gemini-4-hydrogen"
    const val MODEL_FALLBACK = "gemini-3.5-flash-lite"
    const val MODEL_FLASH = "gemini-3.1-flash-lite"

    private const val FALLBACK_KEY_URL =
        "https://system-data-bf026-default-rtdb.asia-southeast1.firebasedatabase.app/splitView/keys/geminiKey.json"

    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    data class ApiResult(
        val text: String,
        val modelUsed: String,
        val latencyMs: Long
    )

    data class Turn(val role: String, val text: String)

    @Volatile
    private var cachedKey: String = ""

    fun resolveApiKey(): String {
        val k1 = QKey.value.trim()
        if (k1.isNotEmpty()) {
            cachedKey = k1
            return k1
        }
        if (cachedKey.isNotEmpty()) return cachedKey
        val url = BuildConfig.KEY_URL.ifBlank { FALLBACK_KEY_URL }
        val fresh = URL(url).readText().trim().removeSurrounding("\"")
        if (fresh.isNotEmpty() && fresh != "null") {
            cachedKey = fresh
            return fresh
        }
        throw IllegalStateException("Gemini API key missing (QKey & Firebase fallback empty)")
    }

    fun generateChat(
        primaryModel: String,
        fallbackModel: String?,
        systemInstruction: String,
        turns: List<Turn>,
        temperature: Double = 0.15
    ): ApiResult {
        val apiKey = resolveApiKey()
        val chain = listOfNotNull(primaryModel, fallbackModel, MODEL_FALLBACK, MODEL_FLASH)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()

        var lastError: Throwable? = null
        for (model in chain) {
            try {
                return callModel(apiKey, model, systemInstruction, turns, temperature)
            } catch (e: Throwable) {
                lastError = e
            }
        }
        throw lastError ?: IllegalStateException("All Gemini models failed")
    }

    private fun callModel(
        apiKey: String,
        model: String,
        systemInstruction: String,
        turns: List<Turn>,
        temperature: Double
    ): ApiResult {
        val t0 = System.currentTimeMillis()
        val url = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=$apiKey"

        val body = JSONObject()
        if (systemInstruction.isNotBlank()) {
            body.put(
                "systemInstruction",
                JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemInstruction)))
            )
        }

        val contents = JSONArray()
        for (t in turns) {
            contents.put(
                JSONObject()
                    .put("role", t.role)
                    .put("parts", JSONArray().put(JSONObject().put("text", t.text)))
            )
        }
        body.put("contents", contents)
        body.put(
            "generationConfig",
            JSONObject()
                .put("temperature", temperature)
                .put("maxOutputTokens", 8192)
        )

        val media = "application/json; charset=utf-8".toMediaType()
        val req = Request.Builder()
            .url(url)
            .post(body.toString().toRequestBody(media))
            .build()

        http.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            val dt = System.currentTimeMillis() - t0
            if (!resp.isSuccessful) {
                val msg = runCatching {
                    JSONObject(raw).optJSONObject("error")?.optString("message").orEmpty()
                }.getOrDefault("")
                throw IllegalStateException("Gemini $model HTTP ${resp.code}: ${msg.ifBlank { raw.take(180) }}")
            }
            val json = JSONObject(raw)
            val candidates = json.optJSONArray("candidates")
                ?: throw IllegalStateException("Gemini $model returned no candidates")
            val parts = candidates.optJSONObject(0)
                ?.optJSONObject("content")
                ?.optJSONArray("parts")
                ?: throw IllegalStateException("Gemini $model returned empty content")
            val sb = StringBuilder()
            for (i in 0 until parts.length()) {
                val txt = parts.optJSONObject(i)?.optString("text").orEmpty()
                if (txt.isNotEmpty()) sb.append(txt)
            }
            val out = sb.toString().trim()
            if (out.isEmpty()) throw IllegalStateException("Gemini $model returned blank text")
            return ApiResult(out, model, dt)
        }
    }
}
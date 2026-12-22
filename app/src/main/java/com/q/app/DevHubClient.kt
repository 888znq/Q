package com.q.app

import android.net.Uri
import android.util.Log
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit

object DevHubClient {
    private const val TAG = "DevHubClient"

    const val DEV_HUB_URL =
        "https://script.google.com/macros/s/AKfycbzyjlroJ7ICi2AzjfHvnonjFGn5VTaOqkzR2eh8yuvkFEk8_7HYVFfxJGLyAs4HwF3v/exec"
    const val FFTBOT_RENDER_URL = "https://fftbot-8edi.onrender.com/"

    private val http = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    private fun getText(queryParams: Map<String, String>): String {
        val sb = StringBuilder(DEV_HUB_URL)
        var sep = '?'
        for ((k, v) in queryParams) {
            sb.append(sep).append(Uri.encode(k)).append('=').append(Uri.encode(v))
            sep = '&'
        }
        val url = sb.toString()
        val req = Request.Builder().url(url).get().build()
        http.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IllegalStateException("DEV_HUB GET HTTP ${resp.code}: ${body.take(180)}")
            }
            return body
        }
    }

    private fun postJson(payload: JSONObject): JSONObject {
        val media = "application/json; charset=utf-8".toMediaType()
        val body = payload.toString().toRequestBody(media)
        val req = Request.Builder().url(DEV_HUB_URL).post(body).build()
        http.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IllegalStateException("DEV_HUB POST HTTP ${resp.code}: ${raw.take(200)}")
            }
            return try {
                JSONObject(raw)
            } catch (e: Throwable) {
                Log.e(TAG, "Non-JSON response: ${raw.take(200)}")
                JSONObject().put("ok", false).put("error", "Non-JSON DEV_HUB response: ${raw.take(120)}")
            }
        }
    }

    fun fetchPromptInit(repo: String = "FFTBOT"): String =
        getText(mapOf("action" to "prompt", "repo" to repo))

    fun fetchMap(repo: String = "FFTBOT"): String =
        getText(mapOf("action" to "map", "repo" to repo))

    fun grep(repo: String, query: String, limit: Int = 18): JSONObject =
        JSONObject(getText(mapOf(
            "action" to "grep",
            "repo" to repo,
            "q" to query,
            "limit" to limit.toString(),
            "format" to "json"
        )))

    fun slice(repo: String, specs: List<String>, live: Boolean = true): String =
        getText(mapOf(
            "action" to "slice",
            "repo" to repo,
            "specs" to specs.joinToString(","),
            "live" to if (live) "1" else "0",
            "format" to "raw"
        ))

    fun fetchHotCache(scope: String = "today", refresh: Boolean = false): JSONObject =
        JSONObject(getText(mapOf(
            "action" to "hotcache",
            "scope" to scope,
            "refresh" to if (refresh) "1" else "0",
            "format" to "json"
        )))

    fun fetchDeployStatus(): JSONObject =
        JSONObject(getText(mapOf("action" to "deploy_status")))

    fun syncRepo(repo: String): JSONObject =
        JSONObject(getText(mapOf("action" to "sync", "repo" to repo)))

    fun applyCodePatch(repo: String, path: String, patch: String, message: String): JSONObject {
        val inner = JSONObject()
            .put("repo", repo)
            .put("path", path)
            .put("message", message)
            .put("patch", patch)
        val req = JSONObject()
            .put("action", "enqueue")
            .put("run_now", true)
            .put("type", "CODE_PATCH")
            .put("target", repo)
            .put("payload", inner)
        return postJson(req)
    }

    fun rollbackFile(repo: String, path: String, prevBlobSha: String): JSONObject {
        val inner = JSONObject()
            .put("repo", repo)
            .put("path", path)
        if (prevBlobSha.isNotBlank()) inner.put("prev_blob_sha", prevBlobSha)
        val req = JSONObject()
            .put("action", "enqueue")
            .put("run_now", true)
            .put("type", "ROLLBACK")
            .put("target", repo)
            .put("payload", inner)
        return postJson(req)
    }

    fun triggerRenderDeploy(clearCache: Boolean = false): JSONObject =
        postJson(JSONObject().put("action", "trigger_deploy").put("clear_cache", clearCache))
}
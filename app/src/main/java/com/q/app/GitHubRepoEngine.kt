package com.q.app

import android.content.Context
import android.util.Base64
import android.util.Log
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Universal GitHub repo discovery, RAM hydration, transactional multi-file patch applier,
 * atomic Git Data API committer, and GitHub Pages deploy watcher for any 888znq repositories.
 */
object GitHubRepoEngine {
    private const val TAG = "GitHubRepoEngine"
    private const val DEFAULT_OWNER = "888znq"
    private const val PREFS = "q_universal_repos_v1"
    private const val KEY_PAT = "manual_gh_pat"
    private const val KEY_CACHED_REPOS = "cached_repos_json"
    private const val KEY_URL_PREFIX = "repo_url_"
    private const val KEY_BRANCH_PREFIX = "repo_branch_"
    private const val KEY_HIDDEN_REPOS = "hidden_repos_set"
    private const val FB_BASE = "https://system-data-bf026-default-rtdb.asia-southeast1.firebasedatabase.app"

    private val TOK_SPLIT = "===" + "SPLIT" + "==="
    private val TOK_BLOCK = "===" + "BLOCK" + "==="

    private val IGNORE_DIR_RE = Regex("""(?:^|/)(?:node_modules|\.git|build|\.gradle|dist|\.idea|\.next|__pycache__|target)/""", RegexOption.IGNORE_CASE)
    private val IGNORE_EXT_RE = Regex("""\.(?:tflite|jks|keystore|jar|apk|aab|so|png|jpe?g|webp|ico|gif|bmp|pdf|zip|gz|tar|7z|mp3|wav|ogg|mp4|webm|ttf|otf|woff2?|bin|class|dex|aar|bak|log|pyc|exe|dll)$""", RegexOption.IGNORE_CASE)
    private val IGNORE_NAME_RE = Regex("""(?:^|/)(?:package-lock\.json|yarn\.lock|pnpm-lock\.yaml|.*_dump\.txt|dump\.txt)$""", RegexOption.IGNORE_CASE)

    data class RepoEntry(
        val fullName: String,
        val name: String,
        val defaultBranch: String = "main",
        val hasPages: Boolean = false,
        val homepage: String = "",
        val isPrivate: Boolean = false
    )

    data class FileEdit(val path: String, val patchBody: String)

    data class CommitResult(
        val ok: Boolean,
        val commitSha: String = "",
        val committedFiles: List<Triple<String, String, String>> = emptyList(), // (path, prevBlobSha, commitSha)
        val failPath: String = "",
        val errorCode: String = "",
        val error: String = "",
        val actualSnippet: String = "",
        val snippetLineStart: Int = 0,
        val snippetLineEnd: Int = 0
    )

    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    @Volatile private var appCtx: Context? = null
    @Volatile private var cachedPat: String = ""
    @Volatile private var patHydratedAt: Long = 0L
    private val branchCache = ConcurrentHashMap<String, String>()
    private val repoMetaMap = ConcurrentHashMap<String, RepoEntry>()

    fun init(context: Context) {
        val c = context.applicationContext
        appCtx = c
        val prefs = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val manual = prefs.getString(KEY_PAT, "").orEmpty().trim()
        if (manual.isNotBlank()) cachedPat = manual
        loadCachedReposIntoMap(c)
    }

    fun setManualPat(context: Context, pat: String) {
        val clean = pat.trim()
        appCtx = context.applicationContext
        cachedPat = clean
        patHydratedAt = System.currentTimeMillis()
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_PAT, clean).apply()
    }

    fun normalizeRepo(raw: String): Pair<String, String> {
        val clean = raw.trim().removePrefix("https://github.com/").removeSuffix(".git").trim('/')
        return if (clean.contains('/')) {
            val parts = clean.split('/', limit = 2)
            parts[0].ifBlank { DEFAULT_OWNER } to parts[1]
        } else {
            DEFAULT_OWNER to clean.ifBlank { "FFTBOT" }
        }
    }

    fun fullRepoName(raw: String): String {
        val (o, n) = normalizeRepo(raw)
        return "$o/$n"
    }

    fun shortRepoKey(raw: String): String {
        val (o, n) = normalizeRepo(raw)
        return if (o.equals(DEFAULT_OWNER, ignoreCase = true)) n else "$o/$n"
    }

    fun resolvePat(context: Context? = appCtx): String {
        val ctx = (context ?: appCtx)?.applicationContext
        if (ctx != null) {
            val manual = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(KEY_PAT, "").orEmpty().trim()
            if (manual.isNotBlank()) {
                cachedPat = manual
                return manual
            }
        }
        if (cachedPat.isNotBlank() && (System.currentTimeMillis() - patHydratedAt) < 300_000L) {
            return cachedPat
        }
        val endpoints = listOf(
            "$FB_BASE/aicompiler/gh_config.json" to listOf("token", "ghToken", "githubPat"),
            "$FB_BASE/third_eye_audit/config.json" to listOf("githubPat", "ghToken", "token"),
            "$FB_BASE/splitView/keys.json" to listOf("ghToken", "GH_TOKEN", "githubToken", "github_token", "token")
        )
        for ((url, keys) in endpoints) {
            try {
                val req = Request.Builder().url(url).get().build()
                http.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use
                    val raw = resp.body?.string().orEmpty().trim()
                    if (!raw.startsWith("{")) return@use
                    val obj = JSONObject(raw)
                    for (k in keys) {
                        val v = obj.optString(k, "").trim()
                        if (v.isNotBlank() && v != "null") {
                            cachedPat = v
                            patHydratedAt = System.currentTimeMillis()
                            return v
                        }
                    }
                }
            } catch (_: Throwable) {}
        }
        return cachedPat
    }

    private fun ghReq(url: String, pat: String, accept: String = "application/vnd.github+json"): Request.Builder {
        val rb = Request.Builder()
            .url(url)
            .header("Accept", accept)
            .header("User-Agent", "Q-Universal-Pipeline/1.0")
        if (pat.isNotBlank()) rb.header("Authorization", "token $pat")
        return rb
    }

    private fun loadCachedReposIntoMap(ctx: Context): List<RepoEntry> {
        val raw = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_CACHED_REPOS, "").orEmpty()
        if (raw.isBlank()) return emptyList()
        val out = mutableListOf<RepoEntry>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val e = RepoEntry(
                    fullName = o.optString("fullName"),
                    name = o.optString("name"),
                    defaultBranch = o.optString("defaultBranch", "main").ifBlank { "main" },
                    hasPages = o.optBoolean("hasPages", false),
                    homepage = o.optString("homepage", ""),
                    isPrivate = o.optBoolean("isPrivate", false)
                )
                if (e.fullName.isNotBlank()) {
                    out.add(e)
                    repoMetaMap[shortRepoKey(e.fullName).lowercase()] = e
                    branchCache[e.fullName.lowercase()] = e.defaultBranch
                }
            }
        } catch (_: Throwable) {}
        return out
    }

    fun getCachedRepos(context: Context? = appCtx): List<RepoEntry> {
        val ctx = (context ?: appCtx)?.applicationContext ?: return repoMetaMap.values.toList()
        return loadCachedReposIntoMap(ctx)
    }

    fun listUserRepos(context: Context? = appCtx): List<RepoEntry> {
        val ctx = (context ?: appCtx)?.applicationContext
        val pat = resolvePat(ctx)
        val urls = if (pat.isNotBlank()) {
            listOf(
                "https://api.github.com/user/repos?per_page=100&sort=updated&affiliation=owner,collaborator",
                "https://api.github.com/users/$DEFAULT_OWNER/repos?per_page=100&sort=updated"
            )
        } else {
            listOf("https://api.github.com/users/$DEFAULT_OWNER/repos?per_page=100&sort=updated")
        }
        val result = mutableListOf<RepoEntry>()
        for (url in urls) {
            try {
                http.newCall(ghReq(url, pat).get().build()).execute().use { resp ->
                    if (!resp.isSuccessful) return@use
                    val arr = JSONArray(resp.body?.string().orEmpty())
                    for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        val full = o.optString("full_name").trim()
                        val name = o.optString("name").trim()
                        if (full.isBlank() || name.isBlank()) continue
                        val entry = RepoEntry(
                            fullName = full,
                            name = name,
                            defaultBranch = o.optString("default_branch", "main").ifBlank { "main" },
                            hasPages = o.optBoolean("has_pages", false),
                            homepage = o.optString("homepage", "").orEmpty().trim(),
                            isPrivate = o.optBoolean("private", false)
                        )
                        result.add(entry)
                        repoMetaMap[shortRepoKey(full).lowercase()] = entry
                        branchCache[full.lowercase()] = entry.defaultBranch
                    }
                }
                if (result.isNotEmpty()) break
            } catch (e: Throwable) {
                Log.w(TAG, "listUserRepos failed ($url): ${e.message}")
            }
        }
        if (result.isNotEmpty() && ctx != null) {
            val arr = JSONArray()
            for (e in result) {
                arr.put(
                    JSONObject()
                        .put("fullName", e.fullName)
                        .put("name", e.name)
                        .put("defaultBranch", e.defaultBranch)
                        .put("hasPages", e.hasPages)
                        .put("homepage", e.homepage)
                        .put("isPrivate", e.isPrivate)
                )
            }
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putString(KEY_CACHED_REPOS, arr.toString()).apply()
        }
        return if (result.isNotEmpty()) result else getCachedRepos(ctx)
    }

    fun getHiddenRepoKeys(context: Context? = appCtx): Set<String> {
        val ctx = (context ?: appCtx)?.applicationContext ?: return emptySet()
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getStringSet(KEY_HIDDEN_REPOS, emptySet())
            ?.map { it.lowercase() }
            ?.toSet()
            ?: emptySet()
    }

    fun isRepoVisible(context: Context? = appCtx, repo: String): Boolean {
        return shortRepoKey(repo).lowercase() !in getHiddenRepoKeys(context)
    }

    fun setRepoVisible(context: Context? = appCtx, repo: String, visible: Boolean) {
        val ctx = (context ?: appCtx)?.applicationContext ?: return
        val key = shortRepoKey(repo).lowercase()
        val next = getHiddenRepoKeys(ctx).toMutableSet()
        if (visible) next.remove(key) else next.add(key)
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putStringSet(KEY_HIDDEN_REPOS, next).apply()
    }

    fun showAllRepos(context: Context? = appCtx) {
        val ctx = (context ?: appCtx)?.applicationContext ?: return
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().remove(KEY_HIDDEN_REPOS).apply()
    }

    fun saveCustomPreviewUrl(context: Context? = appCtx, repo: String, url: String) {
        val ctx = (context ?: appCtx)?.applicationContext ?: return
        val key = KEY_URL_PREFIX + shortRepoKey(repo).lowercase()
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(key, url.trim()).apply()
    }

    fun resolvePreviewUrl(context: Context? = appCtx, repo: String): String {
        val ctx = (context ?: appCtx)?.applicationContext
        val key = shortRepoKey(repo).lowercase()
        if (ctx != null) {
            val custom = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(KEY_URL_PREFIX + key, "").orEmpty().trim()
            if (custom.startsWith("http://", true) || custom.startsWith("https://", true)) {
                return custom
            }
        }
        val (owner, name) = normalizeRepo(repo)
        if (name.equals("FFTBOT", ignoreCase = true)) return DevHubClient.FFTBOT_RENDER_URL

        val meta = repoMetaMap[key]
        if (meta != null) {
            if (meta.homepage.startsWith("http://", true) || meta.homepage.startsWith("https://", true)) {
                return meta.homepage
            }
            if (meta.hasPages) {
                return if (name.equals("$owner.github.io", ignoreCase = true)) {
                    "https://$owner.github.io/"
                } else {
                    "https://$owner.github.io/$name/"
                }
            }
        }
        return "https://github.com/$owner/$name"
    }

    fun isGitHubPagesUrl(url: String): Boolean = url.contains(".github.io", ignoreCase = true)

    fun isWebPreviewRepo(context: Context? = appCtx, repo: String): Boolean {
        val u = resolvePreviewUrl(context, repo)
        return !u.startsWith("https://github.com/", ignoreCase = true)
    }

    fun fetchDefaultBranch(context: Context? = appCtx, repo: String): String {
        val full = fullRepoName(repo)
        branchCache[full.lowercase()]?.let { return it }
        val ctx = (context ?: appCtx)?.applicationContext
        if (ctx != null) {
            val saved = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(KEY_BRANCH_PREFIX + full.lowercase(), "").orEmpty().trim()
            if (saved.isNotBlank()) {
                branchCache[full.lowercase()] = saved
                return saved
            }
        }
        val pat = resolvePat(ctx)
        try {
            http.newCall(ghReq("https://api.github.com/repos/$full", pat).get().build()).execute().use { resp ->
                if (resp.isSuccessful) {
                    val j = JSONObject(resp.body?.string().orEmpty())
                    val br = j.optString("default_branch", "main").ifBlank { "main" }
                    branchCache[full.lowercase()] = br
                    val entry = RepoEntry(
                        fullName = full,
                        name = j.optString("name", full.substringAfter('/')),
                        defaultBranch = br,
                        hasPages = j.optBoolean("has_pages", false),
                        homepage = j.optString("homepage", "").orEmpty().trim(),
                        isPrivate = j.optBoolean("private", false)
                    )
                    repoMetaMap[shortRepoKey(full).lowercase()] = entry
                    ctx?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                        ?.edit()?.putString(KEY_BRANCH_PREFIX + full.lowercase(), br)?.apply()
                    return br
                }
            }
        } catch (_: Throwable) {}
        return "main"
    }

    fun fetchRepoTreePaths(context: Context? = appCtx, repo: String, branchOverride: String = ""): List<String> {
        val full = fullRepoName(repo)
        val pat = resolvePat(context)
        val branch = branchOverride.ifBlank { fetchDefaultBranch(context, full) }
        val encBranch = URLEncoder.encode(branch, "UTF-8")
        try {
            val refUrl = "https://api.github.com/repos/$full/git/ref/heads/$encBranch?_t=${System.currentTimeMillis()}"
            val headSha = http.newCall(ghReq(refUrl, pat).get().build()).execute().use { r ->
                if (!r.isSuccessful) return emptyList()
                JSONObject(r.body?.string().orEmpty()).optJSONObject("object")?.optString("sha").orEmpty()
            }
            if (headSha.isBlank()) return emptyList()
            val treeUrl = "https://api.github.com/repos/$full/git/trees/$headSha?recursive=1"
            http.newCall(ghReq(treeUrl, pat).get().build()).execute().use { r ->
                if (!r.isSuccessful) return emptyList()
                val arr = JSONObject(r.body?.string().orEmpty()).optJSONArray("tree") ?: return emptyList()
                val out = mutableListOf<String>()
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    if (o.optString("type") != "blob") continue
                    val p = o.optString("path").trim().removePrefix("/")
                    val sz = o.optInt("size", 0)
                    if (p.isBlank() || sz > 650_000) continue
                    if (IGNORE_DIR_RE.containsMatchIn(p) || IGNORE_EXT_RE.containsMatchIn(p) || IGNORE_NAME_RE.containsMatchIn(p)) continue
                    out.add(p)
                }
                return out
            }
        } catch (e: Throwable) {
            Log.w(TAG, "fetchRepoTreePaths($full) err: ${e.message}")
            return emptyList()
        }
    }

    fun fetchFileContent(context: Context? = appCtx, repo: String, path: String, branchOverride: String = ""): String? {
        val full = fullRepoName(repo)
        val pat = resolvePat(context)
        val branch = branchOverride.ifBlank { fetchDefaultBranch(context, full) }
        val cleanPath = path.trim().removePrefix("/")
        val encPath = cleanPath.split('/').joinToString("/") { URLEncoder.encode(it, "UTF-8").replace("+", "%20") }
        val encBranch = URLEncoder.encode(branch, "UTF-8")
        val url = "https://api.github.com/repos/$full/contents/$encPath?ref=$encBranch"
        try {
            http.newCall(ghReq(url, pat, accept = "application/vnd.github.raw+json").get().build()).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val raw = resp.body?.string() ?: return null
                if (raw.startsWith("{") && raw.contains("\"encoding\"") && raw.contains("\"sha\"")) {
                    val j = runCatching { JSONObject(raw) }.getOrNull()
                    if (j != null && j.optString("encoding") == "base64") {
                        val b64 = j.optString("content").replace("\n", "").replace("\r", "")
                        return String(Base64.decode(b64, Base64.DEFAULT), Charsets.UTF_8)
                    }
                    if (j != null && j.optString("encoding") == "none" && j.optString("git_url").isNotBlank()) {
                        http.newCall(ghReq(j.optString("git_url"), pat).get().build()).execute().use { br ->
                            if (!br.isSuccessful) return null
                            val bj = JSONObject(br.body?.string().orEmpty())
                            val b64 = bj.optString("content").replace("\n", "").replace("\r", "")
                            return String(Base64.decode(b64, Base64.DEFAULT), Charsets.UTF_8)
                        }
                    }
                }
                return raw
            }
        } catch (_: Throwable) {
            return null
        }
    }

    private fun fetchFileWithSha(fullRepo: String, path: String, branch: String, pat: String): Pair<String?, String> {
        val cleanPath = path.trim().removePrefix("/")
        val encPath = cleanPath.split('/').joinToString("/") { URLEncoder.encode(it, "UTF-8").replace("+", "%20") }
        val encBranch = URLEncoder.encode(branch, "UTF-8")
        val url = "https://api.github.com/repos/$fullRepo/contents/$encPath?ref=$encBranch&_t=${System.currentTimeMillis()}"
        http.newCall(ghReq(url, pat).get().build()).execute().use { resp ->
            if (resp.code == 404) return null to ""
            if (!resp.isSuccessful) throw IllegalStateException("GitHub read $cleanPath HTTP ${resp.code}")
            val j = JSONObject(resp.body?.string().orEmpty())
            val sha = j.optString("sha", "")
            val enc = j.optString("encoding", "")
            val text = when {
                enc == "base64" -> {
                    val b64 = j.optString("content").replace("\n", "").replace("\r", "")
                    String(Base64.decode(b64, Base64.DEFAULT), Charsets.UTF_8)
                }
                j.optString("git_url").isNotBlank() -> {
                    http.newCall(ghReq(j.optString("git_url"), pat).get().build()).execute().use { br ->
                        if (!br.isSuccessful) throw IllegalStateException("GitHub blob read HTTP ${br.code}")
                        val bj = JSONObject(br.body?.string().orEmpty())
                        val b64 = bj.optString("content").replace("\n", "").replace("\r", "")
                        String(Base64.decode(b64, Base64.DEFAULT), Charsets.UTF_8)
                    }
                }
                else -> null
            }
            return text to sha
        }
    }

    private data class ApplyOutcome(
        val ok: Boolean,
        val updated: String = "",
        val errCode: String = "",
        val errMsg: String = "",
        val snippet: String = "",
        val lineStart: Int = 0,
        val lineEnd: Int = 0
    )

    private fun buildFailureSnippet(source: String, oldSeg: String): Triple<String, Int, Int> {
        val lines = source.split("\n")
        val probes = oldSeg.split("\n").map { it.trim() }.filter { it.length >= 6 }
        var hit = -1
        outer@ for (p in probes) {
            for (i in lines.indices) {
                if (lines[i].contains(p)) { hit = i; break@outer }
            }
        }
        val lo = if (hit >= 0) (hit - 18).coerceAtLeast(0) else 0
        val hi = if (hit >= 0) (hit + 30).coerceAtMost(lines.lastIndex) else (lines.lastIndex.coerceAtMost(50))
        val body = if (lines.isNotEmpty()) lines.subList(lo, hi + 1).joinToString("\n") else ""
        return Triple(body, lo + 1, hi + 1)
    }

    private fun applyHunksToSource(source: String, patchBody: String, fileExisted: Boolean): ApplyOutcome {
        var cur = source.replace("\r\n", "\n").replace("\r", "\n")
        val blocks = patchBody.replace("\r\n", "\n").replace("\r", "\n").split(TOK_BLOCK)
        var changed = false

        for ((bIdx, rawBlk) in blocks.withIndex()) {
            val blk = rawBlk.trim()
            if (blk.isEmpty()) continue
            val parts = blk.split(TOK_SPLIT)
            if (parts.size != 2) {
                return ApplyOutcome(false, errCode = "MALFORMED_BLOCK", errMsg = "Block ${bIdx + 1} missing $TOK_SPLIT.")
            }
            val oldSeg = parts[0].trim('\n')
            val newSeg = parts[1].trim('\n')

            if (!fileExisted && oldSeg.trim().isEmpty()) {
                cur = newSeg
                changed = true
                continue
            }
            if (oldSeg.trim().isEmpty()) {
                return ApplyOutcome(false, errCode = "EMPTY_OLD", errMsg = "Block ${bIdx + 1} has empty OLD section.")
            }
            if (oldSeg == newSeg) {
                return ApplyOutcome(false, errCode = "NO_OP", errMsg = "Block ${bIdx + 1} has identical OLD and NEW code.")
            }

            // 1) Exact match
            val firstIdx = cur.indexOf(oldSeg)
            if (firstIdx >= 0) {
                val secondIdx = cur.indexOf(oldSeg, firstIdx + 1)
                if (secondIdx >= 0) {
                    val (snip, s1, s2) = buildFailureSnippet(cur, oldSeg)
                    return ApplyOutcome(false, errCode = "AMBIGUOUS_MATCH", errMsg = "OLD block ${bIdx + 1} matches multiple places. Include 2-4 more surrounding lines.", snippet = snip, lineStart = s1, lineEnd = s2)
                }
                cur = cur.substring(0, firstIdx) + newSeg + cur.substring(firstIdx + oldSeg.length)
                changed = true
                continue
            }

            // 2) Trimmed-line sequence match (tolerates minor leading/trailing whitespace drift)
            val srcLines = cur.split("\n")
            val oldLines = oldSeg.split("\n")
            val oldTrimmed = oldLines.map { it.trim() }
            val matchIndices = mutableListOf<Int>()
            val limit = srcLines.size - oldTrimmed.size
            for (i in 0..limit) {
                var ok = true
                for (j in oldTrimmed.indices) {
                    if (srcLines[i + j].trim() != oldTrimmed[j]) { ok = false; break }
                }
                if (ok) matchIndices.add(i)
            }
            if (matchIndices.size == 1) {
                val startLine = matchIndices[0]
                val baseIndent = Regex("^[ \\t]*").find(srcLines[startLine])?.value.orEmpty()
                val newLines = newSeg.split("\n").toMutableList()
                val nonEmpty = newLines.filter { it.trim().isNotEmpty() }
                val minIndent = nonEmpty.minOfOrNull { Regex("^[ \\t]*").find(it)?.value?.length ?: 0 } ?: 0
                if (baseIndent.length > minIndent) {
                    val pad = baseIndent.substring(minIndent)
                    for (k in newLines.indices) {
                        if (newLines[k].trim().isNotEmpty()) newLines[k] = pad + newLines[k]
                    }
                }
                val rebuilt = ArrayList<String>(srcLines.size - oldLines.size + newLines.size)
                rebuilt.addAll(srcLines.subList(0, startLine))
                rebuilt.addAll(newLines)
                rebuilt.addAll(srcLines.subList(startLine + oldLines.size, srcLines.size))
                cur = rebuilt.joinToString("\n")
                changed = true
                continue
            }
            if (matchIndices.size > 1) {
                val (snip, s1, s2) = buildFailureSnippet(cur, oldSeg)
                return ApplyOutcome(false, errCode = "AMBIGUOUS_MATCH", errMsg = "OLD block ${bIdx + 1} matches ${matchIndices.size} places.", snippet = snip, lineStart = s1, lineEnd = s2)
            }

            val (snip, s1, s2) = buildFailureSnippet(cur, oldSeg)
            return ApplyOutcome(false, errCode = "CHUNK_NOT_FOUND", errMsg = "OLD block ${bIdx + 1} not found in live file.", snippet = snip, lineStart = s1, lineEnd = s2)
        }

        if (!changed) return ApplyOutcome(false, errCode = "NO_CHANGES", errMsg = "Patch produced zero changes.")
        return ApplyOutcome(true, updated = cur)
    }

    private fun checkSyntaxIntegrity(path: String, text: String): String? {
        if (text.trim().isEmpty()) return "Patched file would be empty."
        val ext = path.substringAfterLast('.', "").lowercase()
        when (ext) {
            "json" -> {
                val t = text.trim()
                val ok = runCatching { if (t.startsWith("[")) JSONArray(t) else JSONObject(t) }.isSuccess
                if (!ok) return "Invalid JSON syntax in $path"
            }
            "kt", "kts", "java" -> {
                var curly = 0; var paren = 0; var i = 0; val n = text.length
                var inStr = false; var inRaw = false
                while (i < n) {
                    val c = text[i]
                    if (inRaw) {
                        if (c == '"' && i + 2 < n && text[i + 1] == '"' && text[i + 2] == '"') { inRaw = false; i += 3; continue }
                        i++; continue
                    }
                    if (inStr) {
                        if (c == '\\') { i += 2; continue }
                        if (c == '"') inStr = false
                        i++; continue
                    }
                    if (c == '/' && i + 1 < n && text[i + 1] == '/') { while (i < n && text[i] != '\n') i++; continue }
                    if (c == '/' && i + 1 < n && text[i + 1] == '*') {
                        i += 2
                        while (i + 1 < n && !(text[i] == '*' && text[i + 1] == '/')) i++
                        i += 2; continue
                    }
                    if (ext != "java" && c == '"' && i + 2 < n && text[i + 1] == '"' && text[i + 2] == '"') { inRaw = true; i += 3; continue }
                    if (c == '"') { inStr = true; i++; continue }
                    if (c == '\'') {
                        var j = i + 1
                        if (j < n && text[j] == '\\') j += 2 else j++
                        if (j < n && text[j] == '\'') { i = j + 1; continue }
                    }
                    when (c) {
                        '{' -> curly++
                        '}' -> { curly--; if (curly < 0) return "Extra '}' in $path" }
                        '(' -> paren++
                        ')' -> { paren--; if (paren < 0) return "Extra ')' in $path" }
                    }
                    i++
                }
                if (inStr || inRaw) return "Unclosed string literal in $path"
                if (curly != 0) return "Unbalanced braces (delta=$curly) in $path"
                if (paren != 0) return "Unbalanced parentheses (delta=$paren) in $path"
            }
            "html", "htm" -> {
                val noComments = Regex("<!--[\\s\\S]*?-->").replace(text, "")
                val clean = Regex(
                    "<script\\b[^>]*type\\s*=\\s*[\"'](?:text/plain|text/html|text/template|application/json)[\"'][^>]*>[\\s\\S]*?</script\\s*>",
                    RegexOption.IGNORE_CASE
                ).replace(noComments, "")
                val sOpen = Regex("<script\\b", RegexOption.IGNORE_CASE).findAll(clean).count()
                val sClose = Regex("</script\\s*>", RegexOption.IGNORE_CASE).findAll(clean).count()
                if (sOpen != sClose) return "Unbalanced <script> tags ($sOpen open vs $sClose close) in $path"
                val cOpen = Regex("<style\\b", RegexOption.IGNORE_CASE).findAll(clean).count()
                val cClose = Regex("</style\\s*>", RegexOption.IGNORE_CASE).findAll(clean).count()
                if (cOpen != cClose) return "Unbalanced <style> tags ($cOpen open vs $cClose close) in $path"
            }
        }
        return null
    }

    fun applyAndCommitFiles(
        context: Context? = appCtx,
        repo: String,
        edits: List<FileEdit>,
        message: String
    ): CommitResult {
        val full = fullRepoName(repo)
        val pat = resolvePat(context)
        if (pat.isBlank()) {
            return CommitResult(ok = false, errorCode = "NO_GH_PAT", error = "No GitHub PAT found. Set token in Switch Repo -> Set GitHub Token.")
        }
        val branch = fetchDefaultBranch(context, full)
        val stagedContent = LinkedHashMap<String, String>()
        val prevShas = LinkedHashMap<String, String>()

        // 1. Transactional dry-run across all files before touching GitHub
        for (ed in edits) {
            val path = ed.path.trim().removePrefix("/")
            val existing: String?
            val prevSha: String
            if (stagedContent.containsKey(path)) {
                existing = stagedContent[path]
                prevSha = prevShas[path].orEmpty()
            } else {
                val fetched = try {
                    fetchFileWithSha(full, path, branch, pat)
                } catch (e: Throwable) {
                    return CommitResult(ok = false, failPath = path, errorCode = "GH_READ_ERROR", error = e.message ?: "Read failed")
                }
                existing = fetched.first
                prevSha = fetched.second
                prevShas[path] = prevSha
            }

            val outcome = applyHunksToSource(existing.orEmpty(), ed.patchBody, fileExisted = existing != null)
            if (!outcome.ok) {
                return CommitResult(
                    ok = false,
                    failPath = path,
                    errorCode = outcome.errCode,
                    error = outcome.errMsg,
                    actualSnippet = outcome.snippet,
                    snippetLineStart = outcome.lineStart,
                    snippetLineEnd = outcome.lineEnd
                )
            }
            val synErr = checkSyntaxIntegrity(path, outcome.updated)
            if (synErr != null) {
                return CommitResult(ok = false, failPath = path, errorCode = "SYNTAX_GUARD", error = synErr)
            }
            stagedContent[path] = outcome.updated
        }

        // 2. Atomic single-commit push via GitHub Git Data API
        val jsonMedia = "application/json; charset=utf-8".toMediaType()
        val encBranch = URLEncoder.encode(branch, "UTF-8")
        try {
            val parentSha = http.newCall(
                ghReq("https://api.github.com/repos/$full/git/ref/heads/$encBranch?_t=${System.currentTimeMillis()}", pat).get().build()
            ).execute().use { r ->
                if (!r.isSuccessful) throw IllegalStateException("Read ref HTTP ${r.code}")
                JSONObject(r.body?.string().orEmpty()).optJSONObject("object")?.optString("sha").orEmpty()
            }
            val baseTreeSha = http.newCall(
                ghReq("https://api.github.com/repos/$full/git/commits/$parentSha", pat).get().build()
            ).execute().use { r ->
                if (!r.isSuccessful) throw IllegalStateException("Read commit HTTP ${r.code}")
                JSONObject(r.body?.string().orEmpty()).optJSONObject("tree")?.optString("sha").orEmpty()
            }

            val treeArr = JSONArray()
            for ((path, newText) in stagedContent) {
                val b64 = Base64.encodeToString(newText.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
                val blobBody = JSONObject().put("content", b64).put("encoding", "base64").toString().toRequestBody(jsonMedia)
                val blobSha = http.newCall(
                    ghReq("https://api.github.com/repos/$full/git/blobs", pat).post(blobBody).build()
                ).execute().use { r ->
                    if (!r.isSuccessful) throw IllegalStateException("Create blob ($path) HTTP ${r.code}")
                    JSONObject(r.body?.string().orEmpty()).optString("sha")
                }
                treeArr.put(
                    JSONObject()
                        .put("path", path)
                        .put("mode", "100644")
                        .put("type", "blob")
                        .put("sha", blobSha)
                )
            }

            val treeReqBody = JSONObject().put("base_tree", baseTreeSha).put("tree", treeArr).toString().toRequestBody(jsonMedia)
            val newTreeSha = http.newCall(
                ghReq("https://api.github.com/repos/$full/git/trees", pat).post(treeReqBody).build()
            ).execute().use { r ->
                if (!r.isSuccessful) throw IllegalStateException("Create tree HTTP ${r.code}")
                JSONObject(r.body?.string().orEmpty()).optString("sha")
            }

            val commitReqBody = JSONObject()
                .put("message", message)
                .put("tree", newTreeSha)
                .put("parents", JSONArray().put(parentSha))
                .toString().toRequestBody(jsonMedia)
            val newCommitSha = http.newCall(
                ghReq("https://api.github.com/repos/$full/git/commits", pat).post(commitReqBody).build()
            ).execute().use { r ->
                if (!r.isSuccessful) throw IllegalStateException("Create commit HTTP ${r.code}")
                JSONObject(r.body?.string().orEmpty()).optString("sha")
            }

            val refPatchBody = JSONObject().put("sha", newCommitSha).put("force", false).toString().toRequestBody(jsonMedia)
            http.newCall(
                ghReq("https://api.github.com/repos/$full/git/refs/heads/$encBranch", pat).patch(refPatchBody).build()
            ).execute().use { r ->
                if (!r.isSuccessful) {
                    val errTxt = r.body?.string().orEmpty().take(160)
                    throw IllegalStateException("Update ref HTTP ${r.code}: $errTxt")
                }
            }

            val committed = stagedContent.keys.map { p -> Triple(p, prevShas[p].orEmpty(), newCommitSha) }
            return CommitResult(ok = true, commitSha = newCommitSha, committedFiles = committed)
        } catch (e: Throwable) {
            return CommitResult(ok = false, errorCode = "GH_COMMIT_ERROR", error = e.message ?: "Atomic commit failed")
        }
    }

    fun pollGitHubPagesDeploy(
        context: Context? = appCtx,
        repo: String,
        commitSha: String,
        onProgress: (Int, String) -> Unit
    ): Boolean {
        val full = fullRepoName(repo)
        val pat = resolvePat(context)
        val shortSha = commitSha.take(7)
        try {
            val hasPages = http.newCall(ghReq("https://api.github.com/repos/$full/pages?_t=${System.currentTimeMillis()}", pat).get().build())
                .execute().use { it.isSuccessful }
            if (!hasPages) return false
        } catch (_: Throwable) {
            return false
        }
        for (attempt in 1..30) {
            try { Thread.sleep(3000L) } catch (_: InterruptedException) { break }
            try {
                // Check Actions-based Pages workflow first
                http.newCall(ghReq("https://api.github.com/repos/$full/actions/runs?per_page=5&_t=${System.currentTimeMillis()}", pat).get().build())
                    .execute().use { r ->
                        if (r.isSuccessful) {
                            val runs = JSONObject(r.body?.string().orEmpty()).optJSONArray("workflow_runs")
                            if (runs != null) {
                                for (i in 0 until runs.length()) {
                                    val run = runs.optJSONObject(i) ?: continue
                                    val name = run.optString("name", "") + " " + run.optString("path", "")
                                    if (!name.contains("pages", ignoreCase = true)) continue
                                    if (commitSha.isNotBlank() && run.optString("head_sha") == commitSha) {
                                        val st = run.optString("status")
                                        val conc = run.optString("conclusion")
                                        if (st == "completed" && conc == "success") return true
                                        if (st == "completed" && conc != "success") return false
                                    }
                                }
                            }
                        }
                    }
                // Check legacy Pages builds API
                http.newCall(ghReq("https://api.github.com/repos/$full/pages/builds/latest?_t=${System.currentTimeMillis()}", pat).get().build())
                    .execute().use { r ->
                        if (r.isSuccessful) {
                            val b = JSONObject(r.body?.string().orEmpty())
                            if (commitSha.isNotBlank() && b.optString("commit").startsWith(shortSha, true)) {
                                if (b.optString("status") == "built") return true
                            }
                        }
                    }
            } catch (_: Throwable) {}
            val pct = (86 + (attempt / 3).coerceAtMost(9)).coerceAtMost(95)
            onProgress(pct, "PAGES BUILDING (${attempt * 3}s)...")
        }
        return true
    }
}
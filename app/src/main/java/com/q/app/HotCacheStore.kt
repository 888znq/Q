package com.q.app

import android.content.Context
import android.net.Uri
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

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

    private const val KEY_REPO_SLUG = "repo_slug"
    private const val KEY_REPO_BRANCH = "repo_branch"
    private const val KEY_REPO_TOKEN = "repo_github_token"
    private const val KEY_REPO_SHA = "repo_commit_sha"
    private const val KEY_REPO_SYNCED_IST = "repo_synced_ist"
    private const val KEY_REPO_SYNC_STATE = "repo_sync_state"
    private const val KEY_REPO_SYNC_ERROR = "repo_sync_error"

    private const val DEFAULT_REPO_SLUG = "888znq/FFTBOT"
    private const val DEFAULT_REPO_BRANCH = "main"
    private const val CACHE_DIR_NAME = "fftbot_hot_cache_v2"
    private const val REPO_DIR_NAME = "repo_files"
    private const val FILE_TODAY_RAW = "today_trades_raw.txt"
    private const val FILE_HISTORY_RAW = "history_trades_raw.txt"
    private const val MAX_TRADE_DISK_CHARS = 262144
    private const val MAX_REPO_FILE_BYTES = 524288
    private const val MAX_SNAPSHOT_TRADES_CHARS = 5500
    private const val MAX_TOOL_CODE_CHARS = 48000

    private val ramLoaded = AtomicBoolean(false)
    private val syncInProgress = AtomicBoolean(false)
    private val repoFilesRam = ConcurrentHashMap<String, String>()
    @Volatile private var todayTradesRam: String = ""
    @Volatile private var historyTradesRam: String = ""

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

        private fun cacheDir(context: Context): File {
            val dir = File(context.filesDir, CACHE_DIR_NAME)
            if (!dir.exists()) dir.mkdirs()
            return dir
        }

        private fun repoDir(context: Context): File {
            val dir = File(cacheDir(context), REPO_DIR_NAME)
            if (!dir.exists()) dir.mkdirs()
            return dir
        }

        private fun readDiskText(file: File): String {
            return try {
                if (file.exists() && file.isFile) file.readText(Charsets.UTF_8) else ""
            } catch (e: Throwable) {
                Log.w(TAG, "Disk read failed (${file.name}): ${e.message}")
                ""
            }
        }

        private fun writeDiskText(file: File, text: String) {
            try {
                file.parentFile?.let { if (!it.exists()) it.mkdirs() }
                file.writeText(text, Charsets.UTF_8)
            } catch (e: Throwable) {
                Log.w(TAG, "Disk write failed (${file.name}): ${e.message}")
            }
        }

        private fun sanitizeRelPath(raw: String): String {
            val norm = raw.replace('\\', '/').trim().trimStart('/')
            if (norm.isBlank() || norm.contains("..")) return ""
            return norm
        }

        private fun isTextRepoPath(path: String): Boolean {
            val lower = path.lowercase(Locale.US)
            if (lower.startsWith(".git/") || lower.contains("/.git/") ||
                lower.startsWith("node_modules/") || lower.contains("/node_modules/") ||
                lower.startsWith("dist/") || lower.contains("/dist/") ||
                lower.startsWith("build/") || lower.contains("/build/")
            ) return false
            val binaryExts = listOf(
                ".png", ".jpg", ".jpeg", ".gif", ".webp", ".ico", ".bmp", ".svgz",
                ".mp3", ".wav", ".ogg", ".mp4", ".webm", ".pdf", ".zip", ".gz", ".tar",
                ".jar", ".apk", ".aab", ".dex", ".so", ".dll", ".exe", ".bin",
                ".ttf", ".otf", ".woff", ".woff2", ".onnx", ".tflite", ".pt", ".db", ".sqlite"
            )
            return binaryExts.none { lower.endsWith(it) }
        }

        private fun safeDouble(v: Double): Double = if (v.isNaN() || v.isInfinite()) 0.0 else v

        private fun round2(v: Double): Double = Math.round(safeDouble(v) * 100.0) / 100.0

        fun ensureLoaded(context: Context?) {
            if (context == null) return
            rolloverIfNeeded(context)
            if (!ramLoaded.compareAndSet(false, true)) return

            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val diskToday = readDiskText(File(cacheDir(context), FILE_TODAY_RAW))
            todayTradesRam = diskToday.ifBlank { prefs.getString(KEY_TODAY_TRADES, "") ?: "" }

            val diskHistory = readDiskText(File(cacheDir(context), FILE_HISTORY_RAW))
            historyTradesRam = diskHistory.ifBlank { prefs.getString(KEY_HISTORY, "") ?: "" }

            val rDir = repoDir(context)
            val basePath = rDir.absolutePath
            try {
                rDir.walkTopDown().filter { it.isFile }.forEach { f ->
                    val rel = f.absolutePath.removePrefix(basePath).replace('\\', '/').trimStart('/')
                    if (rel.isNotBlank() && f.length() <= MAX_REPO_FILE_BYTES) {
                        repoFilesRam[rel] = readDiskText(f)
                    }
                }
            } catch (e: Throwable) {
                Log.w(TAG, "Repo RAM hydrate warning: ${e.message}")
            }
        }

        private fun rolloverIfNeeded(context: Context) {
            val todayIst = istDateNow()
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val savedDate = prefs.getString(KEY_TODAY_DATE, "") ?: ""
            if (savedDate.isNotEmpty() && savedDate != todayIst) {
                val prevRaw = readDiskText(File(cacheDir(context), FILE_TODAY_RAW))
                    .ifBlank { prefs.getString(KEY_TODAY_TRADES, "") ?: "" }
                if (prevRaw.isNotBlank()) {
                    val existingHist = readDiskText(File(cacheDir(context), FILE_HISTORY_RAW))
                        .ifBlank { prefs.getString(KEY_HISTORY, "") ?: "" }
                    val archivedEntry = "=== ARCHIVED DAY $savedDate (IST) ===\n${prevRaw.take(24000)}\n"
                    val mergedHist = (archivedEntry + "\n" + existingHist).trim().take(MAX_TRADE_DISK_CHARS)
                    historyTradesRam = mergedHist
                    writeDiskText(File(cacheDir(context), FILE_HISTORY_RAW), mergedHist)
                    prefs.edit().putString(KEY_HISTORY, mergedHist.take(6000)).apply()
                }
                todayTradesRam = ""
                writeDiskText(File(cacheDir(context), FILE_TODAY_RAW), "")
                prefs.edit()
                    .putString(KEY_TODAY_DATE, todayIst)
                    .putString(KEY_TODAY_TRADES, "")
                    .putString(KEY_TODAY_UPDATED, "Reset at $todayIst 00:00 IST")
                    .apply()
            }
        }

        fun setEndpoints(context: Context, todayUrl: String, historyUrl: String = "") {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_ENDPOINT_TODAY, todayUrl.trim())
                .putString(KEY_ENDPOINT_HISTORY, historyUrl.trim())
                .apply()
        }

        fun setRepoConfig(
            context: Context,
            repoSlug: String = DEFAULT_REPO_SLUG,
            branch: String = DEFAULT_REPO_BRANCH,
            githubToken: String = ""
        ) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_REPO_SLUG, repoSlug.trim().ifBlank { DEFAULT_REPO_SLUG })
                .putString(KEY_REPO_BRANCH, branch.trim().ifBlank { DEFAULT_REPO_BRANCH })
                .putString(KEY_REPO_TOKEN, githubToken.trim())
                .apply()
        }

        fun updateTodayTrades(context: Context, breakdownText: String) {
            ensureLoaded(context)
            val cleaned = breakdownText.trim().take(MAX_TRADE_DISK_CHARS)
            todayTradesRam = cleaned
            writeDiskText(File(cacheDir(context), FILE_TODAY_RAW), cleaned)
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_TODAY_DATE, istDateNow())
                .putString(KEY_TODAY_TRADES, cleaned.take(6000))
                .putString(KEY_TODAY_UPDATED, istTimeNow())
                .apply()
        }

        fun updateHistory(context: Context, historyText: String) {
            ensureLoaded(context)
            val cleaned = historyText.trim().take(MAX_TRADE_DISK_CHARS)
            historyTradesRam = cleaned
            writeDiskText(File(cacheDir(context), FILE_HISTORY_RAW), cleaned)
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_HISTORY, cleaned.take(6000))
                .apply()
        }

        fun updatePatchLoop(context: Context, stateText: String, errorText: String = "") {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_PATCH_STATE, stateText.trim().take(1200))
                .putString(KEY_PATCH_ERROR, errorText.trim().take(2500))
                .apply()
        }

        fun updateRepoFiles(
            context: Context,
            files: Map<String, String>,
            commitSha: String = "",
            branch: String = DEFAULT_REPO_BRANCH,
            sourceLabel: String = "sync"
        ) {
            val cleaned = LinkedHashMap<String, String>()
            files.forEach { (rawPath, content) ->
                val rel = sanitizeRelPath(rawPath)
                if (rel.isNotBlank() && isTextRepoPath(rel) && content.length <= MAX_REPO_FILE_BYTES) {
                    cleaned[rel] = content
                }
            }
            val rDir = repoDir(context)
            try {
                rDir.deleteRecursively()
                rDir.mkdirs()
                cleaned.forEach { (rel, content) ->
                    writeDiskText(File(rDir, rel), content)
                }
            } catch (e: Throwable) {
                Log.e(TAG, "Failed persisting repo cache: ${e.message}")
            }

            repoFilesRam.clear()
            repoFilesRam.putAll(cleaned)
            ramLoaded.set(true)

            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_REPO_BRANCH, branch.ifBlank { DEFAULT_REPO_BRANCH })
                .apply {
                    if (commitSha.isNotBlank()) putString(KEY_REPO_SHA, commitSha.trim())
                }
                .putString(KEY_REPO_SYNCED_IST, istTimeNow())
                .putString(KEY_REPO_SYNC_STATE, "SYNCED ($sourceLabel)")
                .putString(KEY_REPO_SYNC_ERROR, "")
                .apply()
        }

        private fun fetchUrlText(url: String, maxChars: Int = MAX_TRADE_DISK_CHARS, bearerToken: String = ""): String? {
            if (url.isBlank()) return null
            return try {
                val builder = Request.Builder()
                    .url(url)
                    .header("User-Agent", "Q-Android-HotCache")
                    .get()
                if (bearerToken.isNotBlank()) {
                    builder.header("Authorization", "Bearer $bearerToken")
                }
                http.newCall(builder.build()).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        Log.w(TAG, "HotCache HTTP ${resp.code} from $url")
                        return null
                    }
                    resp.body?.string()?.trim()?.take(maxChars)
                }
            } catch (e: Throwable) {
                Log.e(TAG, "HotCache fetch error ($url): ${e.message}")
                null
            }
        }

        fun syncRepoNow(context: Context?, force: Boolean = false): JSONObject {
            if (context == null) {
                return JSONObject().put("error", "Missing Android context")
            }
            ensureLoaded(context)
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val repoSlug = (prefs.getString(KEY_REPO_SLUG, DEFAULT_REPO_SLUG) ?: DEFAULT_REPO_SLUG).ifBlank { DEFAULT_REPO_SLUG }
            val branch = (prefs.getString(KEY_REPO_BRANCH, DEFAULT_REPO_BRANCH) ?: DEFAULT_REPO_BRANCH).ifBlank { DEFAULT_REPO_BRANCH }
            val token = prefs.getString(KEY_REPO_TOKEN, "") ?: ""
            val prevSha = prefs.getString(KEY_REPO_SHA, "") ?: ""

            return try {
                val commitUrl = "https://api.github.com/repos/$repoSlug/commits/${Uri.encode(branch)}"
                val commitRaw = fetchUrlText(commitUrl, 65536, token)
                if (commitRaw.isNullOrBlank()) {
                    val state = if (repoFilesRam.isNotEmpty()) "STALE_OFFLINE" else "SYNC_ERROR"
                    prefs.edit()
                        .putString(KEY_REPO_SYNC_STATE, state)
                        .putString(KEY_REPO_SYNC_ERROR, "Failed fetching HEAD commit from $commitUrl")
                        .apply()
                    return getRepoStatusJson(context)
                }

                val commitSha = JSONObject(commitRaw).optString("sha", "").trim()
                if (!force && commitSha.isNotBlank() && commitSha == prevSha && repoFilesRam.isNotEmpty()) {
                    prefs.edit()
                        .putString(KEY_REPO_SYNCED_IST, istTimeNow())
                        .putString(KEY_REPO_SYNC_STATE, "SYNCED (UP-TO-DATE)")
                        .putString(KEY_REPO_SYNC_ERROR, "")
                        .apply()
                    return getRepoStatusJson(context).put("skipped_unchanged", true)
                }

                val treeRef = commitSha.ifBlank { branch }
                val treeUrl = "https://api.github.com/repos/$repoSlug/git/trees/${Uri.encode(treeRef)}?recursive=1"
                val treeRaw = fetchUrlText(treeUrl, 524288, token)
                if (treeRaw.isNullOrBlank()) {
                    val state = if (repoFilesRam.isNotEmpty()) "STALE_OFFLINE" else "SYNC_ERROR"
                    prefs.edit()
                        .putString(KEY_REPO_SYNC_STATE, state)
                        .putString(KEY_REPO_SYNC_ERROR, "Failed fetching git tree from $treeUrl")
                        .apply()
                    return getRepoStatusJson(context)
                }

                val treeArr = JSONObject(treeRaw).optJSONArray("tree") ?: JSONArray()
                val fetched = LinkedHashMap<String, String>()
                for (i in 0 until treeArr.length()) {
                    val entry = treeArr.optJSONObject(i) ?: continue
                    if (entry.optString("type") != "blob") continue
                    val path = sanitizeRelPath(entry.optString("path", ""))
                    val size = entry.optInt("size", 0)
                    if (path.isBlank() || !isTextRepoPath(path) || size > MAX_REPO_FILE_BYTES) continue
                    val rawUrl = "https://raw.githubusercontent.com/$repoSlug/${Uri.encode(treeRef)}/${Uri.encode(path, "/")}"
                    val content = fetchUrlText(rawUrl, MAX_REPO_FILE_BYTES, token)
                    if (content != null) {
                        fetched[path] = content
                    }
                }

                if (fetched.isNotEmpty()) {
                    updateRepoFiles(context, fetched, commitSha.ifBlank { branch }, branch, "github")
                } else {
                    val state = if (repoFilesRam.isNotEmpty()) "STALE_EMPTY_FETCH" else "SYNC_ERROR"
                    prefs.edit()
                        .putString(KEY_REPO_SYNC_STATE, state)
                        .putString(KEY_REPO_SYNC_ERROR, "Git tree returned 0 readable text files")
                        .apply()
                }
                getRepoStatusJson(context)
            } catch (e: Throwable) {
                val state = if (repoFilesRam.isNotEmpty()) "STALE_ERROR" else "SYNC_ERROR"
                prefs.edit()
                    .putString(KEY_REPO_SYNC_STATE, state)
                    .putString(KEY_REPO_SYNC_ERROR, e.message ?: e.javaClass.simpleName)
                    .apply()
                getRepoStatusJson(context)
            }
        }

        fun syncTradesNow(context: Context?): JSONObject {
            if (context == null) return JSONObject().put("error", "Missing Android context")
            ensureLoaded(context)
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val todayUrl = prefs.getString(KEY_ENDPOINT_TODAY, "") ?: ""
            val historyUrl = prefs.getString(KEY_ENDPOINT_HISTORY, "") ?: ""
            var todaySynced = false
            var historySynced = false
            if (todayUrl.isNotBlank()) {
                fetchUrlText(todayUrl)?.let {
                    updateTodayTrades(context, it)
                    todaySynced = true
                }
            }
            if (historyUrl.isNotBlank()) {
                fetchUrlText(historyUrl)?.let {
                    updateHistory(context, it)
                    historySynced = true
                }
            }
            return JSONObject()
                .put("today_synced", todaySynced)
                .put("history_synced", historySynced)
                .put("last_sync_ist", prefs.getString(KEY_TODAY_UPDATED, "Not synced yet") ?: "Not synced yet")
        }

        fun syncAllNow(context: Context?, targetRaw: String = "all", forceRepo: Boolean = false): JSONObject {
            if (context == null) return JSONObject().put("error", "Missing Android context")
            ensureLoaded(context)
            val target = targetRaw.trim().lowercase(Locale.US).ifBlank { "all" }
            val out = JSONObject()
                .put("target", target)
                .put("timestamp_ist", istTimeNow())
            if (target == "repo" || target == "all") {
                out.put("repo", syncRepoNow(context, forceRepo))
            }
            if (target == "trades" || target == "today" || target == "all") {
                out.put("trades", syncTradesNow(context))
            }
            return out
        }

        fun syncAllAsync(context: Context?, forceRepo: Boolean = false) {
            if (context == null) return
            ensureLoaded(context)
            if (!syncInProgress.compareAndSet(false, true)) return
            val appCtx = context.applicationContext ?: context
            Thread {
                try {
                    syncAllNow(appCtx, "all", forceRepo)
                } catch (e: Throwable) {
                    Log.w(TAG, "Background HotCache sync error: ${e.message}")
                } finally {
                    syncInProgress.set(false)
                }
            }.apply {
                name = "HotCacheSync"
                isDaemon = true
                start()
            }
        }

        fun getRepoStatusJson(context: Context?): JSONObject {
            ensureLoaded(context)
            val prefs = context?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val repoSlug = prefs?.getString(KEY_REPO_SLUG, DEFAULT_REPO_SLUG)?.ifBlank { DEFAULT_REPO_SLUG } ?: DEFAULT_REPO_SLUG
            val branch = prefs?.getString(KEY_REPO_BRANCH, DEFAULT_REPO_BRANCH)?.ifBlank { DEFAULT_REPO_BRANCH } ?: DEFAULT_REPO_BRANCH
            val sha = prefs?.getString(KEY_REPO_SHA, "") ?: ""
            val syncedIst = prefs?.getString(KEY_REPO_SYNCED_IST, "Not synced yet") ?: "Not synced yet"
            val state = prefs?.getString(KEY_REPO_SYNC_STATE, if (repoFilesRam.isNotEmpty()) "CACHED" else "NOT_SYNCED")
                ?: "NOT_SYNCED"
            val err = prefs?.getString(KEY_REPO_SYNC_ERROR, "") ?: ""

            val manifest = JSONArray()
            var totalBytes = 0
            var totalLines = 0
            val sortedPaths = repoFilesRam.keys.sorted()
            for (p in sortedPaths) {
                val content = repoFilesRam[p] ?: ""
                val lines = if (content.isEmpty()) 0 else content.count { it == '\n' } + 1
                val bytes = content.toByteArray(Charsets.UTF_8).size
                totalBytes += bytes
                totalLines += lines
                manifest.put(
                    JSONObject()
                        .put("path", p)
                        .put("lines", lines)
                        .put("bytes", bytes)
                )
            }

            return JSONObject()
                .put("repo", repoSlug)
                .put("branch", branch)
                .put("commit_sha", sha.ifBlank { "unknown" })
                .put("commit_short", if (sha.length >= 7) sha.substring(0, 7) else sha.ifBlank { "unknown" })
                .put("sync_state", state)
                .put("last_sync_ist", syncedIst)
                .put("sync_error", err.ifBlank { "None" })
                .put("file_count", sortedPaths.size)
                .put("total_lines", totalLines)
                .put("total_bytes", totalBytes)
                .put("files", manifest)
        }

        fun getRepoFile(context: Context?, pathRaw: String, startLine: Int = 1, endLine: Int = 0): JSONObject {
            ensureLoaded(context)
            val req = sanitizeRelPath(pathRaw)
            if (req.isBlank()) {
                return JSONObject().put("error", "Empty or invalid path")
            }
            if (repoFilesRam.isEmpty()) {
                return JSONObject()
                    .put("error", "Repository Hot Cache is empty. Call sync_hot_cache(target=\"repo\") first.")
                    .put("path", req)
            }

            var matchedPath: String? = if (repoFilesRam.containsKey(req)) req else null
            if (matchedPath == null) {
                val exactCi = repoFilesRam.keys.firstOrNull { it.equals(req, ignoreCase = true) }
                if (exactCi != null) {
                    matchedPath = exactCi
                } else {
                    val suffixMatches = repoFilesRam.keys.filter {
                        it.endsWith("/$req", ignoreCase = true) || it.equals(req, ignoreCase = true)
                    }.sorted()
                    when (suffixMatches.size) {
                        1 -> matchedPath = suffixMatches[0]
                        0 -> {
                            val available = JSONArray()
                            repoFilesRam.keys.sorted().take(40).forEach { available.put(it) }
                            return JSONObject()
                                .put("error", "File not found in FFTBOT Hot Cache: $req")
                                .put("available_files_sample", available)
                        }
                        else -> {
                            val amb = JSONArray()
                            suffixMatches.forEach { amb.put(it) }
                            return JSONObject()
                                .put("error", "Ambiguous file path '$req'. Specify exact path.")
                                .put("ambiguous_matches", amb)
                        }
                    }
                }
            }

            val content = repoFilesRam[matchedPath] ?: ""
            val lines = content.split("\n")
            val total = lines.size
            val start = startLine.coerceIn(1, total.coerceAtLeast(1))
            val requestedEnd = if (endLine in start..total) endLine else total
            val sb = StringBuilder()
            var actualEnd = start - 1
            for (ln in start..requestedEnd) {
                val formatted = "$ln: ${lines[ln - 1]}\n"
                if (sb.length + formatted.length > MAX_TOOL_CODE_CHARS && actualEnd >= start) {
                    break
                }
                sb.append(formatted)
                actualEnd = ln
            }

            val hasMore = actualEnd < total
            return JSONObject()
                .put("path", matchedPath)
                .put("total_lines", total)
                .put("start_line", start)
                .put("end_line", actualEnd)
                .put("has_more", hasMore)
                .put("next_start_line", if (hasMore) actualEnd + 1 else 0)
                .put("content", sb.toString())
        }

        fun searchRepoCode(context: Context?, queryRaw: String, maxResults: Int = 25): JSONObject {
            ensureLoaded(context)
            val q = queryRaw.trim()
            if (q.isBlank()) return JSONObject().put("error", "Search query is empty")
            if (repoFilesRam.isEmpty()) {
                return JSONObject().put("error", "Repository Hot Cache is empty. Call sync_hot_cache(target=\"repo\") first.")
            }
            val limit = maxResults.coerceIn(1, 100)
            val matches = JSONArray()
            var totalHits = 0
            val sortedPaths = repoFilesRam.keys.sorted()
            for (p in sortedPaths) {
                val lines = (repoFilesRam[p] ?: "").split("\n")
                for (idx in lines.indices) {
                    val line = lines[idx]
                    if (line.contains(q, ignoreCase = true)) {
                        totalHits++
                        if (matches.length() < limit) {
                            matches.put(
                                JSONObject()
                                    .put("path", p)
                                    .put("line", idx + 1)
                                    .put("snippet", line.trim().take(240))
                            )
                        }
                    }
                }
            }
            return JSONObject()
                .put("query", q)
                .put("files_searched", sortedPaths.size)
                .put("total_matches", totalHits)
                .put("returned_matches", matches.length())
                .put("matches", matches)
        }

        private fun extractTradeAnalytics(raw: String): JSONObject {
            val trimmed = raw.trim()
            val out = JSONObject()
            if (trimmed.isBlank()) {
                return out.put("parsed", false).put("total_trades", 0)
            }

            try {
                if (trimmed.startsWith("{")) {
                    val obj = JSONObject(trimmed)
                    val tradeArr = obj.optJSONArray("trades")
                        ?: obj.optJSONArray("today_trades")
                        ?: obj.optJSONArray("items")
                        ?: obj.optJSONArray("records")
                        ?: obj.optJSONArray("data")
                    val stats = if (tradeArr != null) computeStatsFromTradeArray(tradeArr) else JSONObject()
                    val summaryObj = obj.optJSONObject("stats") ?: obj.optJSONObject("summary") ?: obj

                    listOf("balance", "net_pnl", "netPnl", "win_rate", "winRate", "streak", "martingale", "cooldown", "max_drawdown", "drawdown", "active_pair", "active_pairs").forEach { k ->
                        if (summaryObj.has(k) && !stats.has(k)) {
                            stats.put(k, summaryObj.get(k))
                        }
                    }
                    return out
                        .put("parsed", true)
                        .put("format", "json_object")
                        .put("stats", stats)
                        .put("individual_trades", tradeArr ?: JSONArray())
                }
                if (trimmed.startsWith("[")) {
                    val arr = JSONArray(trimmed)
                    val stats = computeStatsFromTradeArray(arr)
                    return out
                        .put("parsed", true)
                        .put("format", "json_array")
                        .put("stats", stats)
                        .put("individual_trades", arr)
                }
            } catch (_: Throwable) {
                // Fall through to text parser
            }

            val lines = trimmed.split("\n").map { it.trim() }.filter { it.isNotEmpty() }
            var wins = 0
            var losses = 0
            val tradeLines = JSONArray()
            for (line in lines) {
                val u = line.uppercase(Locale.US)
                val isTradeLine = u.contains("WIN") || u.contains("LOSS") || u.contains("WON") || u.contains("LOST") ||
                    u.contains("CALL") || u.contains("PUT")
                if (isTradeLine) {
                    tradeLines.put(line)
                    if (u.contains("WIN") || u.contains("WON")) wins++
                    else if (u.contains("LOSS") || u.contains("LOST")) losses++
                }
            }
            val counted = wins + losses
            val winRate = if (counted > 0) round2((wins * 100.0) / counted) else 0.0
            val stats = JSONObject()
                .put("detected_trade_lines", tradeLines.length())
                .put("wins", wins)
                .put("losses", losses)
                .put("win_rate_pct", winRate)
            return out
                .put("parsed", true)
                .put("format", "text")
                .put("stats", stats)
                .put("individual_trades_lines", tradeLines)
        }

        private fun computeStatsFromTradeArray(arr: JSONArray): JSONObject {
            var wins = 0
            var losses = 0
            var even = 0
            var netPnl = 0.0
            var grossProfit = 0.0
            var grossLoss = 0.0
            var runningPnl = 0.0
            var peakPnl = 0.0
            var maxDrawdown = 0.0
            var streakType = "NONE"
            var streakCount = 0
            val pairs = LinkedHashSet<String>()

            for (i in 0 until arr.length()) {
                val t = arr.optJSONObject(i) ?: continue
                val pnlRaw = when {
                    t.has("pnl") -> t.optDouble("pnl", Double.NaN)
                    t.has("profit") -> t.optDouble("profit", Double.NaN)
                    t.has("net_pnl") -> t.optDouble("net_pnl", Double.NaN)
                    t.has("net") -> t.optDouble("net", Double.NaN)
                    else -> Double.NaN
                }
                val pnl = if (pnlRaw.isNaN() || pnlRaw.isInfinite()) 0.0 else pnlRaw
                val resRaw = (t.optString("result").ifBlank { t.optString("status") }.ifBlank { t.optString("outcome") })
                    .trim().uppercase(Locale.US)
                val outcome = when {
                    resRaw.contains("WIN") || resRaw.contains("WON") -> "WIN"
                    resRaw.contains("LOSS") || resRaw.contains("LOST") -> "LOSS"
                    pnl > 0.0 -> "WIN"
                    pnl < 0.0 -> "LOSS"
                    else -> "EVEN"
                }

                when (outcome) {
                    "WIN" -> {
                        wins++
                        if (pnl > 0.0) grossProfit += pnl
                        if (streakType == "WIN") streakCount++ else { streakType = "WIN"; streakCount = 1 }
                    }
                    "LOSS" -> {
                        losses++
                        if (pnl < 0.0) grossLoss += Math.abs(pnl)
                        if (streakType == "LOSS") streakCount++ else { streakType = "LOSS"; streakCount = 1 }
                    }
                    else -> even++
                }

                netPnl += pnl
                runningPnl += pnl
                if (runningPnl > peakPnl) peakPnl = runningPnl
                val dd = peakPnl - runningPnl
                if (dd > maxDrawdown) maxDrawdown = dd

                val sym = t.optString("symbol").ifBlank { t.optString("pair") }.ifBlank { t.optString("asset") }.trim()
                if (sym.isNotBlank()) pairs.add(sym)
            }

            val total = arr.length()
            val decided = wins + losses
            val winRate = if (decided > 0) round2((wins * 100.0) / decided) else 0.0
            val pairsArr = JSONArray()
            pairs.forEach { pairsArr.put(it) }

            return JSONObject()
                .put("total_trades", total)
                .put("wins", wins)
                .put("losses", losses)
                .put("breakeven", even)
                .put("win_rate_pct", winRate)
                .put("net_pnl", round2(netPnl))
                .put("gross_profit", round2(grossProfit))
                .put("gross_loss", round2(grossLoss))
                .put("max_drawdown", round2(maxDrawdown))
                .put("current_streak", if (streakCount > 0) "${streakType} x$streakCount" else "NONE")
                .put("active_pairs", pairsArr)
        }

        fun queryScope(context: Context?, scopeRaw: String): JSONObject {
            val scope = scopeRaw.trim().lowercase(Locale.US).ifBlank { "today" }
            val todayIst = istDateNow()
            if (context == null) {
                return JSONObject().put("date_ist", todayIst).put("error", "Missing Android context")
            }

            ensureLoaded(context)
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

            if (scope == "today" || scope == "all") {
                val url = prefs.getString(KEY_ENDPOINT_TODAY, "") ?: ""
                if (url.isNotBlank()) fetchUrlText(url)?.let { updateTodayTrades(context, it) }
            }
            if (scope == "history" || scope == "all") {
                val url = prefs.getString(KEY_ENDPOINT_HISTORY, "") ?: ""
                if (url.isNotBlank()) fetchUrlText(url)?.let { updateHistory(context, it) }
            }
            if ((scope == "repo_status" || scope == "repo_code") && repoFilesRam.isEmpty()) {
                syncRepoNow(context, false)
            }

            val todayData = todayTradesRam.ifBlank { prefs.getString(KEY_TODAY_TRADES, "") ?: "" }
            val todayUpdated = prefs.getString(KEY_TODAY_UPDATED, "Not synced yet") ?: "Not synced yet"
            val historyData = historyTradesRam.ifBlank { prefs.getString(KEY_HISTORY, "") ?: "" }
            val patchState = prefs.getString(KEY_PATCH_STATE, "Idle / Ready") ?: "Idle / Ready"
            val patchError = prefs.getString(KEY_PATCH_ERROR, "None") ?: "None"

            val out = JSONObject()
                .put("bot", "FFTBOT")
                .put("scope", scope)
                .put("date_ist", todayIst)
                .put("today_start_ist", "$todayIst 00:00:00 IST")
                .put("last_sync_ist", todayUpdated)

            if (scope == "today" || scope == "all") {
                out.put("today_analytics", extractTradeAnalytics(todayData))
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
            if (scope == "repo_status" || scope == "all") {
                out.put("repo_sync_status", getRepoStatusJson(context))
            }
            if (scope == "repo_code") {
                out.put("repo_sync_status", getRepoStatusJson(context))
                val codeBundle = JSONObject()
                var used = 0
                var truncated = false
                for (p in repoFilesRam.keys.sorted()) {
                    val c = repoFilesRam[p] ?: ""
                    if (used + c.length > MAX_TOOL_CODE_CHARS) {
                        truncated = true
                        break
                    }
                    codeBundle.put(p, c)
                    used += c.length
                }
                out.put("repo_files_code", codeBundle)
                out.put("truncated", truncated)
                if (truncated) {
                    out.put("note", "Full source exceeds single-response cap; call get_repo_file(path, start_line, end_line) or search_repo_code(query) for any file in full.")
                }
            }
            return out
        }

        fun buildContextSnapshot(context: Context?): String {
            val todayIst = istDateNow()
            if (context == null) {
                return "=== FFTBOT UNIFIED HOT CACHE ($todayIst, since 00:00 IST) ===\nStatus: Waiting for live sync."
            }
            ensureLoaded(context)
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val savedDate = prefs.getString(KEY_TODAY_DATE, todayIst) ?: todayIst
            val todayData = if (savedDate == todayIst) todayTradesRam.ifBlank { prefs.getString(KEY_TODAY_TRADES, "") ?: "" } else ""
            val updated = prefs.getString(KEY_TODAY_UPDATED, "Not synced yet") ?: "Not synced yet"
            val patchState = prefs.getString(KEY_PATCH_STATE, "Idle / Ready") ?: "Idle / Ready"
            val patchErr = prefs.getString(KEY_PATCH_ERROR, "") ?: ""

            val analytics = extractTradeAnalytics(todayData)
            val statsObj = analytics.optJSONObject("stats")
            val repoStatus = getRepoStatusJson(context)
            val repoFiles = repoStatus.optJSONArray("files") ?: JSONArray()

            return buildString {
                append("=== FFTBOT UNIFIED HOT CACHE SNAPSHOT (DATE: ").append(todayIst).append(" | WINDOW: 00:00 IST -> NOW) ===\n")
                append("[1. TODAY TRADING INTELLIGENCE]\n")
                append("Last Trade Sync: ").append(updated).append("\n")
                if (statsObj != null && statsObj.length() > 0) {
                    append("Computed Stats: ").append(statsObj.toString()).append("\n")
                }
                append("Today FFTBOT Trade Breakdown:\n")
                if (todayData.isBlank()) {
                    append("(Awaiting live FFTBOT trade sync for today ").append(todayIst)
                        .append(" 00:00 IST onward; call get_hot_cache('today') or sync_hot_cache('trades') for live check.)\n")
                } else {
                    append(todayData.take(MAX_SNAPSHOT_TRADES_CHARS)).append("\n")
                    if (todayData.length > MAX_SNAPSHOT_TRADES_CHARS) {
                        append("...(truncated in initial prompt; total ").append(todayData.length)
                            .append(" chars cached in RAM. Call get_hot_cache('today') for complete trade list.)\n")
                    }
                }

                append("\n[2. FFTBOT REPOSITORY SYNCHRONIZATION & SOURCE MANIFEST]\n")
                append("Repo: ").append(repoStatus.optString("repo"))
                    .append(" | Branch: ").append(repoStatus.optString("branch"))
                    .append(" | Commit: ").append(repoStatus.optString("commit_short"))
                    .append(" | State: ").append(repoStatus.optString("sync_state"))
                    .append(" | Synced: ").append(repoStatus.optString("last_sync_ist")).append("\n")
                append("Cached Source Files: ").append(repoStatus.optInt("file_count"))
                    .append(" files (").append(repoStatus.optInt("total_lines")).append(" lines, ")
                    .append(repoStatus.optInt("total_bytes")).append(" bytes)\n")
                if (repoFiles.length() == 0) {
                    append("(Repo files syncing/not yet cached; call sync_hot_cache('repo') to pull latest 888znq/FFTBOT source.)\n")
                } else {
                    append("Manifest (instant RAM read via get_repo_file / search_repo_code):\n")
                    val maxList = minOf(repoFiles.length(), 80)
                    for (i in 0 until maxList) {
                        val f = repoFiles.optJSONObject(i) ?: continue
                        append("- ").append(f.optString("path")).append(" (").append(f.optInt("lines")).append(" lines)\n")
                    }
                    if (repoFiles.length() > maxList) {
                        append("- ... +").append(repoFiles.length() - maxList).append(" more files (call get_hot_cache('repo_status'))\n")
                    }
                }

                append("\n[3. PATCHING LOOP STATUS]\n")
                append("State: ").append(patchState).append("\n")
                append("Latest Error: ").append(patchErr.ifBlank { "None" }).append("\n")
                append("=== END FFTBOT UNIFIED HOT CACHE ===")
            }
        }
    }
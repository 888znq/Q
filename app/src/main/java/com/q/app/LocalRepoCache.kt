package com.q.app

import android.util.Log
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

object LocalRepoCache {
    private const val TAG = "LocalRepoCache"
    private const val RAW_GH_OWNER = "888znq"
    private const val INIT_TTL_MS = 180_000L

    private val bgPool = Executors.newFixedThreadPool(6)
    private val hydrating = AtomicBoolean(false)

    private val files = ConcurrentHashMap<String, List<String>>()
    @Volatile private var cachedRepo = ""
    @Volatile private var cachedInitRepo = ""
    @Volatile private var cachedInitPack = ""
    @Volatile private var cachedInitAtMs = 0L

    fun prewarm(repo: String, onLog: (String) -> Unit = {}) {
        bgPool.execute {
            try {
                val pack = fetchAndCacheInit(repo)
                if (pack.isNotBlank()) {
                    onLog("Pre-warmed $repo init (${pack.length}c)")
                }
                hydrateRepoFiles(repo, pack, onLog)
            } catch (e: Throwable) {
                Log.w(TAG, "Prewarm warning ($repo): ${e.message}")
            }
        }
    }

    fun getPrewarmedInit(repo: String): String? {
        if (!cachedInitRepo.equals(repo, ignoreCase = true)) return null
        if (cachedInitPack.isBlank()) return null
        return cachedInitPack
    }

    fun refreshInitAsync(repo: String) {
        bgPool.execute {
            try { fetchAndCacheInit(repo) } catch (_: Throwable) {}
        }
    }

    private fun fetchAndCacheInit(repo: String): String {
        if (repo.equals("FFTBOT", ignoreCase = true)) {
            val u = DevHubClient.DEV_HUB_URL
            val pack = runCatching {
                DevHubClient.fetchPromptInit(repo)
                    .replace("YOUR_DEV_HUB_EXEC_URL", u)
                    .replace(Regex("https://script\\.google\\.com/macros/s/[^\\s\"']+/dev"), u)
            }.getOrDefault("")
            if (pack.isNotBlank()) {
                cachedInitRepo = repo
                cachedInitPack = pack
                cachedInitAtMs = System.currentTimeMillis()
                return pack
            }
        }
        return ""
    }

    fun getFileMapSummary(repo: String, maxFiles: Int = 70): String {
        if (!cachedRepo.equals(repo, ignoreCase = true) || files.isEmpty()) return ""
        return files.entries
            .sortedBy { it.key }
            .take(maxFiles)
            .joinToString("\n") { (p, ls) -> "- $p (${ls.size}L)" }
    }

    private fun hydrateRepoFiles(repo: String, initPack: String, onLog: (String) -> Unit) {
        if (!hydrating.compareAndSet(false, true)) return
        try {
            if (!cachedRepo.equals(repo, ignoreCase = true)) {
                files.clear()
                cachedRepo = repo
            }

            val isFftbot = repo.equals("FFTBOT", ignoreCase = true)
            val paths = if (isFftbot) {
                val mapText = initPack.ifBlank {
                    try { DevHubClient.fetchMap(repo) } catch (_: Throwable) { "" }
                }
                extractPathsFromMap(mapText).ifEmpty {
                    GitHubRepoEngine.fetchRepoTreePaths(repo = repo).ifEmpty {
                        listOf("public/index.html", "autotrade.js", "src/http-routes.js", "settings.js", "engine.js", "server.js")
                    }
                }
            } else {
                GitHubRepoEngine.fetchRepoTreePaths(repo = repo)
            }
            if (paths.isEmpty()) return

            val branch = if (isFftbot) "main" else GitHubRepoEngine.fetchDefaultBranch(repo = repo)
            val probePath = paths.firstOrNull { it.endsWith(".html") || it.endsWith(".js") || it.endsWith(".kt") || it.endsWith(".json") } ?: paths.first()
            val ghPublic = isFftbot && fetchFromRawGithub(repo, probePath) != null

            val targets = if (isFftbot) {
                if (ghPublic) {
                    paths.filterNot { it == "package-lock.json" || it.endsWith(".png") || it.endsWith(".ico") }
                } else {
                    paths.filter {
                        it == "public/index.html" || it == "autotrade.js" || it == "src/http-routes.js" ||
                            it == "settings.js" || it == "engine.js" || it == "server.js" || it.endsWith(".kt")
                    }.take(10)
                }
            } else {
                paths.sortedBy { p ->
                    when {
                        p == "index.html" || p == "public/index.html" -> 0
                        p.endsWith("MainActivity.kt") || p == "server.js" || p == "app.py" -> 1
                        p.endsWith(".html") || p.endsWith(".kt") || p.endsWith(".js") || p.endsWith(".ts") -> 2
                        p.endsWith(".css") || p.endsWith(".xml") || p.endsWith(".json") || p.endsWith(".gradle.kts") -> 3
                        else -> 5
                    }
                }.take(45)
            }

            val futs = targets.map { p ->
                bgPool.submit {
                    try {
                        val content = if (isFftbot) {
                            fetchSingleFile(repo, p, ghPublic)
                        } else {
                            GitHubRepoEngine.fetchFileContent(repo = repo, path = p, branchOverride = branch)
                        }
                        if (content != null) {
                            files[p] = content.replace("\r\n", "\n").replace("\r", "\n").split("\n")
                        }
                    } catch (_: Throwable) {}
                }
            }
            for (f in futs) {
                try { f.get(20, java.util.concurrent.TimeUnit.SECONDS) } catch (_: Throwable) {}
            }
            if (!isFftbot && files.isNotEmpty()) {
                val mapBody = getFileMapSummary(repo, 90)
                cachedInitRepo = repo
                cachedInitPack = "SESSION INIT - Repo: ${GitHubRepoEngine.fullRepoName(repo)} ($branch)\nFILES:\n$mapBody"
                cachedInitAtMs = System.currentTimeMillis()
            }
            onLog("RAM repo mirror ready: ${files.size}/${targets.size} files ($repo)")
        } finally {
            hydrating.set(false)
        }
    }

    private fun extractPathsFromMap(text: String): List<String> {
        val re = Regex("""^(?:-\s+)?([^\s#()]+)\s+\(\d+[LB]\)""")
        val out = LinkedHashSet<String>()
        for (line in text.lineSequence()) {
            val m = re.find(line.trim()) ?: continue
            val p = m.groupValues[1].trim()
            if (p.isNotBlank() && !p.startsWith("http")) out.add(p)
        }
        return out.toList()
    }

    private fun fetchFromRawGithub(repo: String, path: String): String? {
        val url = "https://raw.githubusercontent.com/$RAW_GH_OWNER/$repo/main/$path"
        return DevHubClient.fetchRawUrl(url)
    }

    private fun fetchSingleFile(repo: String, path: String, tryGhRaw: Boolean): String? {
        if (repo.equals("FFTBOT", ignoreCase = true) && path == "public/index.html") {
            DevHubClient.fetchRawUrl(DevHubClient.FFTBOT_RENDER_URL.trimEnd('/') + "/index.html")?.let {
                if (it.contains("</html>")) return it
            }
        }
        if (tryGhRaw) {
            fetchFromRawGithub(repo, path)?.let { return it }
        }
        val raw = try {
            DevHubClient.slice(repo, listOf("$path:1-4000"), live = true)
        } catch (_: Throwable) {
            return null
        }
        return stripSliceHeader(raw)
    }

    private fun stripSliceHeader(raw: String): String? {
        val clean = raw.replace("\r\n", "\n").trim()
        if (clean.isBlank()) return null
        val firstNl = clean.indexOf('\n')
        return if (clean.startsWith("==== SLICE:") && firstNl > 0) {
            clean.substring(firstNl + 1)
        } else {
            clean
        }
    }

    fun applyPatchToRam(repo: String, path: String, patchBody: String) {
        if (!cachedRepo.equals(repo, ignoreCase = true)) return
        val curLines = files[path] ?: return
        var text = curLines.joinToString("\n")
        val blocks = patchBody.replace("\r\n", "\n").split("===" + "BLOCK" + "===")
        var changed = false
        for (blk in blocks) {
            val parts = blk.split("===" + "SPLIT" + "===")
            if (parts.size != 2) continue
            val oldSeg = parts[0].trim('\n')
            val newSeg = parts[1].trim('\n')
            if (oldSeg.isNotEmpty() && text.contains(oldSeg)) {
                text = text.replaceFirst(oldSeg, newSeg)
                changed = true
            }
        }
        if (changed) {
            files[path] = text.split("\n")
            Log.d(TAG, "RAM mirror updated in-place: $path (${files[path]?.size}L)")
        } else {
            bgPool.execute {
                val fresh = fetchSingleFile(repo, path, tryGhRaw = true)
                if (fresh != null) {
                    files[path] = fresh.replace("\r\n", "\n").replace("\r", "\n").split("\n")
                }
            }
        }
    }

    fun localSliceSpecs(repo: String, specs: List<String>): String? {
        if (!cachedRepo.equals(repo, ignoreCase = true)) {
            if (repo.equals("FFTBOT", ignoreCase = true)) return null
            files.clear()
            cachedRepo = repo
        }
        val specRe = Regex("""^(.+):(\d+)-(\d+)$""")
        val sb = StringBuilder()
        for (sp in specs) {
            val m = specRe.matchEntire(sp.trim()) ?: return null
            val path = m.groupValues[1].trim().removePrefix("/")
            var lines = files[path]
            if (lines == null && !repo.equals("FFTBOT", ignoreCase = true)) {
                val fetched = GitHubRepoEngine.fetchFileContent(repo = repo, path = path)
                if (fetched != null) {
                    lines = fetched.replace("\r\n", "\n").replace("\r", "\n").split("\n")
                    files[path] = lines
                }
            }
            if (lines == null) return null
            val total = lines.size
            if (total == 0) continue
            val lo = (m.groupValues[2].toIntOrNull() ?: 1).coerceIn(1, total)
            val hi = (m.groupValues[3].toIntOrNull() ?: lo).coerceIn(lo, total)
            sb.append("==== SLICE: ").append(path)
                .append(" (L").append(lo).append("-L").append(hi)
                .append(" / ").append(total).append("L, ram-cache) ====\n")
            sb.append(lines.subList(lo - 1, hi).joinToString("\n")).append("\n\n")
        }
        return sb.toString().trim().take(28000).ifBlank { null }
    }

    fun isHydrated(repo: String): Boolean = cachedRepo.equals(repo, ignoreCase = true) && files.isNotEmpty()

    fun localAutoSlice(repo: String, prompt: String): String? {
        if (!cachedRepo.equals(repo, ignoreCase = true) || files.isEmpty()) return null

        val lowPrompt = prompt.lowercase()
        val stop = setOf(
            "the", "and", "for", "with", "this", "that", "from", "into", "make", "change", "update",
            "please", "want", "need", "add", "fix", "remove", "button", "color", "text", "show", "hide",
            "light", "dark", "purple", "green", "blue", "white", "black", "red", "yellow"
        )
        val keywords = Regex("[A-Za-z0-9_./-]{3,}").findAll(prompt)
            .map { it.value.lowercase() }
            .filter { it !in stop }
            .distinct()
            .take(4)
            .toMutableList()

        if (repo.equals("FFTBOT", ignoreCase = true)) {
            if (lowPrompt.contains("chart") || lowPrompt.contains("tick")) {
                keywords.add(0, "tcwrap")
                keywords.add(1, "pc = {")
            }
            if (lowPrompt.contains("background") && lowPrompt.contains("chart")) {
                keywords.add(0, "var pc =")
            }
            if (lowPrompt.contains("ladder") || lowPrompt.contains("martingale")) {
                keywords.add(0, "mgsheet")
            }
        }

        val skipRootIndex = files.containsKey("public/index.html") && !lowPrompt.contains("root index.html")
        val orderedPaths = files.keys.sortedBy { p ->
            when {
                p == "public/index.html" -> 0
                p == "index.html" && !skipRootIndex -> 0
                p.endsWith("MainActivity.kt") || p == "autotrade.js" -> 1
                p.startsWith("src/") || p.endsWith(".kt") -> 2
                p == "settings.js" || p == "engine.js" || p == "server.js" || p == "app.py" -> 3
                p == "index.html" -> 9
                else -> 5
            }
        }.filterNot { it == "package-lock.json" || it == ".gitignore" || (skipRootIndex && it == "index.html") }

        val rawSpecs = mutableListOf<String>()

        for (kw in keywords) {
            if (kw.contains(".") && !kw.startsWith(".")) {
                val matched = orderedPaths.firstOrNull { it.equals(kw, true) || it.endsWith("/$kw", true) }
                if (matched != null) rawSpecs.add("$matched:1-120")
            }
        }

        if (rawSpecs.size < 2) {
            for (kw in keywords.take(4)) {
                var kwHits = 0
                for (p in orderedPaths) {
                    val lines = files[p] ?: continue
                    for (idx in lines.indices) {
                        if (lines[idx].lowercase().contains(kw)) {
                            val ln = idx + 1
                            rawSpecs.add("$p:${(ln - 16).coerceAtLeast(1)}-${(ln + 26).coerceAtMost(lines.size)}")
                            kwHits++
                            if (kwHits >= 2) break
                        }
                    }
                    if (kwHits >= 2 || rawSpecs.size >= 4) break
                }
                if (rawSpecs.size >= 4) break
            }
        }

        if (repo.equals("FFTBOT", ignoreCase = true)) {
            val styleRe = Regex("""\b(color|colour|bg|background|theme|dark|light|line|chart|pill|bar|css|style|border|text|font|purple|green|red|blue|white|black|yellow|cyan|amber|pink|orange)\b""")
            if (styleRe.containsMatchIn(lowPrompt)) {
                val htmlLines = files["public/index.html"]
                if (htmlLines != null) {
                    rawSpecs.add(0, "public/index.html:1-${minOf(45, htmlLines.size)}")
                    val lockIdx = htmlLines.indexOfFirst { it.contains("fft-5color-lock", ignoreCase = true) }
                    if (lockIdx >= 0) {
                        var endIdx = (lockIdx + 90).coerceAtMost(htmlLines.lastIndex)
                        for (j in lockIdx..minOf(lockIdx + 140, htmlLines.lastIndex)) {
                            if (htmlLines[j].contains("</style>", ignoreCase = true)) { endIdx = j; break }
                        }
                        rawSpecs.add(1, "public/index.html:${lockIdx + 1}-${endIdx + 1}")
                    }
                }
            }
        }
        if (rawSpecs.isEmpty() && orderedPaths.isNotEmpty()) {
            val lead = orderedPaths.first()
            val total = files[lead]?.size ?: 1
            rawSpecs.add("$lead:1-${minOf(140, total)}")
        }
        if (rawSpecs.isEmpty()) return null
        val merged = mergeSpecs(rawSpecs, maxCount = 5)
        return localSliceSpecs(repo, merged)?.take(18000)
    }

    private fun mergeSpecs(rawSpecs: List<String>, maxCount: Int): List<String> {
        val byFile = LinkedHashMap<String, MutableList<Pair<Int, Int>>>()
        val specRe = Regex("""^(.+):(\d+)-(\d+)$""")
        for (s in rawSpecs) {
            val m = specRe.matchEntire(s.trim()) ?: continue
            val path = m.groupValues[1].trim()
            val a = m.groupValues[2].toIntOrNull() ?: continue
            val b = m.groupValues[3].toIntOrNull() ?: continue
            val lo = minOf(a, b).coerceAtLeast(1)
            val hi = maxOf(a, b).coerceAtLeast(lo)
            byFile.getOrPut(path) { mutableListOf() }.add(lo to hi)
        }
        val out = mutableListOf<String>()
        for ((path, ranges) in byFile) {
            ranges.sortBy { it.first }
            var curLo = ranges[0].first
            var curHi = ranges[0].second
            for (i in 1 until ranges.size) {
                val (lo, hi) = ranges[i]
                if (lo <= curHi + 10) curHi = maxOf(curHi, hi)
                else {
                    out.add("$path:$curLo-$curHi")
                    curLo = lo; curHi = hi
                }
            }
            out.add("$path:$curLo-$curHi")
            if (out.size >= maxCount) break
        }
        return out.take(maxCount)
    }
}
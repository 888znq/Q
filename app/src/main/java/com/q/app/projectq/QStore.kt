package com.q.app.projectq

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

data class QAggregates(
    val done: Int,
    val total: Int,
    val percent: Int,
    val lines: Int,
    val bytes: Int,
    val nextSliceId: String?
)

data class QMasterInfo(
    val internalFile: File,
    val externalFile: File?,
    val sha256: String,
    val lines: Int,
    val bytes: Int,
    val text: String
)

object QStore {
    private fun rootDir(context: Context): File = File(context.filesDir, "projectq").apply { mkdirs() }
    private fun stateFile(context: Context): File = File(rootDir(context), "state.json")
    private fun slicesDir(context: Context): File = File(rootDir(context), "slices").apply { mkdirs() }
    private fun attemptsDir(context: Context): File = File(rootDir(context), "attempts").apply { mkdirs() }
    private fun masterDir(context: Context): File = File(rootDir(context), "master").apply { mkdirs() }

    fun overrideConstitutionFile(context: Context): File = File(rootDir(context), "Q.txt")
    fun sliceFile(context: Context, id: String): File = File(slicesDir(context), "$id.txt")
    fun masterFile(context: Context): File = File(masterDir(context), "Project_Q_Master_Prompt.txt")

    fun writeAtomic(target: File, content: String) {
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, "${target.name}.tmp")
        tmp.writeText(content, Charsets.UTF_8)
        if (!tmp.renameTo(target)) {
            if (target.exists()) target.delete()
            if (!tmp.renameTo(target)) {
                target.writeText(content, Charsets.UTF_8)
                tmp.delete()
            }
        }
    }

    fun writeConstitutionOverride(context: Context, rawText: String) {
        writeAtomic(overrideConstitutionFile(context), QCatalog.normalize(rawText))
    }

    fun loadState(context: Context, constitution: QConstitution): QState {
        val f = stateFile(context)
        if (!f.exists()) {
            return freshState(context, constitution)
        }
        val parsed = runCatching {
            val raw = f.readText(Charsets.UTF_8)
            parseStateJson(JSONObject(raw))
        }.onFailure { err ->
            Log.e(QConst.TAG, "Corrupt state.json, quarantining", err)
            val quarantine = File(rootDir(context), "state.json.corrupt-${System.currentTimeMillis()}")
            runCatching { f.renameTo(quarantine) }
        }.getOrNull()

        if (parsed == null) {
            return freshState(context, constitution)
        }
        val attachedPlan = QCatalog.attachSourceTexts(parsed.plan, constitution)
        parsed.plan.clear()
        parsed.plan.addAll(attachedPlan)
        return parsed
    }

    fun freshState(context: Context, constitution: QConstitution): QState {
        val plan = if (constitution.state == QConstitutionState.LOADED) {
            QCatalog.buildPlan(constitution).plan.toMutableList()
        } else {
            mutableListOf()
        }
        val slices = LinkedHashMap<String, QSliceRecord>()
        for (p in plan) {
            val existing = sliceFile(context, p.id)
            if (existing.exists() && existing.isFile) {
                val body = runCatching { existing.readText(Charsets.UTF_8) }.getOrNull().orEmpty()
                if (body.isNotEmpty()) {
                    val bytes = body.toByteArray(Charsets.UTF_8).size
                    val lines = countLines(body)
                    slices[p.id] = QSliceRecord(
                        status = QSliceStatus.DONE,
                        rev = 1,
                        lines = lines,
                        bytes = bytes,
                        sha256 = QCatalog.sha256(body),
                        summary = "",
                        acceptedAt = existing.lastModified()
                    )
                    continue
                }
            }
            slices[p.id] = QSliceRecord()
        }
        val st = QState(
            schema = 1,
            constSha = constitution.sha256,
            awaitingSliceId = null,
            dirtySync = mutableListOf(),
            plan = plan,
            slices = slices
        )
        if (plan.isNotEmpty()) {
            saveState(context, st)
        }
        return st
    }

    fun saveState(context: Context, state: QState) {
        val json = toStateJson(state)
        writeAtomic(stateFile(context), json.toString(2))
    }

    fun countLines(body: String): Int =
        if (body.isEmpty()) 0 else body.count { it == '\n' } + 1

    fun readSliceBody(context: Context, id: String): String {
        val f = sliceFile(context, id)
        return if (f.exists()) runCatching { f.readText(Charsets.UTF_8) }.getOrDefault("") else ""
    }

    fun readAllDoneBodies(context: Context, state: QState): Map<String, String> {
        val map = LinkedHashMap<String, String>()
        for (p in state.plan) {
            val rec = state.slices[p.id] ?: continue
            if (rec.status == QSliceStatus.DONE) {
                val body = readSliceBody(context, p.id)
                if (body.isNotEmpty()) map[p.id] = body
            }
        }
        return map
    }

    fun saveRejectedAttempt(context: Context, sliceId: String, raw: String) {
        val dir = attemptsDir(context)
        val prefix = "${sliceId}_"
        val existing = dir.listFiles { f ->
            f.isFile && f.name.startsWith(prefix) && f.name.endsWith(".txt")
        }.orEmpty()
        var maxIdx = 0
        val numbered = existing.mapNotNull { file ->
            val num = file.name.removePrefix(prefix).removeSuffix(".txt").toIntOrNull()
            if (num != null) {
                if (num > maxIdx) maxIdx = num
                num to file
            } else null
        }.sortedBy { it.first }

        val nextFile = File(dir, "${sliceId}_${maxIdx + 1}.txt")
        writeAtomic(nextFile, raw)

        val all = numbered + ((maxIdx + 1) to nextFile)
        if (all.size > QConst.ATTEMPTS_KEEP) {
            val toDelete = all.take(all.size - QConst.ATTEMPTS_KEEP)
            for ((_, file) in toDelete) {
                runCatching { file.delete() }
            }
        }
    }

    fun readLastRejectedAttempt(context: Context, sliceId: String): String? {
        val dir = attemptsDir(context)
        val prefix = "${sliceId}_"
        val latest = dir.listFiles { f ->
            f.isFile && f.name.startsWith(prefix) && f.name.endsWith(".txt")
        }.orEmpty().mapNotNull { file ->
            val num = file.name.removePrefix(prefix).removeSuffix(".txt").toIntOrNull()
            if (num != null) num to file else null
        }.maxByOrNull { it.first }?.second ?: return null
        return runCatching { latest.readText(Charsets.UTF_8) }.getOrNull()
    }

    fun acceptSlice(
        context: Context,
        state: QState,
        sliceId: String,
        body: String,
        footer: QFooter?,
        overrideUsed: Boolean,
        overriddenCodes: List<String>
    ): QMasterInfo {
        // 1. Write slice body
        writeAtomic(sliceFile(context, sliceId), body)
        // 2. Compute bytes, lines, sha256
        val bytes = body.toByteArray(Charsets.UTF_8).size
        val lines = countLines(body)
        val sha = QCatalog.sha256(body)
        // 3. Update slice record
        val prev = state.slices[sliceId] ?: QSliceRecord()
        val rec = QSliceRecord(
            status = QSliceStatus.DONE,
            rev = prev.rev + 1,
            lines = lines,
            bytes = bytes,
            sha256 = sha,
            summary = footer?.summary ?: prev.summary,
            defines = footer?.defines ?: prev.defines,
            acceptedAt = System.currentTimeMillis(),
            syncedAt = 0L,
            overrideUsed = overrideUsed,
            overriddenCodes = overriddenCodes,
            lastFailCodes = emptyList()
        )
        state.slices[sliceId] = rec
        if (!state.dirtySync.contains(sliceId)) {
            state.dirtySync.add(sliceId)
        }
        // 4. Clear awaitingSliceId and persist state
        val updated = state.copy(awaitingSliceId = null)
        saveState(context, updated)
        // 5. Rebuild master
        return rebuildMaster(context, updated, writeExternal = false)
    }

    fun recordRejection(
        context: Context,
        state: QState,
        sliceId: String,
        raw: String,
        failCodes: List<String>
    ) {
        saveRejectedAttempt(context, sliceId, raw)
        val prev = state.slices[sliceId] ?: QSliceRecord()
        val newStatus = if (prev.status == QSliceStatus.DONE) QSliceStatus.DONE else QSliceStatus.FAILED
        state.slices[sliceId] = prev.copy(status = newStatus, lastFailCodes = failCodes)
        saveState(context, state)
    }

    fun resetAllLocal(context: Context, constitution: QConstitution): QState {
        runCatching { stateFile(context).delete() }
        slicesDir(context).listFiles()?.forEach { runCatching { it.delete() } }
        attemptsDir(context).listFiles()?.forEach { runCatching { it.delete() } }
        masterDir(context).listFiles()?.forEach { runCatching { it.delete() } }
        return freshState(context, constitution)
    }

    fun aggregates(state: QState): QAggregates {
        val total = state.plan.size
        var done = 0
        var lines = 0
        var bytes = 0
        var nextId: String? = null
        for (p in state.plan) {
            val rec = state.slices[p.id]
            if (rec != null && rec.status == QSliceStatus.DONE) {
                done++
                lines += rec.lines
                bytes += rec.bytes
            } else if (nextId == null) {
                nextId = p.id
            }
        }
        val pct = if (total == 0) 0 else (done * 100) / total
        return QAggregates(done, total, pct, lines, bytes, nextId)
    }

    fun nextSliceId(state: QState): String? = aggregates(state).nextSliceId

    fun rebuildMaster(context: Context, state: QState, writeExternal: Boolean): QMasterInfo {
        val agg = aggregates(state)
        val isoFmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        val nowIso = isoFmt.format(Date())
        val sb = StringBuilder()
        sb.append("# PROJECT Q v4.0 — MASTER CODE-BUILDER PROMPT (ASSEMBLED)\n")
        sb.append("# constitution sha256: ").append(state.constSha)
            .append(" slices: ").append(agg.done).append('/').append(agg.total)
            .append(" generated: ").append(nowIso).append('\n')
        sb.append("# total lines: ").append(agg.lines)
            .append(" total bytes: ").append(agg.bytes).append('\n')
        for (p in state.plan) {
            val rec = state.slices[p.id]
            if (rec != null && rec.status == QSliceStatus.DONE) {
                sb.append("# index: ").append(p.id)
                    .append(" sha ").append(rec.sha256.take(8))
                    .append(" rev ").append(rec.rev)
                    .append(" (").append(rec.lines).append("L, ").append(rec.bytes).append("B)\n")
            }
        }
        sb.append('\n')
        for (p in state.plan) {
            val rec = state.slices[p.id]
            if (rec != null && rec.status == QSliceStatus.DONE) {
                val body = readSliceBody(context, p.id)
                sb.append("<!-- Q-SLICE ").append(p.id)
                    .append(" rev ").append(rec.rev)
                    .append(" sha256=").append(rec.sha256).append(" -->\n")
                sb.append(body).append("\n\n")
            } else {
                sb.append("<!-- Q-SLICE ").append(p.id).append(" PENDING -->\n\n")
            }
        }
        val text = sb.toString()
        val internal = masterFile(context)
        writeAtomic(internal, text)

        var extFile: File? = null
        if (writeExternal) {
            extFile = runCatching {
                val base = context.getExternalFilesDir(null) ?: return@runCatching null
                val dir = File(base, "ProjectQ").apply { mkdirs() }
                val out = File(dir, "Project_Q_Master_Prompt.txt")
                writeAtomic(out, text)
                out
            }.getOrNull()
        }
        return QMasterInfo(
            internalFile = internal,
            externalFile = extFile,
            sha256 = QCatalog.sha256(text),
            lines = countLines(text),
            bytes = text.toByteArray(Charsets.UTF_8).size,
            text = text
        )
    }

    fun splitMasterForCopy(masterText: String): List<String> {
        if (masterText.length <= QConst.MASTER_COPY_CHUNK) return listOf(masterText)
        val marker = "<!-- Q-SLICE "
        val sections = ArrayList<String>()
        var pos = 0
        while (pos < masterText.length) {
            val next = masterText.indexOf(marker, pos + marker.length)
            if (next < 0) {
                sections.add(masterText.substring(pos))
                break
            } else {
                sections.add(masterText.substring(pos, next))
                pos = next
            }
        }
        val chunks = ArrayList<String>()
        val cur = StringBuilder()
        for (sec in sections) {
            if (cur.isNotEmpty() && cur.length + sec.length > QConst.MASTER_COPY_CHUNK) {
                chunks.add(cur.toString())
                cur.setLength(0)
            }
            if (sec.length > QConst.MASTER_COPY_CHUNK) {
                var sPos = 0
                while (sPos < sec.length) {
                    val end = (sPos + QConst.MASTER_COPY_CHUNK).coerceAtMost(sec.length)
                    chunks.add(sec.substring(sPos, end))
                    sPos = end
                }
            } else {
                cur.append(sec)
            }
        }
        if (cur.isNotEmpty()) chunks.add(cur.toString())
        return chunks
    }

    fun formatKb(bytes: Int): String =
        String.format(Locale.US, "%.1f KB", bytes / 1024.0)

    fun formatInt(n: Int): String =
        String.format(Locale.US, "%,d", n)

    private fun toStateJson(state: QState): JSONObject {
        val root = JSONObject()
        root.put("schema", state.schema)
        root.put("constSha", state.constSha)
        root.put("awaitingSliceId", state.awaitingSliceId ?: JSONObject.NULL)
        val dirtyArr = JSONArray()
        for (d in state.dirtySync) dirtyArr.put(d)
        root.put("dirtySync", dirtyArr)

        val planArr = JSONArray()
        for (p in state.plan) {
            val o = JSONObject()
            o.put("id", p.id)
            o.put("baseId", p.baseId)
            o.put("order", p.order)
            o.put("title", p.title)
            o.put("srcStart", p.srcStart)
            o.put("srcEnd", p.srcEnd)
            o.put("srcSha", p.srcSha)
            o.put("sourceEmpty", p.sourceEmpty)
            o.put("isFirstPart", p.isFirstPart)
            o.put("invIds", JSONArray(p.invIds))
            o.put("banIds", JSONArray(p.banIds))
            o.put("lineRanges", JSONArray(p.lineRanges))
            planArr.put(o)
        }
        root.put("plan", planArr)

        val slicesObj = JSONObject()
        for ((id, rec) in state.slices) {
            val s = JSONObject()
            s.put("status", rec.status.name)
            s.put("rev", rec.rev)
            s.put("lines", rec.lines)
            s.put("bytes", rec.bytes)
            s.put("sha256", rec.sha256)
            s.put("summary", rec.summary)
            s.put("defines", JSONArray(rec.defines))
            s.put("acceptedAt", rec.acceptedAt)
            s.put("syncedAt", rec.syncedAt)
            s.put("overrideUsed", rec.overrideUsed)
            s.put("overriddenCodes", JSONArray(rec.overriddenCodes))
            s.put("lastFailCodes", JSONArray(rec.lastFailCodes))
            slicesObj.put(id, s)
        }
        root.put("slices", slicesObj)
        return root
    }

    private fun parseStateJson(root: JSONObject): QState {
        val schema = root.optInt("schema", 1)
        val constSha = root.optString("constSha", "")
        val awaiting = if (root.isNull("awaitingSliceId")) null else root.optString("awaitingSliceId", "").ifBlank { null }
        val dirty = jsonStringList(root.optJSONArray("dirtySync")).toMutableList()

        val plan = mutableListOf<QPlanSlice>()
        val planArr = root.optJSONArray("plan")
        if (planArr != null) {
            for (i in 0 until planArr.length()) {
                val o = planArr.optJSONObject(i) ?: continue
                val id = o.optString("id", "")
                if (id.isBlank()) continue
                val baseId = o.optString("baseId", QCatalog.baseIdOf(id))
                plan.add(
                    QPlanSlice(
                        id = id,
                        baseId = baseId,
                        order = o.optInt("order", i + 1),
                        title = o.optString("title", id),
                        srcStart = o.optInt("srcStart", 0),
                        srcEnd = o.optInt("srcEnd", 0),
                        lineRanges = jsonStringList(o.optJSONArray("lineRanges")),
                        srcSha = o.optString("srcSha", ""),
                        sourceEmpty = o.optBoolean("sourceEmpty", false),
                        invIds = jsonStringList(o.optJSONArray("invIds")),
                        banIds = jsonStringList(o.optJSONArray("banIds")),
                        sourceText = "",
                        isFirstPart = o.optBoolean("isFirstPart", id == baseId || id.endsWith("a"))
                    )
                )
            }
        }

        val slices = LinkedHashMap<String, QSliceRecord>()
        val slicesObj = root.optJSONObject("slices")
        if (slicesObj != null) {
            val keys = slicesObj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val s = slicesObj.optJSONObject(k) ?: continue
                val st = runCatching { QSliceStatus.valueOf(s.optString("status", "PENDING")) }
                    .getOrDefault(QSliceStatus.PENDING)
                slices[k] = QSliceRecord(
                    status = st,
                    rev = s.optInt("rev", 0),
                    lines = s.optInt("lines", 0),
                    bytes = s.optInt("bytes", 0),
                    sha256 = s.optString("sha256", ""),
                    summary = s.optString("summary", ""),
                    defines = jsonStringList(s.optJSONArray("defines")),
                    acceptedAt = s.optLong("acceptedAt", 0L),
                    syncedAt = s.optLong("syncedAt", 0L),
                    overrideUsed = s.optBoolean("overrideUsed", false),
                    overriddenCodes = jsonStringList(s.optJSONArray("overriddenCodes")),
                    lastFailCodes = jsonStringList(s.optJSONArray("lastFailCodes"))
                )
            }
        }
        return QState(schema, constSha, awaiting, dirty, plan, slices)
    }

    private fun jsonStringList(arr: JSONArray?): List<String> {
        if (arr == null) return emptyList()
        val out = ArrayList<String>(arr.length())
        for (i in 0 until arr.length()) {
            val v = arr.optString(i, "")
            if (v.isNotEmpty()) out.add(v)
        }
        return out
    }
}

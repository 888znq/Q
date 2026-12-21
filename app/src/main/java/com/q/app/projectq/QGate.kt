package com.q.app.projectq

import org.json.JSONObject
import java.util.Locale
import kotlin.math.ceil

data class QCheck(
    val code: String,
    val message: String,
    val overridable: Boolean = true,
    val detail: String = ""
)

data class QFooter(
    val id: String,
    val summary: String,
    val defines: List<String>,
    val invRefs: List<String>,
    val tagsUsed: List<String>
)

data class QGateResult(
    val passed: Boolean,
    val failures: List<QCheck>,
    val warnings: List<QCheck>,
    val body: String?,
    val footer: QFooter?
)

data class QPacketResult(
    val packet: String,
    val rev: Int,
    val compactionLevel: Int,
    val exceedsLimit: Boolean
)

object QGate {
    private val BEGIN_MARKER_RE = Regex("""<<<Q-SLICE-BEGIN\s+id=(\S+)\s+rev=(\d+)>>>""")
    private val END_MARKER_RE = Regex("""<<<Q-SLICE-END\s+id=(\S+)>>>""")
    private val DEFINE_RE = Regex("""^[A-Za-z_][A-Za-z0-9_.\-]*=.+$""")
    private val FENCE_LINE_RE = Regex("""^\s*```.*$""")
    private val ANY_TAG_RE = Regex("""\[[A-Z][A-Z0-9_\-]{2,}\]""")
    private val BRACKET_TAG_RE = Regex("""\[[A-Z][A-Z0-9_\- ]{2,28}\]""")
    private val RULE_LINE_ALLOW_RE =
        Regex("""(?i)\b(ban|banned|forbid|forbidden|prohibit|prohibited|never|must not|no)\b""")

    private val PLACEHOLDER_PATTERNS: List<Regex> = listOf(
        Regex("""(?i)\b(TODO|TBD|FIXME|XXX)\b"""),
        Regex("""(?i)\betc\."""),
        Regex("""(?i)same as above"""),
        Regex("""(?i)rest of (the )?(slice|section|file)"""),
        Regex("""(?i)\[(insert|placeholder|your)[^\]]*\]"""),
        Regex("""(?i)lorem ipsum"""),
        Regex("""(?i)<placeholder>"""),
        Regex("""^\s*(\.\.\.|…)\s*$""")
    )

    fun buildPacket(
        slice: QPlanSlice,
        state: QState,
        constitution: QConstitution
    ): QPacketResult {
        val base = QCatalog.baseSliceFor(slice.id)
        val rev = (state.slices[slice.id]?.rev ?: 0) + 1
        val startLevel = if (base.synthetic) 2 else 0

        var chosenLevel = startLevel
        var chosenPacket = ""
        for (level in startLevel..2) {
            val pkt = renderPacket(slice, base, rev, state, constitution, level)
            chosenLevel = level
            chosenPacket = pkt
            if (pkt.length <= QConst.PACKET_MAX_CHARS) {
                return QPacketResult(pkt, rev, level, false)
            }
        }
        return QPacketResult(chosenPacket, rev, chosenLevel, chosenPacket.length > QConst.PACKET_MAX_CHARS)
    }

    private fun renderPacket(
        slice: QPlanSlice,
        base: QBaseSlice,
        rev: Int,
        state: QState,
        constitution: QConstitution,
        level: Int
    ): String {
        val vocabLine = if (constitution.tagVocabulary.isNotEmpty()) {
            constitution.tagVocabulary.joinToString(" ")
        } else {
            "use the tag set defined in the Epistemic Truth Tags section"
        }

        val doneSlices = state.plan.filter { p ->
            p.id != slice.id && state.slices[p.id]?.status == QSliceStatus.DONE
        }
        val completedLines = StringBuilder()
        if (doneSlices.isEmpty()) {
            completedLines.append("(none yet)\n")
        } else {
            val totalDone = doneSlices.size
            for (idx in doneSlices.indices) {
                val p = doneSlices[idx]
                val rec = state.slices[p.id] ?: continue
                val isRecent = idx >= totalDone - 3
                val shortSha = rec.sha256.take(8)
                when (level) {
                    0 -> {
                        val maxLen = if (isRecent) 500 else 160
                        val sum = compactText(rec.summary, maxLen)
                        completedLines.append(p.id).append(" · ").append(p.title)
                            .append(" · ").append(QStore.formatInt(rec.bytes)).append(" B · sha ")
                            .append(shortSha).append(": ").append(sum).append('\n')
                    }
                    1 -> {
                        val sum = compactText(rec.summary, 160)
                        completedLines.append(p.id).append(" · ").append(p.title)
                            .append(" · ").append(QStore.formatInt(rec.bytes)).append(" B · sha ")
                            .append(shortSha).append(": ").append(sum).append('\n')
                    }
                    else -> {
                        val sum = compactText(rec.summary, 40)
                        val line = "${p.id} ${p.title}: $sum".take(80)
                        completedLines.append(line).append('\n')
                    }
                }
            }
        }

        val definesText = buildDefinesSoFar(doneSlices, state)
        val reqConceptLabels = if (slice.isFirstPart) {
            base.requiredConcepts.map { it.first }
        } else {
            emptyList()
        }
        val reqIds = ArrayList<String>()
        if (!slice.sourceEmpty) {
            reqIds.addAll(slice.invIds)
            reqIds.addAll(slice.banIds)
        }
        if (base.synthetic) {
            for (p in state.plan) {
                if (p.id != slice.id) reqIds.add(p.id)
            }
        }

        val deliverables = base.deliverables.replace("{id}", slice.id)
        val sampleTag = constitution.tagVocabulary.firstOrNull() ?: "[VERIFIED-SPEC]"
        val sampleInv = slice.invIds.firstOrNull() ?: "Q-INV-01"

        val sb = StringBuilder()
        sb.append("[[Q-PACKET-v1]]\n")
        sb.append("### PROJECT Q v4.0 · META-PROMPT BUILDER · SLICE ")
            .append(slice.id).append(" (").append(slice.order).append('/').append(state.plan.size)
            .append(") · rev ").append(rev).append('\n')
        sb.append("ROLE: You write ONE slice of the Project Q v4.0 Master Code-Builder Prompt. Output only the slice in the required format. No preamble, no commentary.\n")
        sb.append("HARD RULES:\n")
        sb.append("1. No TODO, TBD, FIXME, XXX, \"etc.\", \"same as above\", \"[insert ...]\" or any placeholder.\n")
        sb.append("2. Do not repeat or contradict COMPLETED SLICES. Reference them by id.\n")
        sb.append("3. Tag every normative statement with an Epistemic Truth Tag from TAG VOCABULARY.\n")
        sb.append("4. Cover every REQUIRED CONCEPT and REQUIRED ID.\n")
        sb.append("5. Do not define a NAME that appears in DEFINED SO FAR with a different value.\n")
        sb.append("TAG VOCABULARY: ").append(vocabLine).append('\n')
        sb.append("COMPLETED SLICES (rolling summaries):\n")
        sb.append(completedLines)
        sb.append("DEFINED SO FAR: ").append(definesText.ifBlank { "(none)" }).append('\n')
        sb.append("THIS SLICE: ").append(slice.id).append(" · ").append(slice.title).append('\n')
        if (reqConceptLabels.isNotEmpty()) {
            sb.append("REQUIRED CONCEPTS: ").append(reqConceptLabels.joinToString(", ")).append('\n')
        }
        if (reqIds.isNotEmpty()) {
            sb.append("REQUIRED IDS: ").append(reqIds.joinToString(", ")).append('\n')
        }
        sb.append("DELIVERABLES: ").append(deliverables).append('\n')
        if (base.synthetic) {
            sb.append("SOURCE CONSTITUTION EXCERPT (Q.txt): synthetic assembly slice — write the master header, the ordered slice index, the cross-slice consistency checklist, and the final self-audit against every invariant and ban.\n")
        } else if (slice.sourceEmpty) {
            sb.append(QConst.EMPTY_SOURCE_NOTICE).append('\n')
        } else {
            sb.append("SOURCE CONSTITUTION EXCERPT (Q.txt):\n")
            sb.append("<<<SOURCE\n")
            sb.append(slice.sourceText).append('\n')
            sb.append("SOURCE>>>\n")
        }
        sb.append("OUTPUT FORMAT (exact):\n")
        sb.append("<<<Q-SLICE-BEGIN id=").append(slice.id).append(" rev=").append(rev).append(">>>\n")
        sb.append("...slice body...\n")
        sb.append("<<<Q-SLICE-END id=").append(slice.id).append(">>>\n")
        sb.append("Q-FOOTER {\"id\":\"").append(slice.id)
            .append("\",\"summary\":\"<40-500 chars>\",\"defines\":[\"NAME=value\"],\"inv_refs\":[\"")
            .append(sampleInv).append("\"],\"tags_used\":[\"").append(sampleTag).append("\"]}\n")
        sb.append("[[/Q-PACKET-v1]]")
        return sb.toString()
    }

    private fun buildDefinesSoFar(doneSlices: List<QPlanSlice>, state: QState): String {
        val items = ArrayList<String>()
        for (p in doneSlices) {
            val rec = state.slices[p.id] ?: continue
            items.addAll(rec.defines)
        }
        if (items.isEmpty()) return ""
        val kept = ArrayDeque<String>()
        var total = 0
        for (i in items.size - 1 downTo 0) {
            val d = items[i]
            val addLen = d.length + if (kept.isEmpty()) 0 else 2
            if (total + addLen > 4000) break
            kept.addFirst(d)
            total += addLen
        }
        return kept.joinToString("; ")
    }

    private fun compactText(s: String, maxChars: Int): String {
        val clean = s.replace('\n', ' ').trim()
        if (clean.isEmpty()) return "(no summary)"
        return if (clean.length <= maxChars) clean else clean.take(maxChars - 1).trimEnd() + "…"
    }

    fun validate(
        raw: String,
        slice: QPlanSlice,
        state: QState,
        constitution: QConstitution,
        doneBodies: Map<String, String>,
        lastRejectedRaw: String?
    ): QGateResult {
        val failures = ArrayList<QCheck>()
        val warnings = ArrayList<QCheck>()
        val trimmed = raw.replace("\r\n", "\n").replace('\r', '\n').trim()

        // G01: Empty (hard, not overridable, short-circuit)
        if (trimmed.length < 100) {
            failures.add(QCheck("G01", "EMPTY", overridable = false, detail = "length=${trimmed.length} (<100)"))
            return QGateResult(false, failures, warnings, null, null)
        }

        // G03: Outgoing prompt pasted (hard, not overridable, short-circuit)
        if (trimmed.contains("[[Q-PACKET-v1]]") ||
            trimmed.contains("### PROJECT Q v4.0 · META-PROMPT BUILDER") ||
            trimmed.contains("<<<SOURCE")
        ) {
            failures.add(
                QCheck(
                    "G03",
                    "OUTGOING PROMPT PASTED — copy Gemini's reply, not the prompt",
                    overridable = false
                )
            )
            return QGateResult(false, failures, warnings, null, null)
        }

        // G04: Markers
        val beginMatch = BEGIN_MARKER_RE.find(trimmed)
        val endMatch = END_MARKER_RE.find(trimmed)
        var body: String? = null
        var afterEndText = ""
        if (beginMatch == null || endMatch == null || endMatch.range.first <= beginMatch.range.last) {
            failures.add(QCheck("G04", "NO MARKERS / TRUNCATED", overridable = true))
        } else {
            val beginId = beginMatch.groupValues[1]
            val endId = endMatch.groupValues[1]
            if (beginId != endId) {
                failures.add(QCheck("G04", "MARKER MISMATCH", overridable = true, detail = "$beginId != $endId"))
            } else if (beginId != slice.id) {
                failures.add(
                    QCheck(
                        "G04",
                        "WRONG SLICE: got $beginId, expected ${slice.id}",
                        overridable = false
                    )
                )
            }
            body = trimmed.substring(beginMatch.range.last + 1, endMatch.range.first).trim()
            val beforeText = trimmed.substring(0, beginMatch.range.first)
            afterEndText = trimmed.substring(endMatch.range.last + 1)

            val nonFenceBefore = beforeText.split('\n').any { it.isNotBlank() && !FENCE_LINE_RE.matches(it) }
            val afterLines = afterEndText.split('\n').filter { it.isNotBlank() && !FENCE_LINE_RE.matches(it) }
            val extraAfter = afterLines.count { !it.trim().startsWith("Q-FOOTER") } > 0
            if (nonFenceBefore || extraAfter) {
                warnings.add(QCheck("G04", "PREAMBLE — extra text outside markers", overridable = true))
            }
        }

        // G05: Footer
        var parsedFooter: QFooter? = null
        val footerCandidateLines = (if (endMatch != null) afterEndText else trimmed)
            .split('\n')
            .map { it.trim() }
            .filter { it.isNotEmpty() && !FENCE_LINE_RE.matches(it) }
        val lastLine = footerCandidateLines.lastOrNull()
        if (lastLine == null || !lastLine.startsWith("Q-FOOTER")) {
            failures.add(QCheck("G05", "BAD FOOTER — missing Q-FOOTER line", overridable = true))
        } else {
            val jsonPart = lastLine.removePrefix("Q-FOOTER").trim()
            val footerErr = parseFooter(jsonPart, slice.id)
            if (footerErr.second != null) {
                failures.add(QCheck("G05", "BAD FOOTER — ${footerErr.second}", overridable = true))
            } else {
                parsedFooter = footerErr.first
            }
        }

        val checkBody = body
        if (checkBody != null) {
            // G02: Length
            val minLen = if (QCatalog.isShortMinSlice(slice.id)) QConst.RESULT_MIN_CHARS_SHORT else QConst.RESULT_MIN_CHARS
            if (checkBody.length > QConst.RESULT_MAX_CHARS) {
                failures.add(
                    QCheck("G02", "TOO LONG (${checkBody.length} > ${QConst.RESULT_MAX_CHARS})", overridable = true)
                )
            } else if (checkBody.length < minLen) {
                failures.add(
                    QCheck("G02", "TOO SHORT (${checkBody.length} < $minLen)", overridable = true)
                )
            }

            val base = QCatalog.baseSliceFor(slice.id)

            // G06: Placeholder scan
            val bodyLines = checkBody.split('\n')
            val phHits = ArrayList<String>()
            for (i in bodyLines.indices) {
                val line = bodyLines[i]
                if (base.placeholderWordsAllowedInRuleLines && RULE_LINE_ALLOW_RE.containsMatchIn(line)) {
                    continue
                }
                val hit = PLACEHOLDER_PATTERNS.any { it.containsMatchIn(line) }
                if (hit) {
                    phHits.add("line ${i + 1}: \"${line.trim().take(80)}\"")
                }
            }
            if (phHits.isNotEmpty()) {
                failures.add(
                    QCheck(
                        "G06",
                        "PLACEHOLDERS FOUND (${phHits.size}): ${phHits.take(4).joinToString("; ")}",
                        overridable = true,
                        detail = phHits.joinToString("\n")
                    )
                )
            }

            // G07: Epistemic tags
            val vocab = constitution.tagVocabulary
            val needed = ceil(checkBody.length / 2000.0).toInt().coerceIn(2, 12)
            var tagCount = 0
            if (vocab.isNotEmpty()) {
                for (tok in vocab) {
                    var pos = 0
                    while (true) {
                        val idx = checkBody.indexOf(tok, pos)
                        if (idx < 0) break
                        tagCount++
                        pos = idx + tok.length
                    }
                }
                val vocabSet = vocab.toSet()
                val unknown = BRACKET_TAG_RE.findAll(checkBody)
                    .map { it.value }
                    .filter { !vocabSet.contains(it) }
                    .distinct()
                    .take(6)
                    .toList()
                if (unknown.isNotEmpty()) {
                    warnings.add(QCheck("G07", "UNKNOWN_TAG: ${unknown.joinToString(", ")}", overridable = true))
                }
            } else {
                tagCount = ANY_TAG_RE.findAll(checkBody).count()
            }
            if (tagCount < needed) {
                failures.add(QCheck("G07", "TAGS MISSING ($tagCount/$needed)", overridable = true))
            }

            // G08: Required concepts & dynamic IDs
            val missing = ArrayList<String>()
            if (slice.isFirstPart) {
                for ((label, rx) in base.requiredConcepts) {
                    if (!rx.containsMatchIn(checkBody)) missing.add(label)
                }
            }
            if (base.synthetic) {
                for (p in state.plan) {
                    if (p.id == slice.id) continue
                    val idRx = Regex("""(?i)\b${Regex.escape(p.id)}\b""")
                    if (!idRx.containsMatchIn(checkBody)) missing.add(p.id)
                }
            } else if (!slice.sourceEmpty) {
                for (inv in slice.invIds) {
                    if (!checkBody.contains(inv, ignoreCase = true)) missing.add(inv)
                }
                for (ban in slice.banIds) {
                    if (!matchesBanId(checkBody, ban)) missing.add(ban)
                }
            }
            if (missing.isNotEmpty()) {
                failures.add(
                    QCheck("G08", "MISSING CONCEPTS/IDS: ${missing.joinToString(", ")}", overridable = true)
                )
            }

            // G09: Duplicates
            val normCur = normalizeForDup(checkBody)
            val curHash = QCatalog.sha256(normCur)
            val curShingles = fiveWordShingles(normCur)
            var dupFound = false
            for ((otherId, otherBody) in doneBodies) {
                if (otherId == slice.id) continue
                val normOther = normalizeForDup(otherBody)
                if (QCatalog.sha256(normOther) == curHash) {
                    failures.add(QCheck("G09", "DUPLICATE_EXACT of $otherId", overridable = true))
                    dupFound = true
                    break
                }
                val sim = jaccard(curShingles, fiveWordShingles(normOther))
                if (sim >= 0.60) {
                    failures.add(
                        QCheck(
                            "G09",
                            String.format(Locale.US, "DUPLICATE of %s (%.2f)", otherId, sim),
                            overridable = true
                        )
                    )
                    dupFound = true
                    break
                }
            }
            if (!dupFound && !lastRejectedRaw.isNullOrBlank()) {
                val prevBody = extractBodyIfAny(lastRejectedRaw) ?: lastRejectedRaw
                val normPrev = normalizeForDup(prevBody)
                val samePrev = QCatalog.sha256(normPrev) == curHash ||
                    jaccard(curShingles, fiveWordShingles(normPrev)) >= 0.95
                if (samePrev) {
                    failures.add(QCheck("G09", "SAME AS LAST FAILED ATTEMPT", overridable = true))
                }
            }

            // G11: Balanced code fences
            val fenceCount = bodyLines.count { FENCE_LINE_RE.matches(it) }
            if (fenceCount % 2 != 0) {
                failures.add(QCheck("G11", "UNBALANCED CODE FENCE (truncated?)", overridable = true))
            }
        }

        // G10 & G12: Footer defines conflicts & unknown inv_refs
        if (parsedFooter != null) {
            val doneDefines = LinkedHashMap<String, Pair<String, String>>()
            for (p in state.plan) {
                if (p.id == slice.id) continue
                val rec = state.slices[p.id] ?: continue
                if (rec.status != QSliceStatus.DONE) continue
                for (d in rec.defines) {
                    val eq = d.indexOf('=')
                    if (eq > 0) {
                        val k = d.substring(0, eq).trim()
                        val v = d.substring(eq + 1).trim()
                        doneDefines[k] = p.id to v
                    }
                }
            }
            for (d in parsedFooter.defines) {
                val eq = d.indexOf('=')
                if (eq > 0) {
                    val k = d.substring(0, eq).trim()
                    val v = d.substring(eq + 1).trim()
                    val existing = doneDefines[k]
                    if (existing != null && existing.second != v) {
                        failures.add(
                            QCheck(
                                "G10",
                                "CONFLICT $k: ${existing.first} says ${existing.second}, this says $v",
                                overridable = true
                            )
                        )
                    }
                }
            }
            if (constitution.allInvIds.isNotEmpty()) {
                val unknownInvs = parsedFooter.invRefs
                    .map { it.uppercase(Locale.US) }
                    .filter { !constitution.allInvIds.contains(it) }
                if (unknownInvs.isNotEmpty()) {
                    warnings.add(QCheck("G12", "UNKNOWN_INV: ${unknownInvs.joinToString(", ")}", overridable = true))
                }
            }
        }

        return QGateResult(
            passed = failures.isEmpty(),
            failures = failures,
            warnings = warnings,
            body = body,
            footer = parsedFooter
        )
    }

    fun buildFixPrompt(
        result: QGateResult,
        slice: QPlanSlice,
        originalPacket: String
    ): String {
        val headerIdx = originalPacket.indexOf("### PROJECT Q v4.0 · META-PROMPT BUILDER")
        val origBody = if (headerIdx >= 0) originalPacket.substring(headerIdx) else originalPacket
        val sb = StringBuilder()
        sb.append("[[Q-PACKET-v1]]\n")
        sb.append("### PROJECT Q v4.0 · FIX REQUEST · SLICE ").append(slice.id).append('\n')
        sb.append("Your previous reply for slice ").append(slice.id)
            .append(" FAILED validation. Reissue the COMPLETE slice (not a diff) and fix every item:\n")
        for (f in result.failures) {
            sb.append("- [").append(f.code).append("] ").append(f.message)
            if (f.detail.isNotBlank() && !f.message.contains(f.detail)) {
                sb.append(" — ").append(f.detail.replace("\n", "; "))
            }
            sb.append('\n')
        }
        for (w in result.warnings) {
            sb.append("- [").append(w.code).append(" WARN] ").append(w.message).append('\n')
        }
        sb.append("Keep the exact output format below. Do not shorten correct parts.\n")
        sb.append("--- ORIGINAL REQUEST (authoritative) ---\n")
        sb.append(origBody)
        if (!origBody.trimEnd().endsWith("[[/Q-PACKET-v1]]")) {
            sb.append("\n[[/Q-PACKET-v1]]")
        }
        sb.append("\n[[/Q-PACKET-v1]]")
        return sb.toString()
    }

    private fun parseFooter(jsonStr: String, targetId: String): Pair<QFooter?, String?> {
        val obj = runCatching { JSONObject(jsonStr) }.getOrNull()
            ?: return null to "invalid JSON"
        val id = obj.optString("id", "")
        if (id != targetId) return null to "id=$id != $targetId"
        val summary = obj.optString("summary", "").trim()
        if (summary.length !in 40..500) {
            return null to "summary length ${summary.length} not in 40..500"
        }
        val defArr = obj.optJSONArray("defines")
            ?: return null to "missing defines array"
        if (defArr.length() > 40) return null to "defines count ${defArr.length()} > 40"
        val defines = ArrayList<String>(defArr.length())
        for (i in 0 until defArr.length()) {
            val s = defArr.optString(i, "")
            if (!DEFINE_RE.matches(s)) return null to "bad define entry \"$s\""
            defines.add(s)
        }
        val invRefs = ArrayList<String>()
        val invArr = obj.optJSONArray("inv_refs")
        if (invArr != null) {
            for (i in 0 until invArr.length()) {
                val v = invArr.optString(i, "").trim()
                if (v.isNotEmpty()) invRefs.add(v)
            }
        }
        val tagsUsed = ArrayList<String>()
        val tagArr = obj.optJSONArray("tags_used")
        if (tagArr != null) {
            for (i in 0 until tagArr.length()) {
                val v = tagArr.optString(i, "").trim()
                if (v.isNotEmpty()) tagsUsed.add(v)
            }
        }
        return QFooter(id, summary, defines, invRefs, tagsUsed) to null
    }

    private fun matchesBanId(body: String, banId: String): Boolean {
        if (body.contains(banId, ignoreCase = true)) return true
        val num = banId.removePrefix("BAN-").toIntOrNull() ?: return false
        val numPat = if (num < 10) "0?$num" else "$num"
        val rx = Regex("""(?i)\b(?:hard[ -]?ban|HB|BAN)[ -]?#?$numPat\b""")
        if (rx.containsMatchIn(body)) return true
        val hashRx = Regex("""(?i)#$numPat\b""")
        for (line in body.split('\n')) {
            if (line.contains("ban", ignoreCase = true) && hashRx.containsMatchIn(line)) return true
        }
        return false
    }

    private fun extractBodyIfAny(raw: String): String? {
        val b = BEGIN_MARKER_RE.find(raw) ?: return null
        val e = END_MARKER_RE.find(raw) ?: return null
        if (e.range.first <= b.range.last) return null
        return raw.substring(b.range.last + 1, e.range.first).trim()
    }

    private fun normalizeForDup(text: String): String =
        text.lowercase(Locale.US)
            .replace(Regex("""[*_`~#>\[\]()|]+"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()

    private fun fiveWordShingles(norm: String): Set<String> {
        val words = norm.split(' ').filter { it.isNotEmpty() }
        if (words.isEmpty()) return emptySet()
        if (words.size < 5) return setOf(words.joinToString(" "))
        val set = HashSet<String>(words.size)
        for (i in 0..(words.size - 5)) {
            set.add("${words[i]} ${words[i + 1]} ${words[i + 2]} ${words[i + 3]} ${words[i + 4]}")
        }
        return set
    }

    private fun jaccard(a: Set<String>, b: Set<String>): Double {
        if (a.isEmpty() || b.isEmpty()) return 0.0
        var inter = 0
        val (small, big) = if (a.size <= b.size) a to b else b to a
        for (s in small) {
            if (big.contains(s)) inter++
        }
        val union = a.size + b.size - inter
        return if (union == 0) 0.0 else inter.toDouble() / union.toDouble()
    }
}

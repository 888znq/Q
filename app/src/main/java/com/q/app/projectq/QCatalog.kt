
package com.q.app.projectq

import android.content.Context
import java.io.File
import java.security.MessageDigest
import java.util.Locale
import kotlin.math.ceil

object QConst {
    const val TAG = "ProjectQ"
    const val BLOCK_MAX_CHARS = 6000
    const val SOURCE_MAX_CHARS = 7000
    const val PACKET_MAX_CHARS = 28000
    const val RESULT_MAX_CHARS = 60000
    const val RESULT_MIN_CHARS = 600
    const val RESULT_MIN_CHARS_SHORT = 400
    const val MASTER_COPY_CHUNK = 200000
    const val ATTEMPTS_KEEP = 3
    val TAG_VOCAB_OVERRIDE: List<String> = emptyList()

    const val ASSET_CONSTITUTION_PATH = "projectq/Q.txt"
    const val FIREBASE_FALLBACK_URL =
        "https://system-data-bf026-default-rtdb.asia-southeast1.firebasedatabase.app"
    const val FIREBASE_ROOT_NODE = "project_q_builder"
    const val GITHUB_RELEASE_API =
        "https://api.github.com/repos/888znq/Q/releases/tags/latest"
    const val GITHUB_RELEASE_WEB =
        "https://github.com/888znq/Q/releases/tag/latest"
    const val RELEASE_APK_NAME = "app-release.apk"
    const val USER_AGENT = "QQ/1"

    const val DELIVERABLES_STANDARD =
        "Rewrite this constitution section as a Master Code-Builder Prompt section: " +
            "(1) normative rules as numbered imperative statements, " +
            "(2) per-rule acceptance check, " +
            "(3) explicit \"MUST NOT\" list drawn from the source, " +
            "(4) cross-references to already-completed slices by id, " +
            "(5) every normative statement tagged with an Epistemic Truth Tag from the vocabulary."

    const val DELIVERABLES_S13 =
        "Produce the master header, the ordered slice index table (every id), " +
            "a consistency checklist covering every invariant and every hard ban, " +
            "and a final self-audit. No new rules."

    const val EMPTY_SOURCE_NOTICE =
        "SOURCE EXCERPT: none found in Q.txt — write this slice strictly from the summaries of completed slices and mark every assertion with an Epistemic Truth Tag for unverified content"
}

enum class QConstitutionState { LOADED, MISSING }

enum class QSliceStatus { PENDING, DONE, STALE, FAILED }

data class QBlock(
    val id: String,
    val startLine: Int,
    val endLine: Int,
    val heading: String,
    val text: String
)

data class QRoutingRule(
    val id: String,
    val regex: Regex,
    val matchBody: Boolean,
    val firstThreeLinesOnly: Boolean,
    val resolveTarget: (MatchResult) -> String
)

val ROUTING_RULES: List<QRoutingRule> = listOf(
    QRoutingRule(
        id = "R1_WAVE",
        regex = Regex("""(?i)\bwave\s*(1|2|3|4|5|i{1,3}|iv|v)\b"""),
        matchBody = false,
        firstThreeLinesOnly = true,
        resolveTarget = { m ->
            when (m.groupValues[1].lowercase(Locale.US)) {
                "1", "i" -> "S08"
                "2", "ii" -> "S09"
                "3", "iii" -> "S10"
                "4", "iv" -> "S11"
                else -> "S12"
            }
        }
    ),
    QRoutingRule(
        id = "R2_EPISTEMIC",
        regex = Regex("""(?i)epistemic|truth[ -]?tag"""),
        matchBody = false,
        firstThreeLinesOnly = false,
        resolveTarget = { "S02" }
    ),
    QRoutingRule(
        id = "R3_HARDBANS",
        regex = Regex("""(?i)hard[ -]?bans?"""),
        matchBody = false,
        firstThreeLinesOnly = false,
        resolveTarget = { "S04" }
    ),
    QRoutingRule(
        id = "R4_INVARIANTS",
        regex = Regex("""(?i)(?:^\s*q-inv-\d{2}|invariants?)"""),
        matchBody = false,
        firstThreeLinesOnly = false,
        resolveTarget = { "S03" }
    ),
    QRoutingRule(
        id = "R5_LIFECYCLE",
        regex = Regex("""(?i)3[- ]block|three[- ]block|lifecycle|\bfsm\b|finite[- ]state"""),
        matchBody = true,
        firstThreeLinesOnly = false,
        resolveTarget = { "S05" }
    ),
    QRoutingRule(
        id = "R6_KILLSWITCH",
        regex = Regex("""(?i)kill[ -]?switch"""),
        matchBody = true,
        firstThreeLinesOnly = false,
        resolveTarget = { "S06" }
    ),
    QRoutingRule(
        id = "R7_LAZY",
        regex = Regex("""(?i)lazy[ -]?residen"""),
        matchBody = true,
        firstThreeLinesOnly = false,
        resolveTarget = { "S07" }
    )
)

data class QBaseSlice(
    val id: String,
    val title: String,
    val keywords: List<String>,
    val requiredConcepts: List<Pair<String, Regex>>,
    val deliverables: String,
    val synthetic: Boolean = false,
    val placeholderWordsAllowedInRuleLines: Boolean = false
)

data class QPlanSlice(
    val id: String,
    val baseId: String,
    val order: Int,
    val title: String,
    val srcStart: Int,
    val srcEnd: Int,
    val lineRanges: List<String>,
    val srcSha: String,
    val sourceEmpty: Boolean,
    val invIds: List<String>,
    val banIds: List<String>,
    val sourceText: String,
    val isFirstPart: Boolean = true
) {
    val sourceChars: Int get() = sourceText.length
}

data class QSliceRecord(
    val status: QSliceStatus = QSliceStatus.PENDING,
    val rev: Int = 0,
    val lines: Int = 0,
    val bytes: Int = 0,
    val sha256: String = "",
    val summary: String = "",
    val defines: List<String> = emptyList(),
    val acceptedAt: Long = 0L,
    val syncedAt: Long = 0L,
    val overrideUsed: Boolean = false,
    val overriddenCodes: List<String> = emptyList(),
    val lastFailCodes: List<String> = emptyList()
)

data class QState(
    val schema: Int = 1,
    val constSha: String = "",
    val awaitingSliceId: String? = null,
    val dirtySync: MutableList<String> = mutableListOf(),
    val plan: MutableList<QPlanSlice> = mutableListOf(),
    val slices: MutableMap<String, QSliceRecord> = linkedMapOf()
)

data class QConstitution(
    val state: QConstitutionState,
    val text: String,
    val sha256: String,
    val fromOverride: Boolean,
    val blocks: List<QBlock>,
    val allInvIds: Set<String>,
    val tagVocabulary: List<String>
)

data class QPlanBuildResult(
    val plan: List<QPlanSlice>,
    val blockCount: Int,
    val unassignedCount: Int
)

object QCatalog {
    private val HEADING_REGEX = Regex(
        """^\s{0,3}(#{1,6}\s+\S.*|(?i:wave|phase|part|section|block|chapter|invariants?|hard[ -]?bans?)\b.*|(?i:q-inv-\d{2})\b.*|={3,}.*|-{3,}\s*\S.*|[A-Z][A-Z0-9 _/&()\-]{5,60}:?)$"""
    )
    private val INV_REGEX = Regex("""(?i)\bQ-INV-\d{2}\b""")
    private val BAN_REGEX = Regex("""(?i)\b(?:hard[ -]?ban|HB|BAN)[ -]?#?(\d{1,2})\b""")
    private val TAG_TOKEN_REGEX = Regex("""\[[A-Z][A-Z0-9_\- ]{2,28}\]""")
    private val BASE_ID_REGEX = Regex("""^(S\d{2})""")

    private fun ciRegex(p: String): Regex = Regex(p, RegexOption.IGNORE_CASE)

    val baseCatalogue: List<QBaseSlice> = listOf(
        QBaseSlice(
            id = "S01",
            title = "Doctrine & Identity",
            keywords = listOf("silicon", "gated", "project q", "doctrine", "purpose", "scope", "glossary", "target"),
            requiredConcepts = listOf(
                "silicon-gated" to ciRegex("""silicon[- ]gated"""),
                "project q" to ciRegex("""project q"""),
                "v4.0" to ciRegex("""v4\.0""")
            ),
            deliverables = QConst.DELIVERABLES_STANDARD
        ),
        QBaseSlice(
            id = "S02",
            title = "Epistemic Truth Tags",
            keywords = listOf("epistemic", "truth", "tag", "verified", "assumed"),
            requiredConcepts = listOf(
                "epistemic" to ciRegex("""epistemic"""),
                "truth tag" to ciRegex("""truth[ -]?tag""")
            ),
            deliverables = QConst.DELIVERABLES_STANDARD
        ),
        QBaseSlice(
            id = "S03",
            title = "Invariants Q-INV-01..20",
            keywords = listOf("invariant", "q-inv", "must hold", "always"),
            requiredConcepts = listOf("invariant" to ciRegex("""invariant""")),
            deliverables = QConst.DELIVERABLES_STANDARD
        ),
        QBaseSlice(
            id = "S04",
            title = "Hard Bans (all 20)",
            keywords = listOf("ban", "forbidden", "never", "prohibited"),
            requiredConcepts = listOf("hard ban" to ciRegex("""hard[ -]?ban""")),
            deliverables = QConst.DELIVERABLES_STANDARD,
            placeholderWordsAllowedInRuleLines = true
        ),
        QBaseSlice(
            id = "S05",
            title = "3-Block Lifecycle FSM",
            keywords = listOf("lifecycle", "block", "state", "transition", "fsm"),
            requiredConcepts = listOf(
                "lifecycle" to ciRegex("""lifecycle"""),
                "fsm/finite-state" to ciRegex("""fsm|finite[- ]state"""),
                "3-block" to ciRegex("""3[- ]block|three[- ]block|block\s*[123]""")
            ),
            deliverables = QConst.DELIVERABLES_STANDARD
        ),
        QBaseSlice(
            id = "S06",
            title = "Kill Switch",
            keywords = listOf("kill", "switch", "abort", "halt", "fail-safe"),
            requiredConcepts = listOf("kill switch" to ciRegex("""kill[ -]?switch""")),
            deliverables = QConst.DELIVERABLES_STANDARD
        ),
        QBaseSlice(
            id = "S07",
            title = "Lazy Residency",
            keywords = listOf("lazy", "residency", "resident", "load", "evict"),
            requiredConcepts = listOf("lazy residency" to ciRegex("""lazy[ -]?residen""")),
            deliverables = QConst.DELIVERABLES_STANDARD
        ),
        QBaseSlice(
            id = "S08",
            title = "Wave 1",
            keywords = listOf("wave 1", "wave i"),
            requiredConcepts = listOf("wave 1" to ciRegex("""wave\s*1|wave\s*i\b""")),
            deliverables = QConst.DELIVERABLES_STANDARD
        ),
        QBaseSlice(
            id = "S09",
            title = "Wave 2",
            keywords = listOf("wave 2", "wave ii"),
            requiredConcepts = listOf("wave 2" to ciRegex("""wave\s*2|wave\s*ii\b""")),
            deliverables = QConst.DELIVERABLES_STANDARD
        ),
        QBaseSlice(
            id = "S10",
            title = "Wave 3",
            keywords = listOf("wave 3", "wave iii"),
            requiredConcepts = listOf("wave 3" to ciRegex("""wave\s*3|wave\s*iii\b""")),
            deliverables = QConst.DELIVERABLES_STANDARD
        ),
        QBaseSlice(
            id = "S11",
            title = "Wave 4",
            keywords = listOf("wave 4", "wave iv"),
            requiredConcepts = listOf("wave 4" to ciRegex("""wave\s*4|wave\s*iv\b""")),
            deliverables = QConst.DELIVERABLES_STANDARD
        ),
        QBaseSlice(
            id = "S12",
            title = "Wave 5",
            keywords = listOf("wave 5", "wave v"),
            requiredConcepts = listOf("wave 5" to ciRegex("""wave\s*5|wave\s*v\b""")),
            deliverables = QConst.DELIVERABLES_STANDARD
        ),
        QBaseSlice(
            id = "S13",
            title = "Master Assembly & Consistency",
            keywords = emptyList(),
            requiredConcepts = listOf("consistency" to ciRegex("""consistency""")),
            deliverables = QConst.DELIVERABLES_S13,
            synthetic = true,
            placeholderWordsAllowedInRuleLines = true
        )
    )

    private val baseMap: Map<String, QBaseSlice> = baseCatalogue.associateBy { it.id }

    fun baseIdOf(sliceId: String): String =
        BASE_ID_REGEX.find(sliceId)?.groupValues?.get(1) ?: sliceId

    fun baseSliceFor(sliceId: String): QBaseSlice =
        baseMap[baseIdOf(sliceId)] ?: baseCatalogue.first()

    fun isShortMinSlice(sliceId: String): Boolean {
        val b = baseIdOf(sliceId)
        return b == "S06" || b == "S07"
    }

    fun sha256(text: String): String {
        val md = MessageDigest.getInstance("SHA-256")
        val bytes = md.digest(text.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            sb.append(String.format(Locale.US, "%02x", b.toInt() and 0xff))
        }
        return sb.toString()
    }

    fun normalize(raw: String): String {
        val noBom = if (raw.startsWith("\uFEFF")) raw.substring(1) else raw
        val lf = noBom.replace("\r\n", "\n").replace('\r', '\n')
        return lf.split('\n').joinToString("\n") { it.trimEnd(' ', '\t') }
    }

    fun sanitizeFirebaseKey(key: String): String =
        key.replace(Regex("""[.$#\[\]/]"""), "_")

    fun loadConstitution(context: Context): QConstitution {
        val overrideFile = File(File(context.filesDir, "projectq"), "Q.txt")
        var rawText: String? = null
        var fromOverride = false
        if (overrideFile.exists() && overrideFile.isFile) {
            rawText = runCatching { overrideFile.readText(Charsets.UTF_8) }.getOrNull()
            if (!rawText.isNullOrBlank()) fromOverride = true
        }
        if (rawText.isNullOrBlank()) {
            rawText = runCatching {
                context.assets.open(QConst.ASSET_CONSTITUTION_PATH).bufferedReader(Charsets.UTF_8).use { it.readText() }
            }.getOrNull()
        }
        if (rawText.isNullOrBlank()) {
            return QConstitution(
                state = QConstitutionState.MISSING,
                text = "",
                sha256 = "",
                fromOverride = false,
                blocks = emptyList(),
                allInvIds = emptySet(),
                tagVocabulary = QConst.TAG_VOCAB_OVERRIDE
            )
        }
        val norm = normalize(rawText)
        val sha = sha256(norm)
        val blocks = parseBlocks(norm)
        val allInvs = extractInvIds(norm).toSet()
        val tempBuild = buildPlanFromBlocks(blocks)
        val s02Source = tempBuild.plan
            .filter { baseIdOf(it.id) == "S02" }
            .joinToString("\n") { it.sourceText }
        val vocab = extractTagVocabulary(s02Source, norm)
        return QConstitution(
            state = QConstitutionState.LOADED,
            text = norm,
            sha256 = sha,
            fromOverride = fromOverride,
            blocks = blocks,
            allInvIds = allInvs,
            tagVocabulary = vocab
        )
    }

    fun extractTagVocabulary(s02Source: String, fullConstitution: String): List<String> {
        val fromS02 = TAG_TOKEN_REGEX.findAll(s02Source).map { it.value }.distinct().toList()
        if (fromS02.size >= 2) return fromS02
        val fromAll = TAG_TOKEN_REGEX.findAll(fullConstitution).map { it.value }.distinct().toList()
        if (fromAll.size >= 2) return fromAll
        return QConst.TAG_VOCAB_OVERRIDE
    }

    fun extractInvIds(text: String): List<String> =
        INV_REGEX.findAll(text).map { it.value.uppercase(Locale.US) }.distinct().toList()

    fun extractBanIds(text: String): List<String> {
        val out = LinkedHashSet<String>()
        for (m in BAN_REGEX.findAll(text)) {
            val num = m.groupValues[1].toIntOrNull() ?: continue
            if (num in 1..99) {
                out.add(String.format(Locale.US, "BAN-%02d", num))
            }
        }
        return out.toList()
    }

    private data class RawSpan(val startLine: Int, val endLine: Int, val heading: String)

    fun parseBlocks(normalized: String): List<QBlock> {
        val lines = normalized.split('\n')
        if (lines.isEmpty()) return emptyList()
        val spans = ArrayList<RawSpan>()
        var curStart = -1
        var curEnd = -1
        var curHeading = ""
        var blankRun = 0

        for (idx in lines.indices) {
            val lineNo = idx + 1
            val line = lines[idx]
            if (line.isBlank()) {
                blankRun++
                continue
            }
            val isHeading = HEADING_REGEX.matches(line)
            val startNew = curStart == -1 || isHeading || blankRun >= 2
            if (startNew) {
                if (curStart != -1) {
                    spans.add(RawSpan(curStart, curEnd, curHeading))
                }
                curStart = lineNo
                curEnd = lineNo
                curHeading = line.trim().take(120)
            } else {
                curEnd = lineNo
            }
            blankRun = 0
        }
        if (curStart != -1) {
            spans.add(RawSpan(curStart, curEnd, curHeading))
        }
        if (spans.isEmpty()) return emptyList()

        // Merge blocks shorter than 200 chars into the following block.
        val merged = ArrayList<RawSpan>()
        var i = 0
        while (i < spans.size) {
            var s = spans[i]
            while (i + 1 < spans.size && sliceLines(lines, s.startLine, s.endLine).length < 200) {
                val next = spans[i + 1]
                s = RawSpan(
                    startLine = s.startLine,
                    endLine = next.endLine,
                    heading = if (s.heading.isNotBlank()) s.heading else next.heading
                )
                i++
            }
            merged.add(s)
            i++
        }

        // Split blocks longer than BLOCK_MAX_CHARS at the last line boundary <= 6000 chars.
        val result = ArrayList<QBlock>()
        var seq = 1
        for (sp in merged) {
            var partStart = sp.startLine
            var first = true
            while (partStart <= sp.endLine) {
                var partEnd = partStart
                var chars = lines[partStart - 1].length
                while (partEnd < sp.endLine) {
                    val nextLen = lines[partEnd].length + 1
                    if (chars + nextLen > QConst.BLOCK_MAX_CHARS) break
                    chars += nextLen
                    partEnd++
                }
                val text = sliceLines(lines, partStart, partEnd)
                val blockId = String.format(Locale.US, "B%03d", seq++)
                result.add(
                    QBlock(
                        id = blockId,
                        startLine = partStart,
                        endLine = partEnd,
                        heading = if (first) sp.heading else "",
                        text = text
                    )
                )
                first = false
                partStart = partEnd + 1
            }
        }
        return result
    }

    private fun sliceLines(lines: List<String>, start1: Int, end1: Int): String {
        val s = (start1 - 1).coerceIn(0, lines.size)
        val e = end1.coerceIn(s, lines.size)
        return lines.subList(s, e).joinToString("\n")
    }

    private fun routeBlock(block: QBlock, prevSliceId: String?): String {
        // Pass 1: Rules 1-7 on heading first
        if (block.heading.isNotBlank()) {
            for (rule in ROUTING_RULES) {
                val m = rule.regex.find(block.heading)
                if (m != null) return rule.resolveTarget(m)
            }
        }
        // Pass 2: Rules 1 (first 3 lines) and 5-7 (body)
        val firstThree = block.text.split('\n').take(3).joinToString("\n")
        for (rule in ROUTING_RULES) {
            if (rule.firstThreeLinesOnly) {
                val m = rule.regex.find(firstThree)
                if (m != null) return rule.resolveTarget(m)
            } else if (rule.matchBody) {
                val m = rule.regex.find(block.text)
                if (m != null) return rule.resolveTarget(m)
            }
        }
        // Pass 3 (Rule 8): keyword scoring
        val lowerBody = block.text.lowercase(Locale.US)
        var bestId: String? = null
        var bestScore = 0
        for (base in baseCatalogue) {
            if (base.synthetic || base.keywords.isEmpty()) continue
            var score = 0
            for (kw in base.keywords) {
                var pos = 0
                while (true) {
                    val found = lowerBody.indexOf(kw, pos)
                    if (found < 0) break
                    score++
                    pos = found + kw.length
                }
            }
            if (score >= 2 && score > bestScore) {
                bestScore = score
                bestId = base.id
            }
        }
        if (bestId != null) return bestId
        // Pass 4 (Rule 9): inherit previous or S01
        return prevSliceId ?: "S01"
    }

    fun buildPlan(constitution: QConstitution): QPlanBuildResult {
        if (constitution.state != QConstitutionState.LOADED) {
            return QPlanBuildResult(emptyList(), 0, 0)
        }
        return buildPlanFromBlocks(constitution.blocks)
    }

    private fun buildPlanFromBlocks(blocks: List<QBlock>): QPlanBuildResult {
        val grouped = LinkedHashMap<String, MutableList<QBlock>>()
        for (b in baseCatalogue) {
            grouped[b.id] = mutableListOf()
        }
        var prevTarget: String? = null
        var assigned = 0
        for (blk in blocks) {
            val target = routeBlock(blk, prevTarget)
            val bucket = grouped[target] ?: grouped.getValue("S01")
            bucket.add(blk)
            prevTarget = target
            assigned++
        }
        val unassigned = blocks.size - assigned

        val out = ArrayList<QPlanSlice>()
        var order = 1
        for (base in baseCatalogue) {
            if (base.synthetic) {
                out.add(
                    QPlanSlice(
                        id = base.id,
                        baseId = base.id,
                        order = order++,
                        title = base.title,
                        srcStart = 0,
                        srcEnd = 0,
                        lineRanges = emptyList(),
                        srcSha = sha256(""),
                        sourceEmpty = true,
                        invIds = emptyList(),
                        banIds = emptyList(),
                        sourceText = "",
                        isFirstPart = true
                    )
                )
                continue
            }
            val list = grouped[base.id].orEmpty()
            if (list.isEmpty()) {
                out.add(
                    QPlanSlice(
                        id = base.id,
                        baseId = base.id,
                        order = order++,
                        title = base.title,
                        srcStart = 0,
                        srcEnd = 0,
                        lineRanges = emptyList(),
                        srcSha = sha256(""),
                        sourceEmpty = true,
                        invIds = emptyList(),
                        banIds = emptyList(),
                        sourceText = "",
                        isFirstPart = true
                    )
                )
                continue
            }
            val fullExcerpt = formatExcerpt(list)
            if (fullExcerpt.length <= QConst.SOURCE_MAX_CHARS || list.size == 1) {
                out.add(makePlanSlice(base.id, base.id, order++, base.title, list, true))
            } else {
                val k = ceil(fullExcerpt.length.toDouble() / QConst.SOURCE_MAX_CHARS.toDouble())
                    .toInt()
                    .coerceIn(2, list.size)
                val parts = partitionBlocks(list, k)
                for (pIdx in parts.indices) {
                    val letter = ('a'.code + pIdx).toChar()
                    val partId = "${base.id}$letter"
                    val partTitle = "${base.title} (part ${pIdx + 1}/${parts.size})"
                    out.add(makePlanSlice(partId, base.id, order++, partTitle, parts[pIdx], pIdx == 0))
                }
            }
        }
        return QPlanBuildResult(out, blocks.size, unassigned)
    }

    private fun formatExcerpt(blocks: List<QBlock>): String =
        blocks.joinToString("\n\n") { b -> "[Q.txt L${b.startLine}-${b.endLine}]\n${b.text}" }

    private fun makePlanSlice(
        id: String,
        baseId: String,
        order: Int,
        title: String,
        blocks: List<QBlock>,
        isFirstPart: Boolean
    ): QPlanSlice {
        val excerpt = formatExcerpt(blocks)
        val ranges = blocks.map { "L${it.startLine}-${it.endLine}" }
        return QPlanSlice(
            id = id,
            baseId = baseId,
            order = order,
            title = title,
            srcStart = blocks.minOf { it.startLine },
            srcEnd = blocks.maxOf { it.endLine },
            lineRanges = ranges,
            srcSha = sha256(excerpt),
            sourceEmpty = false,
            invIds = extractInvIds(excerpt),
            banIds = extractBanIds(excerpt),
            sourceText = excerpt,
            isFirstPart = isFirstPart
        )
    }

    private fun partitionBlocks(blocks: List<QBlock>, k: Int): List<List<QBlock>> {
        val totalChars = blocks.sumOf { it.text.length + 24 }
        val targetPerPart = (totalChars.toDouble() / k.toDouble()).coerceAtLeast(1.0)
        val parts = ArrayList<MutableList<QBlock>>(k)
        var cur = mutableListOf<QBlock>()
        var curChars = 0
        for (i in blocks.indices) {
            val b = blocks[i]
            val remainingBlocks = blocks.size - i
            val remainingParts = k - parts.size
            if (cur.isNotEmpty() && remainingParts > 1 &&
                (curChars >= targetPerPart || remainingBlocks == remainingParts)
            ) {
                parts.add(cur)
                cur = mutableListOf()
                curChars = 0
            }
            cur.add(b)
            curChars += b.text.length + 24
        }
        if (cur.isNotEmpty()) parts.add(cur)
        return parts
    }

    /**
     * Rehydrates sourceText & lineRanges onto a persisted plan when constSha matches.
     */
    fun attachSourceTexts(plan: List<QPlanSlice>, constitution: QConstitution): List<QPlanSlice> {
        if (constitution.state != QConstitutionState.LOADED) return plan
        val fresh = buildPlan(constitution).plan.associateBy { it.id }
        val lines = constitution.text.split('\n')
        return plan.map { p ->
            val match = fresh[p.id]
            if (match != null && match.srcSha == p.srcSha) {
                p.copy(sourceText = match.sourceText, lineRanges = match.lineRanges)
            } else if (!p.sourceEmpty && p.srcStart > 0 && p.srcEnd >= p.srcStart && p.srcEnd <= lines.size) {
                val body = sliceLines(lines, p.srcStart, p.srcEnd)
                val excerpt = "[Q.txt L${p.srcStart}-${p.srcEnd}]\n$body"
                p.copy(sourceText = excerpt, lineRanges = listOf("L${p.srcStart}-${p.srcEnd}"))
            } else {
                p
            }
        }
    }

    /**
     * On-demand split of a single slice in half when its packet still exceeds PACKET_MAX_CHARS.
     */
    fun splitSliceInHalf(plan: List<QPlanSlice>, sliceId: String): List<QPlanSlice>? {
        val idx = plan.indexOfFirst { it.id == sliceId }
        if (idx < 0) return null
        val target = plan[idx]
        if (target.sourceEmpty || target.sourceText.length < 400) return null

        val lines = target.sourceText.split('\n')
        if (lines.size < 2) return null
        val halfChars = target.sourceText.length / 2
        var splitLine = 1
        var acc = 0
        for (i in lines.indices) {
            acc += lines[i].length + 1
            if (acc >= halfChars && i > 0 && i < lines.size - 1) {
                splitLine = i
                break
            }
        }
        val textA = lines.subList(0, splitLine).joinToString("\n").trim()
        val textB = lines.subList(splitLine, lines.size).joinToString("\n").trim()
        if (textA.isEmpty() || textB.isEmpty()) return null

        val idA: String
        val idB: String
        if (target.id == target.baseId) {
            idA = "${target.baseId}a"
            idB = "${target.baseId}b"
        } else {
            idA = "${target.id}1"
            idB = "${target.id}2"
        }
        val cleanTitle = target.title.replace(Regex("""\s*\(part \d+/\d+\)$"""), "")
        val midLine = (target.srcStart + target.srcEnd) / 2
        val partA = target.copy(
            id = idA,
            title = "$cleanTitle (part 1/2)",
            srcEnd = midLine.coerceAtLeast(target.srcStart),
            lineRanges = listOf("L${target.srcStart}-${midLine.coerceAtLeast(target.srcStart)}"),
            srcSha = sha256(textA),
            invIds = extractInvIds(textA),
            banIds = extractBanIds(textA),
            sourceText = textA,
            isFirstPart = target.isFirstPart
        )
        val partB = target.copy(
            id = idB,
            title = "$cleanTitle (part 2/2)",
            srcStart = (midLine + 1).coerceAtMost(target.srcEnd),
            lineRanges = listOf("L${(midLine + 1).coerceAtMost(target.srcEnd)}-${target.srcEnd}"),
            srcSha = sha256(textB),
            invIds = extractInvIds(textB),
            banIds = extractBanIds(textB),
            sourceText = textB,
            isFirstPart = false
        )

        val rebuilt = ArrayList<QPlanSlice>(plan.size + 1)
        for (i in plan.indices) {
            if (i == idx) {
                rebuilt.add(partA)
                rebuilt.add(partB)
            } else {
                rebuilt.add(plan[i])
            }
        }
        return rebuilt.mapIndexed { pos, s -> s.copy(order = pos + 1) }
    }

    fun rebuildPlanKeepingDone(oldState: QState, constitution: QConstitution): QState {
        val built = buildPlan(constitution)
        val oldPlanMap = oldState.plan.associateBy { it.id }
        val newSlices = LinkedHashMap<String, QSliceRecord>()
        for (p in built.plan) {
            val prevRec = oldState.slices[p.id]
            val prevPlan = oldPlanMap[p.id]
            if (prevRec != null && prevRec.status == QSliceStatus.DONE) {
                val changed = prevPlan == null || prevPlan.srcSha != p.srcSha
                newSlices[p.id] = if (changed) prevRec.copy(status = QSliceStatus.STALE) else prevRec
            } else if (prevRec != null) {
                newSlices[p.id] = prevRec
            } else {
                newSlices[p.id] = QSliceRecord()
            }
        }
        val keptDirty = oldState.dirtySync.filter { newSlices.containsKey(it) }.toMutableList()
        return QState(
            schema = 1,
            constSha = constitution.sha256,
            awaitingSliceId = null,
            dirtySync = keptDirty,
            plan = built.plan.toMutableList(),
            slices = newSlices
        )
    }
}

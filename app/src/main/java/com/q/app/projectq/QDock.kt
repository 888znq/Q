package com.q.app.projectq

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.text.InputType
import android.text.TextUtils
import android.util.Log
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.q.app.fastvoice.ShizukuShell
import java.util.Locale
import java.util.concurrent.Executors

private object QTheme {
    val BG = Color.parseColor("#000432")
    val SURFACE = Color.parseColor("#0B1045")
    val ROW_ALT = Color.parseColor("#060A3A")
    val ACCENT = Color.parseColor("#00F5D4")
    val GREEN = Color.parseColor("#00FF85")
    val OFF_BG = Color.parseColor("#181E52")
    val WARN = Color.parseColor("#FFD166")
    val DANGER = Color.parseColor("#FF3D5A")
    val TEXT_PRI = Color.parseColor("#EEF4FF")
    val TEXT_SEC = Color.parseColor("#93A6C8")
    val STROKE = Color.parseColor("#182266")
}

class QDock(
    private val activity: Activity,
    private val onOpenAllTasks: () -> Unit
) {
    private val dp = activity.resources.displayMetrics.density
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "ProjectQ").apply { isDaemon = true }
    }

    @Volatile private var busy = false
    @Volatile private var constitution: QConstitution = QConstitution(
        QConstitutionState.MISSING, "", "", false, emptyList(), emptySet(), emptyList()
    )
    @Volatile private var state: QState = QState()
    @Volatile private var lastBuildStats: Pair<Int, Int> = 0 to 0
    @Volatile private var promptedConstSha: String? = null

    private lateinit var badgeView: TextView
    private lateinit var barFillView: View
    private lateinit var barRestView: View
    private lateinit var metricsView: TextView
    private lateinit var nextSliceView: TextView
    private lateinit var copyBtn: Button
    private lateinit var pasteBtn: Button
    private lateinit var statusView: TextView

    fun buildView(): View {
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg(QTheme.SURFACE, QTheme.STROKE)
            setPadding(px(9), px(7), px(9), px(7))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = px(2) }
        }

        val titleRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = px(4) }
        }
        val titleTv = TextView(activity).apply {
            text = "PROJECT Q · FEEDER"
            setTextColor(QTheme.ACCENT)
            textSize = 10f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            letterSpacing = 0.08f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        badgeView = TextView(activity).apply {
            text = "READY"
            setTextColor(QTheme.TEXT_SEC)
            textSize = 9.5f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            setPadding(px(4), 0, px(6), 0)
        }
        val mapBtn = makeBtn("MAP", QTheme.TEXT_PRI, QTheme.ROW_ALT, 0f, 26) { openMapDialog() }
        titleRow.addView(titleTv)
        titleRow.addView(badgeView)
        titleRow.addView(mapBtn)

        val barRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                px(6)
            ).apply { bottomMargin = px(3) }
        }
        barFillView = View(activity).apply {
            setBackgroundColor(QTheme.GREEN)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 0.001f)
        }
        barRestView = View(activity).apply {
            setBackgroundColor(QTheme.OFF_BG)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
        }
        barRow.addView(barFillView)
        barRow.addView(barRestView)

        metricsView = TextView(activity).apply {
            text = "0% 0/0 · 0 lines · 0.0 KB"
            setTextColor(QTheme.TEXT_PRI)
            textSize = 10f
            typeface = Typeface.MONOSPACE
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
        }

        nextSliceView = TextView(activity).apply {
            text = "LOADING..."
            setTextColor(QTheme.TEXT_SEC)
            textSize = 9.5f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, px(2), 0, px(4))
        }

        val btnRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = px(4) }
        }
        copyBtn = makeBtn("COPY NEXT SLICE", QTheme.BG, QTheme.ACCENT, 1f, 34) { onCopyNextClick() }
        pasteBtn = makeBtn("PASTE & VALIDATE", QTheme.TEXT_PRI, QTheme.SURFACE, 1f, 34) { onPasteClick() }.apply {
            background = cardBg(QTheme.SURFACE, QTheme.ACCENT)
            (layoutParams as LinearLayout.LayoutParams).apply {
                marginStart = px(4)
                marginEnd = 0
            }
            setOnLongClickListener {
                safeUi { openManualPasteDialog(null) }
                true
            }
        }
        btnRow.addView(copyBtn)
        btnRow.addView(pasteBtn)

        statusView = TextView(activity).apply {
            text = "Ready"
            setTextColor(QTheme.TEXT_SEC)
            textSize = 9f
            typeface = Typeface.MONOSPACE
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
        }

        card.addView(titleRow)
        card.addView(barRow)
        card.addView(metricsView)
        card.addView(nextSliceView)
        card.addView(btnRow)
        card.addView(statusView)

        reloadAsync(flushDirty = false)
        return card
    }

    fun onResume() {
        safeUi { reloadAsync(flushDirty = true) }
    }

    fun shutdown() {
        runCatching {
            QNet.cancelAll()
            executor.shutdownNow()
        }
    }

    private fun reloadAsync(flushDirty: Boolean) {
        runBg("reload") {
            val c = QCatalog.loadConstitution(activity)
            constitution = c
            val built = QCatalog.buildPlan(c)
            lastBuildStats = built.blockCount to built.unassignedCount
            val loaded = QStore.loadState(activity, c)
            state = loaded

            val constChanged = c.state == QConstitutionState.LOADED &&
                loaded.constSha.isNotEmpty() &&
                loaded.constSha != c.sha256 &&
                loaded.slices.values.any { it.status == QSliceStatus.DONE || it.status == QSliceStatus.STALE }

            if (c.state == QConstitutionState.LOADED && loaded.plan.isEmpty()) {
                val fresh = QStore.freshState(activity, c)
                state = fresh
            }

            postUi {
                renderDock()
                if (constChanged && promptedConstSha != c.sha256) {
                    promptedConstSha = c.sha256
                    showConstitutionChangedDialog(c)
                }
            }

            if (flushDirty && state.dirtySync.isNotEmpty() && QNet.isNetworkAvailable(activity)) {
                val rep = QNet.sync(activity, state, null, forceAllDone = false)
                postUi {
                    renderDock()
                    if (rep.denied) {
                        setStatus(rep.lastError, QTheme.DANGER)
                    } else if (rep.ok && rep.sent > 0) {
                        setStatus("Synced ${rep.sent} item(s)", QTheme.GREEN)
                    }
                }
            }
        }
    }

    private fun renderDock() {
        if (!::badgeView.isInitialized) return
        if (constitution.state != QConstitutionState.LOADED) {
            badgeView.text = "NO Q.TXT"
            badgeView.setTextColor(QTheme.DANGER)
            metricsView.text = "0% 0/0 · 0 lines · 0.0 KB"
            nextSliceView.text = "NO Q.TXT — MAP ▸ REPLACE Q.TXT"
            setBarWeights(0, 1)
            copyBtn.isEnabled = false
            pasteBtn.isEnabled = false
            setStatus("NO Q.TXT — MAP ▸ REPLACE Q.TXT", QTheme.WARN)
            return
        }
        val agg = QStore.aggregates(state)
        setBarWeights(agg.done, (agg.total - agg.done).coerceAtLeast(0))
        metricsView.text = String.format(
            Locale.US,
            "%d%% %d/%d · %s lines · %s",
            agg.percent,
            agg.done,
            agg.total,
            QStore.formatInt(agg.lines),
            QStore.formatKb(agg.bytes)
        )
        val nextId = agg.nextSliceId
        val nextSlice = state.plan.firstOrNull { it.id == nextId }
        nextSliceView.text = if (nextSlice == null) {
            "ALL ${agg.total} SLICES COMPLETE"
        } else {
            "NEXT: ${nextSlice.id} ${nextSlice.title}"
        }
        val awaiting = state.awaitingSliceId
        when {
            awaiting != null -> {
                badgeView.text = "AWAITING REPLY"
                badgeView.setTextColor(QTheme.WARN)
            }
            nextId == null -> {
                badgeView.text = "ALL DONE"
                badgeView.setTextColor(QTheme.GREEN)
            }
            else -> {
                badgeView.text = "NEXT $nextId"
                badgeView.setTextColor(QTheme.ACCENT)
            }
        }
        copyBtn.isEnabled = !busy
        pasteBtn.isEnabled = !busy
    }

    private fun setBarWeights(done: Int, remain: Int) {
        val d = if (done <= 0) 0.001f else done.toFloat()
        val r = if (remain <= 0) 0.001f else remain.toFloat()
        (barFillView.layoutParams as LinearLayout.LayoutParams).weight = d
        (barRestView.layoutParams as LinearLayout.LayoutParams).weight = r
        barFillView.requestLayout()
    }

    private fun setStatus(msg: String, color: Int) {
        if (!::statusView.isInitialized) return
        statusView.text = msg
        statusView.setTextColor(color)
    }

    private fun onCopyNextClick() {
        safeUi {
            if (busy) {
                setStatus("BUSY", QTheme.WARN)
                return@safeUi
            }
            if (constitution.state != QConstitutionState.LOADED) {
                setStatus("NO Q.TXT — MAP ▸ REPLACE Q.TXT", QTheme.DANGER)
                return@safeUi
            }
            val nextId = QStore.nextSliceId(state)
            if (nextId == null) {
                setStatus("ALL DONE", QTheme.GREEN)
                return@safeUi
            }
            copySlicePacket(nextId)
        }
    }

    private fun copySlicePacket(sliceId: String) {
        if (busy) {
            setStatus("BUSY", QTheme.WARN)
            return
        }
        busy = true
        renderDock()
        setStatus("BUILDING $sliceId…", QTheme.TEXT_SEC)
        runBg("copySlice") {
            try {
                val initialTarget = state.plan.firstOrNull { it.id == sliceId } ?: run {
                    postUi { setStatus("SLICE NOT FOUND: $sliceId", QTheme.DANGER) }
                    return@runBg
                }
                var pktRes = QGate.buildPacket(initialTarget, state, constitution)
                val finalTarget = if (pktRes.exceedsLimit) {
                    val origId = initialTarget.id
                    val splitPlan = QCatalog.splitSliceInHalf(state.plan, origId)
                    if (splitPlan != null) {
                        val oldRec = state.slices.remove(origId)
                        state.plan.clear()
                        state.plan.addAll(splitPlan)
                        val newFirst = splitPlan.firstOrNull {
                            it.id == "${origId}a" || it.id == "${origId}1"
                        }
                        for (p in splitPlan) {
                            if (!state.slices.containsKey(p.id)) {
                                state.slices[p.id] = if (p.id == newFirst?.id && oldRec != null) oldRec else QSliceRecord()
                            }
                        }
                        QStore.saveState(activity, state)
                        if (newFirst != null) {
                            pktRes = QGate.buildPacket(newFirst, state, constitution)
                            newFirst
                        } else initialTarget
                    } else initialTarget
                } else initialTarget

                val finalPkt = pktRes.packet
                val updated = state.copy(awaitingSliceId = finalTarget.id)
                state = updated
                QStore.saveState(activity, updated)
                postUi {
                    copyToClipboard("ProjectQ ${finalTarget.id}", finalPkt)
                    renderDock()
                    setStatus(
                        "COPIED ${finalTarget.id} (${QStore.formatInt(finalPkt.length)} chars) — paste into Gemini",
                        QTheme.GREEN
                    )
                }
            } finally {
                busy = false
                postUi { renderDock() }
            }
        }
    }

    private fun onPasteClick() {
        safeUi {
            if (busy) {
                setStatus("BUSY", QTheme.WARN)
                return@safeUi
            }
            if (constitution.state != QConstitutionState.LOADED) {
                setStatus("NO Q.TXT — MAP ▸ REPLACE Q.TXT", QTheme.DANGER)
                return@safeUi
            }
            val clip = readClipboard()
            if (clip.isNullOrBlank()) {
                setStatus("CLIPBOARD EMPTY", QTheme.WARN)
                openManualPasteDialog(null)
            } else {
                validateRawInput(clip)
            }
        }
    }

    private fun openManualPasteDialog(prefill: String?) {
        val targetId = state.awaitingSliceId ?: QStore.nextSliceId(state) ?: "NONE"
        val edit = EditText(activity).apply {
            hint = "Paste Gemini reply for $targetId here..."
            setText(prefill.orEmpty())
            setTextColor(QTheme.TEXT_PRI)
            setHintTextColor(QTheme.TEXT_SEC)
            setBackgroundColor(QTheme.ROW_ALT)
            textSize = 10f
            typeface = Typeface.MONOSPACE
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            minLines = 10
            maxLines = 16
            gravity = Gravity.TOP or Gravity.START
            setPadding(px(8), px(6), px(8), px(6))
        }
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(QTheme.BG)
            setPadding(px(10), px(8), px(10), px(8))
        }
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = px(6) }
        }
        row.addView(makeBtn("PASTE FROM CLIPBOARD", QTheme.BG, QTheme.ACCENT, 1f, 30) {
            edit.setText(readClipboard().orEmpty())
        })
        row.addView(makeBtn("CLEAR", QTheme.TEXT_PRI, QTheme.OFF_BG, 0f, 30) {
            edit.setText("")
        })
        box.addView(row)
        box.addView(edit)

        AlertDialog.Builder(activity)
            .setTitle("Paste & Validate · $targetId")
            .setView(box)
            .setPositiveButton("VALIDATE") { _, _ ->
                validateRawInput(edit.text?.toString().orEmpty())
            }
            .setNegativeButton("CANCEL", null)
            .show()
    }

    private fun validateRawInput(raw: String) {
        if (busy) {
            setStatus("BUSY", QTheme.WARN)
            return
        }
        val targetId = state.awaitingSliceId ?: QStore.nextSliceId(state)
        if (targetId == null) {
            setStatus("ALL DONE", QTheme.GREEN)
            return
        }
        val slice = state.plan.firstOrNull { it.id == targetId }
        if (slice == null) {
            setStatus("SLICE NOT FOUND: $targetId", QTheme.DANGER)
            return
        }
        busy = true
        copyBtn.isEnabled = false
        pasteBtn.isEnabled = false
        setStatus("VALIDATING…", QTheme.WARN)

        runBg("validate") {
            try {
                val doneBodies = QStore.readAllDoneBodies(activity, state)
                val lastRejected = QStore.readLastRejectedAttempt(activity, slice.id)
                val res = QGate.validate(raw, slice, state, constitution, doneBodies, lastRejected)
                if (!res.passed) {
                    val codes = res.failures.map { it.code }.distinct()
                    QStore.recordRejection(activity, state, slice.id, raw, codes)
                    QNet.logEventBestEffort(activity, "REJECT", slice.id, codes)
                    postUi {
                        setStatus("${slice.id} REJECTED: ${codes.joinToString(", ")}", QTheme.DANGER)
                        showRejectionDialog(slice, res)
                    }
                    return@runBg
                }
                acceptAndSync(slice, res.body.orEmpty(), res.footer, false, emptyList(), res.warnings.size)
            } finally {
                busy = false
                postUi { renderDock() }
            }
        }
    }

    private fun acceptAndSync(
        slice: QPlanSlice,
        body: String,
        footer: QFooter?,
        overrideUsed: Boolean,
        overriddenCodes: List<String>,
        warnCount: Int
    ) {
        val master = QStore.acceptSlice(activity, state, slice.id, body, footer, overrideUsed, overriddenCodes)
        state = QStore.loadState(activity, constitution)
        val rec = state.slices[slice.id]
        val shortSha = rec?.sha256?.take(6).orEmpty()
        val warnSuffix = if (warnCount > 0) " +$warnCount warn" else ""
        postUi {
            renderDock()
            setStatus("${slice.id} ACCEPTED · sha $shortSha · syncing…$warnSuffix", QTheme.GREEN)
        }
        QNet.logEventBestEffort(activity, "ACCEPT", slice.id, overriddenCodes)
        val rep = QNet.sync(activity, state, master, forceAllDone = false)
        postUi {
            renderDock()
            when {
                rep.denied -> setStatus("${slice.id} ACCEPTED · ${rep.lastError}", QTheme.WARN)
                rep.ok -> setStatus("${slice.id} ACCEPTED · sha $shortSha · synced$warnSuffix", QTheme.GREEN)
                else -> setStatus("${slice.id} ACCEPTED · sha $shortSha · sync pending$warnSuffix", QTheme.WARN)
            }
        }
    }

    private fun showRejectionDialog(slice: QPlanSlice, res: QGateResult) {
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(QTheme.BG)
            setPadding(px(12), px(10), px(12), px(10))
        }
        for (f in res.failures) {
            box.addView(TextView(activity).apply {
                text = "[${f.code}] ${f.message}"
                setTextColor(QTheme.DANGER)
                textSize = 10f
                typeface = Typeface.MONOSPACE
                setPadding(0, px(2), 0, px(3))
            })
        }
        for (w in res.warnings) {
            box.addView(TextView(activity).apply {
                text = "[${w.code} WARN] ${w.message}"
                setTextColor(QTheme.WARN)
                textSize = 9.5f
                typeface = Typeface.MONOSPACE
                setPadding(0, px(2), 0, px(2))
            })
        }
        val scroll = ScrollView(activity).apply { addView(box) }
        val canOverride = res.failures.all { it.overridable } && !res.body.isNullOrBlank()

        val dlg = AlertDialog.Builder(activity)
            .setTitle("${slice.id} Validation Failed")
            .setView(scroll)
            .setPositiveButton("COPY FIX PROMPT") { _, _ ->
                runBg("copyFix") {
                    val orig = QGate.buildPacket(slice, state, constitution).packet
                    val fix = QGate.buildFixPrompt(res, slice, orig)
                    postUi {
                        copyToClipboard("ProjectQ FIX ${slice.id}", fix)
                        setStatus("COPIED FIX PROMPT for ${slice.id}", QTheme.WARN)
                    }
                }
            }
            .setNegativeButton("CLOSE", null)

        if (canOverride) {
            dlg.setNeutralButton("ACCEPT ANYWAY") { _, _ ->
                runBg("acceptOverride") {
                    busy = true
                    try {
                        val codes = res.failures.map { it.code }.distinct()
                        acceptAndSync(slice, res.body.orEmpty(), res.footer, true, codes, res.warnings.size)
                    } finally {
                        busy = false
                        postUi { renderDock() }
                    }
                }
            }
        }
        dlg.show()
    }

    private fun openMapDialog() {
        safeUi {
            val agg = QStore.aggregates(state)
            val container = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(QTheme.BG)
                setPadding(px(10), px(8), px(10), px(8))
            }
            container.addView(TextView(activity).apply {
                text = String.format(
                    Locale.US,
                    "%d%% · %d/%d DONE · %s lines · %s · dirtySync:%d",
                    agg.percent, agg.done, agg.total,
                    QStore.formatInt(agg.lines), QStore.formatKb(agg.bytes), state.dirtySync.size
                )
                setTextColor(QTheme.ACCENT)
                textSize = 10f
                typeface = Typeface.MONOSPACE
                setTypeface(typeface, Typeface.BOLD)
                setPadding(0, 0, 0, px(8))
            })

            var dialogRef: AlertDialog? = null
            fun toolRow(label: String, fg: Int, bg: Int, action: () -> Unit) {
                container.addView(makeBtn(label, fg, bg, 0f, 32) {
                    dialogRef?.dismiss()
                    action()
                }.apply {
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        px(32)
                    ).apply { bottomMargin = px(4) }
                })
            }

            toolRow("OPEN ALL TASKS", QTheme.BG, QTheme.ACCENT) { onOpenAllTasks() }
            toolRow("SYNC NOW", QTheme.TEXT_PRI, QTheme.SURFACE) { runManualSync() }
            toolRow("EXPORT MASTER .TXT", QTheme.TEXT_PRI, QTheme.SURFACE) { runExportMaster() }
            toolRow("COPY MASTER", QTheme.TEXT_PRI, QTheme.SURFACE) { runCopyMaster() }
            toolRow("CHECK UPDATE", QTheme.TEXT_PRI, QTheme.SURFACE) { runCheckUpdate() }
            toolRow("VIEW SLICE MAP", QTheme.TEXT_PRI, QTheme.SURFACE) { showSliceMapDialog() }
            toolRow("REPLACE Q.TXT FROM CLIPBOARD", QTheme.WARN, QTheme.SURFACE) { confirmReplaceConstitution() }
            toolRow("RESET ALL", QTheme.DANGER, QTheme.ROW_ALT) { confirmResetStep1() }

            container.addView(TextView(activity).apply {
                text = "SLICES (${state.plan.size})"
                setTextColor(QTheme.TEXT_SEC)
                textSize = 9.5f
                typeface = Typeface.MONOSPACE
                setTypeface(typeface, Typeface.BOLD)
                setPadding(0, px(8), 0, px(4))
            })

            val firstUndoneIdx = state.plan.indexOfFirst { state.slices[it.id]?.status != QSliceStatus.DONE }
            for (idx in state.plan.indices) {
                val p = state.plan[idx]
                val rec = state.slices[p.id] ?: QSliceRecord()
                val isLocked = firstUndoneIdx >= 0 && idx > firstUndoneIdx && rec.status != QSliceStatus.DONE
                val (glyph, gColor) = when {
                    rec.status == QSliceStatus.DONE -> "✓" to QTheme.GREEN
                    rec.status == QSliceStatus.STALE -> "~" to QTheme.WARN
                    rec.status == QSliceStatus.FAILED -> "!" to QTheme.DANGER
                    idx == firstUndoneIdx -> "▶" to QTheme.ACCENT
                    else -> "•" to QTheme.TEXT_SEC
                }
                val meta = when {
                    rec.status == QSliceStatus.DONE ->
                        "rev ${rec.rev} · ${QStore.formatInt(rec.bytes)} B · sha ${rec.sha256.take(6)}"
                    isLocked -> "LOCKED"
                    else -> rec.status.name
                }
                val row = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    setBackgroundColor(if (idx % 2 == 0) QTheme.SURFACE else QTheme.ROW_ALT)
                    setPadding(px(8), px(6), px(8), px(6))
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = px(2) }
                    setOnClickListener {
                        dialogRef?.dismiss()
                        if (isLocked) {
                            setStatus("${p.id} LOCKED — finish previous slices first", QTheme.WARN)
                        } else {
                            showSliceActionsDialog(p, rec)
                        }
                    }
                }
                row.addView(TextView(activity).apply {
                    text = "$glyph ${p.id} · ${p.title}"
                    setTextColor(gColor)
                    textSize = 10f
                    typeface = Typeface.MONOSPACE
                    setTypeface(typeface, Typeface.BOLD)
                })
                row.addView(TextView(activity).apply {
                    text = meta
                    setTextColor(QTheme.TEXT_SEC)
                    textSize = 9f
                    typeface = Typeface.MONOSPACE
                })
                container.addView(row)
            }

            val scroll = ScrollView(activity).apply { addView(container) }
            dialogRef = AlertDialog.Builder(activity)
                .setTitle("Project Q Map & Tools")
                .setView(scroll)
                .setNegativeButton("CLOSE", null)
                .show()
        }
    }

    private fun showSliceActionsDialog(p: QPlanSlice, rec: QSliceRecord) {
        val options = arrayOf("VIEW TEXT", "RE-RUN THIS SLICE", "COPY SLICE", "CLOSE")
        AlertDialog.Builder(activity)
            .setTitle("${p.id} · ${p.title}")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> runBg("viewSlice") {
                        val txt = QStore.readSliceBody(activity, p.id)
                        postUi {
                            showTextViewer("${p.id} (rev ${rec.rev})", txt.ifBlank { "(empty — not accepted yet)" })
                        }
                    }
                    1 -> copySlicePacket(p.id)
                    2 -> runBg("copySliceBody") {
                        val txt = QStore.readSliceBody(activity, p.id)
                        postUi {
                            if (txt.isBlank()) setStatus("${p.id} has no saved text", QTheme.WARN)
                            else {
                                copyToClipboard("ProjectQ ${p.id}", txt)
                                setStatus("COPIED ${p.id} BODY (${QStore.formatInt(txt.length)} chars)", QTheme.GREEN)
                            }
                        }
                    }
                }
            }
            .show()
    }

    private fun showTextViewer(title: String, body: String) {
        val tv = TextView(activity).apply {
            text = body
            setTextColor(QTheme.TEXT_PRI)
            textSize = 9.5f
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
            setPadding(px(10), px(8), px(10), px(8))
        }
        val sv = ScrollView(activity).apply {
            setBackgroundColor(QTheme.BG)
            addView(tv)
        }
        AlertDialog.Builder(activity)
            .setTitle(title)
            .setView(sv)
            .setPositiveButton("COPY") { _, _ ->
                copyToClipboard(title, body)
                setStatus("COPIED (${QStore.formatInt(body.length)} chars)", QTheme.GREEN)
            }
            .setNegativeButton("CLOSE", null)
            .show()
    }

    private fun showSliceMapDialog() {
        val sb = StringBuilder()
        sb.append("PARSER STATS: blocks=").append(lastBuildStats.first)
            .append("  unassigned=").append(lastBuildStats.second)
            .append("  constSha=").append(constitution.sha256.take(12)).append('\n')
        sb.append("TAG VOCAB (").append(constitution.tagVocabulary.size).append("): ")
            .append(constitution.tagVocabulary.joinToString(" ").ifBlank { "(fallback regex)" }).append("\n\n")
        for (p in state.plan) {
            val ranges = if (p.lineRanges.isEmpty()) "(none)" else p.lineRanges.joinToString(", ") { "Q.txt $it" }
            sb.append(p.id).append(" · ").append(p.title).append('\n')
            sb.append("  src: ").append(ranges)
                .append("  chars=").append(p.sourceChars)
                .append("  inv=").append(p.invIds.size)
                .append("  ban=").append(p.banIds.size).append('\n')
        }
        showTextViewer("Slice Map (${state.plan.size})", sb.toString())
    }

    private fun runManualSync() {
        setStatus("SYNCING TO FIREBASE…", QTheme.WARN)
        runBg("syncNow") {
            val master = QStore.rebuildMaster(activity, state, writeExternal = false)
            val rep = QNet.sync(activity, state, master, forceAllDone = true)
            postUi {
                renderDock()
                val msg = when {
                    rep.denied -> rep.lastError
                    rep.ok -> "SYNC OK · sent ${rep.sent}"
                    else -> "SYNC PARTIAL · sent ${rep.sent}, failed ${rep.failed}: ${rep.lastError}"
                }
                setStatus(msg, if (rep.ok) QTheme.GREEN else QTheme.DANGER)
            }
        }
    }

    private fun runExportMaster() {
        runBg("exportMaster") {
            val info = QStore.rebuildMaster(activity, state, writeExternal = true)
            val extPath = info.externalFile?.absolutePath
            val msg = buildString {
                append("Internal:\n").append(info.internalFile.absolutePath).append("\n\n")
                append("External:\n").append(extPath ?: "(unavailable)").append("\n\n")
                append("Lines: ").append(QStore.formatInt(info.lines))
                    .append(" · Size: ").append(QStore.formatKb(info.bytes))
                    .append(" · sha: ").append(info.sha256.take(12))
            }
            postUi {
                val dlg = AlertDialog.Builder(activity)
                    .setTitle("Master Prompt Exported")
                    .setMessage(msg)
                    .setPositiveButton("COPY") { _, _ -> copyMasterChunks(info.text) }
                    .setNegativeButton("CLOSE", null)
                if (extPath != null && ShizukuShell.isReady()) {
                    dlg.setNeutralButton("COPY TO DOWNLOADS (SHIZUKU)") { _, _ ->
                        runBg("cpDownloads") {
                            val safe = extPath.replace("'", "'\\''")
                            val sent = ShizukuShell.runFast("cp '$safe' /sdcard/Download/Project_Q_Master_Prompt.txt")
                            postUi {
                                setStatus(
                                    if (sent) "Copy to Downloads command sent" else "SHIZUKU NOT READY",
                                    if (sent) QTheme.ACCENT else QTheme.DANGER
                                )
                            }
                        }
                    }
                }
                dlg.show()
            }
        }
    }

    private fun runCopyMaster() {
        runBg("copyMaster") {
            val info = QStore.rebuildMaster(activity, state, writeExternal = false)
            postUi { copyMasterChunks(info.text) }
        }
    }

    private fun copyMasterChunks(masterText: String) {
        val parts = QStore.splitMasterForCopy(masterText)
        if (parts.size == 1) {
            copyToClipboard("ProjectQ Master", parts[0])
            setStatus("COPIED MASTER (${QStore.formatInt(parts[0].length)} chars)", QTheme.GREEN)
            return
        }
        val labels = parts.mapIndexed { i, p ->
            "PART ${i + 1}/${parts.size} (${QStore.formatInt(p.length)} chars)"
        }.toTypedArray()
        AlertDialog.Builder(activity)
            .setTitle("Copy Master in ${parts.size} Parts")
            .setItems(labels) { _, which ->
                copyToClipboard("ProjectQ Master Part ${which + 1}", parts[which])
                setStatus("COPIED MASTER PART ${which + 1}/${parts.size}", QTheme.GREEN)
            }
            .setNegativeButton("CLOSE", null)
            .show()
    }

    private fun runCheckUpdate() {
        setStatus("CHECKING GITHUB RELEASE…", QTheme.TEXT_SEC)
        runBg("checkUpdate") {
            val rel = QNet.checkLatestRelease(activity)
            postUi {
                if (!rel.ok) {
                    setStatus("UPDATE CHECK: ${rel.error}", QTheme.WARN)
                    AlertDialog.Builder(activity)
                        .setTitle("Update Check Failed")
                        .setMessage(rel.error)
                        .setNegativeButton("CLOSE", null)
                        .show()
                    return@postUi
                }
                val tag = if (rel.updateAvailable) "UPDATE AVAILABLE" else "UP TO DATE"
                val summary = "installed ${rel.installedVerCode} / latest ${rel.latestVerCode} · $tag"
                setStatus(summary, if (rel.updateAvailable) QTheme.ACCENT else QTheme.GREEN)
                val dlg = AlertDialog.Builder(activity)
                    .setTitle("Q Release Check")
                    .setMessage("$summary\nInstalled: ${rel.installedVerName}\nLatest: ${rel.latestVerName}")
                    .setPositiveButton("OPEN RELEASE PAGE") { _, _ ->
                        activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(QConst.GITHUB_RELEASE_WEB)))
                    }
                    .setNegativeButton("CLOSE", null)
                if (rel.updateAvailable && ShizukuShell.isReady()) {
                    dlg.setNeutralButton("INSTALL VIA SHIZUKU") { _, _ ->
                        setStatus("DOWNLOADING APK…", QTheme.WARN)
                        runBg("shizukuInstall") {
                            val res = QNet.downloadAndInstallViaShizuku(activity, rel)
                            postUi { setStatus(res, QTheme.ACCENT) }
                        }
                    }
                }
                dlg.show()
            }
        }
    }

    private fun confirmReplaceConstitution() {
        val clip = readClipboard()
        if (clip.isNullOrBlank()) {
            setStatus("CLIPBOARD EMPTY", QTheme.WARN)
            return
        }
        AlertDialog.Builder(activity)
            .setTitle("Replace Q.txt from Clipboard?")
            .setMessage("Write ${QStore.formatInt(clip.length)} chars to filesDir/projectq/Q.txt?")
            .setPositiveButton("REPLACE") { _, _ ->
                runBg("replaceQ") {
                    QStore.writeConstitutionOverride(activity, clip)
                    promptedConstSha = null
                    val c = QCatalog.loadConstitution(activity)
                    constitution = c
                    val built = QCatalog.buildPlan(c)
                    lastBuildStats = built.blockCount to built.unassignedCount
                    val hasExisting = state.slices.values.any {
                        it.status == QSliceStatus.DONE || it.status == QSliceStatus.STALE
                    }
                    if (hasExisting && state.constSha.isNotEmpty() && state.constSha != c.sha256) {
                        postUi { showConstitutionChangedDialog(c) }
                    } else {
                        state = QStore.freshState(activity, c)
                        postUi {
                            renderDock()
                            setStatus("Q.txt LOADED (${state.plan.size} slices)", QTheme.GREEN)
                        }
                    }
                }
            }
            .setNegativeButton("CANCEL", null)
            .show()
    }

    private fun showConstitutionChangedDialog(newConst: QConstitution) {
        AlertDialog.Builder(activity)
            .setTitle("Q.txt changed")
            .setMessage("Constitution SHA changed. Choose how to update the slice plan:")
            .setPositiveButton("KEEP DONE SLICES") { _, _ ->
                runBg("replanKeep") {
                    state = QCatalog.rebuildPlanKeepingDone(state, newConst)
                    QStore.saveState(activity, state)
                    postUi {
                        renderDock()
                        setStatus("RE-PLANNED (changed slices marked STALE)", QTheme.WARN)
                    }
                }
            }
            .setNeutralButton("RE-PLAN FROM ZERO") { _, _ ->
                runBg("replanZero") {
                    state = QStore.resetAllLocal(activity, newConst)
                    postUi {
                        renderDock()
                        setStatus("RE-PLANNED FROM ZERO (${state.plan.size} slices)", QTheme.ACCENT)
                    }
                }
            }
            .setNegativeButton("CANCEL", null)
            .show()
    }

    private fun confirmResetStep1() {
        AlertDialog.Builder(activity)
            .setTitle("Reset All Local Progress?")
            .setMessage("Deletes state.json and all local slice files. Q.txt override and Firebase are untouched.")
            .setPositiveButton("CONTINUE") { _, _ -> confirmResetStep2() }
            .setNegativeButton("CANCEL", null)
            .show()
    }

    private fun confirmResetStep2() {
        val input = EditText(activity).apply {
            hint = "Type RESET to confirm"
            setSingleLine(true)
        }
        AlertDialog.Builder(activity)
            .setTitle("Final Confirmation")
            .setMessage("Type RESET below to wipe local slices and state:")
            .setView(input)
            .setPositiveButton("RESET") { _, _ ->
                if (input.text?.toString()?.trim() == "RESET") {
                    runBg("resetAll") {
                        state = QStore.resetAllLocal(activity, constitution)
                        postUi {
                            renderDock()
                            setStatus("LOCAL PROGRESS RESET", QTheme.WARN)
                        }
                    }
                } else {
                    setStatus("RESET CANCELLED", QTheme.TEXT_SEC)
                }
            }
            .setNegativeButton("CANCEL", null)
            .show()
    }

    private fun copyToClipboard(label: String, text: String) {
        val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
    }

    private fun readClipboard(): String? {
        val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return null
        if (!cm.hasPrimaryClip()) return null
        val clip = cm.primaryClip ?: return null
        if (clip.itemCount <= 0) return null
        return clip.getItemAt(0)?.coerceToText(activity)?.toString()
    }

    private fun runBg(label: String, block: () -> Unit) {
        runCatching {
            executor.execute {
                try {
                    block()
                } catch (t: Throwable) {
                    Log.e(QConst.TAG, "bg[$label] failed", t)
                    postUi { setStatus("INTERNAL ERROR: ${t.message ?: t.javaClass.simpleName}", QTheme.DANGER) }
                }
            }
        }.onFailure { t ->
            Log.e(QConst.TAG, "executor rejected [$label]", t)
            setStatus("INTERNAL ERROR: ${t.message ?: "executor stopped"}", QTheme.DANGER)
        }
    }

    private fun safeUi(block: () -> Unit) {
        try {
            if (activity.isFinishing || activity.isDestroyed) return
            block()
        } catch (t: Throwable) {
            Log.e(QConst.TAG, "ui error", t)
            setStatus("INTERNAL ERROR: ${t.message ?: t.javaClass.simpleName}", QTheme.DANGER)
        }
    }

    private fun postUi(block: () -> Unit) {
        activity.runOnUiThread { safeUi(block) }
    }

    private fun px(v: Int): Int = (v * dp).toInt().coerceAtLeast(1)

    private fun cardBg(fill: Int, stroke: Int): GradientDrawable = GradientDrawable().apply {
        setColor(fill)
        setStroke(px(1).coerceAtLeast(2), stroke)
        cornerRadius = 4f * dp
    }

    private fun makeBtn(
        label: String,
        fg: Int,
        bg: Int,
        weight: Float,
        heightDp: Int,
        onClick: () -> Unit
    ): Button = Button(activity).apply {
        text = label
        setTextColor(fg)
        setBackgroundColor(bg)
        textSize = 10f
        typeface = Typeface.MONOSPACE
        setTypeface(typeface, Typeface.BOLD)
        minHeight = 0
        minimumHeight = 0
        minWidth = 0
        minimumWidth = 0
        setPadding(px(8), px(6), px(8), px(6))
        layoutParams = if (weight > 0f) {
            LinearLayout.LayoutParams(0, px(heightDp), weight).apply { marginEnd = px(4) }
        } else {
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, px(heightDp)).apply {
                marginStart = px(4)
            }
        }
        setOnClickListener { safeUi(onClick) }
    }
}

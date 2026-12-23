package com.q.app

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

object HawkeyeUi {

    private fun copyText(ctx: Context, label: String, text: String) {
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
        Toast.makeText(ctx, "Copied $label (${text.length} chars) — paste in split-screen AI", Toast.LENGTH_LONG).show()
    }

    private fun statusColor(st: String): String = when (st) {
        "B", "ERR" -> "#FF2E5B"
        "D", "DRIFT" -> "#F59E0B"
        "O", "OK" -> "#10B981"
        else -> "#00F5D4"
    }

    private fun tv(ctx: Context, text: String, hex: String, sp: Float, bold: Boolean = false) = TextView(ctx).apply {
        this.text = text
        setTextColor(Color.parseColor(hex))
        textSize = sp
        typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.MONOSPACE
        setPadding(0, 6, 0, 6)
    }

    private fun btn(ctx: Context, label: String, strokeHex: String, onClick: () -> Unit) = Button(ctx).apply {
        text = label
        isAllCaps = false
        setTextColor(Color.parseColor("#F8FAFC"))
        textSize = 12f
        background = GradientDrawable().apply {
            setColor(Color.parseColor("#0D1322"))
            cornerRadius = 14f
            setStroke(2, Color.parseColor(strokeHex))
        }
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = 10 }
        setOnClickListener { onClick() }
    }

    fun showInspector(activity: Activity) {
        if (activity.isFinishing) return
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#050811"))
            setPadding(30, 26, 30, 26)
        }

        val stWord = HawkeyeTopology.word(HawkeyeEngine.overallState)
        val stHex = statusColor(HawkeyeEngine.overallState)
        val pending = HawkeyeEngine.getPendingFaults()

        box.addView(tv(activity, "HAWKEYE INSPECTOR · $stWord (${HawkeyeEngine.mode})", stHex, 15f, bold = true))
        box.addView(tv(activity, "READ-ONLY · NO AUTO-POPUP · ${pending.size} pending · ${QPerms.summary(activity)}", "#94A3B8", 10.5f))

        val dialog = AlertDialog.Builder(activity)
            .setView(ScrollView(activity).apply { addView(box) })
            .setNegativeButton("Close", null)
            .create()

        // 1. PENDING MESSAGES / ERRORS INBOX (User opens on demand via 👁)
        box.addView(tv(activity, "\nPENDING ERROR MESSAGES (${pending.size})", if (pending.isEmpty()) "#10B981" else "#FF2E5B", 12.5f, bold = true))
        if (pending.isEmpty()) {
            box.addView(tv(activity, "No pending alerts. All errors stay silently queued here as 👁 badge counts.", "#64748B", 11f))
        } else {
            pending.forEach { f ->
                val card = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(18, 14, 18, 14)
                    background = GradientDrawable().apply {
                        setColor(Color.parseColor("#0B1120"))
                        cornerRadius = 12f
                        setStroke(2, Color.parseColor(statusColor(f.level)))
                    }
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = 10 }
                }
                card.addView(tv(activity, "[${f.level}] ${f.plane} · ${f.entityId} · ${f.timeIst} IST", statusColor(f.level), 11.5f, bold = true))
                card.addView(tv(activity, f.title, "#F8FAFC", 12f, bold = true))
                card.addView(tv(activity, f.msg, "#E2E8F0", 10.5f))
                if (f.diff.isNotBlank()) {
                    card.addView(tv(activity, "DIFF: ${f.diff.take(300)}", "#FCA5A5", 10f))
                }
                card.addView(tv(activity, "FIX: ${f.fixHint}", "#A7F3D0", 10.5f))
                card.addView(btn(activity, "COPY REPAIR PACKET (${f.entityId})", "#00F5D4") {
                    Thread {
                        val pkt = HawkeyeEngine.buildUnifiedRepairPacket(targetId = f.entityId, includeLogcat = true)
                        activity.runOnUiThread { copyText(activity, "${f.entityId} Repair Packet", pkt) }
                    }.start()
                })
                card.addView(btn(activity, "MARK READ (CLEAR FROM 👁)", "#475569") {
                    HawkeyeEngine.dismissFault(f.signature)
                    dialog.dismiss()
                    showInspector(activity)
                })
                box.addView(card)
            }
            if (pending.size > 1) {
                box.addView(btn(activity, "MARK ALL ${pending.size} PENDING AS READ", "#F59E0B") {
                    HawkeyeEngine.clearAllPending()
                    dialog.dismiss()
                    showInspector(activity)
                })
            }
        }

        // 2. Quick Controls (Strictly Passive)
        box.addView(tv(activity, "\nDIAGNOSTIC CONTROLS (PASSIVE)", "#00F5D4", 12f, bold = true))
        box.addView(btn(activity, "RUN ALL 5 PROBES NOW", "#00F5D4") {
            Toast.makeText(activity, "Running 5 backend + screen probes...", Toast.LENGTH_SHORT).show()
            HawkeyeEngine.runProbesAsync(force = true) {
                dialog.dismiss()
                showInspector(activity)
            }
        })
        box.addView(btn(activity, "COPY FULL UNIFIED SNAPSHOT", "#38BDF8") {
            copyText(activity, "Hawkeye Snapshot", HawkeyeEngine.buildFullSnapshot())
        })
        box.addView(btn(activity, "Floating Dot HUD: ${if (HawkeyeEngine.isHudEnabled(activity)) "ON" else "OFF"}", "#10B981") {
            HawkeyeEngine.setHudEnabled(activity, !HawkeyeEngine.isHudEnabled(activity))
            dialog.dismiss(); showInspector(activity)
        })
        box.addView(btn(activity, "Visual DOM Boxes Overlay: ${if (HawkeyeEngine.isDomBoxesEnabled(activity)) "ON" else "OFF"}", "#F59E0B") {
            HawkeyeEngine.setDomBoxesEnabled(activity, !HawkeyeEngine.isDomBoxesEnabled(activity))
            dialog.dismiss(); showInspector(activity)
        })
        box.addView(btn(activity, "VIEW HOT-DOM CACHE + SHIZUKU LOGCAT", "#64748B") {
            Thread {
                val dom = HawkeyeDomCache.getHotDomFast(maxAgeMs = 400L)
                val lc = ShizukuShell.readRecentErrors(24)
                activity.runOnUiThread {
                    AlertDialog.Builder(activity)
                        .setTitle("Live Sight (Hot-DOM + Logcat)")
                        .setMessage("=== HOT DOM (${dom.elements.size} nodes · ${dom.activePkg}) ===\n${dom.neuralDump.take(1800)}\n\n=== SHIZUKU LOGCAT ===\n${lc.take(1800)}")
                        .setPositiveButton("Copy All") { _, _ -> copyText(activity, "Live Sight", dom.neuralDump + "\n\n" + lc) }
                        .setNegativeButton("Close", null)
                        .show()
                }
            }.start()
        })
        box.addView(btn(activity, "OPEN PERMISSION GATE (${QPerms.summary(activity)})", "#00F5D4") {
            dialog.dismiss()
            activity.startActivity(Intent(activity, PermGateActivity::class.java).putExtra(PermGateActivity.EXTRA_MANUAL_INSPECT, true))
        })

        // 3. 5 Backend Probes
        box.addView(tv(activity, "\n5 BACKEND PARITY & LIVENESS PROBES", "#00F5D4", 12f, bold = true))
        HawkeyeEngine.probes.values.forEach { p ->
            box.addView(tv(activity, "[${HawkeyeTopology.word(p.status)}] ${p.title}\n  ${p.summary}\n  delta=${p.delta} (${p.checkedAtIst})", statusColor(p.status), 10.5f))
        }

        // 4. 10 Edges (tap any edge to copy packet)
        box.addView(tv(activity, "\n10 SYSTEM EDGES (TAP ANY EDGE FOR PACKET)", "#A855F7", 12f, bold = true))
        HawkeyeEngine.edges.values.forEach { e ->
            val row = tv(activity, "[${HawkeyeTopology.word(e.status)}] ${e.id} ${e.label} (${e.badgeText.ifBlank { "--" }})", statusColor(e.status), 10.5f)
            row.setOnClickListener {
                Thread {
                    val pkt = HawkeyeEngine.buildUnifiedRepairPacket(targetId = e.id, includeLogcat = true)
                    activity.runOnUiThread { copyText(activity, "${e.id} Repair Packet", pkt) }
                }.start()
            }
            box.addView(row)
        }

        // 5. 6 Nodes
        box.addView(tv(activity, "\n6 TOPOLOGY NODES", "#38BDF8", 12f, bold = true))
        HawkeyeEngine.nodes.values.forEach { n ->
            box.addView(tv(activity, "[${HawkeyeTopology.word(n.status)}] ${n.id} ${n.name} (${n.version}) ${n.meta}", statusColor(n.status), 10.5f))
        }

        // 6. Flight Recorder
        box.addView(tv(activity, "\nFLIGHT RECORDER (RECENT EVENTS)", "#94A3B8", 12f, bold = true))
        val evs = HawkeyeEngine.getRecentEvents(14)
        val evText = if (evs.isEmpty()) "(no events yet)" else evs.joinToString("\n") {
            "${HawkeyeEngine.istNow(it.ts)} ${it.level} ${if (it.edgeId.isNotBlank()) "[${it.edgeId}] " else ""}${it.msg}"
        }
        box.addView(tv(activity, evText, "#CBD5E1", 10f))

        dialog.show()
    }
}

package com.q.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class HawkeyeCmdReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "HawkeyeTerm"
    }

    override fun onReceive(context: Context, intent: Intent?) {
        val appCtx = context.applicationContext
        val runId = intent?.getStringExtra("run_id") ?: System.currentTimeMillis().toString()
        val flashOverlay = intent?.getStringExtra("overlay") == "1"

        Thread({
            try {
                runTerminalDemo(appCtx, runId, flashOverlay)
            } catch (t: Throwable) {
                emit("ERR: Hawkeye terminal demo failed: ${t.message}")
            } finally {
                emit("=== HAWKEYE_DEMO_COMPLETE:$runId ===")
            }
        }, "HawkeyeTermDemo").apply { isDaemon = true; start() }
    }

    private fun emit(block: String) {
        val lines = HawkeyeEngine.redact(block).split('\n')
        var count = 0
        for (raw in lines) {
            var s = raw
            while (s.length > 3000) {
                Log.i(TAG, s.substring(0, 3000))
                s = s.substring(3000)
                count++
            }
            Log.i(TAG, s)
            count++
            if (count % 18 == 0) runCatching { Thread.sleep(10L) }
        }
    }

    private fun runTerminalDemo(ctx: Context, runId: String, flashOverlay: Boolean) {
        HawkeyeEngine.ensureRunning(ctx)
        val t0 = System.currentTimeMillis()

        emit(
            "======================================================================\n" +
            "HAWKEYE FULL-POWER DIAGNOSTIC DUMP (STRICTLY PASSIVE / READ-ONLY)\n" +
            "TIME: ${HawkeyeEngine.istNow()} IST | RUN_ID: $runId\n" +
            "======================================================================"
        )

        // STAGE 1: PRIVILEGES & SENSOR LOCK
        val core = QPerms.coreItems(ctx)
        val extra = QPerms.extraItems(ctx)
        val s1 = StringBuilder("\n[STAGE 1/6] PRIVILEGES & SENSOR LOCK (${QPerms.summary(ctx)})\n")
        core.forEach { (k, ok) -> s1.append(if (ok) "  [OK]   " else "  [MISS] ").append(k).append('\n') }
        s1.append("  -- Extras --\n")
        extra.forEach { (k, ok) -> s1.append(if (ok) "  [OK]   " else "  [ -- ] ").append(k).append('\n') }
        s1.append("  A11y Bound=${MyAccessibilityService.isRunning} | LastPkg=${MyAccessibilityService.lastPackage} | Shizuku=${ShizukuShell.isReady()}")
        emit(s1.toString())

        // STAGE 2: LIVE FRONTEND HOT-DOM VISION
        val domStart = System.currentTimeMillis()
        val dom = HawkeyeDomCache.scrapeFullDom(maxElements = 140, buildDump = true)
        val domMs = System.currentTimeMillis() - domStart
        if (flashOverlay) {
            HawkeyeOverlay.showDot(ctx)
            HawkeyeOverlay.showDomBoxes(ctx)
            HawkeyeOverlay.updateDomElements(dom.elements)
        }
        val clickableCnt = dom.elements.count { it.clickable }
        val editableCnt = dom.elements.count { it.editable }
        val s2 = StringBuilder("\n[STAGE 2/6] FRONTEND HOT-DOM VISION (${domMs}ms)\n")
        s2.append("  Screen=${dom.screenW}x${dom.screenH} | ActivePkg=${dom.activePkg} | TotalNodes=${dom.elements.size} (clickable=$clickableCnt, editable=$editableCnt)\n")
        dom.neuralDump.lines().take(28).forEach { s2.append("  ").append(it).append('\n') }
        if (dom.elements.size > 27) s2.append("  ... (+${dom.elements.size - 27} more live nodes in RAM Hot-Cache)")
        emit(s2.toString())

        // STAGE 3: REAL 5-PROBE BACKEND SWEEP
        emit("\n[STAGE 3/6] RUNNING ALL 5 LIVE BACKEND PROBES (Render + DEV_HUB + GitHub + Firebase)...")
        val probeStart = System.currentTimeMillis()
        val latch = CountDownLatch(1)
        HawkeyeEngine.runProbesAsync(force = false) { latch.countDown() }
        val finished = latch.await(22L, TimeUnit.SECONDS)
        // If an earlier startup sweep was already in-flight, wait briefly for it to finish populating
        var waitLoops = 0
        while (HawkeyeEngine.probes.values.all { it.status == "S" } && waitLoops < 30) {
            runCatching { Thread.sleep(300L) }
            waitLoops++
        }
        val probeMs = System.currentTimeMillis() - probeStart

        val s3 = StringBuilder("  Sweep=${if (finished) "DONE" else "TIMEOUT"} in ${probeMs}ms | Overall=${HawkeyeTopology.word(HawkeyeEngine.overallState)} | PendingInEye=${HawkeyeEngine.pendingCount()} | Mode=${HawkeyeEngine.mode}\n")
        HawkeyeEngine.probes.values.forEach { p ->
            s3.append("  [${HawkeyeTopology.word(p.status).padEnd(7)}] ${p.id.uppercase().padEnd(10)} | ${p.summary}\n")
            s3.append("            expected : ${p.expected}\n")
            s3.append("            actual   : ${p.actual}\n")
            s3.append("            delta    : ${p.delta} (checked ${p.checkedAtIst})\n")
        }
        emit(s3.toString())

        // STAGE 4: FULL TOPOLOGY (6 NODES + 10 EDGES + QUANTA)
        val s4 = StringBuilder("\n[STAGE 4/6] UNIFIED TOPOLOGY GRAPH (6 NODES | 10 EDGES | ${HawkeyeEngine.quanta.size} QUANTA)\n")
        s4.append("  -- NODES --\n")
        HawkeyeEngine.nodes.values.forEach { n ->
            s4.append("  ${n.id} [${HawkeyeTopology.word(n.status).padEnd(7)}] ${n.name.padEnd(20)} ver=${n.version} | ${n.meta}\n")
        }
        s4.append("  -- EDGES --\n")
        HawkeyeEngine.edges.values.forEach { e ->
            val lat = e.latencyMs?.let { "${it}ms" } ?: "--"
            s4.append("  ${e.id} [${HawkeyeTopology.word(e.status).padEnd(7)}] ${e.from}->${e.to} (${e.badgeText.ifBlank { "--" }}, $lat) ${e.label}\n")
            if (e.diff.isNotBlank()) s4.append("      DIFF: ${e.diff}\n")
        }
        s4.append("  -- QUANTA --\n")
        HawkeyeEngine.quanta.values.forEach { q ->
            val ms = q.lastMs?.let { "${it}ms" } ?: "--"
            val bud = if (q.budgetMs > 0) "/${q.budgetMs}ms" else ""
            s4.append("  ${q.id} [${HawkeyeTopology.word(q.status).padEnd(7)}] ${q.loop} ${q.edge} $ms$bud | ${q.label}\n")
        }
        emit(s4.toString())

        // STAGE 5: REAL DEVICE LOGCAT CAPTURE
        val lc = ShizukuShell.readRecentErrors(20)
        emit("\n[STAGE 5/6] PRIVILEGED LOGCAT CAPTURE\n$lc")

        // STAGE 6: UNIFIED REPAIR PACKET + DUAL-PLANE PREVIEW
        val livePkt = HawkeyeEngine.buildUnifiedRepairPacket(targetId = null, includeLogcat = true)
        val simHint = HawkeyeTopology.fixFor("E04", "P12", "S4", "parity delta hotcache", "delta 4.20 MG+1")
        val elapsed = System.currentTimeMillis() - t0
        emit(
            "\n[STAGE 6/6] UNIFIED AI REPAIR PACKET (COPY-READY | SECRETS REDACTED)\n" +
            "----------------------------------------------------------------------\n" +
            livePkt + "\n" +
            "----------------------------------------------------------------------\n" +
            "[DUAL-PLANE FAULT SIM PREVIEW (NO STATE MUTATED)]\n" +
            "  Simulated E04 drift (Render PnL=12.40 MG1 vs HotCache PnL=8.20 MG2) + Hot-DOM ${dom.elements.size} nodes on ${dom.activePkg}\n" +
            "  -> Auto Fix Hint: $simHint\n" +
            "======================================================================\n" +
            "DONE in ${elapsed}ms | Zero writes to FFTBOT, Firebase, or Q AI pane.\n" +
            "======================================================================"
        )
    }
}

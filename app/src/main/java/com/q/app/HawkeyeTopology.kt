package com.q.app

object HawkeyeTopology {

    data class NodeState(
        val id: String,
        val name: String,
        val desc: String,
        val files: String,
        @Volatile var status: String = "S", // S=STANDBY, O=NOMINAL, D=DRIFT, B=BROKEN
        @Volatile var version: String = "--",
        @Volatile var meta: String = "",
        @Volatile var updatedIst: String = ""
    )

    data class EdgeState(
        val id: String,
        val from: String,
        val to: String,
        val label: String,
        val invariant: String,
        val failureSig: String,
        val files: String,
        @Volatile var status: String = "S",
        @Volatile var latencyMs: Long? = null,
        @Volatile var badgeText: String = "",
        @Volatile var diff: String = "",
        @Volatile var updatedIst: String = ""
    )

    data class QuantumState(
        val id: String,
        val loop: String,
        val label: String,
        val node: String,
        val edge: String,
        val budgetMs: Long,
        val files: String,
        val invariant: String,
        val failureSig: String,
        @Volatile var status: String = "S",
        @Volatile var lastMs: Long? = null,
        @Volatile var lastError: String = "",
        @Volatile var updatedIst: String = ""
    )

    data class ProbeState(
        val id: String,
        val title: String,
        val spec: String,
        @Volatile var status: String = "S",
        @Volatile var summary: String = "Awaiting probe",
        @Volatile var expected: String = "--",
        @Volatile var actual: String = "--",
        @Volatile var delta: String = "--",
        @Volatile var checkedAtIst: String = "--"
    )

    data class AuditEvent(
        val ts: Long,
        val level: String,
        val loop: String,
        val quantumId: String,
        val edgeId: String,
        val nodeId: String,
        val ms: Long?,
        val msg: String,
        val detail: String
    )

    data class LiveFault(
        val signature: String,
        val plane: String, // BACKEND or FRONTEND
        val level: String, // ERR or DRIFT
        val entityId: String,
        val title: String,
        val msg: String,
        val diff: String,
        val fixHint: String,
        val files: String,
        val timeIst: String
    )

    fun word(st: String): String = when (st) {
        "O" -> "NOMINAL"
        "D" -> "DRIFT"
        "B" -> "FAULT"
        else -> "STANDBY"
    }

    fun initialNodes(): LinkedHashMap<String, NodeState> = linkedMapOf(
        "S1" to NodeState("S1", "Q Controller APK", "888znq/Q dual-WebView host, LocalRepoCache, DevHubClient, AiWebBridge, PatchOrchestrator, Hawkeye.", "DevHubClient.kt,AiWebBridge,PatchOrchestrator,LocalRepoCache"),
        "S2" to NodeState("S2", "AI Web DOM", "Reasoning oracle inside Q's bottom WebView coupled by DOM selectors & text contracts.", "AiWebBridge.kt"),
        "S3" to NodeState("S3", "FFTBOT Render Live", "888znq/FFTBOT Node.js trading server: /ping, /status, /trade, /dev/api/apply, /dev/api/push, /dev/api/rollback.", "devpatch.js,src/http-routes.js"),
        "S4" to NodeState("S4", "DEV_HUB Ledger", "DEV_HUB v4.1 Apps Script: LIVE_STATE, TRADES_LOG, DAILY_HISTORY, PATCH_AUDIT, REPO_MANIFEST, 5m & daily cron.", "DEV_HUB v4.1"),
        "S5" to NodeState("S5", "GitHub·Firebase·Deriv", "Durable truth: GitHub main history, Firebase RTDB boot secrets, Deriv WebSocket feed.", "GitHub main,Firebase RTDB,Deriv WS"),
        "S6" to NodeState("S6", "PC Toolchain", "Local Kali/Windows build, USB ADB setup, clasp deploy scripts.", "local_deploy.sh,adb_grant_hawkeye.sh")
    )

    fun initialEdges(): LinkedHashMap<String, EdgeState> = linkedMapOf(
        "E01" to EdgeState("E01", "S5", "S3", "Firebase Boot Secret Hydration", "GITHUB_TOKEN syncs on Render start <3000ms", "Missing token -> pushes fail silently. Gate push on hydration.", "Firebase RTDB"),
        "E02" to EdgeState("E02", "S5", "S3", "Deriv WS Market & Trade Feed", "UTC_DAY balance and trades stream is live", "bal:null or empty trades. Wait for warm socket.", "Deriv WS"),
        "E03" to EdgeState("E03", "S1", "S4", "Q <-> DEV_HUB Contract", "Pinned URL, ?action=prompt, specs= slice, UTC_DAY", "Pointer drift or payload shape mismatch. Re-pin URL.", "DevHubClient.kt"),
        "E04" to EdgeState("E04", "S3", "S4", "5m Cron Telemetry & PnL Parity", "/trade equals HotCache 1:1 per UTC_DAY including MG Step", "PnL or MG Step delta. Check Sheet '@' format / 5m cron.", "pollFftbotLive_,/trade"),
        "E05" to EdgeState("E05", "S1", "S2", "AI DOM Automation Bridge", "Inject, send, INFO vs PATCH stream watch", "Selector change or truncated stream.", "AiWebBridge.kt"),
        "E06" to EdgeState("E06", "S1", "S3", "Direct Fast-Path Plane", "/trade <250ms; apply <40ms server; graph=0ms", "Latency over budget. Profile apply stages.", "devpatch.js,/dev/api/apply"),
        "E07" to EdgeState("E07", "S3", "S5", "Async BG GitHub Commit", "Non-blocking persistence <5000ms with SHA conflict guard", "409 SHA drift or restart race.", "/dev/api/push"),
        "E08" to EdgeState("E08", "S5", "S3", "Tier 1 Auto-Redeploy Loop", "main webhook -> Render rebuild -> lastRestartEpoch advances", "Epoch stuck or commit SHA mismatch.", "/dev/api/rollback"),
        "E09" to EdgeState("E09", "S4", "S5", "Mirror & Fallback Sync", "GitHub tree = Drive mirror = REPO_MANIFEST", "Manifest empty or SHA mismatch. Re-sync tree.", "REPO_MANIFEST"),
        "E10" to EdgeState("E10", "S6", "S1", "Meta-Deploy Pipeline (S1 & S4)", "Gradle local/CI build & ADB grants", "Build or ADB grant failure.", "local_deploy.sh")
    )

    fun initialQuanta(): LinkedHashMap<String, QuantumState> = linkedMapOf(
        "P01" to QuantumState("P01", "L1", "Render Process Boot", "S3", "E01", 0, "boot_id,lastRestartEpoch", "Render /ping 200 and expected boot epoch", "Cold sleep or ephemeral disk wipe."),
        "P02" to QuantumState("P02", "L1", "Firebase Key Hydration", "S3", "E01", 3000, "GITHUB_TOKEN,Firebase RTDB", "GITHUB_TOKEN loaded before first push", "Missed async load breaks P21 silently."),
        "P03" to QuantumState("P03", "L1", "Deriv WS Connect", "S3", "E02", 0, "Deriv WS", "Balance non-null before /trade trusted", "Cold WS returns bal:null."),
        "P04" to QuantumState("P04", "L1", "Q WebViews + A11y Sight", "S1", "E10", 0, "MainActivity.kt,MyAccessibilityService.kt", "Both WebViews & Accessibility Hot-DOM active", "WebView load error or A11y disconnected."),
        "P06" to QuantumState("P06", "L2", "Q -> ?action=prompt Pointer", "S1", "E03", 0, "DevHubClient.kt", "DevHubClient URL matches live DEV_HUB deploy", "URL pointer drift."),
        "P07" to QuantumState("P07", "L2", "DEV_HUB Health & Pack", "S4", "E03", 0, "DEV_HUB v4.1", "Health OK & MAP/HotCache assembled", "Apps Script down or stale cache."),
        "P11" to QuantumState("P11", "L3", "/trade Direct Fetch", "S1", "E06", 250, "/trade,DevHubClient.kt", "mg.ladder and sessions.day0 match schema", "Schema drift or high RTT."),
        "P12" to QuantumState("P12", "L3", "5m Cron pollFftbotLive_", "S4", "E04", 0, "pollFftbotLive_,LIVE_STATE", "HotCache matches /trade within 5m", "Cron stalled or Sheets Date coercion."),
        "P13" to QuantumState("P13", "L3", "Daily Rollup 05:35 IST", "S4", "E04", 0, "DAILY_HISTORY", "day_mode == UTC_DAY", "Rollup boundary mismatch."),
        "P19" to QuantumState("P19", "L4", "Render /dev/api/apply", "S3", "E06", 40, "devpatch.js,/dev/api/apply", "apply <=40ms and graph=0ms", "Cold graph or slow apply."),
        "P21" to QuantumState("P21", "L4", "Async /dev/api/push", "S3", "E07", 5000, "/dev/api/push", "autoPush on & GH key hydrated", "409 SHA drift or missing token."),
        "P22" to QuantumState("P22", "L5", "Fallback specs= Slice", "S4", "E03", 0, "DEV_HUB v4.1", "specs= returns ==== SLICE: header", "Old deployment or MISSING_PATH."),
        "P23" to QuantumState("P23", "L5", "Redeploy SHA Parity", "S3", "E08", 0, "/dev/api/rollback,REPO_MANIFEST", "Render commit == GitHub main HEAD", "Auto-deploy pending or stuck.")
    )

    fun initialProbes(): LinkedHashMap<String, ProbeState> = linkedMapOf(
        "pointer" to ProbeState("pointer", "Pointer Parity", "Q DevHubClient.kt URL vs DEV_HUB live version & specs="),
        "commit" to ProbeState("commit", "Commit & Mirror Parity", "GitHub HEAD SHA vs Render boot vs DEV_HUB manifest"),
        "telemetry" to ProbeState("telemetry", "Telemetry Truth Parity", "Render /trade vs HotCache: balance, trades, net PnL, MG step"),
        "latency" to ProbeState("latency", "Latency Budget Compliance", "Server apply <=40ms (graph=0ms) & /trade RTT"),
        "liveness" to ProbeState("liveness", "Cron & Keep-Alive Liveness", "Render /ping 200, Deriv WS up, DEV_HUB sync age <10m")
    )

    fun fixFor(edgeId: String, quantumId: String, nodeId: String, msg: String, detail: String = ""): String {
        val e = edgeId.uppercase()
        val q = quantumId.uppercase()
        val n = nodeId.uppercase()
        val m = "$msg $detail".lowercase()
        return when {
            e == "OS_CRASH" || m.contains("keeps stopping") || m.contains("isn't responding") ->
                "App/WebView crash or ANR detected on screen. Copy this packet (includes Shizuku logcat & Hot-DOM) into your external AI in split-screen to pinpoint the exact crashing line."
            e == "WEBVIEW_ERR" || m.contains("ssl err") || m.contains("http 502") || m.contains("http 503") ->
                "Top/Bottom WebView failed to load. Check Render /ping liveness first; if Render is awake, reload the pane or inspect SSL/network logs in this packet."
            e == "UI_SCREEN_ERR" ->
                "On-screen error banner detected via Accessibility Hot-DOM. Inspect the captured DOM node and backend probes in this packet before retrying your action."
            Regex("cors|unreachable|network|status\\s*0|timed out").containsMatchIn(m) ->
                "Verify phone internet, check Render /ping returns HTTP 200, and confirm devpatch.js allows this endpoint."
            e == "E01" || q == "P02" || Regex("gh\\s*key|configured|hasToken").containsMatchIn(m) ->
                "Verify ghToken in Firebase /splitView/keys.json and restart Render so boot secret hydration succeeds."
            e == "E02" || q == "P03" || Regex("bal\\s*null|deriv").containsMatchIn(m) ->
                "Check Deriv WebSocket connection on Render /status and confirm the Deriv API token is valid."
            e == "E03" || q == "P06" || q == "P22" || Regex("ptr|specs|dev_hub").containsMatchIn(m) ->
                "Align DEV_HUB_URL in Q/DevHubClient.kt to the active pinned Apps Script deployment and verify ?action=slice returns ==== SLICE:."
            e == "E04" || q == "P12" || Regex("parity|delta|hotcache|cron stale").containsMatchIn(m) ->
                "Check the 5m Apps Script cron trigger (pollFftbotLive_), open ?action=hotcache&scope=today&refresh=1, and verify UTC_DAY (05:30 IST) cutoff parity."
            e == "E05" || n == "S2" || Regex("ready|selector|dom").containsMatchIn(m) ->
                "Check Q/AiWebBridge.kt DOM selectors, verify the active AI pane is logged in, and ensure no stalled generation is open."
            e == "E06" || q == "P19" || q == "P11" || Regex("apply|/trade").containsMatchIn(m) ->
                "Inspect Render /dev/api/state apply timings (scan/guard/graph/write) or check Q-to-Render network RTT."
            e == "E07" || q == "P21" || m.contains("push") ->
                "Confirm autoPush is enabled on Render /dev/api/state and the GitHub PAT has contents:write scope."
            e == "E08" || Regex("≠|sha|commit").containsMatchIn(m) ->
                "Render is running a different commit than GitHub main HEAD. Wait for Render auto-redeploy to finish or trigger a manual deploy on Render dashboard."
            e == "E09" || Regex("empty map|manifest").containsMatchIn(m) ->
                "Run ?action=map&repo=FFTBOT on DEV_HUB and check GitHub API rate limit / token."
            q == "P01" || n == "S3" || Regex("ping|ws=").containsMatchIn(m) ->
                "Render may be asleep or restarting. Open https://fftbot-8edi.onrender.com/ping to wake it and check Render logs + Deriv WS status."
            else ->
                "Copy the Unified Repair Packet below and paste it into your external AI in split-screen to diagnose the root cause safely."
        }
    }
}

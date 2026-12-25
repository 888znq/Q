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
        "S1" to NodeState("S1", "Q v6.0 Unified IDE", "Always-IDE 2-row Obsidian Dock, 11-repo switcher (GitHubRepoEngine), Draft-First Payload Capsule, QMiniClaudePane, FastVoice <-> G4 Live mic arbitration, QAutoUpdater + QHotTheme/QHotUi.", "MainActivity.kt,GitHubRepoEngine.kt,PatchOrchestrator.kt,LocalRepoCache.kt,GeminiLiveVoice.kt"),
        "S2" to NodeState("S2", "AI Plane: G4 Live + Pane", "models/gemini-4-live (audio + JPEG vision + set_prompt/click_payload), Universal AI Web Pane (ClaudeAskBridge), Direct REST fallback (gemini-4-hydrogen).", "GeminiLiveVoice.kt,ClaudeAskBridge.kt,DirectApiPatchLoop.kt,GeminiApiClient.kt"),
        "S3" to NodeState("S3", "Live Targets: Render + Pages", "888znq/FFTBOT Render live server (/ping, /status, /trade, /dev/api/apply, /dev/api/push) + GitHub Pages live web apps.", "src/devpatch.js,GitHub Pages"),
        "S4" to NodeState("S4", "DEV_HUB Ledger", "DEV_HUB v4.1 Apps Script: LIVE_STATE, TRADES_LOG, DAILY_HISTORY, PATCH_AUDIT, REPO_MANIFEST, 5m & daily cron.", "DEV_HUB v4.1"),
        "S5" to NodeState("S5", "GitHub · Firebase · Deriv", "Durable truth: GitHub Git Data API atomic commits, CI Releases, Firebase RTDB boot secrets + q_device heartbeat + SSE flight recorder, Deriv WS.", "GitHub main,Firebase RTDB,Deriv WS"),
        "S6" to NodeState("S6", "PC Toolchain + CI OTA", "Windows 11 local_deploy.ps1, adb_grant_all.ps1 + q_grant_all.sh (66 perms + Shizuku + A11y), q_force_test.ps1, and CI silent Shizuku OTA.", "local_deploy.ps1,q_grant_all.sh,QAutoUpdater.kt")
    )

    fun initialEdges(): LinkedHashMap<String, EdgeState> = linkedMapOf(
        "E01" to EdgeState("E01", "S5", "S3", "Firebase Boot Secret Hydration", "GITHUB_TOKEN & geminiKey sync on start <3000ms", "Missing token -> pushes or Gemini calls fail silently.", "Firebase RTDB"),
        "E02" to EdgeState("E02", "S5", "S3", "Deriv WS Market & Trade Feed", "UTC_DAY balance and trades stream is live", "bal:null or empty trades. Wait for warm socket.", "Deriv WS"),
        "E03" to EdgeState("E03", "S1", "S4", "Q <-> DEV_HUB Contract", "Pinned URL, ?action=prompt, specs= slice, UTC_DAY", "Pointer drift or payload shape mismatch. Re-pin URL.", "DevHubClient.kt"),
        "E04" to EdgeState("E04", "S3", "S4", "5m Cron Telemetry & PnL Parity", "/trade equals HotCache 1:1 per UTC_DAY including MG Step", "PnL or MG Step delta. Check Sheet '@' format / 5m cron.", "pollFftbotLive_,/trade"),
        "E05" to EdgeState("E05", "S1", "S2", "G4 Live + Universal AI Pane", "Exclusive mic arbitration, set_prompt -> click_payload, ClaudeAskBridge & Direct REST", "WS drop, mic clash, pane stall, or thread error.", "GeminiLiveVoice.kt,ClaudeAskBridge.kt,DirectApiPatchLoop.kt"),
        "E06" to EdgeState("E06", "S1", "S3", "Direct Fast-Path & Pages Plane", "FFTBOT /trade <250ms & apply <40ms server; universal repos reload Pages live", "Latency over budget or stale WebView cache.", "src/devpatch.js,GitHubRepoEngine.kt"),
        "E07" to EdgeState("E07", "S3", "S5", "Atomic GitHub Commit + BG Push", "FFTBOT BG push <5000ms; universal repos atomic Git Data API commit", "409 SHA drift, missing PAT, or SYNTAX_GUARD reject.", "/dev/api/push,GitHubRepoEngine.kt"),
        "E08" to EdgeState("E08", "S5", "S3", "Render & GitHub Pages Deploy", "main push -> Render rebuild or Pages build poll -> reload", "Epoch stuck or Pages workflow failed.", "/dev/api/rollback,GitHubRepoEngine.kt"),
        "E09" to EdgeState("E09", "S4", "S5", "Mirror & Fallback Sync", "GitHub tree = Drive mirror = REPO_MANIFEST", "Manifest empty or SHA mismatch. Re-sync tree.", "REPO_MANIFEST"),
        "E10" to EdgeState("E10", "S6", "S1", "USB Deploy + CI Shizuku OTA", "local_deploy.ps1 + 66 ADB perms + Shizuku + A11y; CI silent OTA", "PermGate lock, A11y unbound, or stale OTA versionCode.", "local_deploy.ps1,q_grant_all.sh,QAutoUpdater.kt")
    )

    fun initialQuanta(): LinkedHashMap<String, QuantumState> = linkedMapOf(
        "P01" to QuantumState("P01", "L1", "Render Process Boot", "S3", "E01", 0, "boot_id,lastRestartEpoch", "Render /ping 200 and expected boot epoch", "Cold sleep or ephemeral disk wipe."),
        "P02" to QuantumState("P02", "L1", "Firebase Key Hydration", "S3", "E01", 3000, "GITHUB_TOKEN,geminiKey,Firebase RTDB", "GITHUB_TOKEN & geminiKey loaded before first call/push", "Missed async load breaks P08/P21 silently."),
        "P03" to QuantumState("P03", "L1", "Deriv WS Connect", "S3", "E02", 0, "Deriv WS", "Balance non-null before /trade trusted", "Cold WS returns bal:null."),
        "P04" to QuantumState("P04", "L1", "Always-IDE Dock + A11y + Mic", "S1", "E10", 0, "MainActivity.kt,MyAccessibilityService.kt,FastVoiceService.kt", "2-row Obsidian Dock, A11y bound, Normal <-> IDE mic arbitration", "A11y unbound or mic clash. Run adb_grant_all.ps1."),
        "P05" to QuantumState("P05", "L1", "Multi-Repo RAM Mirror", "S1", "E06", 0, "LocalRepoCache.kt,GitHubRepoEngine.kt", "Active repo hydrated in RAM (0ms slice)", "Stale RAM mirror breaks P15/P19 anchors."),
        "P06" to QuantumState("P06", "L2", "Q -> ?action=prompt Pointer", "S1", "E03", 0, "DevHubClient.kt", "DevHubClient URL matches live DEV_HUB deploy", "URL pointer drift."),
        "P07" to QuantumState("P07", "L2", "DEV_HUB Health & Pack", "S4", "E03", 0, "DEV_HUB v4.1", "Health OK & MAP/HotCache assembled", "Apps Script down or stale cache."),
        "P08" to QuantumState("P08", "L2", "Gemini 4 Live WS + Vision/DOM", "S1", "E05", 0, "GeminiLiveVoice.kt,Gemini4LiveConfig.kt", "Bidi WS open with exclusive mic, JPEG frames, WebView+A11y DOM", "WS drop, mic rms=0 stall, or invalid geminiKey."),
        "P09" to QuantumState("P09", "L2", "AI Plane Armed (Pane + G4 API)", "S2", "E05", 0, "QMiniClaudePane.kt,ClaudeAskBridge.kt,DirectApiPatchLoop.kt", "Universal AI pane or Direct G4 API armed", "AI pane logged out/stalled or HTTP 429/404."),
        "P11" to QuantumState("P11", "L3", "/trade Direct Fetch", "S1", "E06", 250, "/trade,DevHubClient.kt", "mg.ladder and sessions.day0 match schema", "Schema drift or high RTT."),
        "P12" to QuantumState("P12", "L3", "5m Cron pollFftbotLive_", "S4", "E04", 0, "pollFftbotLive_,LIVE_STATE", "HotCache matches /trade within 5m", "Cron stalled or Sheets Date coercion."),
        "P13" to QuantumState("P13", "L3", "Daily Rollup 05:35 IST", "S4", "E04", 0, "DAILY_HISTORY", "day_mode == UTC_DAY", "Rollup boundary mismatch."),
        "P14" to QuantumState("P14", "L3", "Gemini Voice / Trade Reply", "S2", "E05", 0, "GeminiLiveVoice.kt,DirectApiPatchLoop.kt", "Exact live /trade numbers spoken or returned", "Fabricated numbers or API error."),
        "P15" to QuantumState("P15", "L4", "0ms Multi-Repo RAM Slice", "S1", "E06", 50, "LocalRepoCache.kt,PatchOrchestrator.kt", "localAutoSlice hits target lines <50ms", "Stale RAM or anchor truncation."),
        "P16" to QuantumState("P16", "L4", "Draft-First Payload Capsule", "S1", "E05", 0, "MainActivity.kt,GeminiLiveVoice.kt", "set_prompt drafts live; click_payload fires only on command", "Premature fire or empty draft."),
        "P17" to QuantumState("P17", "L4", "AI Pane / Direct Patch + Repair", "S2", "E05", 0, "ClaudeAskBridge.kt,PatchOrchestrator.kt", "Valid ==== FILE: + ===SPLIT=== diff + self-repair", "PULL limit hit or repeated CHUNK_NOT_FOUND."),
        "P18" to QuantumState("P18", "L4", "FFTBOT vs Universal Repo Router", "S1", "E06", 0, "PatchOrchestrator.kt,GitHubRepoEngine.kt", "FFTBOT -> Render hot-apply; others -> atomic Git Data API", "Wrong router branch or missing GitHub PAT."),
        "P19" to QuantumState("P19", "L4", "Render /dev/api/apply", "S3", "E06", 40, "src/devpatch.js,/dev/api/apply", "apply <=40ms and graph=0ms", "Cold graph or slow apply."),
        "P20" to QuantumState("P20", "L4", "RAM Patch + Dynamic Reload", "S1", "E06", 400, "LocalRepoCache.kt,PatchOrchestrator.kt,MainActivity.kt", "RAM updated, active WebView reloaded & verified live", "Stale cache or voice missed [PATCH_VERIFIED_LIVE]."),
        "P21" to QuantumState("P21", "L4", "Atomic GitHub Commit / BG Push", "S3", "E07", 5000, "/dev/api/push,GitHubRepoEngine.kt", "Transactional commit lands on main with matching SHA", "409 SHA drift, SYNTAX_GUARD reject, or missing PAT."),
        "P22" to QuantumState("P22", "L5", "Fallback specs= Slice", "S4", "E03", 0, "DEV_HUB v4.1", "specs= returns ==== SLICE: header", "Old deployment or MISSING_PATH."),
        "P23" to QuantumState("P23", "L5", "Render / Pages Poll + ROLLBACK", "S3", "E08", 0, "/dev/api/rollback,GitHubRepoEngine.kt", "Render/Pages deploy completes & matches HEAD", "Deploy pending, Pages failed, or invalid prev_blob_sha."),
        "P24" to QuantumState("P24", "L5", "PC Toolchain + CI Shizuku OTA", "S6", "E10", 0, "local_deploy.ps1,q_grant_all.sh,QAutoUpdater.kt", "Monotonic epoch OTA + 66 ADB perms + Shizuku + A11y", "Shizuku offline, A11y unbound, or OTA regression.")
    )

    fun initialProbes(): LinkedHashMap<String, ProbeState> = linkedMapOf(
        "pointer" to ProbeState("pointer", "Pointer Parity", "Q DevHubClient.kt URL vs DEV_HUB live version & specs="),
        "commit" to ProbeState("commit", "Commit & Mirror Parity", "GitHub HEAD SHA vs Render boot vs DEV_HUB manifest"),
        "telemetry" to ProbeState("telemetry", "Telemetry Truth Parity", "Render /trade vs HotCache: balance, trades, net PnL, MG step"),
        "latency" to ProbeState("latency", "Latency Budget Compliance", "Server apply <=40ms (graph=0ms) & /trade RTT"),
        "liveness" to ProbeState("liveness", "Cron & Keep-Alive Liveness", "Render /ping 200, Deriv WS up, DEV_HUB sync age <10m"),
        "ota" to ProbeState("ota", "Q Device & CI OTA Parity", "Installed Q verName/verCode, Shizuku, A11y, Mic & Repo vs CI release")
    )

    fun fixFor(edgeId: String, quantumId: String, nodeId: String, msg: String, detail: String = ""): String {
        val e = edgeId.uppercase()
        val q = quantumId.uppercase()
        val n = nodeId.uppercase()
        val m = "$msg $detail".lowercase()
        return when {
            e == "OS_CRASH" || m.contains("keeps stopping") || m.contains("isn't responding") ->
                "App/WebView crash or ANR detected on screen. Send this packet to Q Payload or inspect Shizuku logcat + Hot-DOM."
            e == "WEBVIEW_ERR" || m.contains("ssl err") || m.contains("http 502") || m.contains("http 503") ->
                "Active repo WebView failed to load. Check Render /ping or GitHub Pages status, then reload."
            e == "UI_SCREEN_ERR" ->
                "On-screen error banner detected via Accessibility Hot-DOM. Inspect the captured DOM node before retrying."
            Regex("cors|unreachable|network|status\\s*0|timed out").containsMatchIn(m) ->
                "Verify phone internet, check Render /ping returns HTTP 200, and confirm CORS headers on the target."
            e == "E01" || q == "P02" || Regex("gh\\s*key|configured|hastoken").containsMatchIn(m) ->
                "Verify ghToken in Firebase /splitView/keys.json (or /third_eye_audit/config.json) and restart Render."
            e == "E02" || q == "P03" || Regex("bal\\s*null|deriv").containsMatchIn(m) ->
                "Check Deriv WebSocket connection on Render /status and confirm the Deriv API token is valid."
            e == "E03" || q == "P06" || q == "P22" || Regex("ptr|specs|dev_hub").containsMatchIn(m) ->
                "Align DEV_HUB_URL in Q/DevHubClient.kt to the active pinned Apps Script deployment and verify ?action=slice."
            e == "E04" || q == "P12" || Regex("parity|delta|hotcache|cron stale").containsMatchIn(m) ->
                "Check the 5m Apps Script cron trigger (pollFftbotLive_), open ?action=hotcache&scope=today&refresh=1, and verify UTC_DAY parity."
            e == "E05" || n == "S2" || Regex("ready|selector|dom|gemini|live|mic").containsMatchIn(m) ->
                "Verify Universal Mic Arbitration (Normal=FastVoice, IDE=G4 Live), inspect QMiniClaudePane login state, or check GeminiApiClient key."
            e == "E06" || q == "P19" || q == "P11" || Regex("apply|/trade").containsMatchIn(m) ->
                "Inspect Render /dev/api/state apply timings (scan/guard/graph/write) or check Q-to-Render network RTT."
            e == "E07" || q == "P21" || m.contains("push") ->
                "Confirm autoPush on Render or GitHub PAT contents:write scope in GitHubRepoEngine."
            e == "E08" || Regex("sha|commit|pages").containsMatchIn(m) ->
                "Wait for Render auto-redeploy or GitHub Pages workflow to finish, then hard-reload the active repo pane."
            e == "E09" || Regex("empty map|manifest").containsMatchIn(m) ->
                "Run ?action=map&repo=FFTBOT on DEV_HUB and check GitHub API rate limit / token."
            e == "E10" || q == "P24" || Regex("ota|shizuku|a11y|perm").containsMatchIn(m) ->
                "Run local_deploy.ps1 (grants 66 ADB perms + Shizuku + A11y) or trigger ota_kick broadcast."
            q == "P01" || n == "S3" || Regex("ping|ws=").containsMatchIn(m) ->
                "Render may be asleep or restarting. Open https://fftbot-8edi.onrender.com/ping and check Deriv WS status."
            else ->
                "Inspect live diff, recent events, and captured DOM in this packet to isolate the failing contract."
        }
    }
}
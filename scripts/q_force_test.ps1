param([switch]$SkipBuild)
$ErrorActionPreference = "Continue"
$qDir = (Resolve-Path (Join-Path $PSScriptRoot "..")).Path
$reportPath = Join-Path $qDir "_force_test_report.txt"
$utf8 = [System.Text.UTF8Encoding]::new($false)
$sb = [System.Text.StringBuilder]::new()
$results = New-Object System.Collections.Generic.List[object]

function Log-Line($t) { [void]$sb.AppendLine($t); Write-Host $t }
function Add-Result($id, $name, $status, $detail) {
    $results.Add([pscustomobject]@{ Id=$id; Name=$name; Status=$status; Detail=$detail })
    $color = switch ($status) { "PASS" { "Green" } "WARN" { "Yellow" } default { "Red" } }
    Write-Host ("[{0,-4}] {1,-3} {2,-34} | {3}" -f $status, $id, $name, $detail) -ForegroundColor $color
}
function Dump-UiXml($tag) {
    $remote = "/data/local/tmp/q_ui_$tag.xml"
    $local  = Join-Path $env:TEMP "q_ui_$tag.xml"
    for ($try = 1; $try -le 4; $try++) {
        Remove-Item $local -Force -ErrorAction SilentlyContinue
        $cmdOut = (& adb shell "uiautomator dump --compressed $remote 2>&1" 2>$null) -join " "
        if ($cmdOut -notmatch "dumped to") {
            $cmdOut = (& adb shell "uiautomator dump $remote 2>&1" 2>$null) -join " "
        }
        & adb pull $remote $local *> $null
        & adb shell rm -f $remote *> $null
        if (Test-Path $local) {
            $txt = [System.IO.File]::ReadAllText($local, $utf8)
            if ($txt.Length -gt 200) { return $txt }
        }
        Start-Sleep -Milliseconds 600
    }
    return ""
}
function Find-NodeCenter($xmlText, $label) {
    if (-not $xmlText) { return $null }
    try {
        [xml]$doc = $xmlText
        foreach ($n in $doc.SelectNodes("//node")) {
            $tx = [string]$n.GetAttribute("text")
            if ($tx -eq $label -or $tx.Trim() -eq $label) {
                $b = [string]$n.GetAttribute("bounds")
                if ($b -match '\[(\d+),(\d+)\]\[(\d+),(\d+)\]') {
                    $cx = [int](([int]$Matches[1] + [int]$Matches[3]) / 2)
                    $cy = [int](([int]$Matches[2] + [int]$Matches[4]) / 2)
                    return @($cx, $cy)
                }
            }
        }
    } catch {}
    return $null
}
function Get-ResumedActivity {
    ((& adb shell "dumpsys activity activities 2>/dev/null | grep -E 'mResumedActivity|topResumedActivity'" 2>$null) -join "`n").Trim()
}
function Is-FastVoiceRunning {
    ((& adb shell "dumpsys activity services com.q.app/.fastvoice.FastVoiceService 2>/dev/null" 2>$null) -join "`n") -match 'ServiceRecord\{.*FastVoiceService'
}
function Get-QState {
    & adb shell "am broadcast -a com.q.app.AUTO_TEST --es cmd dump_state" *> $null
    Start-Sleep -Milliseconds 400
    $line = (& adb logcat -d -s Q_STATE:I 2>$null | Select-Object -Last 1)
    return ([string]$line).Trim()
}

Log-Line "=== Q UNIFIED FORCE-TEST REPORT ($(Get-Date -Format 'yyyy-MM-dd HH:mm:ss')) ==="
Log-Line ("Git HEAD  : " + (git -C $qDir log -1 --oneline 2>$null))
Log-Line ("Git Dirty : " + ((git -C $qDir status --short 2>$null) -join "; "))

& adb logcat -c 2>$null
& adb shell "input keyevent KEYCODE_WAKEUP; wm dismiss-keyguard" 2>$null

# F1: Build & Deploy
if (-not $SkipBuild) {
    try {
        $deployOut = & "$qDir\scripts\local_deploy.ps1" 2>&1 | Out-String
        if ($deployOut -match "DONE: Installed versionCode=(\d+)") {
            Add-Result "F1" "Build & USB Deploy" "PASS" "Installed verCode=$($Matches[1])"
        } elseif ($deployOut -match "BUILD SUCCESSFUL" -and $deployOut -match "Success") {
            Add-Result "F1" "Build & USB Deploy" "PASS" "Build + Streamed Install Success"
        } else {
            Add-Result "F1" "Build & USB Deploy" "FAIL" ($deployOut.Trim().Split("`n")[-5..-1] -join " | ")
        }
    } catch {
        Add-Result "F1" "Build & USB Deploy" "FAIL" $_.Exception.Message
    }
} else {
    & "$qDir\scripts\adb_grant_all.ps1" -Serial "" -NoLaunch | Out-Null
    Add-Result "F1" "Build & USB Deploy" "PASS" "Skipped build; ran adb_grant_all.ps1"
}

Start-Sleep -Seconds 2

# F2: Permissions + Accessibility + Shizuku
$a11ySvc    = ((& adb shell settings get secure enabled_accessibility_services 2>$null) -join "").Trim()
$a11yOn     = ((& adb shell settings get secure accessibility_enabled 2>$null) -join "").Trim()
$a11yBound  = ((& adb shell "dumpsys accessibility 2>/dev/null | grep -c 'com.q.app/com.q.app.MyAccessibilityService'" 2>$null) -join "").Trim()
$shizPid    = ((& adb shell "pidof shizuku_server 2>/dev/null" 2>$null) -join "").Trim()
$pkgDump    = (& adb shell "dumpsys package com.q.app 2>/dev/null" 2>$null)
$grantedCnt = ($pkgDump | Select-String "granted=true").Count
$deniedList = @($pkgDump | Select-String "granted=false" | ForEach-Object { ($_.Line.Trim() -split ':')[0] } | Select-Object -Unique)
$ovOp       = ((& adb shell "appops get com.q.app SYSTEM_ALERT_WINDOW 2>/dev/null" 2>$null) -join " ").Trim()
$rsOp       = ((& adb shell "appops get com.q.app ACCESS_RESTRICTED_SETTINGS 2>/dev/null" 2>$null) -join " ").Trim()

$f2Status = if ($a11yOn -eq "1" -and [int]($a11yBound -replace '\D','') -gt 0) { "PASS" } else { "FAIL" }
Add-Result "F2" "ADB Grants + A11y + Shizuku" $f2Status "a11yOn=$a11yOn bound=$a11yBound shizPid=$shizPid granted=$grantedCnt denied=$($deniedList.Count)"

# F3: PermGate Auto-Pass + manual_inspect UI
& adb shell "am start -W -n com.q.app/.PermGateActivity" *> $null
Start-Sleep -Seconds 2
$resumed1 = Get-ResumedActivity
$f3Auto = ($resumed1 -match 'com\.q\.app/\.MainActivity')
& adb shell "am start -W -n com.q.app/.PermGateActivity -a com.q.app.MANUAL_INSPECT --ez manual_inspect true" *> $null
Start-Sleep -Seconds 2
$uiPerm = Dump-UiXml "perm"
$f3Man = ($uiPerm -match 'PERMISSIONS')
if ($f3Auto -and $f3Man) {
    Add-Result "F3" "PermGate Auto-Pass & Clean UI" "PASS" "Auto-routed to MainActivity; manual_inspect stayed open & rendered"
} else {
    Add-Result "F3" "PermGate Auto-Pass & Clean UI" "FAIL" "autoPass=$f3Auto | manualUi=$f3Man (xmlLen=$($uiPerm.Length), resumed=$(Get-ResumedActivity))"
}

# F4: Normal Mode Default + Offline FastVoice
& adb shell "am start -W -n com.q.app/.MainActivity" *> $null
Start-Sleep -Seconds 2
$uiNorm = Dump-UiXml "norm"
$fvNorm = Is-FastVoiceRunning
$hasNormBtn = ($uiNorm -match 'text="NORM"')
$hasIdeBtn  = ($uiNorm -match 'text="IDE"')
$hasFomoBtn = ($uiNorm -match 'text="FOMO"')
$stNorm = Get-QState
if ($hasIdeBtn -and $hasFomoBtn -and $fvNorm -and ($stNorm -match 'ide=false')) {
    Add-Result "F4" "Normal Mode + FastVoice Armed" "PASS" "IDE/FOMO=$hasIdeBtn/$hasFomoBtn (ide=false) | FastVoice=RUNNING"
} else {
    Add-Result "F4" "Normal Mode + FastVoice Armed" "FAIL" "NORM=$hasNormBtn IDE=$hasIdeBtn FOMO=$hasFomoBtn | FastVoice=$fvNorm"
}

# F5: FomoActivity Dashboard Launch
& adb shell "am start -W -n com.q.app/.FomoActivity" *> $null
Start-Sleep -Seconds 2
$resumedFomo = Get-ResumedActivity
$f5Ok = ($resumedFomo -match 'com\.q\.app/\.FomoActivity')
Add-Result "F5" "FomoActivity Bare-Metal Dash" $(if ($f5Ok) { "PASS" } else { "FAIL" }) "resumed=$($resumedFomo -replace '\s+',' ')"

# Return cleanly to singleTask MainActivity
& adb shell "am start -W -n com.q.app/.MainActivity" *> $null
Start-Sleep -Seconds 2
$uiNorm2 = Dump-UiXml "norm2"

# F6: Tap IDE -> FastVoice STOPS + GitHub Repo Tabs Render
$idePt = Find-NodeCenter $uiNorm2 "IDE"
$uiIde = ""
$stIde = ""
if ($idePt) {
    & adb shell input tap $idePt[0] $idePt[1]
    Start-Sleep -Seconds 3
    $fvIde = Is-FastVoiceRunning
    $uiIde = Dump-UiXml "ide"
    $stIde = Get-QState
    $hasAi  = ($uiIde -match 'text="AI"')
    $hasTab = ($uiIde -match 'text="FFTBOT"|text="PTT"|text="Q"|text="QFomo"')
    if (-not $fvIde -and $hasAi -and $hasTab) {
        Add-Result "F6" "IDE Switch + Mic Arbitration" "PASS" "Tap IDE ($($idePt[0]),$($idePt[1])) -> FastVoice=STOPPED | AI+RepoTabs visible"
    } else {
        Add-Result "F6" "IDE Switch + Mic Arbitration" "FAIL" "FastVoice=$fvIde | hasAI=$hasAi | hasRepoTabs=$hasTab | state=$stIde"
    }
} else {
    Add-Result "F6" "IDE Switch + Mic Arbitration" "FAIL" "IDE button missing in norm2 (xmlLen=$($uiNorm2.Length), resumed=$(Get-ResumedActivity))"
}

# F7: Tap AI pane toggle & return to NORM -> FastVoice resumes
$aiPt   = Find-NodeCenter $uiIde "AI"
$normPt = Find-NodeCenter $uiIde "NORM"
$stAi = ""; $stBack = ""
if ($aiPt -and $normPt) {
    & adb shell input tap $aiPt[0] $aiPt[1]
    Start-Sleep -Seconds 2
    $stAi = Get-QState
    & adb shell input tap $normPt[0] $normPt[1]
    Start-Sleep -Seconds 2
    $fvBack = Is-FastVoiceRunning
    $stBack = Get-QState
    if ($fvBack -and $stAi -match 'aiVis=true') {
        Add-Result "F7" "AI Pane Toggle + Return NORM" "PASS" "AI opened (aiVis=true) -> NORM returned -> FastVoice=RUNNING"
    } else {
        Add-Result "F7" "AI Pane Toggle + Return NORM" $(if ($fvBack) { "WARN" } else { "FAIL" }) "afterAI=[$stAi] | afterNORM=[$stBack] | fv=$fvBack"
    }
} else {
    Add-Result "F7" "AI Pane Toggle + Return NORM" "FAIL" "Missing bounds: AI=$($null -ne $aiPt) NORM=$($null -ne $normPt)"
}

# F8: Broadcast hooks + Logcat crash scan
& adb shell "am broadcast -a com.q.app.AUTO_TEST --es cmd preview_ok" *> $null
Start-Sleep -Seconds 1
$crashes = @(& adb logcat -d -v time *:E 2>$null | Select-String -Pattern 'FATAL EXCEPTION|AndroidRuntime|com\.q\.app|FastVoice|QUnifiedA11y|GitHubRepoEngine|PatchOrchestrator' | Select-Object -Last 30)
$hasFatal = ($crashes | Select-String "FATAL EXCEPTION").Count -gt 0
Add-Result "F8" "Broadcasts & Crash Scan" $(if (-not $hasFatal) { "PASS" } else { "FAIL" }) "fatal=$hasFatal | errorLines=$($crashes.Count)"

# Save full report
[void]$sb.AppendLine("`n=== SUMMARY TABLE ===")
foreach ($r in $results) {
    [void]$sb.AppendLine(("[{0,-4}] {1,-3} {2,-34} | {3}" -f $r.Status, $r.Id, $r.Name, $r.Detail))
}
[void]$sb.AppendLine("`n=== Q_STATE SNAPSHOTS ===")
[void]$sb.AppendLine("NORM      : $stNorm")
[void]$sb.AppendLine("IDE       : $stIde")
[void]$sb.AppendLine("AFTER_AI  : $stAi")
[void]$sb.AppendLine("AFTER_NORM: $stBack")
[void]$sb.AppendLine("`n=== PERMISSION & SYSTEM SNAPSHOT ===")
[void]$sb.AppendLine("A11y Services : $a11ySvc")
[void]$sb.AppendLine("A11y Enabled  : $a11yOn | BoundHits=$a11yBound")
[void]$sb.AppendLine("Shizuku PID   : $shizPid")
[void]$sb.AppendLine("Restricted Op : $rsOp")
[void]$sb.AppendLine("Overlay Op    : $ovOp")
[void]$sb.AppendLine("Granted Perms : $grantedCnt | Denied ($($deniedList.Count)): $($deniedList -join ', ')")
[void]$sb.AppendLine("`n=== IDE BAR VISIBLE LABELS ===")
if ($uiIde) {
    $lbls = [regex]::Matches($uiIde, 'text="([^"]+)"') | ForEach-Object { $_.Groups[1].Value } | Where-Object { $_.Trim().Length -gt 0 } | Select-Object -Unique -First 45
    [void]$sb.AppendLine(($lbls -join " | "))
} else {
    [void]$sb.AppendLine("(no IDE UI dump)")
}
[void]$sb.AppendLine("`n=== LOGCAT ERRORS (LAST 30) ===")
if ($crashes.Count -gt 0) { foreach ($c in $crashes) { [void]$sb.AppendLine($c.Line) } } else { [void]$sb.AppendLine("(none)") }

[System.IO.File]::WriteAllText($reportPath, $sb.ToString(), $utf8)
Write-Host "`n[REPORT SAVED] $reportPath" -ForegroundColor Cyan
Get-Content $reportPath | Select-Object -First 45

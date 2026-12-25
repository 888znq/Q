param(
    [switch]$BuildOnly,
    [switch]$Release
)
$ErrorActionPreference = "Stop"
$QDir = (Resolve-Path (Join-Path $PSScriptRoot "..")).Path
Set-Location $QDir

$dump = cmd /c "adb shell dumpsys package com.q.app 2>nul"
$match = $dump | Select-String -Pattern "versionCode=(\d+)" | Select-Object -First 1
$epochVc = [int][Math]::Floor(([DateTime]::UtcNow - [DateTime]'1970-01-01T00:00:00Z').TotalSeconds) - 1700000000
$curVc = if ($match) { [int]$match.Matches[0].Groups[1].Value } else { 0 }
$nextVc = [Math]::Max($curVc + 1, $epochVc)
$verName = if ($Release) { "local.$nextVc" } else { "local.$nextVc-fast" }
$modeLabel = if ($Release) { "RELEASE (R8)" } else { "FAST DEBUG (same keystore)" }

Write-Host "=== Building Q $verName (verCode=$nextVc | $modeLabel) ===" -ForegroundColor Cyan
$sw = [Diagnostics.Stopwatch]::StartNew()

if ($Release) {
    $gradleArgs = @(
        "assembleRelease",
        "-x", "lintVitalAnalyzeRelease",
        "-PverCode=$nextVc",
        "-PverName=$verName"
    )
    $apk = Join-Path $QDir "app\build\outputs\apk\release\app-release.apk"
} else {
    $gradleArgs = @(
        "assembleDebug",
        "-PverCode=$nextVc",
        "-PverName=$verName"
    )
    $apk = Join-Path $QDir "app\build\outputs\apk\debug\app-debug.apk"
}

& .\gradlew.bat @gradleArgs
if ($LASTEXITCODE -ne 0) { throw "Gradle build failed (exit $LASTEXITCODE)" }
$buildSec = $sw.Elapsed.TotalSeconds

if (-not (Test-Path $apk)) { throw "APK not found at $apk" }
$info = Get-Item $apk
Write-Host ("Built APK in {0:N1}s: {1} ({2:N1} KB)" -f $buildSec, $info.FullName, ($info.Length / 1KB)) -ForegroundColor Green

if ($BuildOnly) { return }

Write-Host "=== Installing over USB (preserving logins) ===" -ForegroundColor Cyan
& adb install -r $apk
if ($LASTEXITCODE -ne 0) { throw "adb install failed (exit $LASTEXITCODE)" }

# Stop old process BEFORE granting Accessibility & Shizuku so force-stop never unbinds A11y
& adb shell "am force-stop com.q.app; am force-stop com.q.fomo" 2>$null

Write-Host "=== Granting ALL Permissions + Shizuku + Force-Binding Accessibility ===" -ForegroundColor Cyan
$grantScript = Join-Path $PSScriptRoot "adb_grant_all.ps1"
if (Test-Path $grantScript) {
    try { & $grantScript -Serial "" -NoLaunch } catch { Write-Host "Permission grant warning: $($_.Exception.Message)" -ForegroundColor Yellow }
}
& adb shell 'am start -n com.q.app/.PermGateActivity'
Write-Output ("=== DONE: Installed versionCode=$nextVc (total {0:N1}s) ===" -f $sw.Elapsed.TotalSeconds)
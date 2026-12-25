param(
    [string]$Serial = "",
    [string]$Pkg = "com.q.app",
    [switch]$NoLaunch
)
$adb = if ($Serial) { @("-s", $Serial) } else { @() }
$targetLabel = if ($Serial) { $Serial } else { "auto" }
$shLocal = Join-Path $PSScriptRoot "q_grant_all.sh"
if (-not (Test-Path $shLocal)) { throw "Missing $shLocal" }

Write-Host "=== GRANTING MAXIMUM ADB PERMISSIONS + SHIZUKU + ACCESSIBILITY ($targetLabel) ===" -ForegroundColor Cyan
$sw = [Diagnostics.Stopwatch]::StartNew()

$noLaunchFlag = if ($NoLaunch) { "1" } else { "0" }
$prevPref = $ErrorActionPreference
$ErrorActionPreference = "Continue"
try {
    & adb @adb push $shLocal /data/local/tmp/q_grant_all.sh *> $null
    $lines = @(& adb @adb shell sh /data/local/tmp/q_grant_all.sh $Pkg $noLaunchFlag 2>&1)
    & adb @adb shell rm -f /data/local/tmp/q_grant_all.sh *> $null
} finally {
    $ErrorActionPreference = $prevPref
}

$vals = @{}
foreach ($ln in $lines) {
    $s = [string]$ln
    if ($s -match '^(A11Y_SVC|A11Y_ON|A11Y_BOUND|SHIZUKU_PID|RESTRICTED|OVERLAY|GRANTED_CNT)=(.*)$') {
        $vals[$Matches[1]] = $Matches[2].Trim()
    }
}

Write-Host ("A11y services   : " + $vals['A11Y_SVC']) -ForegroundColor Green
Write-Host ("A11y enabled    : " + $vals['A11Y_ON'] + " (bound hits=" + $vals['A11Y_BOUND'] + ")") -ForegroundColor Green
Write-Host ("Shizuku server  : " + $(if ($vals['SHIZUKU_PID']) { "RUNNING (pid=" + $vals['SHIZUKU_PID'] + ")" } else { "not running / not installed" })) -ForegroundColor Green
Write-Host ("Permissions OK  : " + $vals['GRANTED_CNT'] + " granted=true in PackageManager") -ForegroundColor Green
Write-Host ("Restricted op   : " + $vals['RESTRICTED']) -ForegroundColor Green
Write-Host ("Overlay appop   : " + $vals['OVERLAY']) -ForegroundColor Green
Write-Host ("Grant time      : {0:N2}s" -f $sw.Elapsed.TotalSeconds) -ForegroundColor Cyan
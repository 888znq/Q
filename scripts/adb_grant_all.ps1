param(
    [string]$Serial = "ZA222WD3BP",
    [string]$Pkg = "com.q.app",
    [switch]$NoLaunch
)
$adb = if ($Serial) { @("-s", $Serial) } else { @() }
$targetLabel = if ($Serial) { $Serial } else { "auto" }

Write-Host "=== GRANTING EVERY PERMISSION + ACCESSIBILITY ($targetLabel, single-call) ===" -ForegroundColor Cyan
$sw = [Diagnostics.Stopwatch]::StartNew()

$ops = @(
    "SYSTEM_ALERT_WINDOW", "GET_USAGE_STATS", "MANAGE_EXTERNAL_STORAGE",
    "WRITE_SETTINGS", "REQUEST_INSTALL_PACKAGES", "SCHEDULE_EXACT_ALARM",
    "RUN_IN_BACKGROUND", "RUN_ANY_IN_BACKGROUND", "LEGACY_STORAGE"
) -join " "

$perms = @(
    "READ_LOGS", "WRITE_SECURE_SETTINGS", "DUMP",
    "RECORD_AUDIO", "CAMERA", "POST_NOTIFICATIONS",
    "ACCESS_FINE_LOCATION", "ACCESS_COARSE_LOCATION", "ACCESS_BACKGROUND_LOCATION",
    "READ_CONTACTS", "WRITE_CONTACTS", "READ_PHONE_STATE",
    "CALL_PHONE", "READ_CALL_LOG", "WRITE_CALL_LOG",
    "ANSWER_PHONE_CALLS", "READ_SMS", "SEND_SMS",
    "RECEIVE_SMS", "READ_CALENDAR", "WRITE_CALENDAR",
    "BODY_SENSORS", "ACTIVITY_RECOGNITION",
    "BLUETOOTH_CONNECT", "BLUETOOTH_SCAN", "BLUETOOTH_ADVERTISE",
    "READ_MEDIA_IMAGES", "READ_MEDIA_VIDEO", "READ_MEDIA_AUDIO",
    "NEARBY_WIFI_DEVICES", "READ_EXTERNAL_STORAGE", "WRITE_EXTERNAL_STORAGE"
) -join " "

$launchCmd = if ($NoLaunch) { "" } else { 'am start -n $PKG/.MainActivity >/dev/null 2>&1; ' }

$sh = @(
    'PKG=__PKG__'
    'SVC=$PKG/$PKG.MyAccessibilityService'
    'appops set $PKG ACCESS_RESTRICTED_SETTINGS allow 2>/dev/null'
    'for op in __OPS__; do appops set --uid $PKG $op allow 2>/dev/null; appops set $PKG $op allow 2>/dev/null; done'
    'dumpsys deviceidle whitelist +$PKG >/dev/null 2>&1'
    'cmd notification allow_listener $PKG/$PKG.QNotifyService 2>/dev/null'
    'cmd notification allow_dnd $PKG 2>/dev/null'
    'dpm set-active-admin --user 0 $PKG/$PKG.QAdmin >/dev/null 2>&1'
    'for p in __PERMS__; do pm grant $PKG android.permission.$p 2>/dev/null; done'
    'CUR=$(settings get secure enabled_accessibility_services 2>/dev/null | tr -d ''\r\n '')'
    'case :$CUR: in *:$SVC:*) NEXT=$CUR ;; :null:|::) NEXT=$SVC ;; *) NEXT=$CUR:$SVC ;; esac'
    'settings put secure enabled_accessibility_services $NEXT 2>/dev/null'
    'settings put secure accessibility_enabled 1 2>/dev/null'
    '__LAUNCH__set -f'
    'echo A11Y_SVC=$(settings get secure enabled_accessibility_services 2>/dev/null)'
    'echo A11Y_ON=$(settings get secure accessibility_enabled 2>/dev/null)'
    'echo RESTRICTED=$(appops get $PKG ACCESS_RESTRICTED_SETTINGS 2>/dev/null | tr ''\r\n'' '' '')'
    'echo OVERLAY=$(appops get $PKG SYSTEM_ALERT_WINDOW 2>/dev/null | tr ''\r\n'' '' '')'
) -join '; '

$sh = $sh.Replace('__PKG__', $Pkg).Replace('__OPS__', $ops).Replace('__PERMS__', $perms).Replace('__LAUNCH__', $launchCmd)

$prevPref = $ErrorActionPreference
$ErrorActionPreference = "Continue"
try {
    $lines = @(& adb @adb shell $sh 2>$null)
} finally {
    $ErrorActionPreference = $prevPref
}

$vals = @{}
foreach ($ln in $lines) {
    if ($ln -match '^(A11Y_SVC|A11Y_ON|RESTRICTED|OVERLAY)=(.*)$') {
        $vals[$Matches[1]] = $Matches[2].Trim()
    }
}

Write-Host ("A11y services   : " + $vals['A11Y_SVC']) -ForegroundColor Green
Write-Host ("A11y enabled    : " + $vals['A11Y_ON']) -ForegroundColor Green
Write-Host ("Restricted op   : " + $vals['RESTRICTED']) -ForegroundColor Green
Write-Host ("Overlay appop   : " + $vals['OVERLAY']) -ForegroundColor Green
Write-Host ("Grant time      : {0:N2}s" -f $sw.Elapsed.TotalSeconds) -ForegroundColor Cyan
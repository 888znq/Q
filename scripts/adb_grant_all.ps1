param(
    [string]$Serial = "ZA222WD3BP",
    [string]$Pkg = "com.q.app"
)
$adb = if ($Serial) { @("-s", $Serial) } else { @() }
function AdbShell([string]$cmd) { $p = $ErrorActionPreference; $ErrorActionPreference = "Continue"; try { & adb @adb shell $cmd 2>$null } finally { $ErrorActionPreference = $p } }

Write-Host "=== GRANTING EVERY PERMISSION + ACCESSIBILITY ($Serial) ===" -ForegroundColor Cyan

# Unlock Android 13-16 Restricted Settings first so Accessibility & Notif Listener stay bound
AdbShell "appops set $Pkg ACCESS_RESTRICTED_SETTINGS allow" | Out-Null

$ops = @(
    "SYSTEM_ALERT_WINDOW", "GET_USAGE_STATS", "MANAGE_EXTERNAL_STORAGE",
    "WRITE_SETTINGS", "REQUEST_INSTALL_PACKAGES", "SCHEDULE_EXACT_ALARM",
    "RUN_IN_BACKGROUND", "RUN_ANY_IN_BACKGROUND", "LEGACY_STORAGE"
)
foreach ($op in $ops) {
    AdbShell "appops set --uid $Pkg $op allow" | Out-Null
    AdbShell "appops set $Pkg $op allow" | Out-Null
}

AdbShell "dumpsys deviceidle whitelist +$Pkg" | Out-Null
AdbShell "cmd notification allow_listener $Pkg/$Pkg.QNotifyService" | Out-Null
AdbShell "cmd notification allow_dnd $Pkg" | Out-Null
AdbShell "dpm set-active-admin --user 0 $Pkg/$Pkg.QAdmin" | Out-Null

$perms = @(
    "android.permission.READ_LOGS", "android.permission.WRITE_SECURE_SETTINGS", "android.permission.DUMP",
    "android.permission.RECORD_AUDIO", "android.permission.CAMERA", "android.permission.POST_NOTIFICATIONS",
    "android.permission.ACCESS_FINE_LOCATION", "android.permission.ACCESS_COARSE_LOCATION",
    "android.permission.ACCESS_BACKGROUND_LOCATION", "android.permission.READ_CONTACTS",
    "android.permission.WRITE_CONTACTS", "android.permission.READ_PHONE_STATE",
    "android.permission.CALL_PHONE", "android.permission.READ_CALL_LOG", "android.permission.WRITE_CALL_LOG",
    "android.permission.ANSWER_PHONE_CALLS", "android.permission.READ_SMS", "android.permission.SEND_SMS",
    "android.permission.RECEIVE_SMS", "android.permission.READ_CALENDAR", "android.permission.WRITE_CALENDAR",
    "android.permission.BODY_SENSORS", "android.permission.ACTIVITY_RECOGNITION",
    "android.permission.BLUETOOTH_CONNECT", "android.permission.BLUETOOTH_SCAN",
    "android.permission.BLUETOOTH_ADVERTISE", "android.permission.READ_MEDIA_IMAGES",
    "android.permission.READ_MEDIA_VIDEO", "android.permission.READ_MEDIA_AUDIO",
    "android.permission.NEARBY_WIFI_DEVICES", "android.permission.READ_EXTERNAL_STORAGE",
    "android.permission.WRITE_EXTERNAL_STORAGE"
)
foreach ($p in $perms) { AdbShell "pm grant $Pkg $p" | Out-Null }

$svc = "$Pkg/$Pkg.MyAccessibilityService"
$cur = (AdbShell "settings get secure enabled_accessibility_services" | Out-String).Trim()
if ($cur -eq "null" -or [string]::IsNullOrWhiteSpace($cur)) {
    $next = $svc
} elseif ($cur -split ":" -notcontains $svc) {
    $next = "$cur`:$svc"
} else {
    $next = $cur
}
AdbShell "settings put secure enabled_accessibility_services $next" | Out-Null
AdbShell "settings put secure accessibility_enabled 1" | Out-Null

AdbShell "am start -n $Pkg/.MainActivity" | Out-Null
Start-Sleep -Milliseconds 700
Write-Host ("A11y services   : " + ((AdbShell "settings get secure enabled_accessibility_services") -join "")) -ForegroundColor Green
Write-Host ("A11y enabled    : " + ((AdbShell "settings get secure accessibility_enabled") -join "")) -ForegroundColor Green
Write-Host ("Restricted op   : " + ((AdbShell "appops get $Pkg ACCESS_RESTRICTED_SETTINGS") -join "")) -ForegroundColor Green
Write-Host ("Overlay appop   : " + ((AdbShell "appops get $Pkg SYSTEM_ALERT_WINDOW") -join "")) -ForegroundColor Green
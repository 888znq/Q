$ErrorActionPreference = "Continue"
$pkg = "com.q.app"
$a11ySvc = "$pkg/$pkg.MyAccessibilityService"
$notifSvc = "$pkg/$pkg.QNotifyService"

Write-Host "=== 1. Waiting for USB ADB device ===" -ForegroundColor Cyan
adb wait-for-device
adb devices -l

Write-Host "=== 2. Unlocking Restricted Settings & AppOps ===" -ForegroundColor Cyan
@(
    "ACCESS_RESTRICTED_SETTINGS", "SYSTEM_ALERT_WINDOW", "GET_USAGE_STATS",
    "MANAGE_EXTERNAL_STORAGE", "REQUEST_INSTALL_PACKAGES",
    "RUN_IN_BACKGROUND", "RUN_ANY_IN_BACKGROUND", "WRITE_SETTINGS"
) | ForEach-Object { adb shell appops set $pkg $_ allow 2>$null | Out-Null }

Write-Host "=== 3. Granting Runtime & ADB Diagnostic Permissions ===" -ForegroundColor Cyan
@("RECORD_AUDIO", "POST_NOTIFICATIONS", "READ_LOGS", "WRITE_SECURE_SETTINGS", "DUMP") |
    ForEach-Object { adb shell pm grant $pkg "android.permission.$_" 2>$null | Out-Null }

Write-Host "=== 4. Whitelisting from Doze / Battery Optimization ===" -ForegroundColor Cyan
adb shell dumpsys deviceidle whitelist "+$pkg"

Write-Host "=== 5. Appending Accessibility & Notification Listener ===" -ForegroundColor Cyan
$curA11y = ((adb shell settings get secure enabled_accessibility_services) -join "").Trim()
$newA11y = if ([string]::IsNullOrWhiteSpace($curA11y) -or $curA11y -eq "null") { $a11ySvc }
    elseif ($curA11y -match "com\.q\.app/(\.|com\.q\.app\.)MyAccessibilityService") { $curA11y }
    else { "${curA11y}:${a11ySvc}" }
adb shell settings put secure enabled_accessibility_services "$newA11y"
adb shell settings put secure accessibility_enabled 1

$curNl = ((adb shell settings get secure enabled_notification_listeners) -join "").Trim()
$newNl = if ([string]::IsNullOrWhiteSpace($curNl) -or $curNl -eq "null") { $notifSvc }
    elseif ($curNl -match "com\.q\.app/(\.|com\.q\.app\.)QNotifyService") { $curNl }
    else { "${curNl}:${notifSvc}" }
adb shell settings put secure enabled_notification_listeners "$newNl"

Write-Host "=== 6. Restarting Q & Verifying ===" -ForegroundColor Cyan
adb shell am force-stop $pkg
adb shell am start -n "$pkg/.PermGateActivity"
Start-Sleep -Seconds 1
Write-Host ("A11y services   : " + ((adb shell settings get secure enabled_accessibility_services) -join "").Trim())
Write-Host ("Notif listeners : " + ((adb shell settings get secure enabled_notification_listeners) -join "").Trim())
Write-Host ("Battery WL      : " + (((adb shell dumpsys deviceidle whitelist) | Select-String $pkg) -join " | "))
Write-Host ("Shizuku pkg     : " + ((adb shell pm list packages moe.shizuku.privileged.api) -join "").Trim())
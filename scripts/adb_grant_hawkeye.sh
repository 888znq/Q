#!/usr/bin/env bash
set -euo pipefail

PKG="com.q.app"
A11Y_SVC="${PKG}/${PKG}.MyAccessibilityService"
NOTIF_SVC="${PKG}/${PKG}.QNotifyService"
ADMIN_RCV="${PKG}/${PKG}.QAdmin"

echo "=== 1. Checking Moto G85 over USB ADB ==="
adb wait-for-device
adb devices -l

echo "=== 2. Starting Shizuku Privileged Daemon FIRST ==="
SHIZUKU_APK=$(adb shell pm path moe.shizuku.privileged.api 2>/dev/null | head -n 1 | sed 's/^package://' | tr -d '\r\n' || true)
if [ -n "$SHIZUKU_APK" ]; then
  SHIZUKU_LIB="${SHIZUKU_APK%/*}/lib/arm64/libshizuku.so"
  adb shell "$SHIZUKU_LIB" 2>/dev/null || adb shell sh /storage/emulated/0/Android/data/moe.shizuku.privileged.api/start.sh 2>/dev/null || true
fi

echo "=== 3. Clean-Restarting Q Process (BEFORE enabling A11y so fresh Shizuku binder attaches) ==="
adb shell am force-stop "$PKG" || true

echo "=== 4. Unlocking Restricted Settings + ALL Special AppOps ==="
APPOPS=(
  ACCESS_RESTRICTED_SETTINGS
  SYSTEM_ALERT_WINDOW
  GET_USAGE_STATS
  MANAGE_EXTERNAL_STORAGE
  REQUEST_INSTALL_PACKAGES
  WRITE_SETTINGS
  RUN_IN_BACKGROUND
  RUN_ANY_IN_BACKGROUND
  SCHEDULE_EXACT_ALARM
  PROJECT_MEDIA
  ACCESS_NOTIFICATIONS
  WAKE_LOCK
)
for OP in "${APPOPS[@]}"; do
  adb shell appops set "$PKG" "$OP" allow 2>/dev/null || true
  adb shell appops set --uid "$PKG" "$OP" allow 2>/dev/null || true
done

echo "=== 5. Granting EVERY Runtime & Privileged ADB Permission ==="
PERMS=(
  READ_LOGS
  WRITE_SECURE_SETTINGS
  DUMP
  RECORD_AUDIO
  CAMERA
  POST_NOTIFICATIONS
  ACCESS_FINE_LOCATION
  ACCESS_COARSE_LOCATION
  ACCESS_BACKGROUND_LOCATION
  READ_CONTACTS
  WRITE_CONTACTS
  READ_PHONE_STATE
  CALL_PHONE
  READ_CALL_LOG
  WRITE_CALL_LOG
  ANSWER_PHONE_CALLS
  READ_SMS
  SEND_SMS
  RECEIVE_SMS
  READ_CALENDAR
  WRITE_CALENDAR
  READ_MEDIA_IMAGES
  READ_MEDIA_VIDEO
  READ_MEDIA_AUDIO
  READ_EXTERNAL_STORAGE
  WRITE_EXTERNAL_STORAGE
  BLUETOOTH_CONNECT
  BLUETOOTH_SCAN
  BLUETOOTH_ADVERTISE
  BODY_SENSORS
  ACTIVITY_RECOGNITION
  NEARBY_WIFI_DEVICES
)
for P in "${PERMS[@]}"; do
  adb shell pm grant "$PKG" "android.permission.$P" 2>/dev/null || true
done

echo "=== 6. Battery / Doze / Standby Unrestricted Lock ==="
adb shell dumpsys deviceidle whitelist +"$PKG" 2>/dev/null || true
adb shell am set-standby-bucket "$PKG" active 2>/dev/null || true

echo "=== 7. Enabling Notification Listener, DND, Device Admin & Accessibility (LAST so A11y stays bound) ==="
adb shell cmd notification allow_listener "$NOTIF_SVC" 2>/dev/null || true
adb shell cmd notification allow_dnd "$PKG" 2>/dev/null || true
adb shell dpm set-active-admin "$ADMIN_RCV" 2>/dev/null || true

CUR_A11Y=$(adb shell settings get secure enabled_accessibility_services | tr -d '\r\n')
if [ "$CUR_A11Y" = "null" ] || [ -z "$CUR_A11Y" ]; then
  NEW_A11Y="$A11Y_SVC"
elif echo "$CUR_A11Y" | grep -q "$A11Y_SVC"; then
  NEW_A11Y="$CUR_A11Y"
else
  NEW_A11Y="${CUR_A11Y}:${A11Y_SVC}"
fi
adb shell settings put secure enabled_accessibility_services "$NEW_A11Y"
adb shell settings put secure accessibility_enabled 1

echo "=== 8. Launching Q Permission Gate ==="
adb shell am start -n "${PKG}/.PermGateActivity" >/dev/null 2>&1 || true

echo "=== 9. Status Summary ==="
echo "A11y   : $(adb shell settings get secure enabled_accessibility_services | tr -d '\r')"
echo "Admin  : $(adb shell dumpsys device_policy | grep -m1 "$PKG" || echo pending)"
echo "Shizuku: $(adb shell ps -ef | grep -i shizuku | grep -v grep | head -n 1 || echo not_running)"
echo "DONE! Only 1 tap left on phone if Shizuku wasn't authorized yet: toggle 'Shizuku Privileged Shell' -> Allow all the time."

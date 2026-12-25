#!/system/bin/sh
PKG="${1:-com.q.app}"
NO_LAUNCH="${2:-0}"
SVC="$PKG/$PKG.MyAccessibilityService"
SHORT_SVC="$PKG/.MyAccessibilityService"
SHIZ_PKG="moe.shizuku.privileged.api"

# 1. Unlock Android 13/14/15 restricted settings FIRST (required before A11y & Notification Listener)
appops set "$PKG" ACCESS_RESTRICTED_SETTINGS allow 2>/dev/null
appops set --uid "$PKG" ACCESS_RESTRICTED_SETTINGS allow 2>/dev/null

# 2. Grant every useful AppOp (both package & uid scopes)
for op in \
  SYSTEM_ALERT_WINDOW GET_USAGE_STATS MANAGE_EXTERNAL_STORAGE WRITE_SETTINGS \
  REQUEST_INSTALL_PACKAGES SCHEDULE_EXACT_ALARM USE_EXACT_ALARM \
  RUN_IN_BACKGROUND RUN_ANY_IN_BACKGROUND START_FOREGROUND INSTANT_APP_START_FOREGROUND \
  LEGACY_STORAGE NO_ISOLATED_STORAGE WAKE_LOCK TURN_SCREEN_ON TOAST_WINDOW \
  PICTURE_IN_PICTURE PROJECT_MEDIA READ_CLIPBOARD WRITE_CLIPBOARD \
  ACCESS_NOTIFICATIONS MANAGE_MEDIA LOADER_USAGE_STATS \
  RECORD_AUDIO CAMERA POST_NOTIFICATION COARSE_LOCATION FINE_LOCATION
do
  appops set --uid "$PKG" "$op" allow 2>/dev/null
  appops set "$PKG" "$op" allow 2>/dev/null
done

# 3. Never auto-revoke permissions + pin active standby bucket + Doze whitelist
appops set "$PKG" AUTO_REVOKE_PERMISSIONS_IF_UNUSED ignore 2>/dev/null
am set-standby-bucket "$PKG" active 2>/dev/null
dumpsys deviceidle whitelist "+$PKG" >/dev/null 2>&1
dumpsys deviceidle whitelist "+$SHIZ_PKG" >/dev/null 2>&1

# 4. Notification Listener + Do Not Disturb + Device Admin
cmd notification allow_listener "$PKG/$PKG.QNotifyService" 2>/dev/null
cmd notification allow_dnd "$PKG" 2>/dev/null
dpm set-active-admin --user 0 "$PKG/$PKG.QAdmin" >/dev/null 2>&1

# 5. Grant ALL declared android.permission.* dynamically + explicit ADB-privileged & runtime permissions
DECLARED=$(dumpsys package "$PKG" 2>/dev/null | grep -oE 'android\.permission\.[A-Z0-9_]+' | sort -u)
for p in $DECLARED; do
  pm grant --user 0 "$PKG" "$p" 2>/dev/null
done

for p in \
  WRITE_SECURE_SETTINGS READ_LOGS DUMP PACKAGE_USAGE_STATS \
  GET_APP_OPS_STATS BATTERY_STATS CHANGE_CONFIGURATION SET_ANIMATION_SCALE \
  RECORD_AUDIO CAMERA POST_NOTIFICATIONS \
  ACCESS_FINE_LOCATION ACCESS_COARSE_LOCATION ACCESS_BACKGROUND_LOCATION \
  READ_CONTACTS WRITE_CONTACTS GET_ACCOUNTS \
  READ_PHONE_STATE CALL_PHONE READ_PHONE_NUMBERS READ_CALL_LOG WRITE_CALL_LOG ANSWER_PHONE_CALLS \
  READ_SMS SEND_SMS RECEIVE_SMS READ_CALENDAR WRITE_CALENDAR \
  BODY_SENSORS BODY_SENSORS_BACKGROUND ACTIVITY_RECOGNITION \
  BLUETOOTH_CONNECT BLUETOOTH_SCAN BLUETOOTH_ADVERTISE NEARBY_WIFI_DEVICES \
  READ_MEDIA_IMAGES READ_MEDIA_VIDEO READ_MEDIA_AUDIO READ_MEDIA_VISUAL_USER_SELECTED ACCESS_MEDIA_LOCATION \
  READ_EXTERNAL_STORAGE WRITE_EXTERNAL_STORAGE
do
  pm grant --user 0 "$PKG" "android.permission.$p" 2>/dev/null
done
pm grant --user 0 "$PKG" "moe.shizuku.privileged.api.permission.API_V23" 2>/dev/null

# 6. Start Shizuku server if installed and not already running (fully detached)
if ! pidof shizuku_server >/dev/null 2>&1; then
  if [ -f "/sdcard/Android/data/$SHIZ_PKG/start.sh" ]; then
    sh "/sdcard/Android/data/$SHIZ_PKG/start.sh" </dev/null >/dev/null 2>&1 &
    sleep 0.7
  else
    SHIZ_APK=$(pm path "$SHIZ_PKG" 2>/dev/null | head -n 1 | cut -d: -f2)
    if [ -n "$SHIZ_APK" ]; then
      SHIZ_LIB="$(dirname "$SHIZ_APK")/lib/arm64/libshizuku.so"
      if [ -x "$SHIZ_LIB" ]; then
        "$SHIZ_LIB" </dev/null >/dev/null 2>&1 &
        sleep 0.7
      fi
    fi
  fi
fi

# 7. Cleanly deduplicate, toggle, and force-rebind AccessibilityService
CUR=$(settings get secure enabled_accessibility_services 2>/dev/null | tr -d '\r\n ')
CLEAN=""
OLD_IFS="$IFS"
IFS=":"
for item in $CUR; do
  [ -z "$item" ] && continue
  [ "$item" = "null" ] && continue
  [ "$item" = "$SVC" ] && continue
  [ "$item" = "$SHORT_SVC" ] && continue
  if [ -z "$CLEAN" ]; then
    CLEAN="$item"
  else
    CLEAN="$CLEAN:$item"
  fi
done
IFS="$OLD_IFS"

if [ -n "$CLEAN" ]; then
  settings put secure enabled_accessibility_services "$CLEAN" 2>/dev/null
  NEXT="$CLEAN:$SVC"
else
  settings delete secure enabled_accessibility_services >/dev/null 2>&1
  NEXT="$SVC"
fi
sleep 0.25
settings put secure enabled_accessibility_services "$NEXT" 2>/dev/null
settings put secure accessibility_enabled 1 2>/dev/null
sleep 0.6

if [ "$NO_LAUNCH" != "1" ]; then
  am start -n "$PKG/.MainActivity" >/dev/null 2>&1
fi

# 8. Emit verification summary
echo "A11Y_SVC=$(settings get secure enabled_accessibility_services 2>/dev/null | tr -d '\r\n')"
echo "A11Y_ON=$(settings get secure accessibility_enabled 2>/dev/null | tr -d '\r\n')"
echo "A11Y_BOUND=$(dumpsys accessibility 2>/dev/null | grep -c 'MyAccessibilityService' | tr -d '\r\n ')"
echo "SHIZUKU_PID=$(pidof shizuku_server 2>/dev/null | tr -d '\r\n')"
echo "RESTRICTED=$(appops get "$PKG" ACCESS_RESTRICTED_SETTINGS 2>/dev/null | tr '\r\n' ' ')"
echo "OVERLAY=$(appops get "$PKG" SYSTEM_ALERT_WINDOW 2>/dev/null | tr '\r\n' ' ')"
echo "GRANTED_CNT=$(dumpsys package "$PKG" 2>/dev/null | grep -c 'granted=true' | tr -d '\r\n ')"
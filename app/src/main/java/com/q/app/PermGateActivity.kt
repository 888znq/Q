package com.q.app

import android.Manifest
import android.app.Activity
import android.app.AlarmManager
import android.app.AppOpsManager
import android.app.NotificationManager
import android.app.admin.DeviceAdminReceiver
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import rikka.shizuku.Shizuku

class QNotifyService : NotificationListenerService()
class QAdmin : DeviceAdminReceiver()

object QPerms {
    enum class Kind { SPECIAL, ADB_PRIV, RUNTIME }

    data class PermItem(
        val id: String,
        val title: String,
        val detail: String,
        val kind: Kind,
        val granted: Boolean,
        val androidPerm: String? = null,
        val core: Boolean = false
    )

    private fun listed(c: Context, key: String, cls: Class<*>): Boolean =
        (Settings.Secure.getString(c.contentResolver, key) ?: "")
            .split(':')
            .any { ComponentName.unflattenFromString(it) == ComponentName(c, cls) }

    private fun hasPerm(c: Context, perm: String): Boolean =
        c.checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED

    @Suppress("DEPRECATION")
    private fun appOpAllowed(c: Context, opStr: String): Boolean = runCatching {
        val ops = c.getSystemService(AppOpsManager::class.java) ?: return false
        ops.checkOpNoThrow(opStr, Process.myUid(), c.packageName) == AppOpsManager.MODE_ALLOWED
    }.getOrDefault(false)

    fun allGrantableAndroidPerms(): List<String> {
        val list = mutableListOf(
            "android.permission.WRITE_SECURE_SETTINGS",
            "android.permission.READ_LOGS",
            "android.permission.DUMP",
            "android.permission.PACKAGE_USAGE_STATS",
            "android.permission.GET_APP_OPS_STATS",
            "android.permission.BATTERY_STATS",
            "android.permission.CHANGE_CONFIGURATION",
            "android.permission.SET_ANIMATION_SCALE",
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.CAMERA,
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
            Manifest.permission.READ_CONTACTS,
            Manifest.permission.WRITE_CONTACTS,
            Manifest.permission.GET_ACCOUNTS,
            Manifest.permission.READ_PHONE_STATE,
            Manifest.permission.CALL_PHONE,
            Manifest.permission.READ_PHONE_NUMBERS,
            Manifest.permission.READ_CALL_LOG,
            Manifest.permission.WRITE_CALL_LOG,
            Manifest.permission.ANSWER_PHONE_CALLS,
            Manifest.permission.READ_SMS,
            Manifest.permission.SEND_SMS,
            Manifest.permission.RECEIVE_SMS,
            Manifest.permission.READ_CALENDAR,
            Manifest.permission.WRITE_CALENDAR,
            Manifest.permission.BODY_SENSORS
        )
        if (Build.VERSION.SDK_INT >= 29) {
            list.add(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
            list.add(Manifest.permission.ACTIVITY_RECOGNITION)
            list.add(Manifest.permission.ACCESS_MEDIA_LOCATION)
        }
        if (Build.VERSION.SDK_INT >= 31) {
            list.add(Manifest.permission.BLUETOOTH_CONNECT)
            list.add(Manifest.permission.BLUETOOTH_SCAN)
            list.add(Manifest.permission.BLUETOOTH_ADVERTISE)
        }
        if (Build.VERSION.SDK_INT >= 33) {
            list.add(Manifest.permission.POST_NOTIFICATIONS)
            list.add(Manifest.permission.READ_MEDIA_IMAGES)
            list.add(Manifest.permission.READ_MEDIA_VIDEO)
            list.add(Manifest.permission.READ_MEDIA_AUDIO)
            list.add(Manifest.permission.NEARBY_WIFI_DEVICES)
            list.add("android.permission.BODY_SENSORS_BACKGROUND")
        } else {
            list.add(Manifest.permission.READ_EXTERNAL_STORAGE)
            list.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
        return list
    }

    @Suppress("DEPRECATION")
    fun allItems(c: Context): List<PermItem> {
        val sdk = Build.VERSION.SDK_INT
        val power = c.getSystemService(PowerManager::class.java)
        val nm = c.getSystemService(NotificationManager::class.java)
        val dpm = c.getSystemService(DevicePolicyManager::class.java)
        val am = c.getSystemService(AlarmManager::class.java)

        val a11yEnabled = runCatching {
            Settings.Secure.getInt(c.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 0) == 1
        }.getOrDefault(false)
        val a11yListed = listed(c, "enabled_accessibility_services", MyAccessibilityService::class.java)
        val a11yOk = MyAccessibilityService.isRunning || (a11yEnabled && a11yListed)

        val out = mutableListOf<PermItem>()

        // 1. Core System Capabilities
        out += PermItem(
            "a11y", "Accessibility Service",
            if (MyAccessibilityService.isRunning) "Bound & live (Hot-DOM + FastVoice)"
            else if (a11yListed) "Enabled in settings (binding...)"
            else "Tap to enable or run adb_grant_all.ps1",
            Kind.SPECIAL, a11yOk, core = true
        )
        out += PermItem(
            "mic", "Microphone",
            "Normal bare-metal voice + IDE Gemini Live",
            Kind.RUNTIME, hasPerm(c, Manifest.permission.RECORD_AUDIO), Manifest.permission.RECORD_AUDIO, core = true
        )
        out += PermItem(
            "overlay", "Draw Over Apps",
            "Teach overlay, tap flashes & HUD",
            Kind.SPECIAL, Settings.canDrawOverlays(c), core = true
        )
        out += PermItem(
            "battery", "Unrestricted Battery",
            "Keep voice & background sync alive",
            Kind.SPECIAL, power?.isIgnoringBatteryOptimizations(c.packageName) == true, core = true
        )
        out += PermItem(
            "all_files", "All Files Storage",
            "Direct local storage & export access",
            Kind.SPECIAL, sdk < 30 || Environment.isExternalStorageManager(), core = true
        )
        out += PermItem(
            "usage", "Usage Stats",
            "Foreground app detection",
            Kind.SPECIAL, appOpAllowed(c, AppOpsManager.OPSTR_GET_USAGE_STATS), core = true
        )
        out += PermItem(
            "notif_listener", "Notification Access",
            "Live notification telemetry",
            Kind.SPECIAL, listed(c, "enabled_notification_listeners", QNotifyService::class.java), core = true
        )
        out += PermItem(
            "write_settings", "Modify System Settings",
            "Brightness, rotation & system toggles",
            Kind.SPECIAL, Settings.System.canWrite(c), core = true
        )
        out += PermItem(
            "install_apk", "Install Packages",
            "Self-update & APK deploy",
            Kind.SPECIAL, c.packageManager.canRequestPackageInstalls(), core = true
        )
        out += PermItem(
            "exact_alarm", "Exact Alarms",
            "Precision timers & routines",
            Kind.SPECIAL, sdk < 31 || (am?.canScheduleExactAlarms() == true), core = true
        )
        if (sdk >= 33) {
            out += PermItem(
                "post_notif", "Post Notifications",
                "Foreground FastVoice service notification",
                Kind.RUNTIME, hasPerm(c, Manifest.permission.POST_NOTIFICATIONS), Manifest.permission.POST_NOTIFICATIONS, core = true
            )
        }

        // 2. Privileged ADB & Shizuku Superpowers
        out += PermItem(
            "shizuku", "Shizuku Shell (UID 2000)",
            ShizukuShell.statusDetail(c),
            Kind.SPECIAL, ShizukuShell.isReady()
        )
        out += PermItem(
            "dnd", "Do Not Disturb Control",
            "Voice DND / silent / ring control",
            Kind.SPECIAL, nm?.isNotificationPolicyAccessGranted == true
        )
        out += PermItem(
            "admin", "Device Admin (Screen Lock)",
            "Instant lock-screen voice reflex",
            Kind.SPECIAL, dpm?.isAdminActive(ComponentName(c, QAdmin::class.java)) == true
        )
        out += PermItem(
            "project_media", "Project Media (Screen Capture)",
            "Zero-prompt screen capture AppOp",
            Kind.ADB_PRIV, appOpAllowed(c, "android:project_media")
        )
        out += PermItem(
            "write_secure", "WRITE_SECURE_SETTINGS",
            "Direct secure & global toggles",
            Kind.ADB_PRIV, hasPerm(c, "android.permission.WRITE_SECURE_SETTINGS"), "android.permission.WRITE_SECURE_SETTINGS"
        )
        out += PermItem(
            "read_logs", "READ_LOGS",
            "Live on-device logcat inspection",
            Kind.ADB_PRIV, hasPerm(c, "android.permission.READ_LOGS"), "android.permission.READ_LOGS"
        )
        out += PermItem(
            "dump", "DUMP",
            "System service telemetry dumps",
            Kind.ADB_PRIV, hasPerm(c, "android.permission.DUMP"), "android.permission.DUMP"
        )
        out += PermItem(
            "app_ops_stats", "GET_APP_OPS_STATS",
            "Inspect AppOps across system",
            Kind.ADB_PRIV, hasPerm(c, "android.permission.GET_APP_OPS_STATS"), "android.permission.GET_APP_OPS_STATS"
        )
        out += PermItem(
            "battery_stats", "BATTERY_STATS",
            "Deep battery & wake diagnostics",
            Kind.ADB_PRIV, hasPerm(c, "android.permission.BATTERY_STATS"), "android.permission.BATTERY_STATS"
        )
        out += PermItem(
            "change_cfg", "CHANGE_CONFIGURATION",
            "System locale & font scaling",
            Kind.ADB_PRIV, hasPerm(c, "android.permission.CHANGE_CONFIGURATION"), "android.permission.CHANGE_CONFIGURATION"
        )
        out += PermItem(
            "anim_scale", "SET_ANIMATION_SCALE",
            "Zero-delay UI animation tuning",
            Kind.ADB_PRIV, hasPerm(c, "android.permission.SET_ANIMATION_SCALE"), "android.permission.SET_ANIMATION_SCALE"
        )

        // 3. Hardware & Runtime Suite
        fun addRt(id: String, title: String, perm: String) {
            out += PermItem(id, title, perm.substringAfterLast('.'), Kind.RUNTIME, hasPerm(c, perm), perm)
        }
        addRt("cam", "Camera & Torch", Manifest.permission.CAMERA)
        addRt("loc_fine", "Precise Location", Manifest.permission.ACCESS_FINE_LOCATION)
        addRt("loc_coarse", "Coarse Location", Manifest.permission.ACCESS_COARSE_LOCATION)
        if (sdk >= 29) {
            addRt("loc_bg", "Background Location", Manifest.permission.ACCESS_BACKGROUND_LOCATION)
            addRt("activity_rec", "Activity Recognition", Manifest.permission.ACTIVITY_RECOGNITION)
            addRt("media_loc", "Media Location", Manifest.permission.ACCESS_MEDIA_LOCATION)
        }
        addRt("contacts_r", "Read Contacts", Manifest.permission.READ_CONTACTS)
        addRt("contacts_w", "Write Contacts", Manifest.permission.WRITE_CONTACTS)
        addRt("accounts", "Device Accounts", Manifest.permission.GET_ACCOUNTS)
        addRt("phone_state", "Phone State", Manifest.permission.READ_PHONE_STATE)
        addRt("call_phone", "Direct Phone Call", Manifest.permission.CALL_PHONE)
        addRt("phone_num", "Phone Numbers", Manifest.permission.READ_PHONE_NUMBERS)
        addRt("answer_calls", "Answer Calls", Manifest.permission.ANSWER_PHONE_CALLS)
        addRt("call_log_r", "Read Call Log", Manifest.permission.READ_CALL_LOG)
        addRt("call_log_w", "Write Call Log", Manifest.permission.WRITE_CALL_LOG)
        addRt("sms_r", "Read SMS", Manifest.permission.READ_SMS)
        addRt("sms_s", "Send SMS", Manifest.permission.SEND_SMS)
        addRt("sms_rx", "Receive SMS", Manifest.permission.RECEIVE_SMS)
        addRt("cal_r", "Read Calendar", Manifest.permission.READ_CALENDAR)
        addRt("cal_w", "Write Calendar", Manifest.permission.WRITE_CALENDAR)
        addRt("sensors", "Body Sensors", Manifest.permission.BODY_SENSORS)
        if (sdk >= 33) {
            addRt("sensors_bg", "Background Sensors", "android.permission.BODY_SENSORS_BACKGROUND")
            addRt("media_img", "Photos & Images", Manifest.permission.READ_MEDIA_IMAGES)
            addRt("media_vid", "Videos", Manifest.permission.READ_MEDIA_VIDEO)
            addRt("media_aud", "Music & Audio", Manifest.permission.READ_MEDIA_AUDIO)
            addRt("nearby_wifi", "Nearby Wi-Fi", Manifest.permission.NEARBY_WIFI_DEVICES)
        } else {
            addRt("ext_r", "Read Storage", Manifest.permission.READ_EXTERNAL_STORAGE)
            addRt("ext_w", "Write Storage", Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
        if (sdk >= 31) {
            addRt("bt_conn", "Bluetooth Connect", Manifest.permission.BLUETOOTH_CONNECT)
            addRt("bt_scan", "Bluetooth Scan", Manifest.permission.BLUETOOTH_SCAN)
            addRt("bt_adv", "Bluetooth Advertise", Manifest.permission.BLUETOOTH_ADVERTISE)
        }
        return out
    }

    fun coreGranted(c: Context): Boolean = allItems(c).filter { it.core }.all { it.granted }
    fun allGranted(c: Context): Boolean = allItems(c).all { it.granted }

    fun coreItems(c: Context): List<Pair<String, Boolean>> =
        allItems(c).filter { it.core }.map { it.title to it.granted }

    fun extraItems(c: Context): List<Pair<String, Boolean>> =
        allItems(c).filter { !it.core }.map { it.title to it.granted }

    fun summary(c: Context): String {
        val all = allItems(c)
        val ok = all.count { it.granted }
        return "$ok/${all.size} permissions granted"
    }
}

class PermGateActivity : Activity() {

    companion object {
        const val EXTRA_MANUAL_INSPECT = "manual_inspect"
        const val ACTION_MANUAL_INSPECT = "com.q.app.MANUAL_INSPECT"
    }

    private val handler = Handler(Looper.getMainLooper())
    private var dp = 1f
    private var launched = false
    private var manualInspect = false

    private lateinit var countBadge: TextView
    private lateinit var subLine: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var rowsHost: LinearLayout

    private val pollTick = object : Runnable {
        override fun run() {
            if (isFinishing || launched) return
            checkAndRender(autoEnter = !manualInspect)
            if (!launched) handler.postDelayed(this, 1200L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        dp = resources.displayMetrics.density
        window.statusBarColor = Color.parseColor("#000432")
        window.navigationBarColor = Color.parseColor("#000432")

        manualInspect = intent?.action == ACTION_MANUAL_INSPECT || intent?.getBooleanExtra(EXTRA_MANUAL_INSPECT, false) == true

        // Instant zero-flash launch into MainActivity when Core permissions are ready
        if (!manualInspect && QPerms.coreGranted(this)) {
            openMainAndFinish()
            return
        }

        buildUi()
        checkAndRender(autoEnter = !manualInspect)
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent?.action == ACTION_MANUAL_INSPECT || intent?.getBooleanExtra(EXTRA_MANUAL_INSPECT, false) == true) {
            manualInspect = true
        }
        checkAndRender(autoEnter = !manualInspect)
    }

    override fun onResume() {
        super.onResume()
        if (launched) return
        handler.removeCallbacks(pollTick)
        checkAndRender(autoEnter = !manualInspect)
        if (!launched) handler.postDelayed(pollTick, 1200L)
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(pollTick)
    }

    override fun onDestroy() {
        handler.removeCallbacks(pollTick)
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        checkAndRender(autoEnter = !manualInspect)
    }

    private fun px(v: Int): Int = (v * dp).toInt().coerceAtLeast(1)

    private fun pillBg(fillHex: String, strokeHex: String, radiusDp: Float = 10f): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusDp * dp
            setColor(Color.parseColor(fillHex))
            setStroke(px(1), Color.parseColor(strokeHex))
        }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#000432"))
            fitsSystemWindows = true
            setPadding(px(16), px(18), px(16), px(14))
        }

        val headRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleTv = TextView(this).apply {
            text = "Q · PERMISSIONS"
            textSize = 18f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#EEF4FF"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        countBadge = TextView(this).apply {
            text = "0 / 0"
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#000432"))
            background = pillBg("#00FF85", "#00FF85", 99f)
            setPadding(px(10), px(4), px(10), px(4))
        }
        headRow.addView(titleTv)
        headRow.addView(countBadge)
        root.addView(headRow)

        subLine = TextView(this).apply {
            text = "Checking system & ADB privileges..."
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor("#93A6C8"))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = px(6) }
        }
        root.addView(subLine)

        progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                px(8)
            ).apply { topMargin = px(10); bottomMargin = px(12) }
        }
        root.addView(progressBar)

        val actRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = px(12) }
        }
        actRow.addView(actionBtn("⚡ SHIZUKU GRANT", "#00F5D4", "#000432") {
            runShizukuAutoGrant()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.2f).apply {
                marginEnd = px(6)
            }
        })
        actRow.addView(actionBtn("RUNTIME", "#0B1045", "#EEF4FF", "#38BDF8") {
            requestMissingRuntimePerms()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.9f).apply {
                marginEnd = px(6)
            }
        })
        actRow.addView(actionBtn("ENTER Q →", "#00FF85", "#000432") {
            openMainAndFinish()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        root.addView(actRow)

        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }
        rowsHost = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        scroll.addView(rowsHost)
        root.addView(scroll)

        setContentView(root)
    }

    private fun actionBtn(
        label: String,
        fillHex: String,
        textHex: String,
        strokeHex: String = fillHex,
        onClick: () -> Unit
    ): TextView = TextView(this).apply {
        text = label
        textSize = 10f
        typeface = Typeface.MONOSPACE
        setTypeface(typeface, Typeface.BOLD)
        setTextColor(Color.parseColor(textHex))
        background = pillBg(fillHex, strokeHex, 8f)
        gravity = Gravity.CENTER
        setPadding(px(8), px(10), px(8), px(10))
        setOnClickListener { onClick() }
    }

    private fun checkAndRender(autoEnter: Boolean) {
        val items = QPerms.allItems(this)
        val coreItems = items.filter { it.core }
        val coreMissing = coreItems.filter { !it.granted }
        val grantedTotal = items.count { it.granted }

        if (autoEnter && coreMissing.isEmpty()) {
            openMainAndFinish()
            return
        }
        if (!::rowsHost.isInitialized) return

        countBadge.text = "$grantedTotal / ${items.size}"
        countBadge.background = pillBg(
            if (coreMissing.isEmpty()) "#00FF85" else "#FFD166",
            if (coreMissing.isEmpty()) "#00FF85" else "#FFD166",
            99f
        )
        progressBar.max = items.size
        progressBar.progress = grantedTotal
        subLine.text = if (coreMissing.isEmpty()) {
            "All core permissions granted."
        } else {
            "${coreMissing.size} core item(s) missing — tap a row to fix or run adb_grant_all.ps1"
        }

        rowsHost.removeAllViews()

        val groups = listOf(
            "CORE REQUIRED (${coreItems.count { it.granted }}/${coreItems.size})" to coreItems.sortedBy { it.granted },
            "ADB PRIVILEGED & SUPERPOWERS" to items.filter { !it.core && it.kind != QPerms.Kind.RUNTIME }.sortedBy { it.granted },
            "HARDWARE & RUNTIME" to items.filter { !it.core && it.kind == QPerms.Kind.RUNTIME }.sortedBy { it.granted }
        )

        for ((header, list) in groups) {
            if (list.isEmpty()) continue
            rowsHost.addView(TextView(this).apply {
                text = header
                textSize = 10f
                typeface = Typeface.MONOSPACE
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(Color.parseColor("#38BDF8"))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = px(8); bottomMargin = px(5) }
            })

            for (item in list) {
                rowsHost.addView(buildPermRow(item))
            }
        }
    }

    private fun buildPermRow(item: QPerms.PermItem): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = pillBg(
                if (item.granted) "#07143A" else "#160D2E",
                if (item.granted) "#14355E" else if (item.core) "#FF3D5A" else "#3B2866",
                8f
            )
            setPadding(px(12), px(9), px(12), px(9))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = px(5) }
        }

        val dot = TextView(this).apply {
            text = if (item.granted) "✓" else "✕"
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor(if (item.granted) "#00FF85" else if (item.core) "#FF3D5A" else "#FFD166"))
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(px(22), LinearLayout.LayoutParams.WRAP_CONTENT)
        }
        row.addView(dot)

        val textCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = px(6)
            }
        }
        textCol.addView(TextView(this).apply {
            text = item.title
            textSize = 11.5f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#EEF4FF"))
        })
        textCol.addView(TextView(this).apply {
            text = item.detail
            textSize = 9.5f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor("#93A6C8"))
        })
        row.addView(textCol)

        if (!item.granted) {
            val tag = TextView(this).apply {
                text = if (item.kind == QPerms.Kind.ADB_PRIV) "ADB" else "FIX"
                textSize = 9.5f
                typeface = Typeface.MONOSPACE
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(Color.parseColor("#000432"))
                background = pillBg(
                    if (item.core) "#FF3D5A" else "#FFD166",
                    if (item.core) "#FF3D5A" else "#FFD166",
                    6f
                )
                setPadding(px(8), px(4), px(8), px(4))
            }
            row.addView(tag)
            row.setOnClickListener { fixItem(item) }
        }
        return row
    }

    private fun fixItem(item: QPerms.PermItem) {
        when (item.id) {
            "a11y" -> openSafe(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            "overlay" -> openSafe(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            "battery" -> openSafe(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
            "all_files" -> {
                if (Build.VERSION.SDK_INT >= 30) {
                    openSafe(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName")))
                }
            }
            "usage" -> openSafe(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
            "notif_listener" -> openSafe(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
            "write_settings" -> openSafe(Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:$packageName")))
            "install_apk" -> openSafe(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
            "exact_alarm" -> {
                if (Build.VERSION.SDK_INT >= 31) {
                    openSafe(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:$packageName")))
                }
            }
            "dnd" -> openSafe(Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS))
            "admin" -> openSafe(Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN).apply {
                putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, ComponentName(this@PermGateActivity, QAdmin::class.java))
            })
            "shizuku" -> {
                if (ShizukuShell.ping()) {
                    runCatching { Shizuku.requestPermission(105) }
                } else {
                    val launch = packageManager.getLaunchIntentForPackage("moe.shizuku.privileged.api")
                    if (launch != null) openSafe(launch)
                    else Toast.makeText(this, "Run scripts/adb_grant_all.ps1 over USB", Toast.LENGTH_SHORT).show()
                }
            }
            else -> {
                if (item.kind == QPerms.Kind.RUNTIME && item.androidPerm != null) {
                    requestPermissions(arrayOf(item.androidPerm), 201)
                } else {
                    runShizukuAutoGrant()
                }
            }
        }
    }

    private fun requestMissingRuntimePerms() {
        val missing = QPerms.allItems(this)
            .filter { !it.granted && it.kind == QPerms.Kind.RUNTIME && it.androidPerm != null }
            .mapNotNull { it.androidPerm }
            .distinct()
        if (missing.isEmpty()) {
            Toast.makeText(this, "All runtime permissions already granted", Toast.LENGTH_SHORT).show()
            return
        }
        requestPermissions(missing.toTypedArray(), 202)
    }

    private fun runShizukuAutoGrant() {
        if (!ShizukuShell.isReady()) {
            if (ShizukuShell.ping()) {
                runCatching { Shizuku.requestPermission(106) }
                Toast.makeText(this, "Approve Shizuku permission popup, then tap again", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, "Shizuku offline — run scripts/adb_grant_all.ps1 via USB", Toast.LENGTH_SHORT).show()
            }
            return
        }
        Toast.makeText(this, "Granting all permissions via Shizuku...", Toast.LENGTH_SHORT).show()
        Thread {
            val (ok, msg) = ShizukuShell.grantAllOnDevice(packageName)
            runOnUiThread {
                Toast.makeText(this, if (ok) "Shizuku grant complete" else "Shizuku: ${msg.take(60)}", Toast.LENGTH_SHORT).show()
                checkAndRender(autoEnter = !manualInspect)
            }
        }.start()
    }

    private fun openSafe(intent: Intent) {
        runCatching { startActivity(intent) }.onFailure {
            Toast.makeText(this, "Cannot open settings screen", Toast.LENGTH_SHORT).show()
        }
    }

    private fun openMainAndFinish() {
        if (launched) return
        launched = true
        handler.removeCallbacks(pollTick)
        startActivity(Intent(this, MainActivity::class.java))
        finish()
    }
}
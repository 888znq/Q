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
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Switch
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
        val androidPerm: String? = null
    )

    private fun listed(c: Context, key: String, cls: Class<*>): Boolean =
        (Settings.Secure.getString(c.contentResolver, key) ?: "").split(':')
            .any { ComponentName.unflattenFromString(it) == ComponentName(c, cls) }

    private fun hasPerm(c: Context, perm: String): Boolean =
        c.checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED

    fun allGrantableAndroidPerms(): List<String> {
        val list = mutableListOf(
            "android.permission.READ_LOGS",
            "android.permission.WRITE_SECURE_SETTINGS",
            "android.permission.DUMP",
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.CAMERA,
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
            Manifest.permission.READ_CONTACTS,
            Manifest.permission.WRITE_CONTACTS,
            Manifest.permission.READ_PHONE_STATE,
            Manifest.permission.CALL_PHONE,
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
        } else {
            list.add(Manifest.permission.READ_EXTERNAL_STORAGE)
            list.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
        return list
    }

    @Suppress("DEPRECATION")
    fun allItems(c: Context): List<PermItem> {
        val sdk = Build.VERSION.SDK_INT
        val ops = c.getSystemService(AppOpsManager::class.java)
        val power = c.getSystemService(PowerManager::class.java)
        val nm = c.getSystemService(NotificationManager::class.java)
        val dpm = c.getSystemService(DevicePolicyManager::class.java)
        val am = c.getSystemService(AlarmManager::class.java)

        val out = mutableListOf<PermItem>()

        // 1. Special & Deep System
        out += PermItem(
            "a11y", "Accessibility Service (Hot-DOM Vision)",
            if (MyAccessibilityService.isRunning) "Bound & scraping live UI" else "Required for live screen DOM & error vision",
            Kind.SPECIAL,
            MyAccessibilityService.isRunning || listed(c, "enabled_accessibility_services", MyAccessibilityService::class.java)
        )
        out += PermItem(
            "shizuku", "Shizuku Privileged Shell",
            ShizukuShell.statusDetail(c),
            Kind.SPECIAL,
            ShizukuShell.isReady()
        )
        out += PermItem(
            "overlay", "Draw Over Other Apps",
            "Floating HUD dot & visual DOM boxes",
            Kind.SPECIAL,
            Settings.canDrawOverlays(c)
        )
        out += PermItem(
            "battery", "Unrestricted Battery (Doze Whitelist)",
            "Keep Hawkeye & probes alive in background",
            Kind.SPECIAL,
            power.isIgnoringBatteryOptimizations(c.packageName)
        )
        out += PermItem(
            "usage", "Usage Access Stats",
            "App & foreground process telemetry",
            Kind.SPECIAL,
            ops.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), c.packageName) == AppOpsManager.MODE_ALLOWED
        )
        out += PermItem(
            "notif_listener", "Notification Access",
            "Monitor system & app notifications",
            Kind.SPECIAL,
            listed(c, "enabled_notification_listeners", QNotifyService::class.java)
        )
        out += PermItem(
            "all_files", "All Files Storage Access",
            "Full internal storage read/write",
            Kind.SPECIAL,
            sdk < 30 || Environment.isExternalStorageManager()
        )
        out += PermItem(
            "write_settings", "Modify System Settings",
            "System settings control",
            Kind.SPECIAL,
            Settings.System.canWrite(c)
        )
        out += PermItem(
            "install_pkgs", "Install Unknown Apps",
            "Allow direct APK updates",
            Kind.SPECIAL,
            c.packageManager.canRequestPackageInstalls()
        )
        out += PermItem(
            "dnd", "Do Not Disturb Access",
            "Notification policy control",
            Kind.SPECIAL,
            nm.isNotificationPolicyAccessGranted
        )
        out += PermItem(
            "admin", "Device Admin (QAdmin)",
            "Administrative device capabilities",
            Kind.SPECIAL,
            dpm.isAdminActive(ComponentName(c, QAdmin::class.java))
        )
        if (sdk >= 31) {
            out += PermItem(
                "exact_alarm", "Alarms & Reminders (Exact Alarm)",
                "Precise background probe scheduling",
                Kind.SPECIAL,
                am.canScheduleExactAlarms()
            )
        }

        // 2. ADB / Shizuku Privileged Permissions
        out += PermItem("read_logs", "READ_LOGS (Full Logcat)", "Read Android system & app logs", Kind.ADB_PRIV, hasPerm(c, "android.permission.READ_LOGS"), "android.permission.READ_LOGS")
        out += PermItem("write_secure", "WRITE_SECURE_SETTINGS", "Secure settings access", Kind.ADB_PRIV, hasPerm(c, "android.permission.WRITE_SECURE_SETTINGS"), "android.permission.WRITE_SECURE_SETTINGS")
        out += PermItem("dump", "DUMP (Dumpsys Diagnostics)", "Deep system service dumps", Kind.ADB_PRIV, hasPerm(c, "android.permission.DUMP"), "android.permission.DUMP")

        // 3. Every Runtime Permission
        fun addRt(id: String, title: String, perm: String) {
            out += PermItem(id, title, perm.substringAfterLast('.'), Kind.RUNTIME, hasPerm(c, perm), perm)
        }

        addRt("mic", "Microphone (Voice / Mic Mode)", Manifest.permission.RECORD_AUDIO)
        addRt("cam", "Camera", Manifest.permission.CAMERA)
        if (sdk >= 33) addRt("post_notif", "Post Notifications", Manifest.permission.POST_NOTIFICATIONS)
        addRt("loc_fine", "Location (Precise / Fine)", Manifest.permission.ACCESS_FINE_LOCATION)
        addRt("loc_coarse", "Location (Approximate / Coarse)", Manifest.permission.ACCESS_COARSE_LOCATION)
        if (sdk >= 29) addRt("loc_bg", "Location (All The Time / Background)", Manifest.permission.ACCESS_BACKGROUND_LOCATION)
        addRt("contacts_r", "Contacts (Read)", Manifest.permission.READ_CONTACTS)
        addRt("contacts_w", "Contacts (Write)", Manifest.permission.WRITE_CONTACTS)
        addRt("phone_state", "Phone State", Manifest.permission.READ_PHONE_STATE)
        addRt("phone_call", "Make Phone Calls", Manifest.permission.CALL_PHONE)
        addRt("call_log_r", "Call Logs (Read)", Manifest.permission.READ_CALL_LOG)
        addRt("call_log_w", "Call Logs (Write)", Manifest.permission.WRITE_CALL_LOG)
        addRt("phone_ans", "Answer Phone Calls", Manifest.permission.ANSWER_PHONE_CALLS)
        addRt("sms_r", "SMS (Read)", Manifest.permission.READ_SMS)
        addRt("sms_s", "SMS (Send)", Manifest.permission.SEND_SMS)
        addRt("sms_rcv", "SMS (Receive)", Manifest.permission.RECEIVE_SMS)
        addRt("cal_r", "Calendar (Read)", Manifest.permission.READ_CALENDAR)
        addRt("cal_w", "Calendar (Write)", Manifest.permission.WRITE_CALENDAR)
        if (sdk >= 33) {
            addRt("media_img", "Photos & Images", Manifest.permission.READ_MEDIA_IMAGES)
            addRt("media_vid", "Videos", Manifest.permission.READ_MEDIA_VIDEO)
            addRt("media_aud", "Music & Audio", Manifest.permission.READ_MEDIA_AUDIO)
            addRt("nearby_wifi", "Nearby Wi-Fi Devices", Manifest.permission.NEARBY_WIFI_DEVICES)
        } else {
            addRt("ext_r", "Storage (Read)", Manifest.permission.READ_EXTERNAL_STORAGE)
            addRt("ext_w", "Storage (Write)", Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
        if (sdk >= 31) {
            addRt("bt_conn", "Bluetooth Connect", Manifest.permission.BLUETOOTH_CONNECT)
            addRt("bt_scan", "Bluetooth Scan", Manifest.permission.BLUETOOTH_SCAN)
            addRt("bt_adv", "Bluetooth Advertise", Manifest.permission.BLUETOOTH_ADVERTISE)
        }
        addRt("sensors", "Body Sensors", Manifest.permission.BODY_SENSORS)
        if (sdk >= 29) addRt("activity_rec", "Physical Activity", Manifest.permission.ACTIVITY_RECOGNITION)

        return out
    }

    fun allGranted(c: Context): Boolean = allItems(c).all { it.granted }

    // Compatibility helpers used by HawkeyeCmdReceiver & HawkeyeUi
    fun coreItems(c: Context): List<Pair<String, Boolean>> =
        allItems(c).filter { it.kind != Kind.RUNTIME }.map { it.title to it.granted }

    fun extraItems(c: Context): List<Pair<String, Boolean>> =
        allItems(c).filter { it.kind == Kind.RUNTIME }.map { it.title to it.granted }

    fun summary(c: Context): String {
        val all = allItems(c)
        return "${all.count { it.granted }}/${all.size} permissions active"
    }
}

class PermGateActivity : Activity() {
    companion object {
        const val EXTRA_MANUAL_INSPECT = "manual_inspect"
        private const val REQ_SHIZUKU = 104
        private const val REQ_RUNTIME = 205
    }

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var box: LinearLayout
    private var manualInspect = false
    private var launchedMain = false

    private val tick: Runnable = Runnable { checkAndRender() }

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        runOnUiThread { checkAndRender() }
    }
    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        runOnUiThread { checkAndRender() }
    }
    private val shizukuPermListener = Shizuku.OnRequestPermissionResultListener { _, grantResult ->
        runOnUiThread {
            if (grantResult == PackageManager.PERMISSION_GRANTED) {
                Toast.makeText(this, "Shizuku GRANTED (UID 2000)", Toast.LENGTH_SHORT).show()
            }
            checkAndRender()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        manualInspect = intent?.getBooleanExtra(EXTRA_MANUAL_INSPECT, false) == true
        ShizukuShell.ensureBinder(this)

        runCatching {
            Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
            Shizuku.addBinderDeadListener(binderDeadListener)
            Shizuku.addRequestPermissionResultListener(shizukuPermListener)
        }

        // Fast skip: if all permissions are already granted and not manually inspecting, open Q directly
        if (!manualInspect && QPerms.allGranted(this)) {
            openMainAndFinish()
            return
        }

        window.statusBarColor = Color.parseColor("#000000")
        box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(30, 42, 30, 64)
        }
        setContentView(ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#050811"))
            addView(box)
        })
    }

    override fun onResume() {
        super.onResume()
        ShizukuShell.ensureBinder(this)
        checkAndRender()
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(tick)
    }

    override fun onDestroy() {
        handler.removeCallbacks(tick)
        runCatching {
            Shizuku.removeBinderReceivedListener(binderReceivedListener)
            Shizuku.removeBinderDeadListener(binderDeadListener)
            Shizuku.removeRequestPermissionResultListener(shizukuPermListener)
        }
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (QPerms.allGranted(this)) {
            if (manualInspect) finish() else openMainAndFinish()
        } else {
            val left = QPerms.allItems(this).count { !it.granted }
            Toast.makeText(this, "HARDCORE GATE LOCKED: $left permission(s) still missing", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        checkAndRender()
    }

    private fun openMainAndFinish() {
        if (launchedMain) return
        launchedMain = true
        handler.removeCallbacks(tick)
        startActivity(Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        })
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
        finish()
    }

    private fun checkAndRender() {
        if (isFinishing || launchedMain) return
        val items = QPerms.allItems(this)
        val granted = items.count { it.granted }
        val total = items.size

        if (!manualInspect && granted == total) {
            openMainAndFinish()
            return
        }

        handler.removeCallbacks(tick)
        handler.postDelayed(tick, 1400L)
        render(items, granted, total)
    }

    private fun label(t: String, hex: String, sp: Float, bold: Boolean = false) = TextView(this).apply {
        text = t
        setTextColor(Color.parseColor(hex))
        textSize = sp
        typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.MONOSPACE
        setPadding(0, 6, 0, 6)
    }

    private fun actionBtn(text: String, strokeHex: String, onClick: () -> Unit) = Button(this).apply {
        this.text = text
        isAllCaps = false
        setTextColor(Color.parseColor("#F8FAFC"))
        textSize = 12f
        background = GradientDrawable().apply {
            setColor(Color.parseColor("#0D1322"))
            cornerRadius = 14f
            setStroke(2, Color.parseColor(strokeHex))
        }
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = 10 }
        setOnClickListener { onClick() }
    }

    private fun render(items: List<QPerms.PermItem>, granted: Int, total: Int) {
        val remaining = total - granted
        box.removeAllViews()

        box.addView(label(
            if (remaining == 0) "Q PERMISSION GATE · ALL UNLOCKED" else "Q HARDCORE PERMISSION GATE · LOCKED",
            if (remaining == 0) "#10B981" else "#FF2E5B",
            17f,
            bold = true
        ))
        box.addView(label(
            "Granted: $granted / $total  ·  Remaining: $remaining\nApp stays locked until every single toggle below is ON.",
            "#94A3B8",
            11f
        ))
        box.addView(ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = total
            progress = granted
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 24).apply {
                topMargin = 8; bottomMargin = 12
            }
        })

        if (remaining == 0) {
            box.addView(actionBtn("ENTER Q NOW (ALL $total PERMISSIONS ACTIVE)", "#10B981") {
                if (manualInspect) finish() else openMainAndFinish()
            })
        } else {
            val missingRuntime = items.filter { it.kind == QPerms.Kind.RUNTIME && !it.granted && it.androidPerm != null }
            if (missingRuntime.isNotEmpty()) {
                box.addView(actionBtn("GRANT ALL MISSING RUNTIME (${missingRuntime.size})", "#00F5D4") {
                    val fg = missingRuntime.mapNotNull { it.androidPerm }
                        .filter { it != Manifest.permission.ACCESS_BACKGROUND_LOCATION }
                    val req = if (fg.isNotEmpty()) fg else missingRuntime.mapNotNull { it.androidPerm }
                    requestPermissions(req.toTypedArray(), REQ_RUNTIME)
                })
            }

            if (ShizukuShell.isReady()) {
                box.addView(actionBtn("⚡ AUTO-GRANT ALL REMAINING VIA SHIZUKU (NO PC)", "#A855F7") {
                    Toast.makeText(this, "Granting via Shizuku UID 2000...", Toast.LENGTH_SHORT).show()
                    Thread {
                        val (ok, msg) = ShizukuShell.grantAllOnDevice(packageName)
                        runOnUiThread {
                            Toast.makeText(this, if (ok) "Shizuku grant sweep complete" else msg, Toast.LENGTH_LONG).show()
                            checkAndRender()
                        }
                    }.start()
                })
            } else {
                box.addView(actionBtn("AUTHORIZE / OPEN SHIZUKU", "#A855F7") { triggerItem(items.first { it.id == "shizuku" }) })
            }
        }

        val groups = listOf(
            "1. SPECIAL & DEEP SYSTEM ACCESS" to items.filter { it.kind == QPerms.Kind.SPECIAL },
            "2. ADB / SHIZUKU PRIVILEGED" to items.filter { it.kind == QPerms.Kind.ADB_PRIV },
            "3. ALL RUNTIME PERMISSIONS" to items.filter { it.kind == QPerms.Kind.RUNTIME }
        )

        groups.forEach { (heading, list) ->
            val okCnt = list.count { it.granted }
            box.addView(label("\n$heading ($okCnt/${list.size})", "#00F5D4", 12f, bold = true))
            // Show missing items first inside each section for rapid toggling
            list.sortedBy { it.granted }.forEach { item ->
                box.addView(makePermRow(item))
            }
        }
    }

    private fun makePermRow(item: QPerms.PermItem): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(18, 14, 18, 14)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#0B1120"))
                cornerRadius = 12f
                setStroke(2, Color.parseColor(if (item.granted) "#10B981" else "#334155"))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = 8 }
        }

        val left = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        left.addView(TextView(this).apply {
            text = (if (item.granted) "[OK] " else "[  ] ") + item.title
            setTextColor(Color.parseColor(if (item.granted) "#10B981" else "#F8FAFC"))
            textSize = 12.5f
            typeface = Typeface.DEFAULT_BOLD
        })
        left.addView(TextView(this).apply {
            text = item.detail
            setTextColor(Color.parseColor("#94A3B8"))
            textSize = 10.5f
            typeface = Typeface.MONOSPACE
        })

        val sw = Switch(this).apply {
            isChecked = item.granted
            setOnClickListener {
                // Keep visual state synced to real OS state until actually granted
                isChecked = item.granted
                if (!item.granted) {
                    triggerItem(item)
                } else {
                    Toast.makeText(this@PermGateActivity, "${item.title} is already ON", Toast.LENGTH_SHORT).show()
                }
            }
        }

        row.addView(left)
        row.addView(sw)
        row.setOnClickListener { if (!item.granted) triggerItem(item) }
        return row
    }

    private fun openAppSettings() {
        runCatching {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        }
    }

    private fun triggerItem(item: QPerms.PermItem) {
        when (item.id) {
            "shizuku" -> {
                ShizukuShell.ensureBinder(this)
                if (ShizukuShell.ping()) {
                    runCatching { Shizuku.requestPermission(REQ_SHIZUKU) }
                        .onFailure { Toast.makeText(this, "Shizuku request error: ${it.message}", Toast.LENGTH_LONG).show() }
                } else {
                    val launch = packageManager.getLaunchIntentForPackage(ShizukuShell.SHIZUKU_PKG)
                    if (launch != null) {
                        Toast.makeText(this, "Start Shizuku service, then return to Q", Toast.LENGTH_LONG).show()
                        startActivity(launch)
                    } else {
                        Toast.makeText(this, "Install Shizuku app first", Toast.LENGTH_LONG).show()
                    }
                }
            }
            "a11y" -> runCatching { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
            "overlay" -> runCatching { startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))) }
            "battery" -> runCatching { startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))) }
            "usage" -> runCatching { startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)) }
            "notif_listener" -> runCatching { startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }
            "all_files" -> {
                if (Build.VERSION.SDK_INT >= 30) {
                    runCatching { startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName"))) }
                        .onFailure { runCatching { startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) } }
                }
            }
            "write_settings" -> runCatching { startActivity(Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:$packageName"))) }
            "install_pkgs" -> runCatching { startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName"))) }
            "dnd" -> runCatching { startActivity(Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)) }
            "admin" -> runCatching {
                startActivity(Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN).apply {
                    putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, ComponentName(this@PermGateActivity, QAdmin::class.java))
                    putExtra(DevicePolicyManager.EXTRA_ADD_EXPLANATION, "Personal Q full-access admin privilege")
                })
            }
            "exact_alarm" -> {
                if (Build.VERSION.SDK_INT >= 31) {
                    runCatching { startActivity(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:$packageName"))) }
                }
            }
            else -> {
                val perm = item.androidPerm ?: return
                if (item.kind == QPerms.Kind.ADB_PRIV) {
                    if (ShizukuShell.isReady()) {
                        Thread {
                            val (ok, out) = ShizukuShell.runOutput("pm grant $packageName $perm")
                            runOnUiThread {
                                Toast.makeText(this, if (ok) "Granted $perm via Shizuku" else "Grant failed: $out", Toast.LENGTH_LONG).show()
                                checkAndRender()
                            }
                        }.start()
                    } else {
                        Toast.makeText(this, "Grant Shizuku first (or run adb_grant_hawkeye.sh over USB)", Toast.LENGTH_LONG).show()
                    }
                } else {
                    if (perm == Manifest.permission.ACCESS_BACKGROUND_LOCATION &&
                        checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED
                    ) {
                        requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION), REQ_RUNTIME)
                    } else {
                        requestPermissions(arrayOf(perm), REQ_RUNTIME)
                        // If Android permanently suppressed the dialog, offer App Info
                        handler.postDelayed({
                            if (!isFinishing && checkSelfPermission(perm) != PackageManager.PERMISSION_GRANTED && !shouldShowRequestPermissionRationale(perm)) {
                                Toast.makeText(this, "If dialog didn't open, enable in App Settings -> Permissions", Toast.LENGTH_SHORT).show()
                                openAppSettings()
                            }
                        }, 600L)
                    }
                }
            }
        }
    }
}

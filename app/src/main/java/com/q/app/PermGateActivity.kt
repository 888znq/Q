package com.q.app

import android.app.*
import android.app.admin.DeviceAdminReceiver
import android.app.admin.DevicePolicyManager
import android.content.*
import android.content.pm.PackageManager
import android.os.*
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.widget.*
import com.q.app.fastvoice.ShizukuShell
import com.q.app.projectq.QAutoUpdater
import com.q.app.projectq.QHotTheme

class QNotifyService : NotificationListenerService()
class QAdmin : DeviceAdminReceiver()

object QPerms {
    private fun listed(c: Context, key: String, cls: Class<*>): Boolean =
        (Settings.Secure.getString(c.contentResolver, key) ?: "").split(':')
            .any { ComponentName.unflattenFromString(it) == ComponentName(c, cls) }

    @Suppress("DEPRECATION")
    fun items(c: Context): List<Pair<String, Boolean>> {
        val sdk = Build.VERSION.SDK_INT
        val names = ("RECORD_AUDIO CAMERA CALL_PHONE ANSWER_PHONE_CALLS READ_PHONE_STATE READ_CALL_LOG WRITE_CALL_LOG " +
            "SEND_SMS READ_SMS RECEIVE_SMS READ_CONTACTS WRITE_CONTACTS READ_CALENDAR WRITE_CALENDAR " +
            "ACCESS_FINE_LOCATION BODY_SENSORS WRITE_SECURE_SETTINGS READ_LOGS DUMP").split(" ").toMutableList()
        if (sdk >= 29) names += listOf("ACCESS_BACKGROUND_LOCATION", "ACTIVITY_RECOGNITION")
        if (sdk >= 31) names += listOf("BLUETOOTH_CONNECT", "BLUETOOTH_SCAN")
        if (sdk >= 33) names += listOf("POST_NOTIFICATIONS", "NEARBY_WIFI_DEVICES", "READ_MEDIA_IMAGES", "READ_MEDIA_VIDEO", "READ_MEDIA_AUDIO")
        val ops = c.getSystemService(AppOpsManager::class.java)
        val nm = c.getSystemService(NotificationManager::class.java)
        val power = c.getSystemService(PowerManager::class.java)
        val dpm = c.getSystemService(DevicePolicyManager::class.java)
        return names.map { it to (c.checkSelfPermission("android.permission.$it") == PackageManager.PERMISSION_GRANTED) } + listOf(
            "Draw over apps" to Settings.canDrawOverlays(c),
            "Modify system settings" to Settings.System.canWrite(c),
            "All files access" to (sdk < 30 || Environment.isExternalStorageManager()),
            "Usage access" to (ops.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), c.packageName) == AppOpsManager.MODE_ALLOWED),
            "Install apps" to c.packageManager.canRequestPackageInstalls(),
            "Unrestricted battery" to power.isIgnoringBatteryOptimizations(c.packageName),
            "Do Not Disturb control" to nm.isNotificationPolicyAccessGranted,
            "Accessibility" to listed(c, "enabled_accessibility_services", MyAccessibilityService::class.java),
            "Notification access" to listed(c, "enabled_notification_listeners", QNotifyService::class.java),
            "Device admin" to dpm.isAdminActive(ComponentName(c, QAdmin::class.java)),
            "Shizuku (running and allowed)" to ShizukuShell.isReady()
        )
    }
}

class PermGateActivity : Activity() {
    companion object {
        fun gate(a: Activity): Boolean {
            if (QPerms.items(a).all { it.second }) return false
            a.startActivity(Intent(a, PermGateActivity::class.java))
            a.finish()
            return true
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var box: LinearLayout
    private var last: List<Pair<String, Boolean>> = emptyList()
    private val tick: Runnable = Runnable { render() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        QHotTheme.init(applicationContext)
        QAutoUpdater.start(applicationContext)
        box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(48, 72, 48, 72) }
        setContentView(ScrollView(this).apply { setBackgroundColor(QHotTheme.bg); addView(box) })
    }

    override fun onResume() { super.onResume(); render() }
    override fun onPause() { super.onPause(); handler.removeCallbacks(tick) }

    private fun line(t: String, color: Int, size: Float) = TextView(this).apply {
        text = t; setTextColor(color); textSize = size; setPadding(0, 14, 0, 14)
    }

    private fun render() {
        handler.removeCallbacks(tick)
        val items = QPerms.items(this)
        if (items.all { it.second }) {
            startActivity(Intent(this, MainActivity::class.java)); finish(); return
        }
        handler.postDelayed(tick, 1500)
        if (items == last) return
        last = items
        val done = items.count { it.second }
        box.removeAllViews()
        box.addView(line("Q needs full access", QHotTheme.textPri, 26f))
        box.addView(line("$done of ${items.size} granted. Q opens when all are green.", QHotTheme.textSec, 15f))
        box.addView(ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = items.size; progress = done })
        box.addView(Button(this).apply {
            text = "ALLOW SHIZUKU"
            setOnClickListener {
                runCatching {
                    if (rikka.shizuku.Shizuku.pingBinder()) rikka.shizuku.Shizuku.requestPermission(104)
                    else Toast.makeText(context, "Start Shizuku first", Toast.LENGTH_LONG).show()
                }
            }
        })
        items.sortedBy { it.second }.forEach { (name, ok) ->
            box.addView(line((if (ok) "[OK]  " else "[  ]  ") + name.replace('_', ' '), if (ok) QHotTheme.green else QHotTheme.danger, 16f))
        }
    }
}
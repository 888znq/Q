package com.q.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.q.app.fastvoice.CommandRegistry

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action == Intent.ACTION_BOOT_COMPLETED ||
            action == Intent.ACTION_LOCKED_BOOT_COMPLETED ||
            action == Intent.ACTION_MY_PACKAGE_REPLACED
        ) {
            Log.i("QUnifiedBoot", "Received $action -> arming Hawkeye + CommandRegistry")
            val appCtx = context.applicationContext
            HawkeyeEngine.ensureRunning(appCtx)
            CommandRegistry.init(appCtx)
        }
    }
}
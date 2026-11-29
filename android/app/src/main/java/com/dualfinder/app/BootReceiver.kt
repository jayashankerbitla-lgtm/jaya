package com.dualfinder.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat

/**
 * Automatically restarts offline protection after a device reboot if it was armed.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED && Config.isProtectionArmed(context)) {
            Config.log("Reboot detected -> auto-starting protection")
            ContextCompat.startForegroundService(
                context,
                Intent(context, DualBeaconService::class.java)
            )
        }
    }
}

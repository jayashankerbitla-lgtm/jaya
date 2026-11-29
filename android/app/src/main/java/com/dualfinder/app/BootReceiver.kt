package com.dualfinder.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat

/**
 * Automatically restarts offline protection and/or helper relay after reboot if armed.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        if (Config.isProtectionArmed(context)) {
            Config.log("Reboot -> auto-starting Lost Beacon")
            ContextCompat.startForegroundService(
                context,
                Intent(context, DualBeaconService::class.java)
            )
        }
        if (Config.isHelperArmed(context)) {
            Config.log("Reboot -> auto-starting Helper Relay")
            ContextCompat.startForegroundService(
                context,
                Intent(context, RelayScannerService::class.java)
            )
        }
    }
}

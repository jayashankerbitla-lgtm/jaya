package com.dualfinder.app

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat

/**
 * Clean 1-line entry point for Community Mode or embedding the scanner inside another app.
 * Calling FinderNetwork.enableCommunityNode(context) arms BOTH:
 *  - DualBeaconService (this phone's offline BLE + Wi-Fi Direct protection)
 *  - RelayScannerService (silently relays nearby lost phones' GPS to the server)
 */
object FinderNetwork {

    fun enableCommunityNode(context: Context, serverUrl: String? = null) {
        if (!serverUrl.isNullOrBlank()) {
            Config.setServerUrl(context, serverUrl)
        }
        Config.setProtectionArmed(context, true)
        Config.setHelperArmed(context, true)
        ContextCompat.startForegroundService(context, Intent(context, DualBeaconService::class.java))
        ContextCompat.startForegroundService(context, Intent(context, RelayScannerService::class.java))
        Config.log("Community Protection ON (Beacon + Helper)")
    }

    fun disableCommunityNode(context: Context) {
        Config.setProtectionArmed(context, false)
        Config.setHelperArmed(context, false)
        context.stopService(Intent(context, DualBeaconService::class.java))
        context.stopService(Intent(context, RelayScannerService::class.java))
        Config.log("Community Protection OFF")
    }
}

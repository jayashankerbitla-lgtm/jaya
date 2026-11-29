package com.dualfinder.app

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import java.util.concurrent.Executors

/**
 * Runs on surrounding Helper Phones.
 * Actively subscribes to GPS + Network location updates so indoor detection never gets stuck
 * waiting for a stale cached location, and scans BOTH BLE and Wi-Fi Direct.
 */
class RelayScannerService : Service() {

    companion object {
        const val CHANNEL_ID = "relay_scanner_channel"
        const val NOTIF_ID = 102
        var isRunning = false
    }

    private lateinit var bleManager: BleBeaconManager
    private lateinit var wifiDirectManager: WifiDirectManager
    private lateinit var queue: SightingQueue
    private val handler = Handler(Looper.getMainLooper())
    private val ioExecutor = Executors.newSingleThreadExecutor()
    private lateinit var myBeaconId: String
    private lateinit var helperId: String

    @Volatile
    private var latestLocation: Location? = null

    private val locationListener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            val prev = latestLocation
            if (prev == null || location.accuracy <= prev.accuracy || (location.time - prev.time) > 15_000L) {
                latestLocation = location
                if (prev == null) {
                    Config.log("GPS ready: ${"%.5f".format(location.latitude)}, ${"%.5f".format(location.longitude)}")
                }
            }
        }

        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
        override fun onProviderEnabled(provider: String) {}
        override fun onProviderDisabled(provider: String) {}
    }

    private val periodicTask = object : Runnable {
        override fun run() {
            wifiDirectManager.discoverOnce { detected ->
                handleDetection(
                    beaconId = detected.beaconId,
                    channel = "WIFI_DIRECT",
                    rssi = null,
                    batteryPct = detected.batteryPct
                )
            }
            ioExecutor.execute {
                val flushed = queue.flushPending(Config.getServerUrl(this@RelayScannerService))
                if (flushed > 0) {
                    Config.log("Uploaded $flushed queued report(s)")
                    updateNotification("Relayed $flushed sighting(s) | Pending: ${queue.pendingCount()}")
                }
            }
            handler.postDelayed(this, 8_000L)
        }
    }

    override fun onCreate() {
        super.onCreate()
        bleManager = BleBeaconManager(this)
        wifiDirectManager = WifiDirectManager(this)
        queue = SightingQueue(this)
        myBeaconId = Config.getOrCreateBeaconId(this)
        helperId = Config.getOrCreateHelperId(this)
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        isRunning = true
        startForeground(NOTIF_ID, buildNotification("Scanning BLE + Wi-Fi Direct nearby..."))
        startLocationUpdates()

        bleManager.startScanning { detected ->
            handleDetection(
                beaconId = detected.beaconId,
                channel = "BLE",
                rssi = detected.rssi,
                batteryPct = detected.batteryPct
            )
        }

        handler.removeCallbacks(periodicTask)
        handler.post(periodicTask)
        return START_STICKY
    }

    override fun onDestroy() {
        isRunning = false
        handler.removeCallbacksAndMessages(null)
        stopLocationUpdates()
        bleManager.stopScanning()
        wifiDirectManager.stopDiscovery()
        ioExecutor.shutdown()
        Config.log("Helper Scanner stopped")
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    @SuppressLint("MissingPermission")
    private fun startLocationUpdates() {
        val lm = getSystemService(LOCATION_SERVICE) as? LocationManager ?: return
        latestLocation = getBestLastLocation(lm)
        if (latestLocation != null) {
            Config.log("Initial GPS: ${"%.5f".format(latestLocation!!.latitude)}, ${"%.5f".format(latestLocation!!.longitude)}")
        } else {
            Config.log("Waiting for GPS/Network location fix...")
        }
        listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER).forEach { provider ->
            try {
                if (lm.isProviderEnabled(provider)) {
                    lm.requestLocationUpdates(provider, 3_000L, 0f, locationListener, Looper.getMainLooper())
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun stopLocationUpdates() {
        val lm = getSystemService(LOCATION_SERVICE) as? LocationManager ?: return
        try {
            lm.removeUpdates(locationListener)
        } catch (_: Exception) {
        }
    }

    private fun handleDetection(beaconId: String, channel: String, rssi: Int?, batteryPct: Int?) {
        if (beaconId == myBeaconId || beaconId == Config.getEphemeralBeaconId(this)) return

        val lm = getSystemService(LOCATION_SERVICE) as? LocationManager
        val loc = latestLocation ?: lm?.let { getBestLastLocation(it) }
        if (loc == null) {
            Config.log("Heard $beaconId ($channel), waiting for GPS fix...")
            return
        }

        // Check cooldown ONLY after we have a valid location so missed GPS doesn't silence future detections!
        if (!queue.shouldReport(beaconId, rssi)) return

        Config.log("Detected $beaconId via $channel" + (if (rssi != null) " ($rssi dBm)" else ""))
        ioExecutor.execute {
            queue.enqueue(
                beaconId = beaconId,
                helperId = helperId,
                channel = channel,
                lat = loc.latitude,
                lng = loc.longitude,
                accuracyM = loc.accuracy,
                rssi = rssi,
                batteryPct = batteryPct
            )
            val sent = queue.flushPending(Config.getServerUrl(this))
            val msg = if (sent > 0) {
                Config.log("Uploaded $beaconId ($channel) to server!")
                "Found $beaconId via $channel & uploaded"
            } else {
                Config.log("Cached $beaconId offline (queue=${queue.pendingCount()})")
                "Found $beaconId via $channel (cached offline: ${queue.pendingCount()})"
            }
            updateNotification(msg)
        }
    }

    @SuppressLint("MissingPermission")
    private fun getBestLastLocation(lm: LocationManager): Location? {
        val providers = lm.getProviders(true)
        var best: Location? = null
        for (p in providers) {
            val l = try {
                lm.getLastKnownLocation(p)
            } catch (_: SecurityException) {
                null
            } ?: continue
            if (best == null || l.accuracy < best.accuracy) {
                best = l
            }
        }
        return best
    }

    private fun createNotificationChannel() {
        val mgr = getSystemService(NotificationManager::class.java)
        val ch = NotificationChannel(
            CHANNEL_ID,
            "Helper Relay Scanner",
            NotificationManager.IMPORTANCE_LOW
        )
        mgr.createNotificationChannel(ch)
    }

    private fun updateNotification(text: String) {
        val mgr = getSystemService(NotificationManager::class.java)
        mgr.notify(NOTIF_ID, buildNotification(text))
    }

    private fun buildNotification(text: String): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Helper Relay Active ($helperId)")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setOngoing(true)
            .build()
    }
}

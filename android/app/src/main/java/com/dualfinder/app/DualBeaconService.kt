package com.dualfinder.app

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.location.Location
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.BatteryManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import org.json.JSONObject
import java.util.concurrent.Executors

/**
 * Always-on Lost Phone Protection Service:
 * 1. Broadcasts a 15-minute rotating encrypted Ephemeral ID via BLE & Wi-Fi Direct.
 * 2. Watches ConnectivityManager: if the phone auto-connects to ANY saved Wi-Fi router,
 *    immediately uploads its own GPS coordinates directly as DIRECT_ROUTER.
 * 3. Uses responsive duty cycling above 20% battery (30s ON / 15s rest) for fast tracking.
 */
class DualBeaconService : Service() {

    companion object {
        const val CHANNEL_ID = "dual_beacon_channel"
        const val NOTIF_ID = 101
        var isRunning = false
    }

    private lateinit var bleManager: BleBeaconManager
    private lateinit var wifiDirectManager: WifiDirectManager
    private val handler = Handler(Looper.getMainLooper())
    private val ioExecutor = Executors.newSingleThreadExecutor()

    private var permanentId: String = ""
    private var activeEphemeralId: String = ""
    private var wifiPulseActive = false
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    private val dutyCycleTask = object : Runnable {
        override fun run() {
            val battery = readBatteryPct()
            val newEphId = Config.getEphemeralBeaconId(this@DualBeaconService)
            if (newEphId != activeEphemeralId) {
                activeEphemeralId = newEphId
                bleManager.stopAdvertising()
                Config.log("Rotated ID -> $activeEphemeralId")
            }

            val lowPowerBle = battery <= 20
            bleManager.startAdvertising(activeEphemeralId, battery, lowPower = lowPowerBle)

            if (battery > 20) {
                if (!wifiPulseActive) {
                    wifiPulseActive = true
                    wifiDirectManager.startBroadcasting(activeEphemeralId, battery)
                    Config.log("Wi-Fi Direct pulse ON (30s)")
                    updateNotification("BLE + Wi-Fi Direct ON | ID: $activeEphemeralId ($battery%)")
                    handler.postDelayed(this, 30_000L)
                } else {
                    wifiPulseActive = false
                    wifiDirectManager.stopBroadcasting()
                    Config.log("Wi-Fi Direct resting (15s)")
                    updateNotification("BLE ON | Wi-Fi Direct resting 15s ($battery%)")
                    handler.postDelayed(this, 15_000L)
                }
            } else {
                wifiPulseActive = false
                wifiDirectManager.stopBroadcasting()
                updateNotification("Battery Saver: BLE-only ($battery%)")
                handler.postDelayed(this, 60_000L)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        bleManager = BleBeaconManager(this)
        wifiDirectManager = WifiDirectManager(this)
        permanentId = Config.getOrCreateBeaconId(this)
        activeEphemeralId = Config.getEphemeralBeaconId(this)
        createNotificationChannel()
        registerSavedWifiWatcher()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        isRunning = true
        Config.setProtectionArmed(this, true)
        startForeground(NOTIF_ID, buildNotification("Offline protection active ($permanentId)"))
        handler.removeCallbacks(dutyCycleTask)
        handler.post(dutyCycleTask)
        return START_STICKY
    }

    override fun onDestroy() {
        isRunning = false
        handler.removeCallbacksAndMessages(null)
        unregisterSavedWifiWatcher()
        bleManager.stopAdvertising()
        wifiDirectManager.stopBroadcasting()
        ioExecutor.shutdown()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun registerSavedWifiWatcher() {
        val cm = getSystemService(CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        val req = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                uploadSelfViaSavedWifi()
            }
        }
        networkCallback = cb
        try {
            cm.registerNetworkCallback(req, cb)
        } catch (_: Exception) {
        }
    }

    private fun unregisterSavedWifiWatcher() {
        val cm = getSystemService(CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        val cb = networkCallback ?: return
        try {
            cm.unregisterNetworkCallback(cb)
        } catch (_: Exception) {
        }
        networkCallback = null
    }

    @SuppressLint("MissingPermission")
    private fun uploadSelfViaSavedWifi() {
        val lm = getSystemService(LOCATION_SERVICE) as? LocationManager ?: return
        val providers = lm.getProviders(true)
        var best: Location? = null
        for (p in providers) {
            val l = try {
                lm.getLastKnownLocation(p)
            } catch (_: SecurityException) {
                null
            } ?: continue
            if (best == null || l.accuracy < best.accuracy) best = l
        }
        val loc = best ?: return
        val serverUrl = Config.getServerUrl(this)
        val battery = readBatteryPct()

        ioExecutor.execute {
            val payload = JSONObject().apply {
                put("beacon_id", permanentId)
                put("helper_id", "SELF-SAVED-WIFI")
                put("channel", "DIRECT_ROUTER")
                put("lat", loc.latitude)
                put("lng", loc.longitude)
                put("accuracy_m", loc.accuracy.toDouble())
                put("battery_pct", battery)
                put("timestamp", System.currentTimeMillis() / 1000.0)
            }.toString()
            if (SightingQueue.postJson("$serverUrl/api/sightings", payload)) {
                Config.log("Saved Wi-Fi auto-uploaded GPS!")
            }
        }
    }

    private fun readBatteryPct(): Int {
        val bm = getSystemService(BATTERY_SERVICE) as? BatteryManager
        val pct = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: 80
        return if (pct in 1..100) pct else 80
    }

    private fun createNotificationChannel() {
        val mgr = getSystemService(NotificationManager::class.java)
        val ch = NotificationChannel(
            CHANNEL_ID,
            "Offline Lost Phone Beacon",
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
            .setContentTitle("Phone Protection Active ($permanentId)")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setOngoing(true)
            .build()
    }
}

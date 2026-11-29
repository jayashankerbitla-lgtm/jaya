package com.dualfinder.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import org.json.JSONObject
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private lateinit var tvBeaconId: TextView
    private lateinit var etServerUrl: EditText
    private lateinit var tvStatus: TextView
    private lateinit var btnCommunityMode: Button
    private lateinit var btnLostMode: Button
    private lateinit var btnHelperMode: Button

    private val ioExecutor = Executors.newSingleThreadExecutor()
    private val uiHandler = Handler(Looper.getMainLooper())
    private val statusRefresher = object : Runnable {
        override fun run() {
            refreshUi()
            uiHandler.postDelayed(this, 1500L)
        }
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val denied = results.filterValues { !it }.keys
        if (denied.isEmpty()) {
            Toast.makeText(this, "All permissions granted!", Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(
                this,
                "Some permissions denied (${denied.size}). Check App Settings.",
                Toast.LENGTH_LONG
            ).show()
        }
        refreshUi()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvBeaconId = findViewById(R.id.tvBeaconId)
        etServerUrl = findViewById(R.id.etServerUrl)
        tvStatus = findViewById(R.id.tvStatus)
        btnCommunityMode = findViewById(R.id.btnCommunityMode)
        btnLostMode = findViewById(R.id.btnLostMode)
        btnHelperMode = findViewById(R.id.btnHelperMode)

        val beaconId = Config.getOrCreateBeaconId(this)
        Config.getOrCreateSecret(this)
        tvBeaconId.text = "My ID: $beaconId (Rotating: ${Config.getEphemeralBeaconId(this)})"
        etServerUrl.setText(Config.getServerUrl(this))

        findViewById<Button>(R.id.btnSaveServer).setOnClickListener {
            val url = etServerUrl.text.toString().trim()
            Config.setServerUrl(this, url)
            registerDevice(beaconId, Config.getServerUrl(this))
        }

        btnCommunityMode.setOnClickListener {
            if (!ensurePermissions()) return@setOnClickListener
            if (DualBeaconService.isRunning && RelayScannerService.isRunning) {
                FinderNetwork.disableCommunityNode(this)
            } else {
                FinderNetwork.enableCommunityNode(this, etServerUrl.text.toString().trim())
            }
            btnCommunityMode.postDelayed({ refreshUi() }, 300)
        }

        btnLostMode.setOnClickListener {
            if (!ensurePermissions()) return@setOnClickListener
            val svc = Intent(this, DualBeaconService::class.java)
            if (DualBeaconService.isRunning) {
                Config.setProtectionArmed(this, false)
                stopService(svc)
            } else {
                Config.setProtectionArmed(this, true)
                ContextCompat.startForegroundService(this, svc)
            }
            btnLostMode.postDelayed({ refreshUi() }, 300)
        }

        btnHelperMode.setOnClickListener {
            if (!ensurePermissions()) return@setOnClickListener
            val svc = Intent(this, RelayScannerService::class.java)
            if (RelayScannerService.isRunning) {
                Config.setHelperArmed(this, false)
                stopService(svc)
            } else {
                Config.setHelperArmed(this, true)
                ContextCompat.startForegroundService(this, svc)
            }
            btnHelperMode.postDelayed({ refreshUi() }, 300)
        }

        findViewById<Button>(R.id.btnOpenMap).setOnClickListener {
            val url = Config.getServerUrl(this)
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        }

        findViewById<Button>(R.id.btnBatteryOpt).setOnClickListener {
            requestBatteryExemption()
        }

        ensurePermissions()
        registerDevice(beaconId, Config.getServerUrl(this), silent = true)
        refreshUi()
    }

    override fun onResume() {
        super.onResume()
        uiHandler.post(statusRefresher)
    }

    override fun onPause() {
        uiHandler.removeCallbacks(statusRefresher)
        super.onPause()
    }

    override fun onDestroy() {
        ioExecutor.shutdown()
        super.onDestroy()
    }

    private fun registerDevice(beaconId: String, serverUrl: String, silent: Boolean = false) {
        ioExecutor.execute {
            val payload = JSONObject().apply {
                put("beacon_id", beaconId)
                put("secret", Config.getOrCreateSecret(this@MainActivity))
                put("name", "${Build.MANUFACTURER} ${Build.MODEL}")
            }.toString()
            val ok = SightingQueue.postJson("$serverUrl/api/register", payload)
            runOnUiThread {
                val msg = if (ok) {
                    Config.log("Registered $beaconId + rotating key")
                    "Registered $beaconId at $serverUrl"
                } else {
                    if (!silent) Config.log("Register failed (server unreachable)")
                    "Saved URL locally (server unreachable right now)"
                }
                if (!silent) {
                    Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                }
                refreshUi()
            }
        }
    }

    private fun ensurePermissions(): Boolean {
        val needed = mutableListOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            needed += Manifest.permission.BLUETOOTH_ADVERTISE
            needed += Manifest.permission.BLUETOOTH_SCAN
            needed += Manifest.permission.BLUETOOTH_CONNECT
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            needed += Manifest.permission.NEARBY_WIFI_DEVICES
            needed += Manifest.permission.POST_NOTIFICATIONS
        }
        val missing = needed.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) return true
        permissionLauncher.launch(missing.toTypedArray())
        return false
    }

    private fun requestBatteryExemption() {
        val pm = getSystemService(POWER_SERVICE) as? PowerManager ?: return
        if (pm.isIgnoringBatteryOptimizations(packageName)) {
            Toast.makeText(this, "Battery optimization already disabled!", Toast.LENGTH_SHORT).show()
            return
        }
        val intent = Intent(
            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
            Uri.parse("package:$packageName")
        )
        startActivity(intent)
    }

    private fun refreshUi() {
        btnCommunityMode.text = if (DualBeaconService.isRunning && RelayScannerService.isRunning) {
            "Stop Community Protection (Both Running)"
        } else {
            "Enable Community Protection (Both Modes)"
        }
        btnLostMode.text = if (DualBeaconService.isRunning) {
            "Stop Lost Phone Mode"
        } else {
            "Start Lost Phone Mode (BLE + Wi-Fi Direct)"
        }
        btnHelperMode.text = if (RelayScannerService.isRunning) {
            "Stop Helper Receiver Mode"
        } else {
            "Start Helper Receiver Mode (Scan & Relay)"
        }
        val beaconId = Config.getOrCreateBeaconId(this)
        tvBeaconId.text = "My ID: $beaconId (Rotating: ${Config.getEphemeralBeaconId(this)})"
        val queueCount = SightingQueue(this).pendingCount()
        tvStatus.text = buildString {
            appendLine("Lost Beacon Mode: ${if (DualBeaconService.isRunning) "RUNNING (BLE + Wi-Fi Direct)" else "OFF"}")
            appendLine("Helper Scanner Mode: ${if (RelayScannerService.isRunning) "RUNNING" else "OFF"}")
            appendLine("Offline Sightings Queued: $queueCount")
            appendLine("--- Live Log ---")
            append(Config.getLogsText())
        }
    }
}

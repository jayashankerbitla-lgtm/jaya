package com.dualfinder.app

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.util.Log
import java.nio.charset.StandardCharsets

/**
 * Handles offline BLE broadcasting (Lost Phone) and BLE scanning (Helper Phone).
 * Uses Manufacturer Specific Data (Company ID 0xFFFF + "DF" prefix) for maximum
 * cross-chipset compatibility, while also accepting ServiceData packets.
 */
class BleBeaconManager(private val context: Context) {

    data class BleDetection(
        val beaconId: String,
        val batteryPct: Int,
        val rssi: Int
    )

    companion object {
        private const val MANUFACTURER_ID = 0xFFFF
    }

    private val bluetoothManager =
        context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    private val adapter = bluetoothManager?.adapter

    private var advertiser: BluetoothLeAdvertiser? = null
    private var advertiseCallback: AdvertiseCallback? = null
    private var isAdvertisingActive = false

    private var scanner: BluetoothLeScanner? = null
    private var scanCallback: ScanCallback? = null
    private var rawPacketsSeen = 0
    private var lastStatsLogMs = 0L

    fun isBluetoothEnabled(): Boolean = adapter?.isEnabled == true

    @SuppressLint("MissingPermission")
    fun startAdvertising(beaconId: String, batteryPct: Int, lowPower: Boolean): Boolean {
        if (isAdvertisingActive) return true
        stopAdvertising()
        val btAdapter = adapter ?: run {
            Config.log("BLE Error: No Bluetooth adapter")
            return false
        }
        if (!btAdapter.isEnabled) {
            Config.log("BLE Error: Bluetooth is OFF")
            return false
        }

        val leAdvertiser = btAdapter.bluetoothLeAdvertiser ?: run {
            Config.log("BLE Error: Device does not support BLE Advertising")
            return false
        }
        advertiser = leAdvertiser

        val mode = if (lowPower) {
            AdvertiseSettings.ADVERTISE_MODE_LOW_POWER
        } else {
            AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY
        }

        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(mode)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            .setConnectable(false)
            .setTimeout(0)
            .build()

        // Payload: "DF" (2 bytes) + 8-byte ASCII beaconId + 1-byte battery percentage = 11 bytes
        val idBytes = beaconId.take(8).padEnd(8, '0').toByteArray(StandardCharsets.UTF_8)
        val payload = ByteArray(11)
        payload[0] = 'D'.code.toByte()
        payload[1] = 'F'.code.toByte()
        System.arraycopy(idBytes, 0, payload, 2, 8)
        payload[10] = batteryPct.coerceIn(0, 100).toByte()

        val data = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .addManufacturerData(MANUFACTURER_ID, payload)
            .build()

        val callback = object : AdvertiseCallback() {
            override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
                isAdvertisingActive = true
                Log.i("BleBeaconManager", "BLE advertising started for $beaconId")
                Config.log("BLE Broadcasting ON ($beaconId)")
            }

            override fun onStartFailure(errorCode: Int) {
                isAdvertisingActive = false
                Log.e("BleBeaconManager", "BLE advertising failed: $errorCode")
                Config.log("BLE Broadcast FAILED (code=$errorCode)")
            }
        }
        advertiseCallback = callback
        leAdvertiser.startAdvertising(settings, data, callback)
        return true
    }

    @SuppressLint("MissingPermission")
    fun stopAdvertising() {
        isAdvertisingActive = false
        val cb = advertiseCallback ?: return
        try {
            advertiser?.stopAdvertising(cb)
        } catch (_: Exception) {
        }
        advertiseCallback = null
    }

    @SuppressLint("MissingPermission")
    fun startScanning(onDetected: (BleDetection) -> Unit): Boolean {
        stopScanning()
        val btAdapter = adapter ?: run {
            Config.log("BLE Scan Error: No Bluetooth adapter")
            return false
        }
        if (!btAdapter.isEnabled) {
            Config.log("BLE Scan skipped: Bluetooth is OFF")
            return false
        }

        val leScanner = btAdapter.bluetoothLeScanner ?: run {
            Config.log("BLE Scan Error: Scanner unavailable")
            return false
        }
        scanner = leScanner
        rawPacketsSeen = 0
        lastStatsLogMs = System.currentTimeMillis()

        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()

        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult?) {
                val r = result ?: return
                rawPacketsSeen++
                val now = System.currentTimeMillis()
                if (now - lastStatsLogMs >= 15_000L) {
                    lastStatsLogMs = now
                    Config.log("BLE alive ($rawPacketsSeen pkts heard)")
                }

                // 1. Check Manufacturer Specific Data (0xFFFF + "DF" prefix)
                val mfg = r.scanRecord?.getManufacturerSpecificData(MANUFACTURER_ID)
                if (mfg != null && mfg.size >= 11 &&
                    mfg[0] == 'D'.code.toByte() && mfg[1] == 'F'.code.toByte()
                ) {
                    val id = String(mfg, 2, 8, StandardCharsets.UTF_8).trim()
                    val battery = mfg[10].toInt() and 0xFF
                    onDetected(BleDetection(beaconId = id, batteryPct = battery, rssi = r.rssi))
                    return
                }

                // 2. Fallback: Check Service Data
                val svc = r.scanRecord?.getServiceData(Config.BLE_SERVICE_UUID) ?: return
                if (svc.size < 9) return
                val id = String(svc, 0, 8, StandardCharsets.UTF_8).trim()
                val battery = svc[8].toInt() and 0xFF
                onDetected(BleDetection(beaconId = id, batteryPct = battery, rssi = r.rssi))
            }

            override fun onScanFailed(errorCode: Int) {
                Log.e("BleBeaconManager", "BLE scan failed: $errorCode")
                Config.log("BLE Scan FAILED (code=$errorCode)")
            }
        }
        scanCallback = callback
        leScanner.startScan(null, settings, callback)
        Config.log("BLE Scanner started (open filter)")
        return true
    }

    @SuppressLint("MissingPermission")
    fun stopScanning() {
        val cb = scanCallback ?: return
        try {
            scanner?.stopScan(cb)
        } catch (_: Exception) {
        }
        scanCallback = null
    }
}

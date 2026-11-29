package com.dualfinder.app

import android.annotation.SuppressLint
import android.content.Context
import android.net.wifi.p2p.WifiP2pManager
import android.net.wifi.p2p.nsd.WifiP2pDnsSdServiceInfo
import android.net.wifi.p2p.nsd.WifiP2pDnsSdServiceRequest
import android.util.Log

/**
 * Handles Wi-Fi Direct DNS-SD service broadcasting and discovery.
 * Registers the ServiceRequest once (preventing BUSY=2 errors from clearing repeatedly).
 */
class WifiDirectManager(private val context: Context) {

    data class WifiDirectDetection(
        val beaconId: String,
        val batteryPct: Int?
    )

    private val manager = context.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
    private val channel: WifiP2pManager.Channel? =
        manager?.initialize(context, context.mainLooper, null)

    private var activeLocalService: WifiP2pDnsSdServiceInfo? = null
    private var activeServiceRequest: WifiP2pDnsSdServiceRequest? = null
    private var serviceRequestRegistered = false

    @SuppressLint("MissingPermission")
    fun startBroadcasting(beaconId: String, batteryPct: Int) {
        val mgr = manager ?: run {
            Config.log("Wi-Fi Direct unsupported")
            return
        }
        val ch = channel ?: return
        stopBroadcasting()

        val record = mapOf(
            "id" to beaconId,
            "bat" to batteryPct.toString()
        )
        val serviceInfo = WifiP2pDnsSdServiceInfo.newInstance(
            "${Config.WIFI_DIRECT_INSTANCE_PREFIX}$beaconId",
            Config.WIFI_DIRECT_SERVICE_TYPE,
            record
        )
        activeLocalService = serviceInfo

        mgr.addLocalService(ch, serviceInfo, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                Log.i("WifiDirectManager", "Wi-Fi Direct local service active for $beaconId")
                Config.log("Wi-Fi Direct service ready ($beaconId)")
                mgr.discoverPeers(ch, object : WifiP2pManager.ActionListener {
                    override fun onSuccess() {}
                    override fun onFailure(reason: Int) {
                        if (reason != WifiP2pManager.BUSY) {
                            Config.log("Wi-Fi Direct peers err=$reason")
                        }
                    }
                })
            }

            override fun onFailure(reason: Int) {
                Log.e("WifiDirectManager", "addLocalService failed: $reason")
                Config.log("Wi-Fi Direct addService err=$reason")
            }
        })
    }

    @SuppressLint("MissingPermission")
    fun stopBroadcasting() {
        val mgr = manager ?: return
        val ch = channel ?: return
        val svc = activeLocalService ?: return
        mgr.removeLocalService(ch, svc, null)
        activeLocalService = null
    }

    @SuppressLint("MissingPermission")
    fun discoverOnce(onDetected: (WifiDirectDetection) -> Unit) {
        val mgr = manager ?: return
        val ch = channel ?: return

        mgr.setDnsSdResponseListeners(
            ch,
            { instanceName, registrationType, _ ->
                if (registrationType.contains(Config.WIFI_DIRECT_SERVICE_TYPE, ignoreCase = true) &&
                    instanceName.startsWith(Config.WIFI_DIRECT_INSTANCE_PREFIX, ignoreCase = true)
                ) {
                    val id = instanceName
                        .substring(Config.WIFI_DIRECT_INSTANCE_PREFIX.length)
                        .trim()
                        .uppercase()
                    if (id.isNotBlank()) {
                        onDetected(WifiDirectDetection(beaconId = id, batteryPct = null))
                    }
                }
            },
            { fullDomainName, txtRecordMap, _ ->
                if (fullDomainName.contains(Config.WIFI_DIRECT_SERVICE_TYPE, ignoreCase = true)) {
                    val id = txtRecordMap["id"]?.trim()?.uppercase()
                    if (!id.isNullOrBlank()) {
                        val bat = txtRecordMap["bat"]?.toIntOrNull()
                        onDetected(WifiDirectDetection(beaconId = id, batteryPct = bat))
                    }
                }
            }
        )

        if (serviceRequestRegistered) {
            runDiscoverServices(mgr, ch)
            return
        }

        val request = activeServiceRequest ?: WifiP2pDnsSdServiceRequest.newInstance().also {
            activeServiceRequest = it
        }
        mgr.addServiceRequest(ch, request, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                serviceRequestRegistered = true
                runDiscoverServices(mgr, ch)
            }

            override fun onFailure(reason: Int) {
                Config.log("Wi-Fi Direct req err=$reason")
            }
        })
    }

    @SuppressLint("MissingPermission")
    private fun runDiscoverServices(mgr: WifiP2pManager, ch: WifiP2pManager.Channel) {
        mgr.discoverServices(ch, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                Log.d("WifiDirectManager", "Wi-Fi Direct service discovery running")
            }

            override fun onFailure(reason: Int) {
                if (reason == WifiP2pManager.BUSY) {
                    // Stop any lingering peer discovery so next cycle succeeds
                    mgr.stopPeerDiscovery(ch, null)
                } else {
                    Config.log("Wi-Fi Direct scan err=$reason")
                }
            }
        })
    }

    @SuppressLint("MissingPermission")
    fun stopDiscovery() {
        val mgr = manager ?: return
        val ch = channel ?: return
        serviceRequestRegistered = false
        mgr.clearServiceRequests(ch, null)
        activeServiceRequest = null
    }
}

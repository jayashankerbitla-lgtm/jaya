package com.dualfinder.app

import android.content.Context
import android.os.ParcelUuid
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

object Config {
    private const val PREFS_NAME = "dual_finder_prefs"
    private const val KEY_BEACON_ID = "beacon_id"
    private const val KEY_SECRET = "beacon_secret"
    private const val KEY_HELPER_ID = "helper_id"
    private const val KEY_SERVER_URL = "server_url"
    private const val KEY_ARMED = "protection_armed"
    private const val KEY_HELPER_ARMED = "helper_armed"
    private const val KEY_CLOUD_DEFAULT_V1 = "cloud_default_v1"

    private const val ROTATION_WINDOW_SEC = 900L // 15 minutes

    val BLE_SERVICE_UUID: ParcelUuid =
        ParcelUuid.fromString("0000FDFA-0000-1000-8000-00805F9B34FB")

    const val WIFI_DIRECT_SERVICE_TYPE = "_dualfinder._tcp"
    const val WIFI_DIRECT_INSTANCE_PREFIX = "DF_"
    const val DEFAULT_SERVER_URL = "https://dual-signal-finder.onrender.com"

    private val logs = CopyOnWriteArrayList<String>()

    fun log(msg: String) {
        val ts = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
        logs.add(0, "[$ts] $msg")
        while (logs.size > 10) {
            logs.removeAt(logs.size - 1)
        }
    }

    fun getLogsText(): String = if (logs.isEmpty()) "No events yet." else logs.joinToString("\n")

    fun getOrCreateBeaconId(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val existing = prefs.getString(KEY_BEACON_ID, null)
        if (!existing.isNullOrBlank()) return existing
        val generated = UUID.randomUUID().toString().replace("-", "").take(8).uppercase()
        prefs.edit().putString(KEY_BEACON_ID, generated).apply()
        return generated
    }

    fun getOrCreateSecret(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val existing = prefs.getString(KEY_SECRET, null)
        if (!existing.isNullOrBlank()) return existing
        val generated = UUID.randomUUID().toString().replace("-", "") +
            UUID.randomUUID().toString().replace("-", "").take(16)
        prefs.edit().putString(KEY_SECRET, generated).apply()
        return generated
    }

    /**
     * Computes a rotating 8-character Ephemeral ID every 15 minutes using HMAC-SHA256.
     * Matches compute_ephemeral_id() in backend/server.py.
     */
    fun getEphemeralBeaconId(context: Context): String {
        val secret = getOrCreateSecret(context)
        val bucket = (System.currentTimeMillis() / 1000L) / ROTATION_WINDOW_SEC
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret.toByteArray(StandardCharsets.UTF_8), "HmacSHA256"))
        val digest = mac.doFinal(bucket.toString().toByteArray(StandardCharsets.UTF_8))
        return digest.take(4).joinToString("") { "%02X".format(it) }
    }

    fun getOrCreateHelperId(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val existing = prefs.getString(KEY_HELPER_ID, null)
        if (!existing.isNullOrBlank()) return existing
        val generated = "AND-${UUID.randomUUID().toString().take(6).uppercase()}"
        prefs.edit().putString(KEY_HELPER_ID, generated).apply()
        return generated
    }

    fun getServerUrl(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(KEY_CLOUD_DEFAULT_V1, false)) {
            prefs.edit()
                .putString(KEY_SERVER_URL, DEFAULT_SERVER_URL)
                .putBoolean(KEY_CLOUD_DEFAULT_V1, true)
                .apply()
            return DEFAULT_SERVER_URL
        }
        return prefs.getString(KEY_SERVER_URL, DEFAULT_SERVER_URL) ?: DEFAULT_SERVER_URL
    }

    fun setServerUrl(context: Context, url: String) {
        val clean = url.trim().trimEnd('/')
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString(KEY_SERVER_URL, clean).apply()
    }

    fun isProtectionArmed(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getBoolean(KEY_ARMED, false)
    }

    fun setProtectionArmed(context: Context, armed: Boolean) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putBoolean(KEY_ARMED, armed).apply()
    }

    fun isHelperArmed(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getBoolean(KEY_HELPER_ARMED, false)
    }

    fun setHelperArmed(context: Context, armed: Boolean) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putBoolean(KEY_HELPER_ARMED, armed).apply()
    }
}

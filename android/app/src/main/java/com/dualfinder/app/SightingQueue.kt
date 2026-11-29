package com.dualfinder.app

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

/**
 * Offline Store-and-Forward SQLite queue + 3-second live-tracking deduplication.
 * Sends fresh updates every ~3 seconds so moving phones draw a smooth live trail on the map.
 */
class SightingQueue(private val context: Context) :
    SQLiteOpenHelper(context, "sightings_queue.db", null, 1) {

    data class CooldownRecord(val timeMs: Long, val rssi: Int?)

    private val recentByBeacon = ConcurrentHashMap<String, CooldownRecord>()
    private val cooldownMs = 3_000L // 3 seconds for live movement tracking

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE pending_sightings (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                payload_json TEXT NOT NULL,
                created_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {}

    fun shouldReport(beaconId: String, rssi: Int?): Boolean {
        val now = System.currentTimeMillis()
        val prev = recentByBeacon[beaconId]
        if (prev != null && (now - prev.timeMs) < cooldownMs) {
            return false
        }
        recentByBeacon[beaconId] = CooldownRecord(now, rssi)
        return true
    }

    fun enqueue(
        beaconId: String,
        helperId: String,
        channel: String,
        lat: Double,
        lng: Double,
        accuracyM: Float,
        rssi: Int?,
        batteryPct: Int?
    ) {
        val json = JSONObject().apply {
            put("beacon_id", beaconId)
            put("helper_id", helperId)
            put("channel", channel)
            put("lat", lat)
            put("lng", lng)
            put("accuracy_m", accuracyM.toDouble())
            if (rssi != null) put("rssi", rssi)
            if (batteryPct != null) put("battery_pct", batteryPct)
            put("timestamp", System.currentTimeMillis() / 1000.0)
        }
        val values = ContentValues().apply {
            put("payload_json", json.toString())
            put("created_at", System.currentTimeMillis())
        }
        writableDatabase.insert("pending_sightings", null, values)
    }

    fun hasInternet(): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false
        val net = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(net) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    fun flushPending(serverBaseUrl: String): Int {
        if (!hasInternet()) return 0
        var sentCount = 0
        val rows = mutableListOf<Pair<Long, String>>()
        readableDatabase.rawQuery(
            "SELECT id, payload_json FROM pending_sightings ORDER BY id ASC LIMIT 25",
            null
        ).use { cursor ->
            while (cursor.moveToNext()) {
                rows.add(cursor.getLong(0) to cursor.getString(1))
            }
        }

        for ((rowId, jsonBody) in rows) {
            if (postJson("$serverBaseUrl/api/sightings", jsonBody)) {
                writableDatabase.delete("pending_sightings", "id = ?", arrayOf(rowId.toString()))
                sentCount++
            } else {
                break
            }
        }
        return sentCount
    }

    fun pendingCount(): Int {
        readableDatabase.rawQuery("SELECT COUNT(*) FROM pending_sightings", null).use { c ->
            return if (c.moveToFirst()) c.getInt(0) else 0
        }
    }

    companion object {
        fun postJson(urlString: String, jsonBody: String): Boolean {
            var conn: HttpURLConnection? = null
            return try {
                val url = URL(urlString)
                conn = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 15000
                    readTimeout = 15000
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                }
                OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { writer ->
                    writer.write(jsonBody)
                    writer.flush()
                }
                conn.responseCode in 200..299
            } catch (_: Exception) {
                false
            } finally {
                conn?.disconnect()
            }
        }
    }
}

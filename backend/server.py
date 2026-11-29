#!/usr/bin/env python3
"""Dual-Signal (BLE + Wi-Fi Direct + Direct Wi-Fi) Lost Phone Finder Backend.

Supports:
- Permanent Beacon IDs AND 15-minute rotating HMAC-SHA256 ephemeral IDs
- Live movement trail & weighted location estimation
- Zero external dependencies (Python 3.9+ standard library)
"""

from __future__ import annotations

import argparse
import hashlib
import hmac
import json
import os
import sqlite3
import time
import uuid
from http import HTTPStatus
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import Optional
from urllib.parse import urlparse

BASE_DIR = Path(__file__).resolve().parent
WEB_DIR = BASE_DIR / "web"
DB_PATH = Path(os.environ.get("DB_PATH", str(BASE_DIR / "finder.db")))
ROTATION_WINDOW_SEC = 900  # 15 minutes


def get_db() -> sqlite3.Connection:
    conn = sqlite3.connect(DB_PATH)
    conn.row_factory = sqlite3.Row
    return conn


def init_db() -> None:
    with get_db() as conn:
        conn.execute(
            """
            CREATE TABLE IF NOT EXISTS devices (
                beacon_id TEXT PRIMARY KEY,
                name TEXT NOT NULL,
                secret TEXT,
                is_lost INTEGER NOT NULL DEFAULT 0,
                created_at REAL NOT NULL
            )
            """
        )
        # Migrate existing DBs created before `secret` column existed.
        try:
            conn.execute("ALTER TABLE devices ADD COLUMN secret TEXT")
        except sqlite3.OperationalError:
            pass

        conn.execute(
            """
            CREATE TABLE IF NOT EXISTS sightings (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                beacon_id TEXT NOT NULL,
                helper_id TEXT NOT NULL,
                channel TEXT NOT NULL,
                lat REAL NOT NULL,
                lng REAL NOT NULL,
                accuracy_m REAL NOT NULL DEFAULT 25.0,
                rssi INTEGER,
                battery_pct INTEGER,
                timestamp REAL NOT NULL
            )
            """
        )
        conn.execute(
            "CREATE INDEX IF NOT EXISTS idx_sightings_beacon_time "
            "ON sightings(beacon_id, timestamp DESC)"
        )


def compute_ephemeral_id(secret: str, bucket: int) -> str:
    digest = hmac.new(
        secret.encode("utf-8"),
        str(bucket).encode("utf-8"),
        hashlib.sha256,
    ).hexdigest()
    return digest[:8].upper()


def recent_ephemeral_ids(secret: Optional[str], lookback_hours: int = 24) -> list[str]:
    if not secret:
        return []
    current_bucket = int(time.time() // ROTATION_WINDOW_SEC)
    buckets_back = int((lookback_hours * 3600) // ROTATION_WINDOW_SEC)
    # Include +1 bucket for minor phone clock skew
    return [
        compute_ephemeral_id(secret, b)
        for b in range(current_bucket - buckets_back, current_bucket + 2)
    ]


def rssi_to_meters(rssi: Optional[int]) -> float:
    if rssi is None:
        return 35.0
    tx_power = -59.0
    n = 2.4
    distance = 10 ** ((tx_power - float(rssi)) / (10.0 * n))
    return round(max(1.0, min(distance, 120.0)), 1)


def estimate_location(sightings: list[dict]) -> Optional[dict]:
    """Uses ONLY the latest location (picking strongest RSSI if multiple helpers
    reported within the last 4 seconds) so moving phones never lag behind old spots.
    """
    if not sightings:
        return None

    newest = sightings[0]
    newest_ts = float(newest["timestamp"])
    fresh_burst = [
        s for s in sightings
        if (newest_ts - float(s["timestamp"])) <= 4.0
    ]

    def score(item: dict) -> tuple[int, float]:
        # Higher score = better: DIRECT_ROUTER > strong BLE RSSI > WIFI_DIRECT
        ch = item.get("channel", "BLE")
        if ch == "DIRECT_ROUTER":
            return (3, -float(item.get("accuracy_m") or 15.0))
        if ch == "BLE" and item.get("rssi") is not None:
            return (2, float(item["rssi"]))
        return (1, float(item["timestamp"]))

    best = max(fresh_burst, key=score)
    if best.get("channel") == "BLE" and best.get("rssi") is not None:
        est_radius = rssi_to_meters(int(best["rssi"])) + float(best.get("accuracy_m") or 10.0) * 0.3
    elif best.get("channel") == "DIRECT_ROUTER":
        est_radius = float(best.get("accuracy_m") or 15.0)
    else:
        est_radius = 45.0

    return {
        "lat": round(float(best["lat"]), 6),
        "lng": round(float(best["lng"]), 6),
        "estimated_radius_m": round(est_radius, 1),
        "samples_used": len(fresh_burst),
    }


class FinderHandler(BaseHTTPRequestHandler):
    server_version = "DualFinder/2.0"

    def _send_json(self, status: int, payload: dict | list) -> None:
        body = json.dumps(payload).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Access-Control-Allow-Origin", "*")
        self.send_header("Access-Control-Allow-Methods", "GET, POST, OPTIONS")
        self.send_header("Access-Control-Allow-Headers", "Content-Type")
        self.end_headers()
        self.wfile.write(body)

    def _read_json(self) -> dict:
        length = int(self.headers.get("Content-Length", "0"))
        if length <= 0 or length > 1_000_000:
            raise ValueError("Invalid request body length")
        raw = self.rfile.read(length)
        return json.loads(raw.decode("utf-8"))

    def do_OPTIONS(self) -> None:
        self._send_json(HTTPStatus.NO_CONTENT, {})

    def do_GET(self) -> None:
        parsed = urlparse(self.path)
        path = parsed.path

        if path == "/" or path == "/index.html":
            index_file = WEB_DIR / "index.html"
            if not index_file.exists():
                self._send_json(HTTPStatus.NOT_FOUND, {"error": "Dashboard not found"})
                return
            data = index_file.read_bytes()
            self.send_response(HTTPStatus.OK)
            self.send_header("Content-Type", "text/html; charset=utf-8")
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)
            return

        if path == "/api/health":
            self._send_json(HTTPStatus.OK, {"status": "ok", "time": time.time()})
            return

        if path == "/api/devices":
            with get_db() as conn:
                rows = conn.execute(
                    "SELECT beacon_id, name, secret IS NOT NULL AS rotating_enabled, is_lost, created_at FROM devices ORDER BY created_at DESC"
                ).fetchall()
                recent = conn.execute(
                    """
                    SELECT beacon_id, COUNT(*) AS count, MAX(timestamp) AS last_seen
                    FROM sightings
                    GROUP BY beacon_id
                    ORDER BY last_seen DESC
                    LIMIT 12
                    """
                ).fetchall()
            self._send_json(
                HTTPStatus.OK,
                {
                    "devices": [dict(r) for r in rows],
                    "recent_beacons": [dict(r) for r in recent],
                },
            )
            return

        if path.startswith("/api/locate/"):
            beacon_id = path.split("/api/locate/", 1)[1].strip().upper()
            if not beacon_id:
                self._send_json(HTTPStatus.BAD_REQUEST, {"error": "Missing beacon_id"})
                return
            with get_db() as conn:
                device = conn.execute(
                    "SELECT beacon_id, name, secret, is_lost, created_at FROM devices WHERE beacon_id = ?",
                    (beacon_id,),
                ).fetchone()
                secret = device["secret"] if device else None
                candidate_ids = [beacon_id] + recent_ephemeral_ids(secret)
                placeholders = ",".join("?" for _ in candidate_ids)
                rows = conn.execute(
                    f"""
                    SELECT id, beacon_id, helper_id, channel, lat, lng, accuracy_m, rssi, battery_pct, timestamp
                    FROM sightings
                    WHERE beacon_id IN ({placeholders})
                    ORDER BY timestamp DESC
                    LIMIT 200
                    """,
                    candidate_ids,
                ).fetchall()
            sightings = [dict(r) for r in rows]
            for s in sightings:
                s["estimated_distance_m"] = (
                    rssi_to_meters(s["rssi"]) if s["channel"] == "BLE" and s["rssi"] is not None else None
                )
            device_info = (
                {
                    "beacon_id": device["beacon_id"],
                    "name": device["name"],
                    "is_lost": device["is_lost"],
                    "rotating_enabled": bool(secret),
                }
                if device
                else {"beacon_id": beacon_id, "name": "Unregistered", "is_lost": 1, "rotating_enabled": False}
            )
            self._send_json(
                HTTPStatus.OK,
                {
                    "device": device_info,
                    "estimate": estimate_location(sightings),
                    "sightings": sightings,
                },
            )
            return

        self._send_json(HTTPStatus.NOT_FOUND, {"error": "Route not found"})

    def do_POST(self) -> None:
        parsed = urlparse(self.path)
        path = parsed.path

        try:
            data = self._read_json()
        except Exception as exc:
            self._send_json(HTTPStatus.BAD_REQUEST, {"error": f"Invalid JSON: {exc}"})
            return

        if path == "/api/register":
            name = str(data.get("name", "My Phone")).strip()[:60] or "My Phone"
            beacon_id = str(data.get("beacon_id") or uuid.uuid4().hex[:8]).strip().upper()[:16]
            secret = data.get("secret")
            secret = str(secret).strip()[:128] if secret else None
            now = time.time()
            with get_db() as conn:
                conn.execute(
                    """
                    INSERT INTO devices (beacon_id, name, secret, is_lost, created_at)
                    VALUES (?, ?, ?, 1, ?)
                    ON CONFLICT(beacon_id) DO UPDATE SET
                        name = excluded.name,
                        secret = COALESCE(excluded.secret, devices.secret)
                    """,
                    (beacon_id, name, secret, now),
                )
            self._send_json(
                HTTPStatus.CREATED,
                {"beacon_id": beacon_id, "name": name, "is_lost": True, "rotating_enabled": bool(secret)},
            )
            return

        if path == "/api/sightings":
            beacon_id = str(data.get("beacon_id", "")).strip().upper()[:16]
            helper_id = str(data.get("helper_id", "helper-unknown")).strip()[:40]
            channel = str(data.get("channel", "BLE")).strip().upper()
            if channel not in {"BLE", "WIFI_DIRECT", "DIRECT_ROUTER"}:
                channel = "BLE"

            try:
                lat = float(data["lat"])
                lng = float(data["lng"])
            except (KeyError, TypeError, ValueError):
                self._send_json(HTTPStatus.BAD_REQUEST, {"error": "lat and lng are required numbers"})
                return

            if not beacon_id:
                self._send_json(HTTPStatus.BAD_REQUEST, {"error": "beacon_id is required"})
                return

            accuracy_m = float(data.get("accuracy_m", 20.0))
            rssi = int(data["rssi"]) if data.get("rssi") is not None else None
            battery_pct = int(data["battery_pct"]) if data.get("battery_pct") is not None else None
            ts = float(data.get("timestamp") or time.time())

            with get_db() as conn:
                cur = conn.execute(
                    """
                    INSERT INTO sightings (beacon_id, helper_id, channel, lat, lng, accuracy_m, rssi, battery_pct, timestamp)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """,
                    (beacon_id, helper_id, channel, lat, lng, accuracy_m, rssi, battery_pct, ts),
                )
                sighting_id = cur.lastrowid

            self._send_json(HTTPStatus.CREATED, {"status": "recorded", "id": sighting_id})
            return

        if path == "/api/clear":
            beacon_id = str(data.get("beacon_id", "")).strip().upper()
            with get_db() as conn:
                if beacon_id:
                    device = conn.execute(
                        "SELECT secret FROM devices WHERE beacon_id = ?", (beacon_id,)
                    ).fetchone()
                    candidate_ids = [beacon_id] + recent_ephemeral_ids(device["secret"] if device else None)
                    placeholders = ",".join("?" for _ in candidate_ids)
                    conn.execute(f"DELETE FROM sightings WHERE beacon_id IN ({placeholders})", candidate_ids)
                else:
                    conn.execute("DELETE FROM sightings")
            self._send_json(HTTPStatus.OK, {"status": "cleared"})
            return

        self._send_json(HTTPStatus.NOT_FOUND, {"error": "Route not found"})

    def log_message(self, format: str, *args) -> None:
        print(f"[{time.strftime('%H:%M:%S')}] {self.address_string()} - {format % args}")


def main() -> None:
    parser = argparse.ArgumentParser(description="Dual-Signal Lost Phone Finder Server")
    parser.add_argument("--host", default=os.environ.get("HOST", "0.0.0.0"))
    parser.add_argument("--port", type=int, default=int(os.environ.get("PORT", "8080")))
    args = parser.parse_args()

    init_db()
    server = ThreadingHTTPServer((args.host, args.port), FinderHandler)
    print(f"Dual-Signal Finder server running on http://{args.host}:{args.port}")
    print(f"Open dashboard in browser: http://127.0.0.1:{args.port}")
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        print("\nShutting down server.")
        server.server_close()


if __name__ == "__main__":
    main()

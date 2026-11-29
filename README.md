# Dual-Signal Lost Phone Finder (BLE + Wi-Fi Direct)

A 100% pure-software prototype that locates an offline phone (no SIM, no internet, screen locked) using **Bluetooth Low Energy (BLE)** and **Wi-Fi Direct** together.

## Project Structure

- `backend/server.py` — Zero-dependency Python backend + SQLite database (`finder.db`) + REST API.
- `backend/web/index.html` — Live Owner Map + Interactive Dual-Signal Simulator.
- `android/` — Android Kotlin project implementing:
  - `BleBeaconManager.kt`: Offline BLE advertising & `ScanFilter` scanning.
  - `WifiDirectManager.kt`: Silent Wi-Fi Direct DNS-SD broadcasting & discovery (no pairing popup).
  - `DualBeaconService.kt`: Lost Phone mode with 3-tier battery duty cycling.
  - `RelayScannerService.kt`: Helper Receiver mode scanning both BLE and Wi-Fi Direct.
  - `SightingQueue.kt`: Local SQLite offline Store-and-Forward queue + 5-minute deduplication.

---

## Step 1: Run the Backend & Simulator on Your Mac (Takes 10 Seconds)

Open Terminal on your Mac and run:

```bash
cd /Users/bitlajayashanker/.gemini/antigravity/scratch/dual-signal-finder/backend
python3 server.py --host 0.0.0.0 --port 8080
```

Then open your browser and go to:

```text
http://127.0.0.1:8080
```

### What to test in the Browser Simulator:
1. Click **Start Simulator**.
2. Click anywhere on the radar map to move the **Lost Phone** (red dot).
3. Watch **Blue dots** (Bluetooth helpers) catch BLE signals and **Purple dots** (Bluetooth-OFF, Wi-Fi-ON helpers) catch Wi-Fi Direct pulses!
4. Watch **Yellow dots** (Offline helpers) store sightings in the left-side offline zone and automatically upload them when entering the right-side internet zone.
5. Drag the **Battery Slider** below `20%` to watch Wi-Fi Direct pause automatically to save battery.

---

## Step 2: Test With 2 Real Android Phones

1. Find your Mac's local Wi-Fi IP address:
   ```bash
   ipconfig getifaddr en0
   ```
   *(Example: `192.168.1.15`)*
2. Open the `android/` folder in **Android Studio**, let Gradle sync, and install the app onto **Phone A** and **Phone B** via USB (`adb`).
3. On both phones:
   - Enter `http://<YOUR_MAC_IP>:8080` in the **Backend Server URL** box.
   - Tap **Save Server URL & Register Phone**.
   - Note **Phone A's Beacon ID** (e.g. `4C91A8B2`).
4. **Make Phone A "Lost & Offline":**
   - Put Phone A into **Airplane Mode**, then turn **Bluetooth ON** and **Wi-Fi ON** (with no Wi-Fi router connected and no SIM/mobile data).
   - Tap **Start Lost Phone Mode (BLE + Wi-Fi Direct)** and lock the screen.
5. **Make Phone B a "Surrounding Receiver":**
   - Keep Phone B's internet + GPS + Bluetooth + Wi-Fi ON.
   - Tap **Start Helper Receiver Mode (Scan & Relay)**.
   - *(Extra test: Turn OFF Bluetooth on Phone B and leave Wi-Fi ON — it will still catch Phone A during Phone A's Wi-Fi Direct pulse!)*
6. **Check the Map:**
   - Open `http://127.0.0.1:8080` on your Mac, type Phone A's Beacon ID into the top box, and click **Locate Now**.

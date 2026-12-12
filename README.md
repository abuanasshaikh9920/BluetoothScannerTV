# Bluetooth Scanner TV

A lightweight, dependency-free Android TV / Google TV utility (`com.abuanas.btv`) that scans for nearby **Classic Bluetooth** and **Bluetooth Low Energy (BLE)** signals, pairs on a single tap or D-pad `OK` press, and configures/connects the **HID Host** profile (`BluetoothProfile.HID_HOST`) for keyboards, mice, air-mice, and remotes.

## Features
- **Dual-Stack Scanning (Classic + BLE):** Runs Classic Bluetooth discovery (auto-restarted every 5s) alongside low-latency BLE scanning (`SCAN_MODE_LOW_LATENCY`, `MATCH_MODE_AGGRESSIVE` on API 23+).
- **BLE HID & Appearance Detection:** Parses BLE `ScanRecord` advertised names, HID over GATT (`0x1812`) and Classic HID (`0x1124`) service UUIDs, and BLE AD Type `0x19` Appearance codes (`0x03C0`–`0x03DF`).
- **All Signals + HID Filter Toggle:** Shows all detected Bluetooth signals and already-paired devices by default (`SHOW: ALL SIGNALS`), with a one-click toggle to `SHOW: HID ONLY`.
- **Single-Tap & TV D-Pad Support:** Works with Android TV D-pad remotes (`LEANBACK_LAUNCHER` + `OK`) as well as single-tap touch, mouse, and air-mouse pointers.
- **HID Host Permission & Connection Flow:**
  - Binds `BluetoothProfile.HID_HOST` (`4`) via `getProfileProxy`.
  - Sets `setConnectionPolicy` / `setPriority` (`100`) and invokes `connect(device)` after bonding, with GATT service discovery fallback (`0x1812`) for BLE HID devices and connection state polling.
  - Includes a **HID & TV PERMISSIONS** dialog with direct shortcuts to runtime permissions (`BLUETOOTH_SCAN`, `BLUETOOTH_CONNECT`, `BLUETOOTH_ADVERTISE`, `ACCESS_FINE_LOCATION`), Location settings (for Android <= 11 BLE scans), and Android TV / Google TV **Remotes & Accessories** (`Settings.ACTION_BLUETOOTH_SETTINGS`).

## Project Structure
- `app/src/main/AndroidManifest.xml` — Permissions, Leanback launcher, landscape & `configChanges` (`navigation`, `keyboard`, `uiMode`, etc.)
- `app/src/main/java/com/abuanas/btv/MainActivity.java` — Scanner, BLE/Classic receivers, single-tap pairing, and HID Host manager
- `app/src/main/res/layout/activity_main.xml` — Two-column TV layout (device list + scan/filter/HID panel)
- `app/src/main/res/layout/item_device.xml` — Focusable/clickable device row
- `app/src/main/res/values/strings.xml` — UI strings
- `build.sh` — Zero-Gradle build script using `aapt2`, `javac`, `d8`, 4-byte zipalign, and `apksigner`

## Build & Install
Requires `openjdk-21` (or JDK 17+), `aapt2`, `d8`, `apksigner`, `zip`, `python`, and `android.jar` (API 35):

```bash
bash build.sh
adb connect <tv-ip>:5555
adb install -r BluetoothScannerTV.apk
```

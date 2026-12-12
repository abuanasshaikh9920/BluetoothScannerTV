Bluetooth Scanner TV  -  v1.8 (build 2026-12-12)
================================================

Detects nearby Bluetooth signals (Classic + BLE), pairs on a single tap or OK press,
and connects/grants HID Host permission for Android TV and Google TV.

What changed in v1.8
  * Shows ALL detected Bluetooth signals by default (Classic + BLE + already paired),
    with a SHOW: ALL SIGNALS / SHOW: HID ONLY toggle button.
  * Parses BLE ScanRecord names, 0x1812 (HID over GATT) service UUIDs, and 0x19
    Appearance codes so BLE keyboards, mice, and remotes are properly identified as HID.
  * Removed focusableInTouchMode from list rows so a single tap (touch, mouse, or
    air-mouse) immediately pairs/connects instead of only focusing on the first tap.
  * Keeps paired devices in the list (fixes missing device name after bonding) and lets
    you tap a paired device to connect/re-grant HID.
  * On pairing, calls setConnectionPolicy/setPriority (100) + connect() on
    BluetoothHidHost (profile 4), triggers BLE GATT service discovery when needed,
    polls getConnectionState() to confirm HID status, and provides a dedicated
    "HID & TV PERMISSIONS" dialog with one-click shortcuts to App Permissions,
    Location Settings (for Android <= 11 BLE scan), and TV Remotes & Accessories.
  * Added navigation configChanges and BLUETOOTH_ADVERTISE / ACCESS_COARSE_LOCATION
    declarations in AndroidManifest.xml.

Rebuilding
  Requires openjdk-21, aapt2, d8, apksigner, zip, python, and android-35 android.jar.
  Run: bash build.sh

Install
  adb connect <tv-ip>:5555
  adb install -r BluetoothScannerTV.apk
  or copy BluetoothScannerTV.apk to the TV and open it with a file manager.

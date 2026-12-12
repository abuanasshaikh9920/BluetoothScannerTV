package com.abuanas.btv;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothClass;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanRecord;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.location.LocationManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelUuid;
import android.os.Parcelable;
import android.provider.Settings;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import java.util.UUID;

public class MainActivity extends Activity {

    private static final int REQ_PERMS = 42;
    private static final long SCAN_MS = 60000L;
    private static final long DISCOVERY_RESTART_MS = 5000L;
    private static final long FIRST_RETRY_MS = 800L;
    private static final long LE_RETRY_MS = 2500L;
    private static final int LE_MAX_RETRIES = 3;
    private static final int RSSI_NONE = -127;

    // HID host profile (BluetoothHidHost is @hide in SDK; profile id 4 = HID_HOST).
    private static final int PROFILE_HID_HOST = 4;
    private static final int CONNECTION_POLICY_ALLOWED = 100;
    private static final UUID UUID_HID_CLASSIC = UUID.fromString("00001124-0000-1000-8000-00805f9b34fb");
    private static final UUID UUID_HID_BLE = UUID.fromString("00001812-0000-1000-8000-00805f9b34fb");
    private static final String HID_STATE_CHANGED = "android.bluetooth.hid.profile.action.CONNECTION_STATE_CHANGED";
    private static final String EXTRA_HID_STATE = "android.bluetooth.profile.extra.STATE";
    private static final int HID_STATE_CONNECTED = 2;

    private BluetoothAdapter adapter;
    private BluetoothLeScanner leScanner;

    private LinearLayout listLayout;
    private ScrollView listScroll;
    private TextView tvStatus, tvCount, tvEmpty, tvConnected, tvDiag;
    private Button btnScan, btnFilter, btnHidPerms;
    private ProgressBar pbScan;

    private final LinkedHashMap<String, Item> items = new LinkedHashMap<String, Item>();
    private final Handler handler = new Handler(Looper.getMainLooper());

    private boolean showAllDevices = true;
    private boolean scanning = false;
    private boolean renderPending = false;
    private boolean classicRunning = false;
    private boolean leRunning = false;
    private int discoveryCycles = 0;
    private int leErrorCode = 0;
    private int leRetries = 0;
    private boolean askedPerms = false;

    private Object hidProxy = null;
    private boolean hidProxyRequested = false;
    private boolean hidBlockedByPlatform = false;
    private String hidState = "not bound";
    private BluetoothDevice lastTargetDevice = null;
    private BluetoothGatt tempGatt = null;

    private ScanCallback leCallback;
    private BroadcastReceiver btReceiver;
    private boolean receiverRegistered = false;

    private static class Item {
        BluetoothDevice device;
        String name;
        String mac;
        int rssi = RSSI_NONE;
        boolean classic;
        boolean ble;
        boolean hid;
        boolean hidConnected;
        boolean aclConnected;
        boolean sdpAsked;
        int deviceClass = -1;
        int majorClass = -1;
        int bondState = BluetoothDevice.BOND_NONE;

        Item(BluetoothDevice d, String mac) {
            this.device = d;
            this.mac = mac;
            this.name = "Unknown device";
        }
    }

    private final Runnable renderTask = new Runnable() {
        public void run() {
            renderPending = false;
            renderList();
        }
    };

    private final Runnable stopTask = new Runnable() {
        public void run() {
            stopScan("Scan complete");
        }
    };

    /**
     * Classic discovery on Android stops after ~12 s and some TV stacks omit
     * ACTION_DISCOVERY_FINISHED, so restart discovery periodically while scanning.
     */
    private final Runnable restartTask = new Runnable() {
        public void run() {
            if (!scanning || adapter == null) return;
            try {
                if (!adapter.isDiscovering()) {
                    if (adapter.startDiscovery()) {
                        discoveryCycles++;
                        classicRunning = true;
                    }
                } else {
                    classicRunning = true;
                }
            } catch (SecurityException e) {
                tvStatus.setText("Bluetooth permission is needed to scan.");
            }
            updateDiag();
            if (scanning) handler.postDelayed(this, DISCOVERY_RESTART_MS);
        }
    };

    private final Runnable leRetryTask = new Runnable() {
        public void run() {
            if (!scanning || adapter == null) return;
            try {
                if (leScanner == null) leScanner = adapter.getBluetoothLeScanner();
                if (leScanner != null) {
                    leScanner.startScan(null, leSettings(), leCallback);
                    leRunning = true;
                    leErrorCode = 0;
                }
            } catch (Exception ignored) {
            }
            updateDiag();
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        listLayout = (LinearLayout) findViewById(R.id.deviceList);
        listScroll = (ScrollView) findViewById(R.id.deviceScroll);
        tvStatus = (TextView) findViewById(R.id.tvStatus);
        tvCount = (TextView) findViewById(R.id.tvCount);
        tvEmpty = (TextView) findViewById(R.id.tvEmpty);
        tvConnected = (TextView) findViewById(R.id.tvConnected);
        tvDiag = (TextView) findViewById(R.id.tvDiag);
        btnScan = (Button) findViewById(R.id.btnScan);
        btnFilter = (Button) findViewById(R.id.btnFilter);
        btnHidPerms = (Button) findViewById(R.id.btnHidPerms);
        pbScan = (ProgressBar) findViewById(R.id.pbScan);

        btnScan.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                if (scanning) stopScan("Scan stopped");
                else startScan();
            }
        });

        btnFilter.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                showAllDevices = !showAllDevices;
                btnFilter.setText(showAllDevices ? R.string.filter_all : R.string.filter_hid);
                renderList();
            }
        });

        btnHidPerms.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                showHidPermissionDialog();
            }
        });

        BluetoothManager bm = (BluetoothManager) getSystemService(Context.BLUETOOTH_SERVICE);
        adapter = (bm != null) ? bm.getAdapter() : BluetoothAdapter.getDefaultAdapter();

        if (adapter == null) {
            tvStatus.setText("This device has no Bluetooth adapter.");
            tvDiag.setText("adapter: not present");
            btnScan.setEnabled(false);
            btnScan.setText("NO BLUETOOTH");
            return;
        }

        leScanner = adapter.getBluetoothLeScanner();
        bindHidProxy();
        buildLeCallback();
        buildReceiver();
        btnScan.requestFocus();
        updateDiag();
    }

    @Override
    protected void onStart() {
        super.onStart();
        if (adapter == null) return;
        registerBtReceiver();
        if (!hasAllPermissions()) {
            requestBtPermissions(false);
        } else {
            bindHidProxy();
            loadBondedDevices();
            scheduleRender();
        }
        updateDiag();
    }

    @Override
    protected void onStop() {
        super.onStop();
        stopScan("Scan stopped");
        unregisterBtReceiver();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        closeTempGatt();
        try {
            if (adapter != null && hidProxy != null) {
                adapter.closeProfileProxy(PROFILE_HID_HOST, (BluetoothProfile) hidProxy);
            }
        } catch (Throwable ignored) {
        }
        hidProxy = null;
    }

    // ---------------- permissions ----------------

    private boolean hasPerm(String p) {
        if (Build.VERSION.SDK_INT < 23) return true;
        return checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED;
    }

    private boolean hasAllPermissions() {
        if (Build.VERSION.SDK_INT >= 31) {
            return hasPerm(Manifest.permission.BLUETOOTH_SCAN)
                    && hasPerm(Manifest.permission.BLUETOOTH_CONNECT);
        }
        return hasPerm(Manifest.permission.ACCESS_FINE_LOCATION);
    }

    private boolean isLocationRequiredAndOff() {
        if (Build.VERSION.SDK_INT < 23 || Build.VERSION.SDK_INT >= 31) return false;
        LocationManager lm = (LocationManager) getSystemService(Context.LOCATION_SERVICE);
        if (lm == null) return false;
        if (Build.VERSION.SDK_INT >= 28) return !lm.isLocationEnabled();
        return !lm.isProviderEnabled(LocationManager.GPS_PROVIDER)
                && !lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER);
    }

    private void requestBtPermissions(boolean openSettingsIfDenied) {
        List<String> need = new ArrayList<String>();
        if (Build.VERSION.SDK_INT >= 31) {
            if (!hasPerm(Manifest.permission.BLUETOOTH_SCAN)) need.add(Manifest.permission.BLUETOOTH_SCAN);
            if (!hasPerm(Manifest.permission.BLUETOOTH_CONNECT)) need.add(Manifest.permission.BLUETOOTH_CONNECT);
            if (!hasPerm(Manifest.permission.BLUETOOTH_ADVERTISE)) need.add(Manifest.permission.BLUETOOTH_ADVERTISE);
        } else if (Build.VERSION.SDK_INT >= 23) {
            if (!hasPerm(Manifest.permission.ACCESS_FINE_LOCATION)) need.add(Manifest.permission.ACCESS_FINE_LOCATION);
            if (!hasPerm(Manifest.permission.ACCESS_COARSE_LOCATION)) need.add(Manifest.permission.ACCESS_COARSE_LOCATION);
        }
        if (need.isEmpty()) return;

        if (askedPerms && openSettingsIfDenied) {
            tvStatus.setText("Open App Permissions and allow Nearby devices / Location.");
            openAppSettings();
            return;
        }

        askedPerms = true;
        tvStatus.setText("Allow Bluetooth access so scanning, pairing, and HID can run.");
        requestPermissions(need.toArray(new String[need.size()]), REQ_PERMS);
    }

    private void openAppSettings() {
        try {
            Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", getPackageName(), null));
            startActivity(i);
        } catch (Exception ignored) {
        }
    }

    private void openTvBluetoothSettings() {
        try {
            startActivity(new Intent(Settings.ACTION_BLUETOOTH_SETTINGS));
        } catch (Exception e) {
            try {
                startActivity(new Intent(Settings.ACTION_SETTINGS));
            } catch (Exception ignored) {
            }
        }
    }

    private void openLocationSettings() {
        try {
            startActivity(new Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS));
        } catch (Exception ignored) {
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQ_PERMS) return;
        if (hasAllPermissions()) {
            tvStatus.setText(R.string.ready);
            bindHidProxy();
            loadBondedDevices();
            scheduleRender();
            btnScan.requestFocus();
        } else {
            tvStatus.setText("Bluetooth permission denied. Tap HID & TV PERMISSIONS to grant.");
        }
        updateDiag();
    }

    // ---------------- HID host & permissions dialog ----------------

    private final BluetoothProfile.ServiceListener hidListener = new BluetoothProfile.ServiceListener() {
        public void onServiceConnected(int profile, BluetoothProfile proxy) {
            if (profile != PROFILE_HID_HOST) return;
            hidProxy = proxy;
            hidBlockedByPlatform = false;
            hidState = "ready";
            refreshHidStates();
            updateDiag();
            scheduleRender();
        }

        public void onServiceDisconnected(int profile) {
            if (profile != PROFILE_HID_HOST) return;
            hidProxy = null;
            hidState = "disconnected";
            updateDiag();
        }
    };

    private void bindHidProxy() {
        if (adapter == null || hidProxy != null) return;
        if (hidProxyRequested && !"disconnected".equals(hidState) && !"refused".equals(hidState)) return;
        hidProxyRequested = true;
        try {
            boolean ok = adapter.getProfileProxy(this, hidListener, PROFILE_HID_HOST);
            hidState = ok ? "binding" : "refused";
        } catch (Throwable t) {
            hidState = "unsupported";
        }
        updateDiag();
    }

    /** Allow HID connection policy/priority on the HID Host profile via best-effort reflection. */
    private void allowHidPolicy(BluetoothDevice d) {
        if (hidProxy == null || d == null) return;
        try {
            Method m = hidProxy.getClass().getMethod("setConnectionPolicy", BluetoothDevice.class, int.class);
            m.invoke(hidProxy, d, CONNECTION_POLICY_ALLOWED);
            return;
        } catch (Throwable ignored) {
        }
        try {
            Method m = hidProxy.getClass().getMethod("setPriority", BluetoothDevice.class, int.class);
            m.invoke(hidProxy, d, CONNECTION_POLICY_ALLOWED);
        } catch (Throwable ignored) {
        }
    }

    private int getHidConnectionState(BluetoothDevice d) {
        if (hidProxy == null || d == null) return BluetoothProfile.STATE_DISCONNECTED;
        try {
            Method m = hidProxy.getClass().getMethod("getConnectionState", BluetoothDevice.class);
            Object r = m.invoke(hidProxy, d);
            if (r instanceof Integer) return ((Integer) r).intValue();
        } catch (Throwable ignored) {
        }
        try {
            Method m = hidProxy.getClass().getMethod("getConnectedDevices");
            Object r = m.invoke(hidProxy);
            if (r instanceof List) {
                List<?> list = (List<?>) r;
                for (int i = 0; i < list.size(); i++) {
                    Object o = list.get(i);
                    if (o instanceof BluetoothDevice) {
                        String mac = ((BluetoothDevice) o).getAddress();
                        if (mac != null && mac.equals(d.getAddress())) return BluetoothProfile.STATE_CONNECTED;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return BluetoothProfile.STATE_DISCONNECTED;
    }

    /** Grants HID connection policy and connects the HID Host profile on Android TV / Google TV. */
    private boolean grantAndConnectHid(final Item it) {
        if (it == null || it.device == null) return false;
        final BluetoothDevice d = it.device;
        lastTargetDevice = d;

        if (hidProxy == null) bindHidProxy();

        if (getHidConnectionState(d) == BluetoothProfile.STATE_CONNECTED) {
            it.hid = true;
            it.hidConnected = true;
            hidState = "connected";
            tvConnected.setText("HID connected: " + it.name);
            tvStatus.setText("HID permission active for " + it.name);
            updateDiag();
            scheduleRender();
            return true;
        }

        boolean invoked = false;
        if (hidProxy != null) {
            allowHidPolicy(d);
            try {
                Method m = hidProxy.getClass().getMethod("connect", BluetoothDevice.class);
                Object r = m.invoke(hidProxy, d);
                boolean ok = (r instanceof Boolean) && ((Boolean) r).booleanValue();
                invoked = ok;
                hidState = ok ? "connecting" : "connect refused";
            } catch (InvocationTargetException ite) {
                Throwable cause = ite.getCause();
                hidBlockedByPlatform = true;
                hidState = (cause instanceof SecurityException) ? "needs TV approval" : "blocked by platform";
            } catch (Throwable t) {
                hidBlockedByPlatform = true;
                hidState = "blocked by platform";
            }
        }

        // For BLE HID devices, also wake GATT service discovery so the TV stack binds 0x1812 HOGP.
        if (!invoked && (it.ble || isBleDevice(d))) {
            probeBleGatt(d);
        }

        if (invoked) {
            tvStatus.setText("Granting HID permission to " + it.name + "...");
            tvConnected.setText("Connecting HID: " + it.name);
        } else {
            tvStatus.setText("Paired with " + it.name + ". Checking TV HID permission...");
            tvConnected.setText("Paired: " + it.name);
        }

        scheduleHidVerify(it, 1500L, false);
        scheduleHidVerify(it, 3500L, true);
        updateDiag();
        scheduleRender();
        return invoked;
    }

    private void scheduleHidVerify(final Item it, long delayMs, final boolean finalCheck) {
        handler.postDelayed(new Runnable() {
            public void run() {
                if (it == null || it.device == null) return;
                boolean connected = getHidConnectionState(it.device) == BluetoothProfile.STATE_CONNECTED;
                if (connected) {
                    it.hid = true;
                    it.hidConnected = true;
                    hidState = "connected";
                    tvConnected.setText("HID connected: " + it.name);
                    tvStatus.setText("HID permission active - " + it.name + " is ready");
                    updateDiag();
                    scheduleRender();
                } else if (finalCheck && hidBlockedByPlatform) {
                    tvStatus.setText("Paired! Tap HID & TV PERMISSIONS to approve HID in Google TV Settings.");
                    updateDiag();
                }
            }
        }, delayMs);
    }

    private void refreshHidStates() {
        for (Item it : items.values()) {
            it.hidConnected = getHidConnectionState(it.device) == BluetoothProfile.STATE_CONNECTED;
            if (it.hidConnected) {
                it.hid = true;
                hidState = "connected";
            }
        }
    }

    private void showHidPermissionDialog() {
        StringBuilder msg = new StringBuilder();
        msg.append("App Bluetooth Permission: ").append(hasAllPermissions() ? "GRANTED" : "DENIED").append("\n");
        if (Build.VERSION.SDK_INT < 31) {
            msg.append("Location Service (BLE scan): ").append(isLocationRequiredAndOff() ? "OFF (turn on)" : "ON").append("\n");
        }
        msg.append("HID Host Profile: ").append(hidState).append("\n\n");
        msg.append("On Android TV / Google TV, pairing via a third-party app may require confirming HID input access in Remotes & Accessories if blocked by the TV.");

        AlertDialog.Builder b = new AlertDialog.Builder(this);
        b.setTitle("HID & Bluetooth Permissions");
        b.setMessage(msg.toString());

        b.setPositiveButton("TV Remotes & Accessories", new DialogInterface.OnClickListener() {
            public void onClick(DialogInterface dialog, int which) {
                openTvBluetoothSettings();
            }
        });

        if (!hasAllPermissions()) {
            b.setNeutralButton("Grant App Permissions", new DialogInterface.OnClickListener() {
                public void onClick(DialogInterface dialog, int which) {
                    requestBtPermissions(true);
                }
            });
        } else if (isLocationRequiredAndOff()) {
            b.setNeutralButton("Turn On Location", new DialogInterface.OnClickListener() {
                public void onClick(DialogInterface dialog, int which) {
                    openLocationSettings();
                }
            });
        } else if (lastTargetDevice != null) {
            b.setNeutralButton("Retry HID Connect", new DialogInterface.OnClickListener() {
                public void onClick(DialogInterface dialog, int which) {
                    Item it = items.get(lastTargetDevice.getAddress());
                    if (it != null) grantAndConnectHid(it);
                }
            });
        }

        b.setNegativeButton("Close", null);
        b.show();
    }

    // ---------------- BLE & GATT ----------------

    private ScanSettings leSettings() {
        ScanSettings.Builder b = new ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY);
        if (Build.VERSION.SDK_INT >= 23) {
            b.setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES);
            b.setMatchMode(ScanSettings.MATCH_MODE_AGGRESSIVE);
        }
        return b.build();
    }

    private void handleLeResult(ScanResult result) {
        if (result == null) return;
        leRunning = true;
        BluetoothDevice d = result.getDevice();
        ScanRecord rec = result.getScanRecord();
        String recName = null;
        boolean recHid = false;
        if (rec != null) {
            recName = rec.getDeviceName();
            List<ParcelUuid> uuids = rec.getServiceUuids();
            if (uuids != null) {
                for (int i = 0; i < uuids.size(); i++) {
                    UUID u = uuids.get(i).getUuid();
                    if (UUID_HID_BLE.equals(u) || UUID_HID_CLASSIC.equals(u)) {
                        recHid = true;
                        break;
                    }
                }
            }
            if (!recHid && hasHidAppearance(rec.getBytes())) {
                recHid = true;
            }
        }
        upsert(d, result.getRssi(), false, true, recName, recHid);
    }

    /** Parse BLE AD Type 0x19 (Appearance) to detect HID keyboards/mice/remotes (0x03C0..0x03DF). */
    private static boolean hasHidAppearance(byte[] bytes) {
        if (bytes == null) return false;
        int i = 0;
        while (i < bytes.length) {
            int len = bytes[i] & 0xFF;
            if (len == 0) break;
            if (i + len >= bytes.length) break;
            int type = bytes[i + 1] & 0xFF;
            if (type == 0x19 && len >= 3) {
                int appearance = (bytes[i + 2] & 0xFF) | ((bytes[i + 3] & 0xFF) << 8);
                if (appearance >= 0x03C0 && appearance <= 0x03DF) return true;
            }
            i += len + 1;
        }
        return false;
    }

    private void buildLeCallback() {
        leCallback = new ScanCallback() {
            @Override
            public void onScanResult(int callbackType, ScanResult result) {
                handleLeResult(result);
            }

            @Override
            public void onBatchScanResults(List<ScanResult> results) {
                if (results == null) return;
                for (int i = 0; i < results.size(); i++) {
                    handleLeResult(results.get(i));
                }
            }

            @Override
            public void onScanFailed(int errorCode) {
                leRunning = false;
                leErrorCode = errorCode;
                if (scanning && leRetries < LE_MAX_RETRIES) {
                    leRetries++;
                    handler.postDelayed(leRetryTask, LE_RETRY_MS);
                }
                updateDiag();
            }
        };
    }

    private boolean isBleDevice(BluetoothDevice d) {
        if (d == null) return false;
        try {
            return d.getType() == BluetoothDevice.DEVICE_TYPE_LE;
        } catch (SecurityException e) {
            return false;
        }
    }

    private void closeTempGatt() {
        if (tempGatt != null) {
            try {
                tempGatt.disconnect();
                tempGatt.close();
            } catch (Throwable ignored) {
            }
            tempGatt = null;
        }
    }

    private void probeBleGatt(BluetoothDevice d) {
        if (d == null) return;
        closeTempGatt();
        try {
            BluetoothGattCallback cb = new BluetoothGattCallback() {
                @Override
                public void onConnectionStateChange(BluetoothGatt gatt, int status, int newState) {
                    if (newState == BluetoothProfile.STATE_CONNECTED) {
                        try {
                            gatt.discoverServices();
                        } catch (SecurityException ignored) {
                        }
                    } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                        handler.post(new Runnable() {
                            public void run() {
                                closeTempGatt();
                            }
                        });
                    }
                }

                @Override
                public void onServicesDiscovered(BluetoothGatt gatt, int status) {
                    boolean foundHid = false;
                    List<BluetoothGattService> svcs = gatt.getServices();
                    if (svcs != null) {
                        for (int i = 0; i < svcs.size(); i++) {
                            if (UUID_HID_BLE.equals(svcs.get(i).getUuid())) {
                                foundHid = true;
                                break;
                            }
                        }
                    }
                    final String mac = gatt.getDevice().getAddress();
                    final boolean hid = foundHid;
                    handler.post(new Runnable() {
                        public void run() {
                            Item it = items.get(mac);
                            if (it != null && hid) {
                                it.hid = true;
                                scheduleRender();
                            }
                            closeTempGatt();
                        }
                    });
                }
            };
            if (Build.VERSION.SDK_INT >= 23) {
                tempGatt = d.connectGatt(this, false, cb, BluetoothDevice.TRANSPORT_LE);
            } else {
                tempGatt = d.connectGatt(this, false, cb);
            }
            handler.postDelayed(new Runnable() {
                public void run() {
                    closeTempGatt();
                }
            }, 5000L);
        } catch (Throwable ignored) {
        }
    }

    // ---------------- receiver ----------------

    private void buildReceiver() {
        btReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                String action = intent.getAction();
                if (action == null) return;

                if (BluetoothDevice.ACTION_FOUND.equals(action)) {
                    BluetoothDevice d = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                    short rssi = intent.getShortExtra(BluetoothDevice.EXTRA_RSSI, (short) RSSI_NONE);
                    String extraName = intent.getStringExtra(BluetoothDevice.EXTRA_NAME);
                    upsert(d, rssi, true, false, extraName, false);
                } else if (BluetoothDevice.ACTION_NAME_CHANGED.equals(action)) {
                    BluetoothDevice d = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                    String extraName = intent.getStringExtra(BluetoothDevice.EXTRA_NAME);
                    upsert(d, RSSI_NONE, false, false, extraName, false);
                } else if (BluetoothAdapter.ACTION_DISCOVERY_STARTED.equals(action)) {
                    classicRunning = true;
                    updateDiag();
                } else if (BluetoothAdapter.ACTION_DISCOVERY_FINISHED.equals(action)) {
                    classicRunning = false;
                    updateDiag();
                } else if (BluetoothDevice.ACTION_PAIRING_REQUEST.equals(action)) {
                    BluetoothDevice d = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                    if (d != null) {
                        Item it = items.get(d.getAddress());
                        String nm = (it != null) ? it.name : safeName(d);
                        tvStatus.setText("Confirm pairing dialog on TV / " + nm);
                    }
                } else if (BluetoothDevice.ACTION_BOND_STATE_CHANGED.equals(action)) {
                    BluetoothDevice d = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                    if (d == null) return;
                    int state = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.BOND_NONE);
                    upsert(d, RSSI_NONE, false, false, null, false);
                    Item it = items.get(d.getAddress());
                    String nm = (it != null) ? it.name : safeName(d);
                    if (it != null) it.bondState = state;

                    if (state == BluetoothDevice.BOND_BONDED) {
                        tvStatus.setText("Paired with " + nm + " - connecting HID...");
                        tvConnected.setText("Paired: " + nm);
                        if (it != null && !isBleDevice(d)) {
                            try {
                                d.fetchUuidsWithSdp();
                            } catch (Exception ignored) {
                            }
                        }
                        if (it != null) grantAndConnectHid(it);
                    } else if (state == BluetoothDevice.BOND_BONDING) {
                        tvStatus.setText("Pairing with " + nm + "...");
                    } else {
                        tvStatus.setText("Pairing with " + nm + " was cancelled or failed");
                        tvConnected.setText("");
                    }
                    scheduleRender();
                } else if (BluetoothDevice.ACTION_UUID.equals(action)) {
                    BluetoothDevice d = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                    if (d == null) return;
                    Parcelable[] uuids = intent.getParcelableArrayExtra(BluetoothDevice.EXTRA_UUID);
                    if (uuids == null) return;
                    Item it = items.get(d.getAddress());
                    if (it == null) return;
                    for (int i = 0; i < uuids.length; i++) {
                        if (uuids[i] instanceof ParcelUuid) {
                            UUID u = ((ParcelUuid) uuids[i]).getUuid();
                            if (UUID_HID_CLASSIC.equals(u) || UUID_HID_BLE.equals(u)) {
                                it.hid = true;
                                break;
                            }
                        }
                    }
                    scheduleRender();
                } else if (HID_STATE_CHANGED.equals(action)) {
                    BluetoothDevice d = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                    int st = intent.getIntExtra(EXTRA_HID_STATE, -1);
                    if (st == HID_STATE_CONNECTED) {
                        hidState = "connected";
                        String nm = safeName(d);
                        if (d != null) {
                            Item it = items.get(d.getAddress());
                            if (it != null) {
                                it.hid = true;
                                it.hidConnected = true;
                                nm = it.name;
                            }
                        }
                        tvConnected.setText("HID connected: " + nm);
                        tvStatus.setText("HID permission active - " + nm + " is ready");
                    } else if (st == BluetoothProfile.STATE_DISCONNECTED && d != null) {
                        Item it = items.get(d.getAddress());
                        if (it != null) it.hidConnected = false;
                    }
                    updateDiag();
                    scheduleRender();
                } else if (BluetoothDevice.ACTION_ACL_CONNECTED.equals(action)) {
                    BluetoothDevice d = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                    if (d != null) {
                        Item it = items.get(d.getAddress());
                        if (it != null) {
                            it.aclConnected = true;
                            scheduleRender();
                        }
                    }
                } else if (BluetoothDevice.ACTION_ACL_DISCONNECTED.equals(action)) {
                    BluetoothDevice d = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                    if (d != null) {
                        Item it = items.get(d.getAddress());
                        if (it != null) {
                            it.aclConnected = false;
                            it.hidConnected = false;
                            scheduleRender();
                        }
                    }
                } else if (BluetoothAdapter.ACTION_STATE_CHANGED.equals(action)) {
                    int st = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR);
                    if (st == BluetoothAdapter.STATE_OFF) {
                        stopScan("Bluetooth is off");
                    } else if (st == BluetoothAdapter.STATE_ON) {
                        tvStatus.setText("Bluetooth on. Press SCAN DEVICES.");
                        bindHidProxy();
                        loadBondedDevices();
                        scheduleRender();
                    }
                    updateDiag();
                }
            }
        };
    }

    private void registerBtReceiver() {
        if (receiverRegistered || btReceiver == null) return;
        IntentFilter f = new IntentFilter();
        f.addAction(BluetoothDevice.ACTION_FOUND);
        f.addAction(BluetoothDevice.ACTION_NAME_CHANGED);
        f.addAction(BluetoothAdapter.ACTION_DISCOVERY_STARTED);
        f.addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED);
        f.addAction(BluetoothDevice.ACTION_PAIRING_REQUEST);
        f.addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED);
        f.addAction(BluetoothDevice.ACTION_UUID);
        f.addAction(BluetoothDevice.ACTION_ACL_CONNECTED);
        f.addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED);
        f.addAction(HID_STATE_CHANGED);
        f.addAction(BluetoothAdapter.ACTION_STATE_CHANGED);
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(btReceiver, f, Context.RECEIVER_EXPORTED);
            } else {
                registerReceiver(btReceiver, f);
            }
            receiverRegistered = true;
        } catch (Exception e) {
            tvStatus.setText("Could not watch Bluetooth state: " + e.getMessage());
        }
    }

    private void unregisterBtReceiver() {
        if (!receiverRegistered || btReceiver == null) return;
        try {
            unregisterReceiver(btReceiver);
        } catch (Exception ignored) {
        }
        receiverRegistered = false;
    }

    // ---------------- scan control ----------------

    private void loadBondedDevices() {
        if (adapter == null || !hasAllPermissions()) return;
        try {
            Set<BluetoothDevice> bonded = adapter.getBondedDevices();
            if (bonded == null) return;
            for (BluetoothDevice d : bonded) {
                upsert(d, RSSI_NONE, false, isBleDevice(d), null, false);
                Item it = items.get(d.getAddress());
                if (it != null) {
                    it.hidConnected = getHidConnectionState(d) == BluetoothProfile.STATE_CONNECTED;
                    if (it.hidConnected) it.hid = true;
                }
            }
        } catch (SecurityException ignored) {
        }
    }

    private void startScan() {
        if (adapter == null) return;

        if (!hasAllPermissions()) {
            requestBtPermissions(true);
            return;
        }

        if (!adapter.isEnabled()) {
            tvStatus.setText("Bluetooth is off. Turn it on in TV settings, then scan again.");
            try {
                startActivity(new Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE));
            } catch (Exception ignored) {
            }
            return;
        }

        loadBondedDevices();

        scanning = true;
        discoveryCycles = 0;
        leErrorCode = 0;
        leRetries = 0;
        btnScan.setText(R.string.stop_scan);
        if (isLocationRequiredAndOff()) {
            tvStatus.setText("Scanning Classic BT. Turn on Location for BLE signals.");
        } else {
            tvStatus.setText("Scanning for nearby Bluetooth signals...");
        }
        if (pbScan != null) pbScan.setVisibility(View.VISIBLE);

        boolean classic = false;
        try {
            if (adapter.isDiscovering()) adapter.cancelDiscovery();
        } catch (Exception ignored) {
        }
        try {
            classic = adapter.startDiscovery();
            if (classic) {
                discoveryCycles = 1;
                classicRunning = true;
            }
        } catch (SecurityException e) {
            classic = false;
        }

        boolean le = false;
        try {
            if (leScanner == null) leScanner = adapter.getBluetoothLeScanner();
            if (leScanner != null) {
                leScanner.startScan(null, leSettings(), leCallback);
                le = true;
                leRunning = true;
            }
        } catch (Exception e) {
            le = false;
            leRunning = false;
        }

        if (!classic && !le) {
            tvStatus.setText("Starting Bluetooth scan...");
        }

        handler.postDelayed(stopTask, SCAN_MS);
        handler.postDelayed(restartTask, classic ? DISCOVERY_RESTART_MS : FIRST_RETRY_MS);
        updateDiag();
        scheduleRender();
    }

    private void stopScan(String message) {
        handler.removeCallbacks(stopTask);
        handler.removeCallbacks(restartTask);
        handler.removeCallbacks(leRetryTask);
        boolean wasScanning = scanning;
        scanning = false;
        classicRunning = false;
        leRunning = false;
        if (btnScan != null) btnScan.setText(R.string.scan_devices);
        if (pbScan != null) pbScan.setVisibility(View.GONE);
        try {
            if (adapter != null) adapter.cancelDiscovery();
        } catch (Exception ignored) {
        }
        try {
            if (leScanner != null && leCallback != null) leScanner.stopScan(leCallback);
        } catch (Exception ignored) {
        }
        if (message != null && tvStatus != null && (wasScanning || tvStatus.length() == 0)) {
            tvStatus.setText(message + " - " + countVisible() + " device(s) listed");
        }
        updateDiag();
    }

    // ---------------- device bookkeeping ----------------

    private String safeName(BluetoothDevice d) {
        if (d == null) return "device";
        try {
            String n = d.getName();
            if (n != null && n.length() > 0) return n;
        } catch (SecurityException ignored) {
        }
        String a = d.getAddress();
        return (a != null) ? a : "device";
    }

    private void upsert(BluetoothDevice d, int rssi, boolean classic, boolean ble, String extraName, boolean recHid) {
        if (d == null) return;
        String mac;
        try {
            mac = d.getAddress();
        } catch (Exception e) {
            return;
        }
        if (mac == null) return;

        String nm = null;
        try {
            nm = d.getName();
        } catch (SecurityException ignored) {
        }
        if ((nm == null || nm.length() == 0) && extraName != null && extraName.length() > 0) {
            nm = extraName;
        }

        Item it = items.get(mac);
        if (it == null) {
            it = new Item(d, mac);
            items.put(mac, it);
        }
        it.device = d;
        if (rssi > it.rssi) it.rssi = rssi;
        if (classic) it.classic = true;
        if (ble) it.ble = true;
        if (recHid) it.hid = true;
        if (nm != null && nm.length() > 0) it.name = nm;

        try {
            it.bondState = d.getBondState();
            BluetoothClass c = d.getBluetoothClass();
            if (c != null) {
                it.deviceClass = c.getDeviceClass();
                it.majorClass = c.getMajorDeviceClass();
                if (it.deviceClass == BluetoothClass.Device.PERIPHERAL_KEYBOARD
                        || it.deviceClass == BluetoothClass.Device.PERIPHERAL_POINTING
                        || it.deviceClass == BluetoothClass.Device.PERIPHERAL_KEYBOARD_POINTING) {
                    it.hid = true;
                }
            }
            ParcelUuid[] cachedUuids = d.getUuids();
            if (cachedUuids != null) {
                for (int i = 0; i < cachedUuids.length; i++) {
                    UUID u = cachedUuids[i].getUuid();
                    if (UUID_HID_CLASSIC.equals(u) || UUID_HID_BLE.equals(u)) {
                        it.hid = true;
                        break;
                    }
                }
            }
        } catch (SecurityException ignored) {
        }

        if (it.classic && isClassUnknown(it.deviceClass) && !it.hid && !it.sdpAsked) {
            it.sdpAsked = true;
            try {
                d.fetchUuidsWithSdp();
            } catch (Exception ignored) {
            }
        }
        scheduleRender();
    }

    private static boolean isClassUnknown(int deviceClass) {
        return deviceClass == -1
                || deviceClass == 0
                || deviceClass == BluetoothClass.Device.PERIPHERAL_NON_KEYBOARD_NON_POINTING;
    }

    private static boolean isHidCandidate(Item it) {
        if (it.hid || it.hidConnected) return true;
        if (it.majorClass == BluetoothClass.Device.Major.PERIPHERAL) return true;
        int dc = it.deviceClass;
        return dc == BluetoothClass.Device.PERIPHERAL_KEYBOARD
                || dc == BluetoothClass.Device.PERIPHERAL_POINTING
                || dc == BluetoothClass.Device.PERIPHERAL_KEYBOARD_POINTING;
    }

    private static String classifyDevice(Item it) {
        int dc = it.deviceClass;
        if (dc == BluetoothClass.Device.PERIPHERAL_KEYBOARD) return "Keyboard";
        if (dc == BluetoothClass.Device.PERIPHERAL_POINTING) return "Mouse";
        if (dc == BluetoothClass.Device.PERIPHERAL_KEYBOARD_POINTING) return "KB+Mouse";
        if (it.hid) return "HID";
        if (it.majorClass == BluetoothClass.Device.Major.PERIPHERAL) return "Remote/HID";
        if (it.majorClass == BluetoothClass.Device.Major.AUDIO_VIDEO) return "Audio/TV";
        if (it.majorClass == BluetoothClass.Device.Major.PHONE) return "Phone";
        if (it.majorClass == BluetoothClass.Device.Major.COMPUTER) return "Computer";
        return null;
    }

    private static boolean isPaired(BluetoothDevice d) {
        try {
            return d.getBondState() == BluetoothDevice.BOND_BONDED;
        } catch (SecurityException e) {
            return false;
        }
    }

    private int countVisible() {
        if (showAllDevices) return items.size();
        int n = 0;
        for (Item it : items.values()) {
            if (isHidCandidate(it)) n++;
        }
        return n;
    }

    private void scheduleRender() {
        if (renderPending) return;
        renderPending = true;
        handler.postDelayed(renderTask, 250);
    }

    private void updateDiag() {
        if (tvDiag == null) return;
        if (adapter == null) {
            tvDiag.setText("no Bluetooth adapter");
            return;
        }
        int visible = countVisible();
        StringBuilder sb = new StringBuilder();
        sb.append("BT ").append(adapter.isEnabled() ? "on" : "off");
        sb.append("  |  perm ").append(hasAllPermissions() ? "OK" : "DENIED");
        if (Build.VERSION.SDK_INT < 31) {
            sb.append("  |  loc ").append(isLocationRequiredAndOff() ? "OFF" : "OK");
        }
        sb.append("\nclassic ").append(classicRunning ? "scanning" : "idle");
        sb.append("  |  BLE ").append(leRunning ? "scanning" : "idle");
        if (leErrorCode != 0) sb.append(" (err ").append(leErrorCode).append(")");
        sb.append("\nHID host ").append(hidState);
        sb.append("  |  cycle ").append(discoveryCycles);
        sb.append("  |  ").append(visible).append("/").append(items.size()).append(" shown");
        tvDiag.setText(sb.toString());
    }

    // ---------------- list ----------------

    private void renderList() {
        if (listLayout == null) return;

        String focusedMac = null;
        View focused = getCurrentFocus();
        if (focused != null && focused.getTag() instanceof Item) {
            focusedMac = ((Item) focused.getTag()).mac;
        }

        List<Item> sorted = new ArrayList<Item>();
        for (Item it : items.values()) {
            if (showAllDevices || isHidCandidate(it)) {
                sorted.add(it);
            }
        }
        Collections.sort(sorted, new Comparator<Item>() {
            public int compare(Item a, Item b) {
                boolean aHid = a.hidConnected || a.hid;
                boolean bHid = b.hidConnected || b.hid;
                if (aHid != bHid) return aHid ? -1 : 1;
                if (a.rssi != b.rssi) return b.rssi - a.rssi;
                return a.name.compareToIgnoreCase(b.name);
            }
        });

        listLayout.removeAllViews();
        for (int i = 0; i < sorted.size(); i++) {
            listLayout.addView(buildRow(sorted.get(i)));
        }

        tvCount.setText(sorted.size() + " found");
        boolean empty = sorted.isEmpty();
        tvEmpty.setVisibility(empty ? View.VISIBLE : View.GONE);
        listScroll.setVisibility(empty ? View.GONE : View.VISIBLE);

        View toFocus = null;
        if (focusedMac != null) {
            for (int i = 0; i < listLayout.getChildCount(); i++) {
                View row = listLayout.getChildAt(i);
                if (row.getTag() instanceof Item && focusedMac.equals(((Item) row.getTag()).mac)) {
                    toFocus = row;
                    break;
                }
            }
        }
        if (toFocus != null) {
            toFocus.requestFocus();
        } else if (focused != null
                && focused.getId() != R.id.btnScan
                && focused.getId() != R.id.btnFilter
                && focused.getId() != R.id.btnHidPerms
                && listLayout.getChildCount() > 0) {
            listLayout.getChildAt(0).requestFocus();
        }
        updateDiag();
    }

    private View buildRow(final Item it) {
        View row = LayoutInflater.from(this).inflate(R.layout.item_device, listLayout, false);
        TextView name = (TextView) row.findViewById(R.id.rowName);
        TextView mac = (TextView) row.findViewById(R.id.rowMac);
        TextView state = (TextView) row.findViewById(R.id.rowState);

        name.setText(it.name);

        StringBuilder sub = new StringBuilder(it.mac);
        sub.append("  |  ");
        if (it.ble && it.classic) sub.append("BLE+Classic");
        else if (it.ble) sub.append("BLE");
        else sub.append("Classic");

        String kind = classifyDevice(it);
        if (kind != null) sub.append("  |  ").append(kind);
        if (it.rssi > RSSI_NONE) sub.append("  |  ").append(it.rssi).append(" dBm");
        mac.setText(sub.toString());

        if (it.hidConnected) {
            state.setText("HID CONNECTED");
            state.setTextColor(0xFF34D399);
        } else if (it.bondState == BluetoothDevice.BOND_BONDED) {
            state.setText("PAIRED - TAP FOR HID");
            state.setTextColor(0xFF60A5FA);
        } else if (it.bondState == BluetoothDevice.BOND_BONDING) {
            state.setText("PAIRING...");
            state.setTextColor(0xFFFBBF24);
        } else {
            state.setText("TAP TO PAIR");
            state.setTextColor(0xFF93C5FD);
        }

        row.setTag(it);
        row.setNextFocusRightId(R.id.btnScan);
        row.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                pairWith(it);
            }
        });
        return row;
    }

    // ---------------- pairing & connecting ----------------

    private boolean createBondSmart(Item it) {
        BluetoothDevice d = it.device;
        // Prefer TRANSPORT_LE (2) on API 23+ for BLE-only peripherals so SMP pairing succeeds.
        if (Build.VERSION.SDK_INT >= 23 && it.ble && !it.classic) {
            try {
                Method m = d.getClass().getMethod("createBond", int.class);
                Object r = m.invoke(d, 2);
                if (r instanceof Boolean && ((Boolean) r).booleanValue()) {
                    return true;
                }
            } catch (Throwable ignored) {
            }
        }
        return d.createBond();
    }

    private void pairWith(final Item it) {
        if (!hasAllPermissions()) {
            requestBtPermissions(true);
            return;
        }
        lastTargetDevice = it.device;

        if (isPaired(it.device)) {
            grantAndConnectHid(it);
            return;
        }

        if (scanning) stopScan("Pairing started");

        try {
            boolean ok = createBondSmart(it);
            if (ok) {
                tvStatus.setText("Pairing with " + it.name + "...");
                tvConnected.setText("Pairing: " + it.name);
                it.bondState = BluetoothDevice.BOND_BONDING;
                scheduleRender();
            } else if (it.ble) {
                tvStatus.setText("Connecting BLE to " + it.name + "...");
                probeBleGatt(it.device);
                handler.postDelayed(new Runnable() {
                    public void run() {
                        if (!isPaired(it.device)) {
                            try {
                                it.device.createBond();
                            } catch (SecurityException ignored) {
                            }
                        }
                    }
                }, 700L);
            } else {
                tvStatus.setText("Could not start pairing with " + it.name + ". Try HID & TV PERMISSIONS.");
            }
        } catch (SecurityException e) {
            tvStatus.setText("Bluetooth permission is needed to pair.");
        }
    }
}

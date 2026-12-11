package com.example.robotcaregiver;

import android.Manifest;
import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.location.LocationManager;
import android.net.wifi.ScanResult;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.method.HideReturnsTransformationMethod;
import android.text.method.PasswordTransformationMethod;
import android.view.View;
import android.widget.ArrayAdapter;
import android.widget.AdapterView;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Settings screen: configure the app without editing code.
 *
 */
public class SettingsActivity extends AppCompatActivity {

    private EditText hostField;
    private Spinner deviceSpinner;
    private TextView btHint;
    private final List<String> deviceLabels = new ArrayList<>();
    private final List<String> deviceMacs = new ArrayList<>();
    private AppSettings settings;
    private RadioGroup transportGroup;
    private RadioButton radioTcp;
    private RadioButton radioBluetooth;
    private RadioButton radioBle;
    private View tcpSection;
    private View bluetoothSection;

    private static final String KIT_NAME = "RobotKit";
    private static final int REQ_PAIR_PERMISSIONS = 2003;

    private final List<BluetoothDevice> foundKits = new ArrayList<>();
    private ArrayAdapter<String> foundKitLabels;
    @Nullable private AlertDialog kitPicker;
    @Nullable private BluetoothDevice pairingKit;
    private boolean receiverRegistered;
    private boolean discoveryStarted;
    private static final long DISCOVERY_START_TIMEOUT_MS = 5000;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable discoveryStartTimeout = this::onDiscoveryNeverStarted;

    private static final int REQ_WIFI_PERMISSIONS = 2004;
    private static final int REQ_BT_CONNECT = 2001;
    private static final int REQ_BT_ADVERTISE = 2002;
    private Spinner wifiSpinner;
    private EditText wifiPasswordField;
    private TextView wifiHint;
    private final List<String> wifiSsids = new ArrayList<>();
    private final Map<String, Boolean> wifiSecured = new HashMap<>();
    private ArrayAdapter<String> wifiLabels;
    private boolean wifiReceiverRegistered;
    private int pendingBtPermissionRequests;

    private static final Pattern IPV4 = Pattern.compile("^(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})\\$");

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_settings);

        settings = new AppSettings(this);
        hostField = findViewById(R.id.hostField);
        transportGroup = findViewById(R.id.transportGroup);
        radioTcp = findViewById(R.id.radioTcp);
        radioBluetooth = findViewById(R.id.radioBluetooth);
        radioBle = findViewById(R.id.radioBle);
        tcpSection = findViewById(R.id.tcpSection);
        bluetoothSection = findViewById(R.id.bluetoothSection);
        deviceSpinner = findViewById(R.id.deviceSpinner);
        btHint = findViewById(R.id.btHint);
        Button saveButton = findViewById(R.id.saveButton);

        // Bluetooth only for now; the WiFi (TCP) and BLE choices are hidden in the layout.
        // if(settings.isBluetooth()) radioBluetooth.setChecked(true);
        // else if(settings.isBle()) radioBle.setChecked(true);
        // else radioTcp.setChecked(true);
        radioBluetooth.setChecked(true);

        // Pre-fill existing values so editing is easy.
        String existingHost = settings.getKitHost();
        if (existingHost != null) hostField.setText(existingHost);

        showRelevantSection();
        transportGroup.setOnCheckedChangeListener((g, id) -> showRelevantSection());

        bluetoothPermissionCheck();
        loadPairedDevices();

        saveButton.setOnClickListener(v -> save());
        findViewById(R.id.pairButton).setOnClickListener(v -> startPairing());

        setUpWifiSection();
    }

    @Override
    protected void onDestroy() {
        BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
        if (adapter != null && hasPermission(Manifest.permission.BLUETOOTH_SCAN)) {
            adapter.cancelDiscovery();
        }
        handler.removeCallbacks(discoveryStartTimeout);
        if (receiverRegistered) {
            unregisterReceiver(pairReceiver);
            receiverRegistered = false;
        }
        if (wifiReceiverRegistered) {
            unregisterReceiver(wifiScanReceiver);
            wifiReceiverRegistered = false;
        }
        super.onDestroy();
    }

    private boolean hasPermission(String permission) {
        return checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED;
    }

    // Scan for nearby kits and let the user pick one, then show pair prompt
    private void startPairing() {
        BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
        if (adapter == null) {
            toast("This device has no Bluetooth");
            return;
        }
        if (!hasPermission(Manifest.permission.BLUETOOTH_SCAN)
                || !hasPermission(Manifest.permission.BLUETOOTH_CONNECT)) {
            requestPermissions(new String[]{Manifest.permission.BLUETOOTH_SCAN,
                    Manifest.permission.BLUETOOTH_CONNECT}, REQ_PAIR_PERMISSIONS);
            return;
        }
        if (!adapter.isEnabled()) {
            toast("Turn Bluetooth on, then try again");
            return;
        }
        if (!receiverRegistered) {
            IntentFilter filter = new IntentFilter();
            filter.addAction(BluetoothDevice.ACTION_FOUND);
            filter.addAction(BluetoothAdapter.ACTION_DISCOVERY_STARTED);
            filter.addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED);
            filter.addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED);
            registerReceiver(pairReceiver, filter);
            receiverRegistered = true;
        }

        foundKits.clear();
        foundKitLabels = new ArrayAdapter<>(this, android.R.layout.simple_list_item_1, new ArrayList<>());
        kitPicker = new AlertDialog.Builder(this)
                .setTitle("Looking for kits\u2026")
                .setAdapter(foundKitLabels, (d, which) -> pairWith(foundKits.get(which)))
                .setNegativeButton("Cancel", (d, w) -> adapter.cancelDiscovery())
                .setOnCancelListener(d -> adapter.cancelDiscovery())
                .show();

        // Only stop a search that is running: stopping when none is can still send "finished"
        discoveryStarted = false;
        if (adapter.isDiscovering()) adapter.cancelDiscovery();
        if (!adapter.startDiscovery()) {
            kitPicker.dismiss();
            toast("Couldn't start looking for kits");
            return;
        }
        handler.removeCallbacks(discoveryStartTimeout);
        handler.postDelayed(discoveryStartTimeout, DISCOVERY_START_TIMEOUT_MS);
    }

    // Android accepted the search but never reported it running
    private void onDiscoveryNeverStarted() {
        if (discoveryStarted || kitPicker == null || !kitPicker.isShowing()) return;
        kitPicker.dismiss();
        BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
        if (adapter != null && hasPermission(Manifest.permission.BLUETOOTH_SCAN)) adapter.cancelDiscovery();
        new AlertDialog.Builder(this)
                .setTitle("Couldn't look for kits")
                .setMessage("Bluetooth didn't start searching. Turn Bluetooth off and on, then try again.")
                .setPositiveButton("Try again", (d, w) -> startPairing())
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void pairWith(BluetoothDevice kit) {
        BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
        if (adapter != null) adapter.cancelDiscovery();
        if (kit.getBondState() == BluetoothDevice.BOND_BONDED) {
            onKitPaired(kit);
            return;
        }
        pairingKit = kit;
        btHint.setText("Pairing with " + kitName(kit) + "\u2026 accept the prompt if one appears");
        if (!kit.createBond()) {
            pairingKit = null;
            btHint.setText("Couldn't start pairing with " + kitName(kit) + ". Try again.");
        }
    }

    // Paired, use this kit over bluetooth
    private void onKitPaired(BluetoothDevice kit) {
        pairingKit = null;
        settings.setKitMac(kit.getAddress());
        settings.setTransport(AppSettings.TRANSPORT_BT);
        toast("Paired with " + kitName(kit));

        if (!saveWifi()) {
            btHint.setText("Paired with " + kitName(kit) + ". Enter the WiFi details, then press Save.");
            loadPairedDevices();
            return;
        }

        finish();
    }

    private String kitName(BluetoothDevice d) {
        String name = hasPermission(Manifest.permission.BLUETOOTH_CONNECT) ? d.getName() : null;
        return name != null ? name : d.getAddress();
    }

    private final BroadcastReceiver pairReceiver = new BroadcastReceiver() {
        @Override
        @SuppressWarnings("deprecation")   // getParcelableExtra(String): fine down to minSdk 31
        public void onReceive(Context context, Intent intent) {
            String action = intent.getAction();
            if (BluetoothDevice.ACTION_FOUND.equals(action)) {
                BluetoothDevice d = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                String name = intent.getStringExtra(BluetoothDevice.EXTRA_NAME);
                if (name == null && d != null) name = kitName(d);
                if (d == null || name == null || !name.equals(KIT_NAME)) return;
                for (BluetoothDevice k : foundKits) {
                    if (k.getAddress().equals(d.getAddress())) return;
                }
                foundKits.add(d);
                if (foundKitLabels != null) foundKitLabels.add(name);
                if (kitPicker != null && kitPicker.isShowing()) kitPicker.setTitle("Tap your kit to pair");

            } else if (BluetoothAdapter.ACTION_DISCOVERY_STARTED.equals(action)) {
                if (kitPicker != null && kitPicker.isShowing()) {
                    discoveryStarted = true;
                    handler.removeCallbacks(discoveryStartTimeout);
                }

            } else if (BluetoothAdapter.ACTION_DISCOVERY_FINISHED.equals(action)) {
                // A "finished" from before our search started (a cancel) isn't the end of ours
                if (!discoveryStarted) return;
                discoveryStarted = false;
                if (kitPicker != null && kitPicker.isShowing() && foundKits.isEmpty()) {
                    kitPicker.dismiss();
                    new AlertDialog.Builder(SettingsActivity.this)
                            .setTitle("No kit found")
                            .setMessage("Make sure the kit is on and close by. It can only be paired "
                                    + "for 3 minutes after it starts.")
                            .setPositiveButton("Try again", (d, w) -> startPairing())
                            .setNegativeButton("Cancel", null)
                            .show();
                }

            } else if (BluetoothDevice.ACTION_BOND_STATE_CHANGED.equals(action)) {
                BluetoothDevice d = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                if (d == null || pairingKit == null || !d.getAddress().equals(pairingKit.getAddress())) return;
                int state = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.ERROR);
                if (state == BluetoothDevice.BOND_BONDED) {
                    onKitPaired(d);
                } else if (state == BluetoothDevice.BOND_NONE) {
                    pairingKit = null;
                    btHint.setText("Pairing with " + kitName(d) + " didn't finish. The kit may not be "
                            + "accepting new phones right now; restart it and try again.");
                }
            }
        }
    };

    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions,
                                           @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_WIFI_PERMISSIONS) {
            if (hasWifiScanPermission()) scanWifi();
            else if (grantResults.length == 0) wifiHint.setText("Press Refresh to list WiFi networks.");
            else if (hasPermission(Manifest.permission.ACCESS_COARSE_LOCATION))
                wifiHint.setText("Listing WiFi networks needs \u201CPrecise\u201D location. Press Refresh to allow it.");
            else wifiHint.setText("Allow location to list WiFi networks, then press Refresh.");
            return;
        }
        if (requestCode == REQ_BT_CONNECT || requestCode == REQ_BT_ADVERTISE) {
            if (pendingBtPermissionRequests > 0) pendingBtPermissionRequests--;
            if (pendingBtPermissionRequests == 0 && !hasWifiScanPermission()) scanWifi();
            return;
        }
        if (requestCode != REQ_PAIR_PERMISSIONS) return;
        if (hasPermission(Manifest.permission.BLUETOOTH_SCAN)
                && hasPermission(Manifest.permission.BLUETOOTH_CONNECT)) {
            startPairing();
        } else {
            toast("Bluetooth permission is needed to pair with the kit");
        }
    }

    private void setUpWifiSection() {
        wifiSpinner = findViewById(R.id.wifiSpinner);
        wifiPasswordField = findViewById(R.id.wifiPasswordField);
        wifiHint = findViewById(R.id.wifiHint);
        CheckBox showPassword = findViewById(R.id.wifiShowPassword);

        wifiLabels = new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, new ArrayList<>());
        wifiSpinner.setAdapter(wifiLabels);
        showWifiNetworks(new ArrayList<>());   // the saved network, if any, until the scan comes in
        String savedSsid = settings.getWifiSsid();
        if (savedSsid != null) wifiPasswordField.setText(settings.getWifiPassword());

        wifiSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, View view, int pos, long id) {
                String ssid = selectedSsid();
                String saved = settings.getWifiSsid();
                if (ssid.isEmpty()) wifiPasswordField.setText("");
                else if (ssid.equals(saved)) wifiPasswordField.setText(settings.getWifiPassword());
                else if (!ssid.equals(wifiPasswordField.getTag())) wifiPasswordField.setText("");
                wifiPasswordField.setTag(ssid);
                wifiPasswordField.setEnabled(!ssid.isEmpty());
            }
            @Override public void onNothingSelected(AdapterView<?> parent) {}
        });

        showPassword.setOnCheckedChangeListener((b, checked) -> {
            wifiPasswordField.setTransformationMethod(checked
                    ? HideReturnsTransformationMethod.getInstance()
                    : PasswordTransformationMethod.getInstance());
            wifiPasswordField.setSelection(wifiPasswordField.getText().length());
        });

        findViewById(R.id.wifiRefreshButton).setOnClickListener(v -> scanWifi());
        scanWifi();
    }

    @NonNull
    private String selectedSsid() {
        int pos = wifiSpinner.getSelectedItemPosition();
        return pos >= 0 && pos < wifiSsids.size() ? wifiSsids.get(pos) : "";
    }

    private boolean hasWifiScanPermission() {
        return hasPermission(Manifest.permission.ACCESS_FINE_LOCATION);
    }

    private void scanWifi() {
        WifiManager wifi = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        if (wifi == null) {
            wifiHint.setText("This device has no WiFi");
            return;
        }
        if (!hasWifiScanPermission()) {
            if (pendingBtPermissionRequests > 0) {
                wifiHint.setText("Waiting for Bluetooth permission\u2026");
                return;
            }
            requestPermissions(new String[]{Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION}, REQ_WIFI_PERMISSIONS);
            return;
        }
        if (!wifi.isWifiEnabled()) {
            wifiHint.setText("Turn WiFi on to list networks, then press Refresh");
            return;
        }
        LocationManager lm = (LocationManager) getSystemService(Context.LOCATION_SERVICE);
        if (lm != null && !lm.isLocationEnabled()) {
            wifiHint.setText("Turn Location on to list WiFi networks, then press Refresh");
            return;
        }
        if (!wifiReceiverRegistered) {
            registerReceiver(wifiScanReceiver, new IntentFilter(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION));
            wifiReceiverRegistered = true;
        }
        wifiHint.setText("Looking for WiFi networks\u2026");
        showScanResults(wifi);

        boolean started = wifi.startScan();
        if (!started) wifiHint.setText("Pick the WiFi network the kit should use");
    }

    // permission checked in scanWifi
    private void showScanResults(@NonNull WifiManager wifi) {
        List<ScanResult> results;
        try {
            results = wifi.getScanResults();
        } catch (SecurityException e) {
            wifiHint.setText("Allow location to list WiFi networks, then press Refresh.");
            return;
        }

        // Strongest first, one entry per network name, hidden networks left out
        results.sort((a, b) -> Integer.compare(b.level, a.level));
        List<String> names = new ArrayList<>();
        wifiSecured.clear();
        for (ScanResult r : results) {
            String ssid = r.SSID;
            if (ssid == null || ssid.isEmpty() || wifiSecured.containsKey(ssid)) continue;
            String caps = r.capabilities == null ? "" : r.capabilities;
            wifiSecured.put(ssid, caps.contains("WPA") || caps.contains("WEP")
                    || caps.contains("SAE") || caps.contains("PSK") || caps.contains("EAP"));
            names.add(ssid);
        }
        showWifiNetworks(names);
        wifiHint.setText(names.isEmpty()
                ? "No WiFi networks found yet. Press Refresh."
                : "Pick the WiFi network the kit should use");
    }

    // Fill the spinner, keep the current choice selected
    private void showWifiNetworks(@NonNull List<String> names) {
        String keep = wifiSsids.isEmpty() ? settings.getWifiSsid() : selectedSsid();
        String saved = settings.getWifiSsid();

        wifiSsids.clear();
        wifiLabels.clear();
        for (String name : names) {
            wifiSsids.add(name);
            wifiLabels.add(name);
        }

        if (saved != null && !saved.isEmpty() && !wifiSsids.contains(saved)) {
            wifiSsids.add(saved);
            wifiLabels.add(saved + " (saved)");
        }
        wifiLabels.notifyDataSetChanged();
        int index = keep == null ? 0 : wifiSsids.indexOf(keep);
        wifiSpinner.setSelection(Math.max(index, 0));
    }

    private final BroadcastReceiver wifiScanReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            WifiManager wifi = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wifi != null) showScanResults(wifi);
        }
    };

    // Saves the kit WiFi choice, false if it isn't valid.
    private boolean saveWifi() {
        String ssid = selectedSsid();
        String password = wifiPasswordField.getText().toString();
        if (ssid.isEmpty() || password.isEmpty()) return true;
        if (password.length() < 8) {
            toast("WiFi passwords are at least 8 characters.");
            return false;
        }
        settings.setWifi(ssid, password);
        KitMessages.sendWifi(ssid, password);
        return true;
    }

    private void showRelevantSection(){
        boolean bt = radioBluetooth.isChecked();
        boolean ble = radioBle.isChecked();
        tcpSection.setVisibility(bt | ble ? View.GONE : View.VISIBLE);
        bluetoothSection.setVisibility(bt ? View.VISIBLE : View.GONE);
    }

    private void loadPairedDevices(){
        deviceLabels.clear();
        deviceMacs.clear();

        BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
        if(adapter == null){
            btHint.setText("No BT available on this device");
            return;
        }

        if(!adapter.isEnabled()){
            btHint.setText("Turn BT on, then retry");
            return;
        }

        if (ActivityCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            requestBtPermission(Manifest.permission.BLUETOOTH_CONNECT, REQ_BT_CONNECT);
            return;
        }
        Set<BluetoothDevice> paired = adapter.getBondedDevices();
        if(paired == null || paired.isEmpty()){
            btHint.setText("No kit paired yet. Press \u201CPair to kit\u201D below.");
            return;
        }

        btHint.setText("Pick the robot kit from the list");
        String savedMac = settings.getKitMac();
        int savedIndex = 0;
        int i = 0;

        for (BluetoothDevice d : paired) {
            String name = d.getName() != null ? d.getName() : "unnamed";
            deviceLabels.add(name + " [" + d.getAddress() + "]");
            deviceMacs.add(d.getAddress());
            if(d.getAddress().equals(savedMac)) savedIndex = i;
            i++;
        }

        deviceSpinner.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, deviceLabels));
        deviceSpinner.setSelection(savedIndex);
    }

    private void save() {

        if(radioBluetooth.isChecked()){
            if(deviceMacs.isEmpty()){
                toast("No kit paired yet. Press \u201CPair to kit\u201D first.");
                return;
            }

            int pos = deviceSpinner.getSelectedItemPosition();
            if(pos < 0 || pos > deviceMacs.size()){
                toast("Select the kit from the list.");
                return;
            }

            if (!saveWifi()) return;
            settings.setKitMac(deviceMacs.get(pos));
            settings.setTransport(AppSettings.TRANSPORT_BT);
        }
        else if (radioBle.isChecked()){
            settings.setTransport(AppSettings.TRANSPORT_BLE);
        }
        else{
            String host = hostField.getText().toString().trim();

            // Validate: must be a non-empty https URL (https keeps us off cleartext).
            if (host.isEmpty()) {
                toast("Enter the kit's IP address.");
                return;
            }

            if (!looksLikeAddress(host)){
                toast("That doesn't look like a valid IP address or hostname");
                return;
            }

            settings.setKitHost(host);
            settings.setTransport(AppSettings.TRANSPORT_TCP);

        }

        toast("Saved.");
        finish(); // return to the main screen
    }

    private boolean looksLikeAddress(@NonNull String host){
        java.util.regex.Matcher m = IPV4.matcher(host);
        if(m.matches()){
            for(int i = 1; i <= 4; i++){
                int octet = Integer.parseInt(m.group(i));
                if(octet < 0 || octet > 255) return false;
            }
            return true;
        }
        return host.matches("^[A-Za-z0-9.-]+$");
    }

    private void bluetoothPermissionCheck(){
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED){
            requestBtPermission(Manifest.permission.BLUETOOTH_CONNECT, REQ_BT_CONNECT);
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && checkSelfPermission(Manifest.permission.BLUETOOTH_ADVERTISE) != PackageManager.PERMISSION_GRANTED){
            requestBtPermission(Manifest.permission.BLUETOOTH_ADVERTISE, REQ_BT_ADVERTISE);
        }
    }

    private void requestBtPermission(String permission, int requestCode) {
        pendingBtPermissionRequests++;
        ActivityCompat.requestPermissions(this, new String[]{permission}, requestCode);
    }

    private void toast(@NonNull String msg) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
    }
}

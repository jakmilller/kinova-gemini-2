package com.example.robotcaregiver;

import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.widget.ArrayAdapter;
import android.view.View;
import android.widget.Button;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.OnBackPressedCallback;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.google.android.material.textfield.MaterialAutoCompleteTextView;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;


public class RobotActivity extends AppCompatActivity
        implements KitMessages.Listener, DynamicListAdapter.PresetActions,
        DynamicListAdapter.StationActions {

    // Tool and preset names: start with a letter, then letters, digits or underscores (max 32)
    private static final Pattern NAME = Pattern.compile("^[A-Za-z][A-Za-z0-9_]{0,31}$");
    private static final double MAX_TOOL_LENGTH = 1.0;   // meters
    private static final Set<String> PROTECTED_PRESETS =
            new HashSet<>(Arrays.asList("home", "holster"));
    private static final long REPLY_TIMEOUT_MS = 5000;
    private static final String DEFAULT_STATION = "Default";

    private static final class Slot {
        final String tool;
        final double length;   // meters

        Slot(String tool, double length) {
            this.tool = tool;
            this.length = length;
        }

        boolean sameAs(Slot other) {
            return other != null && tool.equals(other.tool)
                    && Math.abs(length - other.length) < 1e-9;
        }
    }

    private static final List<String> CONFIG_BLOCKS = Arrays.asList("Holster", "Presets");
    private static final int BLOCK_HOLSTER = 0;
    private static final int BLOCK_PRESETS = 1;
    private enum Pending { NONE, FREE_ON, CAPTURE, FREE_OFF }
    private enum Mode { STATIONS, EDITOR }

    private DynamicListAdapter adapter;
    private RecyclerView recyclerView;
    private TextView screenTitle;
    private View dropdownLayout;
    private MaterialAutoCompleteTextView dropdownMenu;
    private Button btnAddItem;
    private Button btnDone;
    private OnBackPressedCallback blockBack;
    private OnBackPressedCallback editorBack;

    private StationStore stationStore;
    private Mode mode = Mode.STATIONS;
    @Nullable private StationItem editingStation;

    private Pending pending = Pending.NONE;
    @Nullable private String pendingId;
    @Nullable private PresetItem pendingItem;
    @Nullable private PresetItem freeMoveItem;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable replyTimeout = this::onReplyTimeout;

    // Ids of config ops sent to apply a station; screen stays locked until the kit answers them
    private final Set<String> syncIds = new HashSet<>();
    private final Runnable syncTimeout = this::onSyncTimeout;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_robot);

        recyclerView = findViewById(R.id.recyclerView);
        adapter = new DynamicListAdapter();
        adapter.setPresetActions(this);
        adapter.setStationActions(this);
        recyclerView.setLayoutManager(new LinearLayoutManager(this));
        recyclerView.setAdapter(adapter);

        screenTitle = findViewById(R.id.screenTitle);
        dropdownLayout = findViewById(R.id.dropdownLayout);

        dropdownMenu = findViewById(R.id.dropdownMenu);
        dropdownMenu.setAdapter(new ArrayAdapter<>(
                this, android.R.layout.simple_list_item_1, CONFIG_BLOCKS));
        dropdownMenu.setText(CONFIG_BLOCKS.get(BLOCK_HOLSTER), false);

        // Switch the list's row layout to the chosen block
        dropdownMenu.setOnItemClickListener((parent, view, position, id) -> {
            if (position == BLOCK_HOLSTER) {
                adapter.setListFormat(DynamicListAdapter.VIEW_TYPE_HOLSTER);
            } else if (position == BLOCK_PRESETS) {
                adapter.setListFormat(DynamicListAdapter.VIEW_TYPE_PRESET);
            }
        });

        btnAddItem = findViewById(R.id.btnAddItem);
        btnAddItem.setOnClickListener(v -> {
            if (mode == Mode.STATIONS) {
                addStation();
            } else {
                adapter.addNewItem();
            }
            recyclerView.smoothScrollToPosition(Math.max(0, adapter.getItemCount() - 1));
        });

        btnDone = findViewById(R.id.btnDone);
        btnDone.setOnClickListener(v -> {
            if (mode == Mode.STATIONS) {
                onStationsDone();
            } else {
                onEditorDone();
            }
        });

        // Back returns to the stations list without saving
        editorBack = new OnBackPressedCallback(false) {
            @Override
            public void handleOnBackPressed() {
                showStations();
            }
        };
        getOnBackPressedDispatcher().addCallback(this, editorBack);

        // While the arm is in admittance mode, Back is blocked, capture current position to relock  arm  & unblock back
        blockBack = new OnBackPressedCallback(false) {
            @Override
            public void handleOnBackPressed() {
                toast(freeMoveItem != null
                        ? "Press Capture to lock the arm first"
                        : "Waiting for the kit…");
            }
        };
        getOnBackPressedDispatcher().addCallback(this, blockBack);

        // Save stations on app
        stationStore = new StationStore(this);
        StationStore.Snapshot saved = stationStore.load();
        adapter.setStations(saved.stations,
                saved.selected >= 0 ? saved.stations.get(saved.selected) : null);

        KitMessages.addListener(this);

        //kit's current holster & presets are the first station
        if (adapter.getStationItems().isEmpty() && !createDefaultStation()) {
            if (KitMessages.isConnected()) KitMessages.requestSync();
            toast("Waiting for the kit's holster and presets…");
        }

        showStations();
    }

    @Override
    protected void onDestroy() {
        KitMessages.removeListener(this);
        handler.removeCallbacks(replyTimeout);
        handler.removeCallbacks(syncTimeout);
        super.onDestroy();
    }

    private void showStations() {
        mode = Mode.STATIONS;
        editingStation = null;
        screenTitle.setText("Stations");
        dropdownLayout.setVisibility(View.GONE);
        adapter.setListFormat(DynamicListAdapter.VIEW_TYPE_STATION);
        adapter.clearHolsterAndPresets();
        updateLockUi();
    }

    private void showEditor(StationItem station) {
        mode = Mode.EDITOR;
        editingStation = station;
        String name = station.getName() == null ? "" : station.getName().trim();
        screenTitle.setText("Station: " + name);
        dropdownLayout.setVisibility(View.VISIBLE);
        dropdownMenu.setText(CONFIG_BLOCKS.get(BLOCK_HOLSTER), false);
        adapter.setListFormat(DynamicListAdapter.VIEW_TYPE_HOLSTER);
        recyclerView.scrollToPosition(0);
        updateLockUi();
    }

    private boolean createDefaultStation() {
        JSONObject tools = KitMessages.getTools();
        JSONObject presets = KitMessages.getPresets();
        if (tools == null || presets == null) return false;
        StationItem station = new StationItem(DEFAULT_STATION, tools, presets);
        adapter.addStationItem(station);
        adapter.setSelectedStation(station);
        stationStore.save(adapter.getStationItems(), station);
        return true;
    }

    // new stations start as copy of selected station
    private void addStation() {
        StationItem base = adapter.getSelectedStation();
        if (base == null) {
            toast("Waiting for the kit's holster and presets…");
            return;
        }
        adapter.addStationItem(StationItem.copyOf(uniqueStationName(), base));
    }

    private String uniqueStationName() {
        Set<String> used = new HashSet<>();
        for (StationItem s : adapter.getStationItems()) {
            if (s.getName() != null) used.add(s.getName().trim().toLowerCase(Locale.ROOT));
        }
        int n = adapter.getStationItems().size() + 1;
        while (used.contains(("Station " + n).toLowerCase(Locale.ROOT))) n++;
        return "Station " + n;
    }

    // Check the station names, then save them and the selected station on the app
    private boolean saveStations() {
        Set<String> seen = new HashSet<>();
        List<StationItem> items = adapter.getStationItems();
        for (int i = 0; i < items.size(); i++) {
            String name = items.get(i).getName() == null ? "" : items.get(i).getName().trim();
            if (name.isEmpty()) {
                return fail("Station row " + (i + 1) + " needs a name");
            }
            if (!seen.add(name.toLowerCase(Locale.ROOT))) {
                return fail("Station name '" + name + "' is used more than once");
            }
        }
        stationStore.save(items, adapter.getSelectedStation());
        return true;
    }

    @Override
    public void onEditStation(StationItem item) {
        if (isLocked() || !saveStations()) return;
        adapter.clearHolsterAndPresets();
        try {
            for (Map.Entry<Integer, Slot> e : parseTools(item.getTools()).entrySet()) {
                Slot slot = e.getValue();
                adapter.addHolsterItem(String.valueOf(e.getKey()), slot.tool,
                        slot.length == 0 ? "" : formatLength(slot.length));
            }
            for (Map.Entry<String, double[]> e : parsePresets(item.getPresets()).entrySet()) {
                adapter.addPresetItem(e.getKey(), e.getValue());
            }
        } catch (JSONException e) {
            adapter.clearHolsterAndPresets();
            toast("Couldn't read this station: " + e.getMessage());
            return;
        }
        showEditor(item);
    }

    // Make the kit's holster & presets match this station
    @Override
    public void onSelectStation(StationItem item) {
        if (isLocked() || !saveStations()) return;
        List<String> ops = new ArrayList<>();
        if (!buildKitOps(item.getTools(), item.getPresets(), ops)) return;
        if (!sendOps(ops)) return;
        adapter.setSelectedStation(item);
        stationStore.save(adapter.getStationItems(), item);
        toast("Using station '" + item.getName().trim() + "'");
    }

    @Override
    public void onDeleteStation(StationItem item) {
        if (isLocked() || item == adapter.getSelectedStation()) return;
        String name = item.getName() == null ? "" : item.getName().trim();
        new AlertDialog.Builder(this)
                .setTitle("Delete station?")
                .setMessage(name.isEmpty()
                        ? "Delete this station?"
                        : "Delete the station '" + name + "'? It is removed when you press Done.")
                .setPositiveButton("Delete", (d, w) -> adapter.removeStationItem(item))
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void onStationsDone() {
        if (!saveStations()) return;
        setResult(RESULT_OK);
        finish();
    }

    // Save the edited holster & presets, update kit to selected station
    private void onEditorDone() {
        StationItem station = editingStation;
        if (station == null) {
            showStations();
            return;
        }
        Map<Integer, Slot> slots = readHolsterRows();
        if (slots == null) return;
        Map<String, double[]> presets = readPresetRows();
        if (presets == null) return;

        JSONObject toolsJson;
        JSONObject presetsJson;
        try {
            toolsJson = toolsToJson(slots);
            presetsJson = presetsToJson(presets);
        } catch (JSONException e) {
            toast("Couldn't build config: " + e.getMessage());
            return;
        }

        if (station == adapter.getSelectedStation()) {
            List<String> ops = new ArrayList<>();
            if (!buildKitOps(toolsJson, presetsJson, ops)) return;
            if (!sendOps(ops)) return;
        }
        station.setTools(toolsJson);
        station.setPresets(presetsJson);
        stationStore.save(adapter.getStationItems(), adapter.getSelectedStation());
        showStations();
    }

    @Override
    public boolean isProtected(PresetItem item) {
        return item.getOriginalName() != null && PROTECTED_PRESETS.contains(item.getOriginalName());
    }

    @Override
    public void onMoveArm(PresetItem item) {
        if (pending != Pending.NONE || freeMoveItem != null) return;
        sendForRow(Pending.FREE_ON, item, freeMoveRequest(true));
    }

    @Override
    public void onCapture(PresetItem item) {
        if (pending != Pending.NONE) return;
        if (freeMoveItem != null && freeMoveItem != item) return;
        sendForRow(Pending.CAPTURE, item, KitMessages.op("get_joint_angles"));
    }

    @Override
    public void onCancel(PresetItem item) {
        if (pending != Pending.NONE) return;
        if (freeMoveItem != null && freeMoveItem != item) return;
        if (freeMoveItem == null) return;   // arm isn't free, nothing to cancel
        // Lock the arm
        sendForRow(Pending.FREE_OFF, item, freeMoveRequest(false));
    }

    @Override
    public void onDelete(PresetItem item) {
        if (pending != Pending.NONE || freeMoveItem != null || isProtected(item)) return;
        String name = item.getName() == null ? "" : item.getName().trim();
        new AlertDialog.Builder(this)
                .setTitle("Delete preset?")
                .setMessage(name.isEmpty()
                        ? "Delete this preset?"
                        : "Delete the preset '" + name + "'? It is removed from the kit when you press Done.")
                .setPositiveButton("Delete", (d, w) -> adapter.removePresetItem(item))
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void sendForRow(Pending msg, PresetItem item, JSONObject request) {
        String id = KitMessages.send(request);
        if (id == null) {
            toast("Not connected to the kit");
            return;
        }
        pending = msg;
        pendingId = id;
        pendingItem = item;
        handler.removeCallbacks(replyTimeout);
        handler.postDelayed(replyTimeout, REPLY_TIMEOUT_MS);
        updateLockUi();
    }

    private static JSONObject freeMoveRequest(boolean enabled) {
        try {
            return KitMessages.op("set_free_move").put("enabled", enabled);
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public void onConfigReply(@NonNull JSONObject reply) {
        if (adapter.getStationItems().isEmpty() && createDefaultStation()) {
            toast("Saved the robot's current holster and presets as station '" + DEFAULT_STATION + "'");
        }

        // Replies to ops sent to apply a station
        String replyId = reply.optString("id");
        if (syncIds.remove(replyId)) {
            if (!reply.optBoolean("ok", false)) {
                toast("The kit refused a change: " + orUnknown(reply.optString("message", "")));
            }
            if (syncIds.isEmpty()) {
                handler.removeCallbacks(syncTimeout);
                updateLockUi();
            }
            return;
        }

        if (pending == Pending.NONE || pendingId == null
                || !pendingId.equals(reply.optString("id"))) return;
        handler.removeCallbacks(replyTimeout);

        Pending msg = pending;
        PresetItem item = pendingItem;
        pending = Pending.NONE;
        pendingId = null;
        pendingItem = null;

        boolean ok = reply.optBoolean("ok", false);
        String message = reply.optString("message", "");

        switch (msg) {
            case FREE_ON:
                if (ok) {
                    freeMoveItem = item;
                    toast("Arm is free. Move it by hand, then press Capture.");
                } else {
                    toast("Couldn't free the arm: " + orUnknown(message));
                }
                break;

            case CAPTURE: {
                double[] angles = ok ? parseAngles(reply.optJSONArray("joint_angles")) : null;
                if (angles == null) {
                    toast("Couldn't read the arm's position: "
                            + (ok ? "reply had no joint angles" : orUnknown(message)));
                    break;
                }
                item.setAngles(angles);
                adapter.refreshPresetItem(item);
                if (freeMoveItem != null) {
                    // Captured while free: lock the arm again
                    sendForRow(Pending.FREE_OFF, item, freeMoveRequest(false));
                }
                break;
            }

            case FREE_OFF:
                if (ok) {
                    freeMoveItem = null;
                } else {
                    toast("Couldn't lock the arm: " + orUnknown(message)
                            + ". Press Capture to try again.");
                }
                break;

            default:
                break;
        }
        updateLockUi();
    }

    private void onReplyTimeout() {
        Pending msg = pending;
        PresetItem item = pendingItem;
        pending = Pending.NONE;
        pendingId = null;
        pendingItem = null;
        switch (msg) {
            case FREE_ON:
                freeMoveItem = item;
                toast("No reply from the kit. Press Capture to lock the arm.");
                break;
            case CAPTURE:
                toast("No reply from the kit; position not captured");
                break;
            case FREE_OFF:
                toast("No reply from the kit. Press Capture to lock the arm.");
                break;
            default:
                break;
        }
        updateLockUi();
    }

    @Override
    public void onKitConnectionChanged(boolean connected, @NonNull String detail) {
        if (connected) return;
        handler.removeCallbacks(replyTimeout);
        handler.removeCallbacks(syncTimeout);
        boolean wasActive = pending != Pending.NONE || freeMoveItem != null || !syncIds.isEmpty();
        syncIds.clear();
        pending = Pending.NONE;
        pendingId = null;
        pendingItem = null;
        freeMoveItem = null;
        updateLockUi();
        if (wasActive) toast("Disconnected from the kit");
    }

    // Free-move or waiting for the kit, only the free row's Capture stays enabled
    private boolean isLocked() {
        return freeMoveItem != null || pending != Pending.NONE || !syncIds.isEmpty();
    }

    private void updateLockUi() {
        boolean locked = isLocked();
        adapter.setPresetLock(freeMoveItem, pending != Pending.NONE);
        adapter.setStationsBusy(!syncIds.isEmpty());
        btnAddItem.setEnabled(!locked);
        btnDone.setEnabled(!locked);
        dropdownMenu.setEnabled(!locked);
        editorBack.setEnabled(mode == Mode.EDITOR);
        blockBack.setEnabled(locked);
    }


    // Validate the holster rows
    @Nullable
    private Map<Integer, Slot> readHolsterRows() {
        List<HolsterItem> items = adapter.getHolsterItems();
        Map<Integer, Slot> desired = new TreeMap<>();
        Map<String, Integer> nameToMarker = new HashMap<>();

        for (int i = 0; i < items.size(); i++) {
            HolsterItem item = items.get(i);
            String numberText = item.getNumber() == null ? "" : item.getNumber().trim();
            String tool = item.getTool() == null ? "" : item.getTool().trim();
            String lengthText = item.getLength() == null ? "" : item.getLength().trim();

            int number;
            try {
                number = Integer.parseInt(numberText);
            } catch (NumberFormatException e) {
                return failNull("Holster row " + (i + 1) + " needs a marker number");
            }
            if (number <= 0) {
                return failNull("Holster row " + (i + 1) + ": marker number must be greater than 0");
            }
            if (tool.isEmpty()) {
                return failNull("Marker " + number + " needs a tool name");
            }
            if (!NAME.matcher(tool).matches()) {
                return failNull("Marker " + number + ": tool name must start with a letter and contain "
                        + "only letters, numbers, or underscores (max 32)");
            }
            double length = 0.0;
            if (!lengthText.isEmpty()) {
                try {
                    length = Double.parseDouble(lengthText);
                } catch (NumberFormatException e) {
                    length = -1;
                }
                if (!(length >= 0 && length <= MAX_TOOL_LENGTH)) {
                    return failNull("Marker " + number + ": length must be in meters, from 0 to "
                            + MAX_TOOL_LENGTH);
                }
            }
            if (desired.containsKey(number)) {
                return failNull("Marker " + number + " is used more than once");
            }
            Integer other = nameToMarker.put(tool.toLowerCase(Locale.ROOT), number);
            if (other != null) {
                return failNull("'" + tool + "' is in both marker " + other + " and marker " + number);
            }
            desired.put(number, new Slot(tool, length));
        }
        return desired;
    }

    // Validate the preset rows
    @Nullable
    private Map<String, double[]> readPresetRows() {
        List<PresetItem> items = adapter.getPresetItems();
        Map<String, double[]> desired = new LinkedHashMap<>();
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < items.size(); i++) {
            PresetItem item = items.get(i);
            String name = item.getName() == null ? "" : item.getName().trim();
            if (name.isEmpty()) {
                return failNull("Preset row " + (i + 1) + " needs a name");
            }
            if (!NAME.matcher(name).matches()) {
                return failNull("Preset '" + name + "': name must start with a letter and contain only "
                        + "letters, numbers, or underscores (max 32)");
            }
            if (!seen.add(name.toLowerCase(Locale.ROOT))) {
                return failNull("Preset name '" + name + "' is used more than once");
            }
            if (item.getAngles() == null) {
                return failNull("Preset '" + name + "' needs its angles captured");
            }
            desired.put(name, item.getAngles());
        }
        return desired;
    }

    // Add the ops that make the kit's holster & presets match the station config
    private boolean buildKitOps(JSONObject stationTools, JSONObject stationPresets, List<String> ops) {
        if (!KitMessages.isConnected()) {
            return fail("Not connected to the kit");
        }
        JSONObject kitToolsJson = KitMessages.getTools();
        JSONObject kitPresetsJson = KitMessages.getPresets();
        if (kitToolsJson == null || kitPresetsJson == null) {
            KitMessages.requestSync();
            return fail("The kit hasn't sent its holster and presets yet. Try again in a moment.");
        }

        Map<Integer, Slot> kitSlots;
        Map<String, double[]> kitPresets;
        Map<Integer, Slot> desiredSlots;
        Map<String, double[]> desiredPresets;
        try {
            kitSlots = parseTools(kitToolsJson);
            kitPresets = parsePresets(kitPresetsJson);
        } catch (JSONException e) {
            return fail("Couldn't read the kit's config: " + e.getMessage());
        }
        try {
            desiredSlots = parseTools(stationTools);
            desiredPresets = parsePresets(stationPresets);
        } catch (JSONException e) {
            return fail("Couldn't read the station: " + e.getMessage());
        }

        try {
            // clear every removed or changed slot first, then set every changed or new one
            for (Map.Entry<Integer, Slot> e : kitSlots.entrySet()) {
                if (!e.getValue().sameAs(desiredSlots.get(e.getKey()))) {
                    ops.add(KitMessages.op("clear_holster_slot")
                            .put("marker_id", e.getKey()).toString());
                }
            }
            for (Map.Entry<Integer, Slot> e : desiredSlots.entrySet()) {
                Slot slot = e.getValue();
                if (!slot.sameAs(kitSlots.get(e.getKey()))) {
                    ops.add(KitMessages.op("set_holster_slot")
                            .put("marker_id", e.getKey())
                            .put("tool", slot.tool)
                            .put("length", slot.length)
                            .toString());
                }
            }
            for (String name : kitPresets.keySet()) {
                if (!desiredPresets.containsKey(name) && !PROTECTED_PRESETS.contains(name)) {
                    ops.add(KitMessages.op("delete_preset").put("name", name).toString());
                }
            }
            for (Map.Entry<String, double[]> e : desiredPresets.entrySet()) {
                if (Arrays.equals(e.getValue(), kitPresets.get(e.getKey()))) continue;
                JSONArray arr = new JSONArray();
                for (double a : e.getValue()) arr.put(a);
                ops.add(KitMessages.op("set_preset")
                        .put("name", e.getKey()).put("angles", arr).toString());
            }
        } catch (JSONException e) {
            return fail("Couldn't build config: " + e.getMessage());
        }
        return true;
    }

    // Send config ops, the screen stays locked until the kit responds to all
    private boolean sendOps(List<String> ops) {
        for (String op : ops) {
            String id;
            try {
                id = KitMessages.send(new JSONObject(op));
            } catch (JSONException e) {
                return fail("Couldn't build config: " + e.getMessage());
            }
            if (id == null) {
                return fail("Not connected to the kit");
            }
            syncIds.add(id);
        }
        if (!syncIds.isEmpty()) {
            handler.removeCallbacks(syncTimeout);
            handler.postDelayed(syncTimeout, REPLY_TIMEOUT_MS);
            updateLockUi();
        }
        return true;
    }

    private void onSyncTimeout() {
        if (syncIds.isEmpty()) return;
        syncIds.clear();
        toast("No reply from the kit; the station may not be fully applied");
        updateLockUi();
    }

    private static Map<Integer, Slot> parseTools(JSONObject tools) throws JSONException {
        Map<Integer, Slot> out = new TreeMap<>();
        Iterator<String> names = tools.keys();
        while (names.hasNext()) {
            String name = names.next();
            JSONObject entry = tools.getJSONObject(name);
            out.put(entry.getInt("marker"), new Slot(name, entry.optDouble("length", 0.0)));
        }
        return out;
    }

    private static Map<String, double[]> parsePresets(JSONObject presets) throws JSONException {
        Map<String, double[]> out = new LinkedHashMap<>();
        Iterator<String> names = presets.keys();
        while (names.hasNext()) {
            String name = names.next();
            double[] angles = parseAngles(presets.getJSONArray(name));
            if (angles == null) throw new JSONException(name + " needs 7 joint angles");
            out.put(name, angles);
        }
        return out;
    }

    private static JSONObject toolsToJson(Map<Integer, Slot> slots) throws JSONException {
        JSONObject out = new JSONObject();
        for (Map.Entry<Integer, Slot> e : slots.entrySet()) {
            out.put(e.getValue().tool, new JSONObject()
                    .put("marker", e.getKey()).put("length", e.getValue().length));
        }
        return out;
    }

    private static JSONObject presetsToJson(Map<String, double[]> presets) throws JSONException {
        JSONObject out = new JSONObject();
        for (Map.Entry<String, double[]> e : presets.entrySet()) {
            JSONArray arr = new JSONArray();
            for (double a : e.getValue()) arr.put(a);
            out.put(e.getKey(), arr);
        }
        return out;
    }

    // 7 joint angles from a JSON array, or null if it isn't 7 numbers
    @Nullable
    private static double[] parseAngles(@Nullable JSONArray arr) {
        if (arr == null || arr.length() != PresetItem.JOINT_COUNT) return null;
        double[] out = new double[PresetItem.JOINT_COUNT];
        for (int i = 0; i < out.length; i++) {
            double v = arr.optDouble(i, Double.NaN);
            if (Double.isNaN(v) || Double.isInfinite(v)) return null;
            out[i] = v;
        }
        return out;
    }

    private static String formatLength(double meters) {
        return new java.math.BigDecimal(Double.toString(meters)).stripTrailingZeros().toPlainString();
    }

    private static String orUnknown(String message) {
        return message == null || message.isEmpty() ? "unknown error" : message;
    }

    private boolean fail(String msg) {
        toast(msg);
        return false;
    }

    @Nullable
    private <T> T failNull(String msg) {
        toast(msg);
        return null;
    }

    private void toast(String msg) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
    }
}

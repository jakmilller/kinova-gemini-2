package com.example.robotcaregiver;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * Stations saved on the app in shared prefs, plus which one is selected.
 * Stored as {"selected": index, "stations": [{"name", "tools", "presets"}, ...]}.
 */
public class StationStore {

    private static final String PREFS = "robot_caregiver_stations";
    private static final String KEY_DATA = "stations";

    private final SharedPreferences prefs;

    public StationStore(@NonNull Context context) {
        prefs = context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public static final class Snapshot {
        public final List<StationItem> stations;
        public final int selected;

        Snapshot(List<StationItem> stations, int selected) {
            this.stations = stations;
            this.selected = selected;
        }
    }

    @NonNull
    public Snapshot load() {
        List<StationItem> out = new ArrayList<>();
        String raw = prefs.getString(KEY_DATA, null);
        if (raw == null) return new Snapshot(out, -1);
        try {
            JSONObject root = new JSONObject(raw);
            JSONArray arr = root.optJSONArray("stations");
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject s = arr.getJSONObject(i);
                    out.add(new StationItem(s.optString("name", ""),
                            s.optJSONObject("tools"), s.optJSONObject("presets")));
                }
            }
            int selected = root.optInt("selected", -1);
            if (selected < 0 || selected >= out.size()) selected = out.isEmpty() ? -1 : 0;
            return new Snapshot(out, selected);
        } catch (JSONException e) {
            Log.w("StationStore", "couldn't read saved stations", e);
            return new Snapshot(new ArrayList<>(), -1);
        }
    }

    public void save(@NonNull List<StationItem> stations, @Nullable StationItem selected) {
        try {
            JSONArray arr = new JSONArray();
            for (StationItem s : stations) {
                arr.put(new JSONObject()
                        .put("name", s.getName() == null ? "" : s.getName().trim())
                        .put("tools", s.getTools())
                        .put("presets", s.getPresets()));
            }
            JSONObject root = new JSONObject()
                    .put("selected", selected == null ? -1 : stations.indexOf(selected))
                    .put("stations", arr);
            prefs.edit().putString(KEY_DATA, root.toString()).apply();
        } catch (JSONException e) {
            Log.w("StationStore", "couldn't save stations", e);
        }
    }
}

package com.example.robotcaregiver;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.json.JSONException;
import org.json.JSONObject;

/**
 * One station: a named holster + presets set kept on the app.
 *   tools:   {"<tool>": {"marker": id, "length": m}}   (same shape as config.yaml `tools:`)
 *   presets: {"<name>": [7 joint angles, degrees]}     (same shape as config.yaml `presets:`)
 */
public class StationItem {
    private String name;
    private JSONObject tools;
    private JSONObject presets;

    public StationItem(@NonNull String name, @Nullable JSONObject tools, @Nullable JSONObject presets) {
        this.name = name;
        this.tools = copy(tools);
        this.presets = copy(presets);
    }

    // New stations start as a copy of another station
    public static StationItem copyOf(@NonNull String name, @NonNull StationItem source) {
        return new StationItem(name, source.tools, source.presets);
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    @NonNull
    public JSONObject getTools() {
        return copy(tools);
    }

    public void setTools(@Nullable JSONObject tools) {
        this.tools = copy(tools);
    }

    @NonNull
    public JSONObject getPresets() {
        return copy(presets);
    }

    public void setPresets(@Nullable JSONObject presets) {
        this.presets = copy(presets);
    }

    @NonNull
    private static JSONObject copy(@Nullable JSONObject o) {
        if (o == null) return new JSONObject();
        try {
            return new JSONObject(o.toString());
        } catch (JSONException e) {
            return new JSONObject();
        }
    }
}

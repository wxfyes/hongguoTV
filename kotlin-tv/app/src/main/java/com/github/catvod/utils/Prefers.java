package com.github.catvod.utils;

import android.content.SharedPreferences;

public final class Prefers {

    private Prefers() {
    }

    public static String getString(String key) {
        return getString(key, "");
    }

    public static String getString(String key, String defaultValue) {
        SharedPreferences sp = Util.prefs();
        return sp != null ? sp.getString(key, defaultValue) : defaultValue;
    }

    public static void put(String key, Object value) {
        SharedPreferences sp = Util.prefs();
        if (sp == null || key == null) return;
        SharedPreferences.Editor editor = sp.edit();
        if (value == null) editor.remove(key);
        else if (value instanceof Boolean) editor.putBoolean(key, (Boolean) value);
        else if (value instanceof Integer) editor.putInt(key, (Integer) value);
        else if (value instanceof Long) editor.putLong(key, (Long) value);
        else if (value instanceof Float) editor.putFloat(key, (Float) value);
        else editor.putString(key, String.valueOf(value));
        editor.apply();
    }
}

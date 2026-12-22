package com.github.catvod.utils;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.util.HashMap;
import java.util.Map;

public final class Json {

    private static final Gson GSON = new Gson();

    private Json() {
    }

    public static JsonElement parse(String json) {
        return JsonParser.parseString(json);
    }

    public static JsonObject safeObject(String json) {
        try {
            JsonElement el = JsonParser.parseString(json);
            return el != null && el.isJsonObject() ? el.getAsJsonObject() : new JsonObject();
        } catch (Throwable e) {
            return new JsonObject();
        }
    }

    public static String safeString(JsonObject obj, String key) {
        if (obj == null || !obj.has(key) || obj.get(key).isJsonNull()) return "";
        try {
            return obj.get(key).getAsString();
        } catch (Throwable e) {
            return "";
        }
    }

    public static Map<String, String> toMap(String json) {
        Map<String, String> map = new HashMap<>();
        JsonObject obj = safeObject(json);
        for (Map.Entry<String, JsonElement> entry : obj.entrySet()) {
            if (!entry.getValue().isJsonNull()) {
                map.put(entry.getKey(), entry.getValue().isJsonPrimitive()
                    ? entry.getValue().getAsString()
                    : entry.getValue().toString());
            }
        }
        return map;
    }

    public static String toJson(Object obj) {
        return GSON.toJson(obj);
    }
}

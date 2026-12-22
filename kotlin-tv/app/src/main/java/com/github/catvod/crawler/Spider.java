package com.github.catvod.crawler;

import android.app.Activity;
import android.content.Context;
import android.net.Uri;

import com.github.catvod.Proxy;
import com.github.catvod.Runtime;
import com.github.catvod.net.OkHttp;

import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import okhttp3.Dns;

/**
 * Standard TVBox / CatVod Spider abstract base class exposed to DexClassLoader JARs.
 */
public abstract class Spider implements AutoCloseable {

    public String siteKey;

    public static Dns safeDns() {
        return OkHttp.dns();
    }

    public Activity getActivity() {
        return Runtime.activity();
    }

    public String proxyUrl() {
        return proxyUrl(Collections.emptyMap());
    }

    public String proxyUrl(Map<String, String> params) {
        return proxyUrl(params, true);
    }

    public String proxyUrl(Map<String, String> params, boolean local) {
        if (params == null) params = Collections.emptyMap();
        Uri.Builder url = Uri.parse(Proxy.getUrl(local)).buildUpon();
        url.appendQueryParameter("do", "jar");
        if (siteKey != null) url.appendQueryParameter("siteKey", siteKey);
        for (Map.Entry<?, ?> entry : params.entrySet()) {
            if (entry.getKey() instanceof String && entry.getValue() instanceof String) {
                String name = (String) entry.getKey();
                if (!"do".equals(name) && !"siteKey".equals(name)) {
                    url.appendQueryParameter(name, (String) entry.getValue());
                }
            }
        }
        return url.build().toString();
    }

    public String danmakuUrl(String id) {
        return danmakuUrl(siteKey, id);
    }

    public static String danmakuUrl(String siteKey, String id) {
        if (siteKey == null || siteKey.isEmpty() || id == null || id.isEmpty()) return "";
        return new Uri.Builder().scheme("spider").authority(siteKey).appendPath(id).build().toString();
    }

    public void init(Context context) throws Exception {
    }

    public void init(Context context, String extend) throws Exception {
        init(context);
    }

    public String homeContent(boolean filter) throws Exception {
        return "{\"class\":[]}";
    }

    public String homeVideoContent() throws Exception {
        return "{\"list\":[]}";
    }

    public String categoryContent(String tid, String pg, boolean filter, HashMap<String, String> extend) throws Exception {
        return "{\"list\":[]}";
    }

    public String detailContent(List<String> ids) throws Exception {
        return "{\"list\":[]}";
    }

    public String searchContent(String key, boolean quick) throws Exception {
        return searchContent(key, quick, "1");
    }

    public String searchContent(String key, boolean quick, String pg) throws Exception {
        return "{\"list\":[]}";
    }

    public String playerContent(String flag, String id, List<String> vipFlags) throws Exception {
        return "{}";
    }

    public String liveContent(String url) throws Exception {
        return "";
    }

    public boolean manualVideoCheck() throws Exception {
        return false;
    }

    public boolean isVideoFormat(String url) throws Exception {
        return false;
    }

    public Object[] proxy(Map<String, String> params) throws Exception {
        return new Object[]{404, "text/plain", new ByteArrayInputStream(new byte[0])};
    }

    public String action(String action) throws Exception {
        return "{}";
    }

    public JSONObject dialog(JSONObject options) throws Exception {
        return new JSONObject();
    }

    public void destroy() {
    }

    @Override
    public void close() {
        try {
            destroy();
        } catch (Throwable ignored) {
        }
    }
}

package com.github.catvod.net;

import android.annotation.SuppressLint;

import java.io.IOException;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import javax.net.ssl.SSLContext;
import javax.net.ssl.X509TrustManager;

import okhttp3.Call;
import okhttp3.ConnectionSpec;
import okhttp3.Dns;
import okhttp3.FormBody;
import okhttp3.HttpUrl;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.TlsVersion;

/**
 * Lightweight OkHttp facade compatible with TVBox/CatVod spiders.
 * Includes Android 5/6 legacy TLS compatibility and safe header sanitization
 * to prevent empty/non-ASCII header names from throwing IllegalArgumentException.
 */
public final class OkHttp {

    private static final long TIMEOUT_SECONDS = 15L;
    private static volatile OkHttpClient defaultClient;
    private static volatile OkHttpClient noRedirectClient;

    private OkHttp() {
    }

    public static Dns dns() {
        return Dns.SYSTEM;
    }

    public static OkHttpClient client() {
        if (defaultClient == null) {
            synchronized (OkHttp.class) {
                if (defaultClient == null) {
                    OkHttpClient.Builder builder = new OkHttpClient.Builder()
                        .connectTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                        .readTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                        .writeTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                        .followRedirects(true)
                        .followSslRedirects(true);
                    applyLegacyTlsCompat(builder);
                    defaultClient = builder.build();
                }
            }
        }
        return defaultClient;
    }

    @SuppressLint({"TrustAllX509TrustManager", "BadHostnameVerifier", "CustomX509TrustManager"})
    private static void applyLegacyTlsCompat(OkHttpClient.Builder builder) {
        try {
            X509TrustManager trustAll = new X509TrustManager() {
                @Override public void checkClientTrusted(X509Certificate[] chain, String authType) {}
                @Override public void checkServerTrusted(X509Certificate[] chain, String authType) {}
                @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
            };
            SSLContext ctx = SSLContext.getInstance("TLS");
            ctx.init(null, new X509TrustManager[]{trustAll}, new SecureRandom());
            ConnectionSpec modern = new ConnectionSpec.Builder(ConnectionSpec.MODERN_TLS)
                .tlsVersions(TlsVersion.TLS_1_3, TlsVersion.TLS_1_2, TlsVersion.TLS_1_1, TlsVersion.TLS_1_0)
                .build();
            builder.sslSocketFactory(ctx.getSocketFactory(), trustAll)
                .hostnameVerifier((hostname, session) -> true)
                .connectionSpecs(Arrays.asList(modern, ConnectionSpec.COMPATIBLE_TLS, ConnectionSpec.CLEARTEXT));
        } catch (Throwable ignored) {
        }
    }

    private static void applySafeHeaders(Request.Builder builder, Map<String, String> header) {
        if (header == null || header.isEmpty()) return;
        for (Map.Entry<String, String> entry : header.entrySet()) {
            String rawKey = entry.getKey();
            String rawVal = entry.getValue();
            if (rawKey == null || rawVal == null) continue;
            String key = rawKey.trim();
            if (key.isEmpty()) continue;
            boolean keyValid = true;
            for (int i = 0; i < key.length(); i++) {
                char c = key.charAt(i);
                if (c <= 0x20 || c >= 0x7f) {
                    keyValid = false;
                    break;
                }
            }
            if (!keyValid) continue;
            StringBuilder cleanVal = new StringBuilder(rawVal.length());
            for (int i = 0; i < rawVal.length(); i++) {
                char c = rawVal.charAt(i);
                if (c == '\t' || (c >= 0x20 && c <= 0x7e)) {
                    cleanVal.append(c);
                }
            }
            String val = cleanVal.toString().trim();
            if (!val.isEmpty()) {
                builder.header(key, val);
            }
        }
    }

    public static OkHttpClient noRedirect() {
        if (noRedirectClient == null) {
            synchronized (OkHttp.class) {
                if (noRedirectClient == null) {
                    noRedirectClient = client().newBuilder()
                        .followRedirects(false)
                        .followSslRedirects(false)
                        .build();
                }
            }
        }
        return noRedirectClient;
    }

    public static OkHttpClient client(long timeoutMs) {
        return client().newBuilder()
            .connectTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .writeTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .build();
    }

    public static Call newCall(String url) {
        return newCall(url, null);
    }

    public static Call newCall(String url, Map<String, String> header) {
        return newCall(client(), url, header);
    }

    public static Call newCall(OkHttpClient http, String url, Map<String, String> header) {
        Request.Builder builder = new Request.Builder().url(url);
        applySafeHeaders(builder, header);
        return (http != null ? http : client()).newCall(builder.build());
    }

    public static Call newCall(String url, Map<String, String> header, Map<String, String> params) {
        FormBody.Builder form = new FormBody.Builder();
        if (params != null) {
            for (Map.Entry<String, String> entry : params.entrySet()) {
                if (entry.getKey() != null && entry.getValue() != null) {
                    form.add(entry.getKey(), entry.getValue());
                }
            }
        }
        Request.Builder builder = new Request.Builder().url(url).post(form.build());
        applySafeHeaders(builder, header);
        return client().newCall(builder.build());
    }

    public static String string(String url) {
        return string(url, null);
    }

    public static String string(String url, Map<String, String> header) {
        try (Response resp = newCall(url, header).execute()) {
            return resp.body() != null ? resp.body().string() : "";
        } catch (IOException e) {
            return "";
        }
    }

    public static String string(String url, Map<String, String> params, Map<String, String> header) {
        String target = url;
        if (params != null && !params.isEmpty()) {
            HttpUrl parsed = HttpUrl.parse(url);
            if (parsed != null) {
                HttpUrl.Builder ub = parsed.newBuilder();
                for (Map.Entry<String, String> e : params.entrySet()) {
                    if (e.getKey() != null && e.getValue() != null) {
                        ub.addQueryParameter(e.getKey(), e.getValue());
                    }
                }
                target = ub.build().toString();
            }
        }
        return string(target, header);
    }

    public static byte[] bytes(String url) {
        return bytes(url, null);
    }

    public static byte[] bytes(String url, Map<String, String> header) {
        try (Response resp = newCall(url, header).execute()) {
            return resp.body() != null ? resp.body().bytes() : new byte[0];
        } catch (IOException e) {
            return new byte[0];
        }
    }

    public static String post(String url, Map<String, String> params) {
        return post(url, params, null);
    }

    public static String post(String url, Map<String, String> params, Map<String, String> header) {
        try (Response resp = newCall(url, header, params).execute()) {
            return resp.body() != null ? resp.body().string() : "";
        } catch (IOException e) {
            return "";
        }
    }

    public static String post(String url, String json) {
        return post(url, json, null);
    }

    public static String post(String url, String json, Map<String, String> header) {
        RequestBody body = RequestBody.create(json != null ? json : "", MediaType.parse("application/json; charset=utf-8"));
        Request.Builder builder = new Request.Builder().url(url).post(body);
        applySafeHeaders(builder, header);
        try (Response resp = client().newCall(builder.build()).execute()) {
            return resp.body() != null ? resp.body().string() : "";
        } catch (IOException e) {
            return "";
        }
    }

    public static String getLocation(String url, Map<String, String> header) {
        Request.Builder builder = new Request.Builder().url(url);
        applySafeHeaders(builder, header);
        try (Response resp = noRedirect().newCall(builder.build()).execute()) {
            String loc = resp.header("Location");
            return loc != null ? loc : url;
        } catch (IOException e) {
            return url;
        }
    }
}

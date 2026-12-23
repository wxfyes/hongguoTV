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
import okhttp3.Headers;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.TlsVersion;

/**
 * Lightweight OkHttp facade compatible with TVBox/CatVod spiders.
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
        Request.Builder builder = new Request.Builder().url(url);
        if (header != null) {
            for (Map.Entry<String, String> entry : header.entrySet()) {
                if (entry.getKey() != null && entry.getValue() != null) {
                    builder.header(entry.getKey(), entry.getValue());
                }
            }
        }
        return client().newCall(builder.build());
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
        if (header != null) {
            for (Map.Entry<String, String> entry : header.entrySet()) {
                if (entry.getKey() != null && entry.getValue() != null) {
                    builder.header(entry.getKey(), entry.getValue());
                }
            }
        }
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

    public static String post(String url, String json, Map<String, String> header) {
        RequestBody body = RequestBody.create(json != null ? json : "", MediaType.parse("application/json; charset=utf-8"));
        Request.Builder builder = new Request.Builder().url(url).post(body);
        if (header != null) builder.headers(Headers.of(header));
        try (Response resp = client().newCall(builder.build()).execute()) {
            return resp.body() != null ? resp.body().string() : "";
        } catch (IOException e) {
            return "";
        }
    }

    public static String getLocation(String url, Map<String, String> header) {
        Request.Builder builder = new Request.Builder().url(url);
        if (header != null) {
            for (Map.Entry<String, String> entry : header.entrySet()) {
                if (entry.getKey() != null && entry.getValue() != null) {
                    builder.header(entry.getKey(), entry.getValue());
                }
            }
        }
        try (Response resp = noRedirect().newCall(builder.build()).execute()) {
            String loc = resp.header("Location");
            return loc != null ? loc : url;
        } catch (IOException e) {
            return url;
        }
    }
}

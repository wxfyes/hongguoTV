package com.github.catvod.crawler;

import android.text.TextUtils;
import android.util.Log;

public class SpiderDebug {

    private static final String TAG = "SpiderDebug";
    private static final int MAX_LENGTH = 4096;

    public static void log(Throwable th) {
        if (th != null) Log.w(TAG, Log.getStackTraceString(th));
    }

    public static void log(String msg) {
        if (!TextUtils.isEmpty(msg)) Log.d(TAG, trim(msg));
    }

    public static void log(String tag, String msg, Object... args) {
        if (!TextUtils.isEmpty(msg)) {
            String formatted = (args != null && args.length > 0) ? String.format(msg, args) : msg;
            Log.d(tag != null ? tag : TAG, trim(formatted));
        }
    }

    private static String trim(String message) {
        return message.length() <= MAX_LENGTH ? message : message.substring(0, MAX_LENGTH) + " [" + message.length() + " chars]";
    }
}

package com.github.catvod;

import android.app.Activity;
import android.content.Context;

import java.lang.ref.WeakReference;

public final class Runtime {

    private static volatile Context appContext;
    private static volatile WeakReference<Activity> activityRef = new WeakReference<>(null);

    private Runtime() {
    }

    public static void init(Context context) {
        if (context != null) appContext = context.getApplicationContext();
    }

    public static Context context() {
        return appContext;
    }

    public static void setActivity(Activity activity) {
        activityRef = new WeakReference<>(activity);
        if (activity != null && appContext == null) {
            appContext = activity.getApplicationContext();
        }
    }

    public static Activity activity() {
        return activityRef.get();
    }
}

package com.github.catvod.utils;

import android.content.Context;
import android.os.Environment;

import com.github.catvod.Runtime;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

public final class Path {

    private Path() {
    }

    public static File root() {
        Context ctx = Runtime.context();
        if (ctx != null) {
            File ext = ctx.getExternalFilesDir(null);
            if (ext != null) return mkdir(ext);
            return mkdir(ctx.getFilesDir());
        }
        return Environment.getExternalStorageDirectory();
    }

    public static File cache() {
        Context ctx = Runtime.context();
        if (ctx != null) return mkdir(ctx.getCacheDir());
        return mkdir(new File(root(), "cache"));
    }

    public static File files() {
        Context ctx = Runtime.context();
        if (ctx != null) return mkdir(ctx.getFilesDir());
        return root();
    }

    public static File jar() {
        return mkdir(new File(cache(), "tvbox_jar"));
    }

    public static File jar(String name) {
        return new File(jar(), Util.md5(name) + ".jar");
    }

    public static File tv() {
        return mkdir(new File(files(), "TV"));
    }

    public static File tv(String name) {
        return new File(tv(), name);
    }

    public static File mkdir(File file) {
        if (file != null && !file.exists()) file.mkdirs();
        return file;
    }

    public static boolean exists(File file) {
        return file != null && file.exists() && file.length() > 0;
    }

    public static String read(File file) {
        return Util.readFile(file);
    }

    public static File write(File file, byte[] data) {
        try {
            return Util.writeFile(file, data);
        } catch (IOException e) {
            return file;
        }
    }

    public static File write(File file, String data) {
        return write(file, data != null ? data.getBytes(StandardCharsets.UTF_8) : new byte[0]);
    }
}

package com.github.catvod.utils;

import java.io.File;
import java.nio.charset.StandardCharsets;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

public final class Crypto {

    private Crypto() {
    }

    public static String md5(String text) {
        return Util.md5(text);
    }

    public static String md5(File file) {
        return Util.md5(file);
    }

    public static boolean equals(File file, String expectedMd5) {
        if (file == null || !file.exists() || expectedMd5 == null || expectedMd5.isEmpty()) return false;
        return md5(file).equalsIgnoreCase(expectedMd5.trim());
    }

    public static String CBC(String hexCipher, String key, String iv) throws Exception {
        byte[] data = hexToBytes(hexCipher);
        SecretKeySpec keySpec = new SecretKeySpec(pad16(key), "AES");
        IvParameterSpec ivSpec = new IvParameterSpec(pad16(iv));
        Cipher cipher = Cipher.getInstance("AES/CBC/PKCS5Padding");
        cipher.init(Cipher.DECRYPT_MODE, keySpec, ivSpec);
        return new String(cipher.doFinal(data), StandardCharsets.UTF_8);
    }

    public static String ECB(String hexCipher, String key) throws Exception {
        byte[] data = hexToBytes(hexCipher);
        SecretKeySpec keySpec = new SecretKeySpec(pad16(key), "AES");
        Cipher cipher = Cipher.getInstance("AES/ECB/PKCS5Padding");
        cipher.init(Cipher.DECRYPT_MODE, keySpec);
        return new String(cipher.doFinal(data), StandardCharsets.UTF_8);
    }

    private static byte[] pad16(String text) {
        byte[] raw = text.getBytes(StandardCharsets.UTF_8);
        int target = raw.length <= 16 ? 16 : (raw.length <= 24 ? 24 : 32);
        byte[] out = new byte[target];
        System.arraycopy(raw, 0, out, 0, Math.min(raw.length, target));
        return out;
    }

    public static byte[] hexToBytes(String hex) {
        String clean = hex.trim();
        int len = clean.length();
        byte[] out = new byte[len / 2];
        for (int i = 0; i + 1 < len; i += 2) {
            out[i / 2] = (byte) ((Character.digit(clean.charAt(i), 16) << 4)
                + Character.digit(clean.charAt(i + 1), 16));
        }
        return out;
    }
}

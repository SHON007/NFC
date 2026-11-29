package com.example.nfckey;

import android.content.Context;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

public class KeyDictionary {
    private static final List<byte[]> standardKeys = new ArrayList<>();
    private static final List<byte[]> manualKeys = new ArrayList<>();
    private static boolean loaded = false;

    public static synchronized void load(Context context) {
        if (loaded) return;
        try (InputStream is = context.getResources().openRawResource(R.raw.mifare_keys);
             BufferedReader reader = new BufferedReader(new InputStreamReader(is))) {
            String line;
            while ((line = reader.readLine()) != null) {
                line = line.trim();
                if (line.length() == 12 && line.matches("[0-9A-Fa-f]{12}")) {
                    standardKeys.add(hexToBytes(line));
                }
            }
        } catch (IOException e) {
            e.printStackTrace();
        }
        loaded = true;
    }

    public static synchronized void addManualKey(byte[] key) {
        for (byte[] k : manualKeys) {
            if (Arrays.equals(k, key)) return;
        }
        manualKeys.add(0, key);
    }

    public static synchronized List<byte[]> allKeysInOrder() {
        List<byte[]> all = new ArrayList<>(manualKeys.size() + standardKeys.size());
        all.addAll(manualKeys);
        all.addAll(standardKeys);
        return all;
    }

    public static int standardKeyCount() {
        return standardKeys.size();
    }

    public static int manualKeyCount() {
        return manualKeys.size();
    }

    public static byte[] hexToBytes(String s) {
        int len = s.length();
        byte[] data = new byte[len / 2];
        for (int i = 0; i < len; i += 2) {
            data[i / 2] = (byte) ((Character.digit(s.charAt(i), 16) << 4)
                + Character.digit(s.charAt(i + 1), 16));
        }
        return data;
    }

    public static String bytesToHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder();
        for (byte b : bytes) sb.append(String.format("%02X", b));
        return sb.toString();
    }
}

package com.example.nfckey;

import android.app.*;
import android.content.*;
import android.nfc.*;
import android.nfc.tech.*;
import android.os.Bundle;
import android.widget.*;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.*;

public class MainActivity extends Activity {
    private NfcAdapter nfcAdapter;
    private PendingIntent pendingIntent;
    private IntentFilter[] intentFilters;
    private String[][] techLists;
    private TextView tvStatus, tvUid, tvOutput;
    private EditText etKeys, etSectorKeys, etBlockIdx, etBlockHex, etEditor;
    private String actionMode = "SCAN", lastUid = "", lastLog = "";
    private NdefMessage clonedNdef = null;
    private final Map<Integer, byte[]> clonedMfBlocks = new LinkedHashMap<>();

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        tvStatus = findViewById(R.id.tvStatus);
        tvUid = findViewById(R.id.tvUid);
        tvOutput = findViewById(R.id.tvOutput);
        etKeys = findViewById(R.id.etKeys);
        etSectorKeys = findViewById(R.id.etSectorKeys);
        etBlockIdx = findViewById(R.id.etBlockIdx);
        etBlockHex = findViewById(R.id.etBlockHex);
        etEditor = findViewById(R.id.etEditor);
        nfcAdapter = NfcAdapter.getDefaultAdapter(this);

        Intent i = new Intent(this, getClass()).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        pendingIntent = PendingIntent.getActivity(this, 0, i, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_MUTABLE);
        IntentFilter ndef = new IntentFilter(NfcAdapter.ACTION_NDEF_DISCOVERED);
        try { ndef.addDataType("*/*"); } catch (IntentFilter.MalformedMimeTypeException e) { throw new RuntimeException(e); }
        intentFilters = new IntentFilter[]{ndef, new IntentFilter(NfcAdapter.ACTION_TAG_DISCOVERED), new IntentFilter(NfcAdapter.ACTION_TECH_DISCOVERED)};
        techLists = new String[][]{
            new String[]{Ndef.class.getName()},
            new String[]{NdefFormatable.class.getName()},
            new String[]{MifareClassic.class.getName()},
            new String[]{MifareUltralight.class.getName()},
            new String[]{IsoDep.class.getName()},
            new String[]{NfcA.class.getName()}
        };

        findViewById(R.id.btnScan).setOnClickListener(v -> setMode("SCAN", "Режим: Сканиране и дъмп"));
        findViewById(R.id.btnClone).setOnClickListener(v -> setMode("CLONE", "Доближи целеви таг за клониране"));
        findViewById(R.id.btnWriteBlock).setOnClickListener(v -> setMode("WRITE_BLOCK", "Доближи таг за запис на блок/страница"));
        findViewById(R.id.btnWriteText).setOnClickListener(v -> setMode("WRITE_TEXT", "Доближи таг за запис на NDEF текст"));
        findViewById(R.id.btnWriteUrl).setOnClickListener(v -> setMode("WRITE_URL", "Доближи таг за запис на NDEF URL"));
        findViewById(R.id.btnWipe).setOnClickListener(v -> setMode("WIPE", "Доближи таг за изчистване на NDEF"));
        findViewById(R.id.btnApdu).setOnClickListener(v -> setMode("APDU", "Доближи таг за изпращане на HEX/APDU"));
        findViewById(R.id.btnCopy).setOnClickListener(v -> copy("NFC_DATA", lastLog.isEmpty() ? etEditor.getText().toString() : lastLog));
        findViewById(R.id.btnClearUi).setOnClickListener(v -> {
            actionMode = "SCAN"; lastUid = ""; lastLog = "";
            tvUid.setText("UID / Tech: -");
            tvOutput.setText("Резултат / Сектори / Логове: -");
            tvStatus.setText("Готов");
        });

        if (getIntent() != null && getIntent().getParcelableExtra(NfcAdapter.EXTRA_TAG) != null) handleTag(getIntent());
    }

    private void setMode(String m, String msg) {
        actionMode = m;
        tvStatus.setText(msg);
        toast(msg);
    }

    @Override protected void onResume() { super.onResume(); if (nfcAdapter != null) nfcAdapter.enableForegroundDispatch(this, pendingIntent, intentFilters, techLists); }
    @Override protected void onPause() { super.onPause(); if (nfcAdapter != null) nfcAdapter.disableForegroundDispatch(this); }
    @Override protected void onNewIntent(Intent intent) { super.onIntent(intent); setIntent(intent); handleTag(intent); }

    private void handleTag(Intent intent) {
        Tag tag = intent.getParcelableExtra(NfcAdapter.EXTRA_TAG);
        if (tag == null) return;
        lastUid = toHex(tag.getId(), ":");
        tvUid.setText("UID: " + lastUid + " | Tech: " + Arrays.toString(tag.getTechList()));

        String cur = actionMode;
        actionMode = "SCAN";
        String input = etEditor.getText().toString().trim();

        if ("WRITE_BLOCK".equals(cur)) { writeBlockOrPage(tag); return; }
        if ("CLONE".equals(cur)) { cloneToTag(tag); return; }
        if ("WRITE_TEXT".equals(cur) && !input.isEmpty()) {
            writeNdef(tag, new NdefMessage(new NdefRecord[]{NdefRecord.createTextRecord("bg", input)}));
            return;
        }
        if ("WRITE_URL".equals(cur) && !input.isEmpty()) {
            String u = input.startsWith("http://") || input.startsWith("https://") ? input : "https://" + input;
            writeNdef(tag, new NdefMessage(new NdefRecord[]{NdefRecord.createUri(u)}));
            return;
        }
        if ("WIPE".equals(cur)) {
            writeNdef(tag, new NdefMessage(new NdefRecord[]{new NdefRecord(NdefRecord.TNF_EMPTY, new byte[0], new byte[0], new byte[0])}));
            return;
        }
        if ("APDU".equals(cur) && !input.isEmpty()) {
            sendRawCommand(tag, input);
            return;
        }
        scanAndDump(tag);
    }

    private byte[] authSector(MifareClassic mf, int sector, List<byte[]> fallbackKeys, Map<Integer, List<byte[]>> sectorMap) {
        List<byte[]> candidates = new ArrayList<>();
        if (sectorMap.containsKey(sector)) {
            candidates.addAll(sectorMap.get(sector));
        }
        candidates.addAll(fallbackKeys);
        for (byte[] k : candidates) {
            if (k != null && k.length == 6) {
                if (mf.authenticateSectorWithKeyA(sector, k) || mf.authenticateSectorWithKeyB(sector, k)) {
                    return k;
                }
            }
        }
        return null;
    }

    private void scanAndDump(Tag tag) {
        StringBuilder sb = new StringBuilder();
        clonedMfBlocks.clear();
        clonedNdef = null;

        Ndef ndef = Ndef.get(tag);
        if (ndef != null) {
            try {
                ndef.connect();
                NdefMessage msg = ndef.getCachedNdefMessage();
                if (msg == null) msg = ndef.getNdefMessage();
                clonedNdef = msg;
                sb.append("NDEF (writable=").append(ndef.isWritable()).append(", max=").append(ndef.getMaxSize()).append("B)\n");
                if (msg != null) {
                    StringBuilder decoded = new StringBuilder();
                    for (NdefRecord r : msg.getRecords()) {
                        String d = decodeRecord(r);
                        sb.append(" - ").append(d).append("\n");
                        decoded.append(d).append("\n");
                    }
                    etEditor.setText(decoded.toString().trim());
                }
            } catch (Exception e) {
                sb.append("NDEF грешка: ").append(e.getMessage()).append("\n");
            } finally {
                try { ndef.close(); } catch (IOException ignored) {}
            }
        }

        MifareClassic mf = MifareClassic.get(tag);
        if (mf != null) {
            List<byte[]> keys = parseKeys(etKeys.getText().toString());
            Map<Integer, List<byte[]>> sectorMap = parseSectorKeys(etSectorKeys.getText().toString());
            try {
                mf.connect();
                int okSectors = 0;
                for (int s = 0; s < mf.getSectorCount(); s++) {
                    byte[] usedKey = authSector(mf, s, keys, sectorMap);
                    if (usedKey == null) {
                        sb.append("Сектор ").append(s).append(": няма достъп\n");
                        continue;
                    }
                    okSectors++;
                    sb.append("Сектор ").append(s).append(" [Ключ ").append(toHex(usedKey, "")).append("]:\n");
                    int start = mf.sectorToBlock(s);
                    int cnt = mf.getBlockCountInSector(s);
                    for (int b = 0; b < cnt; b++) {
                        int blkIdx = start + b;
                        byte[] data = mf.readBlock(blkIdx);
                        if (!(s == 0 && b == 0) && b < cnt - 1) {
                            clonedMfBlocks.put(blkIdx, data);
                        }
                        sb.append(String.format("  B%02d: %s\n", blkIdx, toHex(data, " ")));
                    }
                }
                tvStatus.setText("Прочетени сектори: " + okSectors + "/" + mf.getSectorCount());
            } catch (Exception e) {
                sb.append("Mifare грешка: ").append(e.getMessage()).append("\n");
            } finally {
                try { mf.close(); } catch (IOException ignored) {}
            }
        } else {
            tvStatus.setText("Сканирано: " + lastUid);
        }

        MifareUltralight ul = MifareUltralight.get(tag);
        if (ul != null) {
            try {
                ul.connect();
                sb.append("Ultralight/NTAG страници:\n");
                for (int p = 0; p < 45; p += 4) {
                    byte[] raw = ul.readPages(p);
                    for (int k = 0; k < 4 && (p + k) < 45; k++) {
                        byte[] pg = Arrays.copyOfRange(raw, k * 4, k * 4 + 4);
                        sb.append(String.format("  P%02d: %s\n", p + k, toHex(pg, " ")));
                    }
                }
            } catch (Exception e) {
                sb.append("UL грешка: ").append(e.getMessage()).append("\n");
            } finally {
                try { ul.close(); } catch (IOException ignored) {}
            }
        }

        lastLog = sb.toString().trim();
        tvOutput.setText(lastLog.isEmpty() ? "Няма прочетени данни" : lastLog);
    }

    private void writeBlockOrPage(Tag tag) {
        int idx;
        try { idx = Integer.parseInt(etBlockIdx.getText().toString().trim()); }
        catch (Exception e) { tvStatus.setText("Въведи номер на блок/страница"); return; }
        byte[] data = hexToBytes(etBlockHex.getText().toString().trim());

        MifareClassic mf = MifareClassic.get(tag);
        if (mf != null) {
            if (data.length != 16) { tvStatus.setText("Mifare блок изисква точно 16 байта HEX"); return; }
            List<byte[]> keys = parseKeys(etKeys.getText().toString());
            Map<Integer, List<byte[]>> sectorMap = parseSectorKeys(etSectorKeys.getText().toString());
            try {
                mf.connect();
                int sec = mf.blockToSector(idx);
                if (authSector(mf, sec, keys, sectorMap) == null) {
                    tvStatus.setText("Няма ключ за сектор " + sec);
                    return;
                }
                mf.writeBlock(idx, data);
                tvStatus.setText("Записан Mifare блок " + idx);
            } catch (Exception e) {
                tvStatus.setText("Грешка запис блок: " + e.getMessage());
            } finally {
                try { mf.close(); } catch (IOException ignored) {}
            }
            return;
        }

        MifareUltralight ul = MifareUltralight.get(tag);
        if (ul != null) {
            if (data.length != 4) { tvStatus.setText("Ultralight страница изисква точно 4 байта HEX"); return; }
            try {
                ul.connect();
                ul.writePage(idx, data);
                tvStatus.setText("Записана UL страница " + idx);
            } catch (Exception e) {
                tvStatus.setText("Грешка UL запис: " + e.getMessage());
            } finally {
                try { ul.close(); } catch (IOException ignored) {}
            }
            return;
        }
        tvStatus.setText("Тагът не поддържа директно писане на блок/страница");
    }

    private void cloneToTag(Tag target) {
        if (clonedNdef != null) {
            writeNdef(target, clonedNdef);
        }
        MifareClassic mf = MifareClassic.get(target);
        if (mf != null && !clonedMfBlocks.isEmpty()) {
            List<byte[]> keys = parseKeys(etKeys.getText().toString());
            Map<Integer, List<byte[]>> sectorMap = parseSectorKeys(etSectorKeys.getText().toString());
            int written = 0;
            try {
                mf.connect();
                for (Map.Entry<Integer, byte[]> entry : clonedMfBlocks.entrySet()) {
                    int blk = entry.getKey();
                    int sec = mf.blockToSector(blk);
                    if (authSector(mf, sec, keys, sectorMap) != null) {
                        mf.writeBlock(blk, entry.getValue());
                        written++;
                    }
                }
                tvStatus.setText("Клонирани блокове: " + written + "/" + clonedMfBlocks.size());
            } catch (Exception e) {
                tvStatus.setText("Грешка при клониране: " + e.getMessage());
            } finally {
                try { mf.close(); } catch (IOException ignored) {}
            }
            return;
        }
        if (clonedNdef == null) tvStatus.setText("Първо сканирай изходен таг");
    }

    private void sendRawCommand(Tag tag, String hexCmd) {
        byte[] cmd = hexToBytes(hexCmd);
        if (cmd.length == 0) { tvStatus.setText("Невалиден HEX"); return; }
        try {
            IsoDep iso = IsoDep.get(tag);
            if (iso != null) {
                iso.connect();
                byte[] res = iso.transceive(cmd);
                iso.close();
                lastLog = "IsoDep Resp: " + toHex(res, " ");
                tvOutput.setText(lastLog);
                tvStatus.setText("APDU изпратено");
                return;
            }
            NfcA nfca = NfcA.get(tag);
            if (nfca != null) {
                nfca.connect();
                byte[] res = nfca.transceive(cmd);
                nfca.close();
                lastLog = "NfcA Resp: " + toHex(res, " ");
                tvOutput.setText(lastLog);
                tvStatus.setText("NfcA команда изпратена");
                return;
            }
            tvStatus.setText("Няма IsoDep / NfcA интерфейс");
        } catch (Exception e) {
            tvStatus.setText("Грешка команда: " + e.getMessage());
        }
    }

    private void writeNdef(Tag tag, NdefMessage msg) {
        try {
            Ndef ndef = Ndef.get(tag);
            if (ndef != null) {
                ndef.connect();
                if (!ndef.isWritable()) { tvStatus.setText("Тагът е само за четене"); ndef.close(); return; }
                ndef.writeNdefMessage(msg); ndef.close();
                tvStatus.setText("NDEF записано успешно"); return;
            }
            NdefFormatable fmt = NdefFormatable.get(tag);
            if (fmt != null) {
                fmt.connect(); fmt.format(msg); fmt.close();
                tvStatus.setText("Форматирано и записано NDEF"); return;
            }
            tvStatus.setText("Тагът не поддържа NDEF");
        } catch (IOException | FormatException e) {
            tvStatus.setText("Грешка NDEF запис: " + e.getMessage());
        }
    }

    private String decodeRecord(NdefRecord r) {
        byte[] p = r.getPayload();
        if (p == null || p.length == 0) return "[EMPTY]";
        if (r.getTnf() == NdefRecord.TNF_WELL_KNOWN && Arrays.equals(r.getType(), NdefRecord.RTD_TEXT)) {
            int l = p[0] & 0x3F;
            if (p.length > 1 + l) return new String(p, 1 + l, p.length - 1 - l, StandardCharsets.UTF_8);
        }
        if (r.getTnf() == NdefRecord.TNF_WELL_KNOWN && Arrays.equals(r.getType(), NdefRecord.RTD_URI) && r.toUri() != null) {
            return r.toUri().toString();
        }
        return new String(p, StandardCharsets.UTF_8) + " [" + toHex(p, " ") + "]";
    }

    private Map<Integer, List<byte[]>> parseSectorKeys(String spec) {
        Map<Integer, List<byte[]>> map = new HashMap<>();
        if (spec == null || spec.trim().isEmpty()) return map;
        for (String entry : spec.split(",")) {
            String[] pair = entry.trim().split(":");
            if (pair.length != 2) continue;
            try {
                int sec = Integer.parseInt(pair[0].trim());
                byte[] k = hexToBytes(pair[1].trim());
                if (k.length == 6) {
                    map.computeIfAbsent(sec, x -> new ArrayList<>()).add(k);
                }
            } catch (Exception ignored) {}
        }
        return map;
    }

    private List<byte[]> parseKeys(String csv) {
        List<byte[]> list = new ArrayList<>();
        for (String part : csv.split(",")) {
            byte[] b = hexToBytes(part.trim());
            if (b.length == 6) list.add(b);
        }
        if (list.isEmpty()) list.add(MifareClassic.KEY_DEFAULT);
        return list;
    }

    private void copy(String label, String txt) {
        if (txt == null || txt.isEmpty()) { toast("Няма данни"); return; }
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) { cm.setPrimaryClip(ClipData.newPlainText(label, txt)); toast("Копирано"); }
    }

    private void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_SHORT).show(); }

    private byte[] hexToBytes(String s) {
        String clean = s.replaceAll("[^0-9A-Fa-f]", "");
        if (clean.length() % 2 != 0) return new byte[0];
        byte[] out = new byte[clean.length() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) Integer.parseInt(clean.substring(i * 2, i * 2 + 2), 16);
        }
        return out;
    }

    private String toHex(byte[] b, String sep) {
        if (b == null) return "";
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format("%02X", x)).append(sep);
        if (!sep.isEmpty() && sb.length() >= sep.length()) sb.setLength(sb.length() - sep.length());
        return sb.toString();
    }
}

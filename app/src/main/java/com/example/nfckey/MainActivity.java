package com.example.nfckey;

import android.app.*;
import android.content.*;
import android.nfc.*;
import android.nfc.tech.*;
import android.os.Bundle;
import android.widget.*;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

public class MainActivity extends Activity {
    static { System.loadLibrary("nfcnative"); }
    private native String nativeParseNdefAndUid(byte[] uid, byte[] ndefRaw);
    private NfcAdapter nfcAdapter;
    private PendingIntent pendingIntent;
    private IntentFilter[] intentFilters;
    private String[][] techLists;
    private TextView tvStatus, tvUid, tvTagInfo;
    private EditText etPayload, etKeyHex;
    private String mode = "READ", lastUid = "", lastLog = "";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        tvStatus = findViewById(R.id.tvStatus);
        tvUid = findViewById(R.id.tvUid);
        tvTagInfo = findViewById(R.id.tvTagInfo);
        etPayload = findViewById(R.id.etPayload);
        etKeyHex = findViewById(R.id.etKeyHex);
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

        findViewById(R.id.btnWriteText).setOnClickListener(v -> setMode("WRITE_TEXT", "Доближи таг за запис на NDEF текст"));
        findViewById(R.id.btnWriteUrl).setOnClickListener(v -> setMode("WRITE_URL", "Доближи таг за запис на NDEF URL"));
        findViewById(R.id.btnWipeNdef).setOnClickListener(v -> setMode("WIPE_NDEF", "Доближи таг за изчистване на NDEF"));
        findViewById(R.id.btnDumpUl).setOnClickListener(v -> setMode("DUMP_UL", "Доближи Mifare Ultralight / NTAG таг"));
        findViewById(R.id.btnDumpMf).setOnClickListener(v -> setMode("DUMP_MF", "Доближи Mifare Classic таг"));
        findViewById(R.id.btnSendApdu).setOnClickListener(v -> setMode("APDU", "Доближи IsoDep/NFC таг за изпращане на HEX/APDU"));
        findViewById(R.id.btnCopyUid).setOnClickListener(v -> copy("UID", lastUid));
        findViewById(R.id.btnCopyData).setOnClickListener(v -> copy("NFC_LOG", lastLog));
        findViewById(R.id.btnClear).setOnClickListener(v -> {
            mode = "READ"; lastUid = ""; lastLog = "";
            tvUid.setText("UID / ATQA / SAK: -");
            tvTagInfo.setText("Детайли / NDEF / Сектори: -");
            tvStatus.setText("Готов за четене");
        });

        if (getIntent() != null && getIntent().getParcelableExtra(NfcAdapter.EXTRA_TAG) != null) handleTag(getIntent());
    }

    private void setMode(String m, String msg) {
        mode = m;
        tvStatus.setText(msg);
        toast(msg);
    }

    @Override protected void onResume() { super.onResume(); if (nfcAdapter != null) nfcAdapter.enableForegroundDispatch(this, pendingIntent, intentFilters, techLists); }
    @Override protected void onPause() { super.onPause(); if (nfcAdapter != null) nfcAdapter.disableForegroundDispatch(this); }
    @Override protected void onNewIntent(Intent intent) { super.onNewIntent(intent); setIntent(intent); handleTag(intent); }

    private void handleTag(Intent intent) {
        Tag tag = intent.getParcelableExtra(NfcAdapter.EXTRA_TAG);
        if (tag == null) return;
        lastUid = toHex(tag.getId(), ":");
        StringBuilder head = new StringBuilder("UID: ").append(lastUid);
        NfcA nfca = NfcA.get(tag);
        if (nfca != null) {
            head.append(" | ATQA: ").append(toHex(nfca.getAtqa(), "")).append(" | SAK: 0x").append(String.format("%02X", nfca.getSak()));
        }
        tvUid.setText(head.toString());

        String val = etPayload.getText().toString().trim();
        String curMode = mode;
        mode = "READ";

        if ("WRITE_TEXT".equals(curMode) && !val.isEmpty()) {
            writeNdef(tag, new NdefMessage(new NdefRecord[]{NdefRecord.createTextRecord("bg", val)}));
            return;
        }
        if ("WRITE_URL".equals(curMode) && !val.isEmpty()) {
            if (!val.startsWith("http://") && !val.startsWith("https://")) val = "https://" + val;
            writeNdef(tag, new NdefMessage(new NdefRecord[]{NdefRecord.createUri(val)}));
            return;
        }
        if ("WIPE_NDEF".equals(curMode)) {
            writeNdef(tag, new NdefMessage(new NdefRecord[]{new NdefRecord(NdefRecord.TNF_EMPTY, new byte[0], new byte[0], new byte[0])}));
            return;
        }
        if ("DUMP_UL".equals(curMode)) {
            dumpUltralight(tag);
            return;
        }
        if ("DUMP_MF".equals(curMode)) {
            dumpMifareClassic(tag);
            return;
        }
        if ("APDU".equals(curMode) && !val.isEmpty()) {
            sendRawOrApdu(tag, val);
            return;
        }
        fullInspect(tag);
    }

    private void fullInspect(Tag tag) {
        StringBuilder out = new StringBuilder("Tech: ").append(Arrays.toString(tag.getTechList())).append("\n");
        Ndef ndef = Ndef.get(tag);
        if (ndef != null) {
            try {
                ndef.connect();
                out.append("NDEF Type: ").append(ndef.getType()).append(", Writable: ").append(ndef.isWritable()).append(", Size: ").append(ndef.getMaxSize()).append("B\n");
                NdefMessage msg = ndef.getCachedNdefMessage();
                if (msg == null) msg = ndef.getNdefMessage();
                if (msg != null) {
                    NdefRecord[] recs = msg.getRecords();
                    for (int i = 0; i < recs.length; i++) {
                        out.append("#").append(i).append(" TNF=").append(recs[i].getTnf()).append(": ").append(decodeRecord(recs[i])).append("\n");
                    }
                }
            } catch (Exception e) {
                out.append("NDEF err: ").append(e.getMessage()).append("\n");
            } finally {
                try { ndef.close(); } catch (IOException ignored) {}
            }
        }
        lastLog = out.toString().trim();
        tvTagInfo.setText(lastLog);
        tvStatus.setText("Прочетено (" + lastUid + ")");
    }

    private void dumpUltralight(Tag tag) {
        MifareUltralight ul = MifareUltralight.get(tag);
        if (ul == null) { tvStatus.setText("Не е MifareUltralight/NTAG"); return; }
        StringBuilder sb = new StringBuilder("UL/NTAG Pages:\n");
        try {
            ul.connect();
            for (int p = 0; p < 45; p += 4) {
                byte[] data = ul.readPages(p);
                for (int k = 0; k < 4 && (p + k) < 45; k++) {
                    byte[] pg = Arrays.copyOfRange(data, k * 4, k * 4 + 4);
                    sb.append(String.format("P%02d: %s\n", p + k, toHex(pg, " ")));
                }
            }
            lastLog = sb.toString().trim();
            tvTagInfo.setText(lastLog);
            tvStatus.setText("Ultralight dump готов");
        } catch (Exception e) {
            tvStatus.setText("UL грешка: " + e.getMessage());
        } finally {
            try { ul.close(); } catch (IOException ignored) {}
        }
    }

    private void dumpMifareClassic(Tag tag) {
        MifareClassic mf = MifareClassic.get(tag);
        if (mf == null) { tvStatus.setText("Не е MifareClassic"); return; }
        byte[] key = hexToBytes(etKeyHex.getText().toString().trim());
        if (key.length != 6) key = MifareClassic.KEY_DEFAULT;
        StringBuilder sb = new StringBuilder("Mifare Classic (").append(mf.getSectorCount()).append(" сектора):\n");
        try {
            mf.connect();
            for (int s = 0; s < mf.getSectorCount(); s++) {
                boolean auth = mf.authenticateSectorWithKeyA(s, key) || mf.authenticateSectorWithKeyB(s, key);
                if (!auth) {
                    sb.append("S").append(s).append(": AUTH FAIL\n");
                    continue;
                }
                int firstBlock = mf.sectorToBlock(s);
                int count = mf.getBlockCountInSector(s);
                for (int b = 0; b < count; b++) {
                    byte[] blk = mf.readBlock(firstBlock + b);
                    sb.append(String.format("S%02dB%d: %s\n", s, b, toHex(blk, " ")));
                }
            }
            lastLog = sb.toString().trim();
            tvTagInfo.setText(lastLog);
            tvStatus.setText("Mifare dump готов");
        } catch (Exception e) {
            tvStatus.setText("Mifare грешка: " + e.getMessage());
        } finally {
            try { mf.close(); } catch (IOException ignored) {}
        }
    }

    private void sendRawOrApdu(Tag tag, String hexInput) {
        byte[] cmd = hexToBytes(hexInput);
        if (cmd.length == 0) { tvStatus.setText("Невалиден HEX"); return; }
        try {
            IsoDep iso = IsoDep.get(tag);
            if (iso != null) {
                iso.connect();
                byte[] resp = iso.transceive(cmd);
                iso.close();
                lastLog = "APDU Resp: " + toHex(resp, " ");
                tvTagInfo.setText(lastLog);
                tvStatus.setText("APDU изпратено");
                return;
            }
            NfcA nfca = NfcA.get(tag);
            if (nfca != null) {
                nfca.connect();
                byte[] resp = nfca.transceive(cmd);
                nfca.close();
                lastLog = "NfcA Resp: " + toHex(resp, " ");
                tvTagInfo.setText(lastLog);
                tvStatus.setText("NfcA команда изпратена");
                return;
            }
            tvStatus.setText("Няма IsoDep / NfcA");
        } catch (Exception e) {
            tvStatus.setText("Команда грешка: " + e.getMessage());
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

    private void writeNdef(Tag tag, NdefMessage msg) {
        try {
            Ndef ndef = Ndef.get(tag);
            if (ndef != null) {
                ndef.connect();
                if (!ndef.isWritable()) { tvStatus.setText("Тагът е само за четене"); ndef.close(); return; }
                if (ndef.getMaxSize() < msg.toByteArray().length) { tvStatus.setText("Малка NDEF памет"); ndef.close(); return; }
                ndef.writeNdefMessage(msg); ndef.close();
                tvStatus.setText("NDEF записано успешно!"); return;
            }
            NdefFormatable fmt = NdefFormatable.get(tag);
            if (fmt != null) {
                fmt.connect(); fmt.format(msg); fmt.close();
                tvStatus.setText("Форматирано и записано!"); return;
            }
            tvStatus.setText("Тагът не поддържа NDEF");
        } catch (IOException | FormatException e) {
            tvStatus.setText("Грешка запис: " + e.getMessage());
        }
    }

    private void copy(String label, String txt) {
        if (txt == null || txt.isEmpty()) { toast("Няма данни"); return; }
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) { cm.setPrimaryClip(ClipData.newPlainText(label, txt)); toast("Копирано: " + label); }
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

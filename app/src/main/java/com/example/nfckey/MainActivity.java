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
    private NfcAdapter nfcAdapter;
    private PendingIntent pendingIntent;
    private IntentFilter[] intentFilters;
    private String[][] techLists;
    private TextView tvStatus, tvUid, tvTagInfo;
    private EditText etPayload;
    private String mode = "NONE", lastUid = "", lastData = "";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        tvStatus = findViewById(R.id.tvStatus);
        tvUid = findViewById(R.id.tvUid);
        tvTagInfo = findViewById(R.id.tvTagInfo);
        etPayload = findViewById(R.id.etPayload);
        nfcAdapter = NfcAdapter.getDefaultAdapter(this);

        Intent i = new Intent(this, getClass()).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        pendingIntent = PendingIntent.getActivity(this, 0, i, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_MUTABLE);
        IntentFilter ndef = new IntentFilter(NfcAdapter.ACTION_NDEF_DISCOVERED);
        try { ndef.addDataType("*/*"); } catch (IntentFilter.MalformedMimeTypeException e) { throw new RuntimeException(e); }
        intentFilters = new IntentFilter[]{ndef, new IntentFilter(NfcAdapter.ACTION_TAG_DISCOVERED)};
        techLists = new String[][]{new String[]{Ndef.class.getName()}, new String[]{NdefFormatable.class.getName()}};

        findViewById(R.id.btnWriteText).setOnClickListener(v -> {
            if (etPayload.getText().toString().trim().isEmpty()) { toast("Въведи текст"); return; }
            mode = "TEXT"; tvStatus.setText("Доближи таг за запис на текст");
        });
        findViewById(R.id.btnWriteUrl).setOnClickListener(v -> {
            if (etPayload.getText().toString().trim().isEmpty()) { toast("Въведи URL"); return; }
            mode = "URL"; tvStatus.setText("Доближи таг за запис на URL");
        });
        findViewById(R.id.btnCopyUid).setOnClickListener(v -> copy("UID", lastUid));
        findViewById(R.id.btnCopyData).setOnClickListener(v -> copy("NDEF", lastData));
        findViewById(R.id.btnClear).setOnClickListener(v -> {
            etPayload.setText(""); tvUid.setText("UID: -"); tvTagInfo.setText("NDEF: -");
            lastUid = ""; lastData = ""; mode = "NONE"; tvStatus.setText("Изчистено");
        });

        if (getIntent() != null && getIntent().getParcelableExtra(NfcAdapter.EXTRA_TAG) != null) handleTag(getIntent());
    }

    @Override protected void onResume() { super.onResume(); if (nfcAdapter != null) nfcAdapter.enableForegroundDispatch(this, pendingIntent, intentFilters, techLists); }
    @Override protected void onPause() { super.onPause(); if (nfcAdapter != null) nfcAdapter.disableForegroundDispatch(this); }
    @Override protected void onNewIntent(Intent intent) { super.onNewIntent(intent); setIntent(intent); handleTag(intent); }

    private void handleTag(Intent intent) {
        Tag tag = intent.getParcelableExtra(NfcAdapter.EXTRA_TAG);
        if (tag == null) return;
        lastUid = toHex(tag.getId());
        tvUid.setText("UID: " + lastUid);
        tvTagInfo.setText("Tech: " + Arrays.toString(tag.getTechList()));
        String val = etPayload.getText().toString().trim();

        if ("TEXT".equals(mode) && !val.isEmpty()) {
            writeTag(tag, new NdefMessage(new NdefRecord[]{NdefRecord.createTextRecord("bg", val)}));
            mode = "NONE"; return;
        }
        if ("URL".equals(mode) && !val.isEmpty()) {
            if (!val.startsWith("http://") && !val.startsWith("https://")) val = "https://" + val;
            writeTag(tag, new NdefMessage(new NdefRecord[]{NdefRecord.createUri(val)}));
            mode = "NONE"; return;
        }
        readTag(tag);
    }

    private void readTag(Tag tag) {
        Ndef ndef = Ndef.get(tag);
        if (ndef == null) { tvStatus.setText("Прочетен UID (без NDEF)"); return; }
        try {
            ndef.connect();
            NdefMessage msg = ndef.getCachedNdefMessage();
            if (msg == null) msg = ndef.getNdefMessage();
            StringBuilder sb = new StringBuilder();
            if (msg != null) {
                for (NdefRecord r : msg.getRecords()) sb.append(decode(r)).append("\n");
            }
            lastData = sb.toString().trim();
            tvTagInfo.setText("NDEF (" + ndef.getType() + ", " + ndef.getMaxSize() + "B):\n" + lastData);
            if (!lastData.isEmpty()) etPayload.setText(lastData);
            tvStatus.setText("Прочетено успешно");
        } catch (Exception e) {
            tvStatus.setText("Грешка четене: " + e.getMessage());
        } finally {
            try { ndef.close(); } catch (IOException ignored) {}
        }
    }

    private String decode(NdefRecord r) {
        byte[] p = r.getPayload();
        if (p == null || p.length == 0) return "";
        if (r.getTnf() == NdefRecord.TNF_WELL_KNOWN && Arrays.equals(r.getType(), NdefRecord.RTD_TEXT)) {
            int l = p[0] & 0x3F;
            if (p.length > 1 + l) return new String(p, 1 + l, p.length - 1 - l, StandardCharsets.UTF_8);
        }
        if (r.getTnf() == NdefRecord.TNF_WELL_KNOWN && Arrays.equals(r.getType(), NdefRecord.RTD_URI) && r.toUri() != null) {
            return r.toUri().toString();
        }
        return new String(p, StandardCharsets.UTF_8);
    }

    private void writeTag(Tag tag, NdefMessage msg) {
        try {
            Ndef ndef = Ndef.get(tag);
            if (ndef != null) {
                ndef.connect();
                if (!ndef.isWritable()) { tvStatus.setText("Тагът е само за четене"); ndef.close(); return; }
                if (ndef.getMaxSize() < msg.toByteArray().length) { tvStatus.setText("Малка памет на тага"); ndef.close(); return; }
                ndef.writeNdefMessage(msg); ndef.close();
                lastData = etPayload.getText().toString().trim();
                tvStatus.setText("Записано успешно!"); return;
            }
            NdefFormatable fmt = NdefFormatable.get(tag);
            if (fmt != null) {
                fmt.connect(); fmt.format(msg); fmt.close();
                lastData = etPayload.getText().toString().trim();
                tvStatus.setText("Форматирано и записано!"); return;
            }
            tvStatus.setText("Не поддържа NDEF");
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

    private String toHex(byte[] b) {
        if (b == null) return "";
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format("%02X:", x));
        if (sb.length() > 0) sb.setLength(sb.length() - 1);
        return sb.toString();
    }
}

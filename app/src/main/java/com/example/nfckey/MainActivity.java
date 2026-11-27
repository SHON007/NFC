package com.example.nfckey;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.Intent;
import android.nfc.NfcAdapter;
import android.nfc.Tag;
import android.nfc.tech.MifareClassic;
import android.os.Bundle;
import android.widget.ScrollView;
import android.widget.TextView;
import java.io.IOException;

public class MainActivity extends Activity {
    private NfcAdapter nfcAdapter;
    private TextView output;
    private static final byte[] DEFAULT_KEY = MifareClassic.KEY_DEFAULT;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        output = new TextView(this);
        output.setTextIsSelectable(true);
        ScrollView scroll = new ScrollView(this);
        scroll.addView(output);
        setContentView(scroll);
        nfcAdapter = NfcAdapter.getDefaultAdapter(this);
        if (nfcAdapter == null) {
            output.setText("Това устройство няма NFC.");
        } else {
            output.setText("Долепи NFC карта до телефона...");
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (nfcAdapter != null) {
            PendingIntent pendingIntent = PendingIntent.getActivity(
                this, 0, new Intent(this, getClass())
                    .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_MUTABLE);
            nfcAdapter.enableForegroundDispatch(this, pendingIntent, null, null);
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (nfcAdapter != null) {
            nfcAdapter.disableForegroundDispatch(this);
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        Tag tag = intent.getParcelableExtra(NfcAdapter.EXTRA_TAG);
        if (tag != null) readTag(tag);
    }

    private void readTag(Tag tag) {
        MifareClassic mifare = MifareClassic.get(tag);
        if (mifare == null) {
            output.setText("Не е MIFARE Classic карта");
            return;
        }
        StringBuilder sb = new StringBuilder();
        try {
            mifare.connect();
            int sectorCount = mifare.getSectorCount();
            for (int sector = 0; sector < sectorCount; sector++) {
                boolean auth = mifare.authenticateSectorWithKeyA(sector, DEFAULT_KEY);
                if (!auth) {
                    sb.append("Сектор ").append(sector).append(": няма достъп\n");
                    continue;
                }
                int firstBlock = mifare.sectorToBlock(sector);
                int blockCount = mifare.getBlockCountInSector(sector);
                for (int b = 0; b < blockCount; b++) {
                    byte[] data = mifare.readBlock(firstBlock + b);
                    sb.append("S").append(sector).append(" B").append(b)
                      .append(": ").append(bytesToHex(data)).append("\n");
                }
            }
            mifare.close();
        } catch (IOException e) {
            sb.append("Грешка: ").append(e.getMessage());
        }
        output.setText(sb.toString());
    }

    private String bytesToHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder();
        for (byte b : bytes) sb.append(String.format("%02X ", b));
        return sb.toString();
    }
}

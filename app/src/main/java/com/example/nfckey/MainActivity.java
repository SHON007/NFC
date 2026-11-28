package com.example.nfckey;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.Intent;
import android.nfc.NfcAdapter;
import android.nfc.Tag;
import android.nfc.tech.MifareClassic;
import android.nfc.tech.NfcA;
import android.os.Bundle;
import android.widget.ScrollView;
import android.widget.TextView;
import java.io.IOException;

public class MainActivity extends Activity {
    private NfcAdapter nfcAdapter;
    private TextView output;

    private static final byte[][] KNOWN_KEYS = {
        hex("FFFFFFFFFFFF"),
        hex("A0A1A2A3A4A5"),
        hex("D3F7D3F7D3F7"),
        hex("000000000000"),
        hex("B0B1B2B3B4B5"),
        hex("4D3A99C351DD"),
        hex("1A982C7E459A"),
        hex("AABBCCDDEEFF"),
        hex("714C5C886E97"),
        hex("587EE5F9350F"),
        hex("A22AE129C013"),
        hex("5C8FF9990DA2"),
        hex("89ECA97F8C2B"),
        hex("DD0577A6AB74"),
        hex("8FD0A4F256E9"),
    };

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
        StringBuilder sb = new StringBuilder();
        sb.append(describeTag(tag));
        sb.append("\n");

        MifareClassic mifare = MifareClassic.get(tag);
        if (mifare == null) {
            sb.append("Не е MIFARE Classic (виж технологиите по-горе).");
            output.setText(sb.toString());
            return;
        }

        try {
            mifare.connect();
            int sectorCount = mifare.getSectorCount();
            for (int sector = 0; sector < sectorCount; sector++) {
                KeyResult result = findWorkingKey(mifare, sector);
                if (result == null) {
                    sb.append("Сектор ").append(sector)
                      .append(": няма достъп (нито един от ").append(KNOWN_KEYS.length)
                      .append(" познати ключа не съвпадна)\n");
                    continue;
                }
                sb.append("Сектор ").append(sector)
                  .append(" [отключен с ").append(result.keyType)
                  .append(" = ").append(bytesToHex(result.key)).append("]\n");

                int firstBlock = mifare.sectorToBlock(sector);
                int blockCount = mifare.getBlockCountInSector(sector);
                for (int b = 0; b < blockCount; b++) {
                    byte[] data = mifare.readBlock(firstBlock + b);
                    sb.append("  B").append(b).append(": ")
                      .append(bytesToHex(data)).append("\n");
                }
            }
            mifare.close();
        } catch (IOException e) {
            sb.append("Грешка: ").append(e.getMessage());
        }
        output.setText(sb.toString());
    }

    private String describeTag(Tag tag) {
        StringBuilder sb = new StringBuilder();
        sb.append("=== Информация за картата ===\n");

        byte[] uid = tag.getId();
        sb.append("UID: ").append(bytesToHex(uid))
          .append(" (").append(uid.length).append(" байта)\n");

        sb.append("Технологии: ");
        String[] techList = tag.getTechList();
        for (String tech : techList) {
            String shortName = tech.substring(tech.lastIndexOf('.') + 1);
            sb.append(shortName).append("  ");
        }
        sb.append("\n");

        NfcA nfcA = NfcA.get(tag);
        if (nfcA != null) {
            byte[] atqa = nfcA.getAtqa();
            short sak = nfcA.getSak();
            sb.append("ATQA: ").append(bytesToHex(atqa)).append("\n");
            sb.append("SAK: 0x").append(String.format("%02X", sak)).append("\n");
            sb.append("Тип чип (по SAK): ").append(guessChipType(sak)).append("\n");
        }

        MifareClassic mifare = MifareClassic.get(tag);
        if (mifare != null) {
            sb.append("MIFARE тип: ").append(mifareTypeName(mifare.getType())).append("\n");
            sb.append("Размер: ").append(mifare.getSize()).append(" байта, ")
              .append(mifare.getSectorCount()).append(" сектора, ")
              .append(mifare.getBlockCount()).append(" блока\n");
        }

        sb.append("=============================\n");
        return sb.toString();
    }

    private String guessChipType(short sak) {
        switch (sak) {
            case 0x08: return "MIFARE Classic 1K";
            case 0x18: return "MIFARE Classic 4K";
            case 0x09: return "MIFARE Mini";
            case 0x00: return "MIFARE Ultralight / NTAG";
            case 0x20: return "MIFARE Plus / DESFire (ISO 14443-4)";
            case 0x28: return "MIFARE Classic 1K (емулация, напр. SmartMX)";
            case 0x38: return "MIFARE Classic 4K (емулация)";
            default:   return "непознат (SAK 0x" + String.format("%02X", sak) + ")";
        }
    }

    private String mifareTypeName(int type) {
        switch (type) {
            case MifareClassic.TYPE_CLASSIC: return "Classic";
            case MifareClassic.TYPE_PLUS:    return "Plus";
            case MifareClassic.TYPE_PRO:     return "Pro";
            default:                         return "неизвестен (" + type + ")";
        }
    }

    private KeyResult findWorkingKey(MifareClassic mifare, int sector) {
        for (byte[] key : KNOWN_KEYS) {
            try {
                if (mifare.authenticateSectorWithKeyA(sector, key)) {
                    return new KeyResult(key, "Key A");
                }
            } catch (IOException ignored) {
            }
            try {
                if (mifare.authenticateSectorWithKeyB(sector, key)) {
                    return new KeyResult(key, "Key B");
                }
            } catch (IOException ignored) {
            }
        }
        return null;
    }

    private static class KeyResult {
        final byte[] key;
        final String keyType;
        KeyResult(byte[] key, String keyType) {
            this.key = key;
            this.keyType = keyType;
        }
    }

    private void writeBlock(Tag tag, int sector, int blockIndex, byte[] newData) {
        MifareClassic mifare = MifareClassic.get(tag);
        try {
            mifare.connect();
            KeyResult result = findWorkingKey(mifare, sector);
            if (result != null) {
                int block = mifare.sectorToBlock(sector) + blockIndex;
                mifare.writeBlock(block, newData);
            }
            mifare.close();
        } catch (IOException e) {
            e.printStackTrace();
        }
    }

    private String bytesToHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder();
        for (byte b : bytes) sb.append(String.format("%02X ", b));
        return sb.toString();
    }

    private static byte[] hex(String s) {
        int len = s.length();
        byte[] data = new byte[len / 2];
        for (int i = 0; i < len; i += 2) {
            data[i / 2] = (byte) ((Character.digit(s.charAt(i), 16) << 4)
                + Character.digit(s.charAt(i + 1), 16));
        }
        return data;
    }
}

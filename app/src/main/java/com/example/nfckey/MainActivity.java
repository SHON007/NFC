package com.example.nfckey;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.PendingIntent;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.graphics.Color;
import android.net.Uri;
import android.nfc.NfcAdapter;
import android.nfc.Tag;
import android.nfc.tech.MifareClassic;
import android.nfc.tech.NfcA;
import android.os.Bundle;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

public class MainActivity extends Activity {

    private static final int REQUEST_EXPORT_DUMP = 1001;
    private static final int REQUEST_IMPORT_DUMP = 1002;

    private NfcAdapter nfcAdapter;
    private LinearLayout rootLayout;

    private Tag currentTag;
    private String cardInfoText = "";
    private String specialMessage = "Долепи NFC карта до телефона...";
    private List<SectorInfo> sectorInfos = new ArrayList<>();
    private JSONObject importedDump = null;
    private boolean showOnlyUnlocked = false;

    private volatile boolean busy = false;
    private volatile boolean operationCancelled = false;
    private String busyLabel = "";
    private int busyDone = 0;
    private int busyTotal = 0;
    private int busyDetail = 0;

    private boolean cloneArmed = false;
    private List<SectorInfo> cloneSource = null;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        KeyDictionary.load(this);

        ScrollView scroll = new ScrollView(this);
        rootLayout = new LinearLayout(this);
        rootLayout.setOrientation(LinearLayout.VERTICAL);
        rootLayout.setPadding(24, 24, 24, 24);
        scroll.addView(rootLayout);
        setContentView(scroll);

        nfcAdapter = NfcAdapter.getDefaultAdapter(this);
        if (nfcAdapter == null) {
            specialMessage = "Това устройство няма NFC.";
        } else {
            specialMessage = "Долепи NFC карта до телефона...\n\nРечник: "
                + KeyDictionary.standardKeyCount() + " стандартни ключа.";
        }
        renderScreen();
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
        if (tag == null) return;

        if (busy) {
            Toast.makeText(this, "Вече тече операция — изчакай или спри.", Toast.LENGTH_SHORT).show();
            return;
        }
        if (cloneArmed) {
            cloneArmed = false;
            startClone(tag);
        } else {
            startScan(tag);
        }
    }

    private void startScan(Tag tag) {
        currentTag = tag;
        specialMessage = null;
        cardInfoText = describeTag(tag);
        sectorInfos = new ArrayList<>();

        MifareClassic mifare = MifareClassic.get(tag);
        if (mifare == null) {
            specialMessage = "Не е MIFARE Classic (виж технологиите по-горе).";
            renderScreen();
            return;
        }

        operationCancelled = false;
        busy = true;
        busyLabel = "Сканиране";
        busyDone = 0;
        busyDetail = 0;
        renderScreen();

        new Thread(() -> runScan(mifare)).start();
    }

    private void runScan(MifareClassic mifare) {
        List<SectorInfo> collected = new ArrayList<>();
        int sectorCount;
        try {
            mifare.connect();
            sectorCount = mifare.getSectorCount();
            busyTotal = sectorCount;

            for (int sector = 0; sector < sectorCount; sector++) {
                if (operationCancelled) break;

                SectorInfo info = new SectorInfo(sector);
                KeyAttempt attempt = tryAllKeysCancelable(mifare, sector);
                if (attempt != null) {
                    info.unlocked = true;
                    info.key = attempt.key;
                    info.keyType = attempt.keyType;
                    try {
                        info.blocks = readSectorBlocks(mifare, sector);
                    } catch (IOException e) {
                        info.unlocked = false;
                    }
                }
                collected.add(info);

                final List<SectorInfo> snapshot = new ArrayList<>(collected);
                final int doneNow = sector + 1;
                runOnUiThread(() -> {
                    sectorInfos = snapshot;
                    busyDone = doneNow;
                    busyDetail = 0;
                    renderScreen();
                });
            }

            for (int sector = collected.size(); sector < sectorCount; sector++) {
                SectorInfo info = new SectorInfo(sector);
                info.scanned = false;
                collected.add(info);
            }
            mifare.close();
        } catch (IOException e) {
            final String msg = e.getMessage();
            runOnUiThread(() -> Toast.makeText(this,
                "Връзката с картата прекъсна: " + msg + " — резултатите дотук са запазени.",
                Toast.LENGTH_LONG).show());
        }

        final List<SectorInfo> finalList = collected;
        runOnUiThread(() -> {
            sectorInfos = finalList;
            busy = false;
            renderScreen();
        });
    }

    private byte[][] readSectorBlocks(MifareClassic mifare, int sector) throws IOException {
        int firstBlock = mifare.sectorToBlock(sector);
        int blockCount = mifare.getBlockCountInSector(sector);
        byte[][] blocks = new byte[blockCount][];
        for (int b = 0; b < blockCount; b++) {
            blocks[b] = mifare.readBlock(firstBlock + b);
        }
        return blocks;
    }

    private static class KeyAttempt {
        byte[] key;
        String keyType;
        KeyAttempt(byte[] key, String keyType) {
            this.key = key;
            this.keyType = keyType;
        }
    }

    private KeyAttempt tryAllKeysCancelable(MifareClassic mifare, int sector) {
        int attempts = 0;
        for (byte[] key : KeyDictionary.allKeysInOrder()) {
            if (operationCancelled) return null;
            attempts++;
            if (attempts % 40 == 0) {
                final int a = attempts;
                runOnUiThread(() -> { busyDetail = a; renderScreen(); });
            }
            try {
                if (mifare.authenticateSectorWithKeyA(sector, key)) {
                    return new KeyAttempt(key, "Key A");
                }
            } catch (IOException ignored) { }
            if (operationCancelled) return null;
            try {
                if (mifare.authenticateSectorWithKeyB(sector, key)) {
                    return new KeyAttempt(key, "Key B");
                }
            } catch (IOException ignored) { }
        }
        return null;
    }

    private boolean hasAnyUnlockedSector() {
        for (SectorInfo info : sectorInfos) {
            if (info.unlocked) return true;
        }
        return false;
    }

    private void armClone() {
        if (!hasAnyUnlockedSector()) {
            Toast.makeText(this, "Няма отключени сектори за клониране", Toast.LENGTH_SHORT).show();
            return;
        }
        new AlertDialog.Builder(this)
            .setTitle("Клониране на карта")
            .setMessage("Ще запишеш данните на тази карта върху следващата карта, "
                + "която допреш. Използвай само собствена празна/презаписваема карта — "
                + "записът е необратим. Продължаваш ли?")
            .setNegativeButton("Отказ", null)
            .setPositiveButton("Да, готов съм", (d, w) -> {
                cloneSource = new ArrayList<>();
                for (SectorInfo info : sectorInfos) {
                    if (info.unlocked) cloneSource.add(info);
                }
                cloneArmed = true;
                Toast.makeText(this, "Сега допри НОВАТА (празна) карта до телефона", Toast.LENGTH_LONG).show();
            })
            .show();
    }

    private void startClone(Tag tag) {
        MifareClassic mifare = MifareClassic.get(tag);
        if (mifare == null) {
            Toast.makeText(this, "Новата карта не е MIFARE Classic", Toast.LENGTH_SHORT).show();
            return;
        }
        operationCancelled = false;
        busy = true;
        busyLabel = "Клониране";
        busyDone = 0;
        busyTotal = cloneSource.size();
        renderScreen();

        new Thread(() -> runClone(mifare)).start();
    }

    private void runClone(MifareClassic mifare) {
        int written = 0;
        int failed = 0;
        try {
            mifare.connect();
            for (SectorInfo src : cloneSource) {
                if (operationCancelled) break;

                boolean auth = false;
                try {
                    auth = mifare.authenticateSectorWithKeyA(src.sector, KeyDictionary.hexToBytes("FFFFFFFFFFFF"));
                } catch (IOException ignored) { }
                if (!auth) {
                    try {
                        auth = "Key B".equals(src.keyType)
                            ? mifare.authenticateSectorWithKeyB(src.sector, src.key)
                            : mifare.authenticateSectorWithKeyA(src.sector, src.key);
                    } catch (IOException ignored) { }
                }
                if (!auth) {
                    failed++;
                    continue;
                }

                int firstBlock = mifare.sectorToBlock(src.sector);
                for (int b = 0; b < src.blocks.length; b++) {
                    if (src.sector == 0 && b == 0) continue;
                    try {
                        mifare.writeBlock(firstBlock + b, src.blocks[b]);
                    } catch (IOException ignored) { }
                }
                written++;
                final int w = written;
                runOnUiThread(() -> { busyDone = w; renderScreen(); });
            }
            mifare.close();
        } catch (IOException e) {
            final String msg = e.getMessage();
            runOnUiThread(() -> Toast.makeText(this, "Грешка при клониране: " + msg, Toast.LENGTH_LONG).show());
        }

        final int w = written, f = failed;
        runOnUiThread(() -> {
            busy = false;
            Toast.makeText(this, "Клониране завършено: " + w + " сектора записани, "
                + f + " неуспешни.", Toast.LENGTH_LONG).show();
            renderScreen();
        });
    }

    private String describeTag(Tag tag) {
        StringBuilder sb = new StringBuilder();
        sb.append("=== Информация за картата ===\n");

        byte[] uid = tag.getId();
        sb.append("UID: ").append(KeyDictionary.bytesToHex(uid))
          .append(" (").append(uid.length).append(" байта)\n");

        sb.append("Технологии: ");
        for (String tech : tag.getTechList()) {
            sb.append(tech.substring(tech.lastIndexOf('.') + 1)).append("  ");
        }
        sb.append("\n");

        NfcA nfcA = NfcA.get(tag);
        if (nfcA != null) {
            sb.append("ATQA: ").append(KeyDictionary.bytesToHex(nfcA.getAtqa())).append("\n");
            short sak = nfcA.getSak();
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
        sb.append("=============================");
        return sb.toString();
    }

    private String guessChipType(short sak) {
        switch (sak) {
            case 0x08: return "MIFARE Classic 1K";
            case 0x18: return "MIFARE Classic 4K";
            case 0x09: return "MIFARE Mini";
            case 0x00: return "MIFARE Ultralight / NTAG";
            case 0x20: return "MIFARE Plus / DESFire (ISO 14443-4)";
            case 0x28: return "MIFARE Classic 1K (емулация)";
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

    private void renderScreen() {
        rootLayout.removeAllViews();

        TextView header = new TextView(this);
        header.setText(cardInfoText);
        header.setTextIsSelectable(true);
        rootLayout.addView(header);

        if (specialMessage != null) {
            TextView msg = new TextView(this);
            msg.setText(specialMessage);
            rootLayout.addView(msg);
            return;
        }

        addSpacing();
        if (busy) {
            TextView status = new TextView(this);
            String detail = busyDetail > 0 ? " (опит " + busyDetail + ")" : "";
            status.setText(busyLabel + "... " + busyDone + "/" + busyTotal + detail
                + "\nДръж картата неподвижно на гърба на телефона.");
            rootLayout.addView(status);
            addToolButton("Спри", v -> operationCancelled = true);
        } else {
            addToolButton("Копирай UID", v -> copyUidToClipboard());
            addToolButton("Въведи ключ ръчно...", v -> showManualKeyDialog(-1));
            addToolButton("Копирай целия dump (текст)", v -> copyFullDumpText());
            addToolButton("Експортирай dump...", v -> exportDump());
            addToolButton("Импортирай dump...", v -> importDump());
            addToolButton(showOnlyUnlocked ? "Покажи всички сектори" : "Покажи само отключените",
                v -> { showOnlyUnlocked = !showOnlyUnlocked; renderScreen(); });
            if (importedDump != null) {
                addToolButton("Сравни с импортиран dump", v -> compareWithImported());
            }
            if (hasAnyUnlockedSector()) {
                addToolButton("Клонирай тази карта върху нова...", v -> armClone());
            }
        }

        addSpacing();
        TextView sectorsLabel = new TextView(this);
        sectorsLabel.setText("Сектори:");
        rootLayout.addView(sectorsLabel);

        for (SectorInfo info : sectorInfos) {
            if (showOnlyUnlocked && !info.unlocked) continue;
            Button b = new Button(this);
            if (!info.scanned) {
                b.setText("Сектор " + info.sector + "  —  ⏸ не е сканиран");
            } else if (info.unlocked) {
                b.setText("Сектор " + info.sector + "  —  ✓ отключен (" + info.keyType + ")");
            } else {
                b.setText("Сектор " + info.sector + "  —  ✗ заключен");
            }
            b.setOnClickListener(v -> {
                if (!info.scanned) {
                    Toast.makeText(this, "Този сектор не е сканиран (сканирането е спряно рано)", Toast.LENGTH_SHORT).show();
                } else {
                    showSectorDialog(info);
                }
            });
            rootLayout.addView(b);
        }
    }

    private void addSpacing() {
        View spacer = new View(this);
        spacer.setMinimumHeight(24);
        rootLayout.addView(spacer);
    }

    private void addToolButton(String label, View.OnClickListener listener) {
        Button b = new Button(this);
        b.setText(label);
        b.setOnClickListener(listener);
        rootLayout.addView(b);
    }

    private void showSectorDialog(SectorInfo info) {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(32, 16, 32, 16);

        TextView content = new TextView(this);
        content.setTextIsSelectable(true);
        if (info.unlocked) {
            StringBuilder sb = new StringBuilder();
            sb.append("Ключ: ").append(info.keyType).append(" = ")
              .append(KeyDictionary.bytesToHex(info.key)).append("\n\n");
            for (int b = 0; b < info.blocks.length; b++) {
                sb.append("Блок ").append(b).append(": ")
                  .append(KeyDictionary.bytesToHex(info.blocks[b])).append("\n");
            }
            content.setText(sb.toString());
        } else {
            content.setText("Секторът е заключен — нито един от " + KeyDictionary.standardKeyCount()
                + " стандартни ключа (плюс ръчно въведените) не съвпадна.");
        }
        layout.addView(content);

        AlertDialog.Builder builder = new AlertDialog.Builder(this)
            .setTitle("Сектор " + info.sector)
            .setView(layout)
            .setNegativeButton("Затвори", null)
            .setNeutralButton("Ръчен ключ за този сектор",
                (dialog, which) -> showManualKeyDialog(info.sector));
        if (info.unlocked) {
            builder.setPositiveButton("Запиши блок...",
                (dialog, which) -> showWriteBlockDialog(info));
        }
        builder.show();
    }

    private void showManualKeyDialog(int presetSector) {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(32, 16, 32, 16);

        TextView sectorLabel = new TextView(this);
        sectorLabel.setText("Номер на сектор (0.." + (sectorInfos.size() - 1) + "):");
        layout.addView(sectorLabel);

        EditText sectorInput = new EditText(this);
        sectorInput.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        if (presetSector >= 0) sectorInput.setText(String.valueOf(presetSector));
        layout.addView(sectorInput);

        TextView keyLabel = new TextView(this);
        keyLabel.setText("Ключ (12 hex символа, напр. FFFFFFFFFFFF):");
        layout.addView(keyLabel);

        EditText keyInput = new EditText(this);
        layout.addView(keyInput);

        AlertDialog dialog = new AlertDialog.Builder(this)
            .setTitle("Ръчно въвеждане на ключ")
            .setView(layout)
            .setNegativeButton("Отказ", null)
            .setPositiveButton("Пробвай като Key A", null)
            .setNeutralButton("Пробвай като Key B", null)
            .create();
        dialog.show();

        dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener(v ->
            attemptManualKey(dialog, sectorInput, keyInput, true));
        dialog.getButton(DialogInterface.BUTTON_NEUTRAL).setOnClickListener(v ->
            attemptManualKey(dialog, sectorInput, keyInput, false));
    }

    private void attemptManualKey(AlertDialog dialog, EditText sectorInput, EditText keyInput, boolean asKeyA) {
        String sectorStr = sectorInput.getText().toString().trim();
        String keyStr = keyInput.getText().toString().trim().toUpperCase();

        int sector;
        try {
            sector = Integer.parseInt(sectorStr);
        } catch (NumberFormatException e) {
            Toast.makeText(this, "Невалиден номер на сектор", Toast.LENGTH_SHORT).show();
            return;
        }
        if (sector < 0 || sector >= sectorInfos.size()) {
            Toast.makeText(this, "Секторът трябва да е между 0 и " + (sectorInfos.size() - 1), Toast.LENGTH_SHORT).show();
            return;
        }
        if (!keyStr.matches("[0-9A-F]{12}")) {
            Toast.makeText(this, "Ключът трябва да е точно 12 hex символа", Toast.LENGTH_SHORT).show();
            return;
        }
        if (currentTag == null) {
            Toast.makeText(this, "Долепи картата отново преди да опиташ ключ", Toast.LENGTH_SHORT).show();
            return;
        }

        byte[] key = KeyDictionary.hexToBytes(keyStr);
        MifareClassic mifare = MifareClassic.get(currentTag);
        if (mifare == null) {
            Toast.makeText(this, "Картата вече не е достъпна — долепи я пак", Toast.LENGTH_SHORT).show();
            return;
        }

        try {
            mifare.connect();
            boolean ok = asKeyA
                ? mifare.authenticateSectorWithKeyA(sector, key)
                : mifare.authenticateSectorWithKeyB(sector, key);
            if (ok) {
                SectorInfo info = sectorInfos.get(sector);
                info.unlocked = true;
                info.key = key;
                info.keyType = asKeyA ? "Key A" : "Key B";
                info.blocks = readSectorBlocks(mifare, sector);
                KeyDictionary.addManualKey(key);
                mifare.close();
                Toast.makeText(this, "Успех! Секторът е отключен.", Toast.LENGTH_SHORT).show();
                dialog.dismiss();
                renderScreen();
            } else {
                mifare.close();
                Toast.makeText(this, "Ключът не съвпадна за този сектор", Toast.LENGTH_SHORT).show();
            }
        } catch (IOException e) {
            Toast.makeText(this, "Грешка: " + e.getMessage() + " — долепи картата по-близо", Toast.LENGTH_SHORT).show();
        }
    }

    private void showWriteBlockDialog(SectorInfo info) {
        int blockCount = info.blocks.length;
        int trailerIndex = blockCount - 1;

        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(32, 16, 32, 16);

        TextView warn = new TextView(this);
        warn.setText("Внимание: грешен запис може трайно да повреди картата.\n"
            + "Блок " + trailerIndex + " (последният в сектора) съдържа ключовете "
            + "и правата за достъп — грешка там може да заключи сектора завинаги.");
        warn.setTextColor(Color.RED);
        layout.addView(warn);

        TextView blockLabel = new TextView(this);
        blockLabel.setText("Номер на блок в сектора (0.." + trailerIndex + "):");
        layout.addView(blockLabel);

        EditText blockInput = new EditText(this);
        blockInput.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        layout.addView(blockInput);

        TextView dataLabel = new TextView(this);
        dataLabel.setText("Нови данни (32 hex символа = 16 байта):");
        layout.addView(dataLabel);

        EditText dataInput = new EditText(this);
        layout.addView(dataInput);

        new AlertDialog.Builder(this)
            .setTitle("Запис в сектор " + info.sector)
            .setView(layout)
            .setNegativeButton("Отказ", null)
            .setPositiveButton("Запиши", (d, which) ->
                confirmAndWriteBlock(info, blockInput.getText().toString().trim(),
                    dataInput.getText().toString().trim().toUpperCase(), trailerIndex))
            .show();
    }

    private void confirmAndWriteBlock(SectorInfo info, String blockStr, String dataStr, int trailerIndex) {
        int blockIndex;
        try {
            blockIndex = Integer.parseInt(blockStr);
        } catch (NumberFormatException e) {
            Toast.makeText(this, "Невалиден номер на блок", Toast.LENGTH_SHORT).show();
            return;
        }
        if (blockIndex < 0 || blockIndex > trailerIndex) {
            Toast.makeText(this, "Блокът трябва да е между 0 и " + trailerIndex, Toast.LENGTH_SHORT).show();
            return;
        }
        if (!dataStr.matches("[0-9A-F]{32}")) {
            Toast.makeText(this, "Данните трябва да са точно 32 hex символа (16 байта)", Toast.LENGTH_SHORT).show();
            return;
        }

        String question = blockIndex == trailerIndex
            ? "Това е TRAILER блокът — съдържа ключовете и правата за достъп. Грешка тук може да заключи сектора ЗАВИНАГИ. Сигурен ли си?"
            : "Ще презапишеш блок " + blockIndex + " в сектор " + info.sector + ". Продължаваш ли?";

        new AlertDialog.Builder(this)
            .setTitle("Потвърждение")
            .setMessage(question)
            .setNegativeButton("Отказ", null)
            .setPositiveButton("Да, презапиши", (d, which) ->
                performWrite(info, blockIndex, KeyDictionary.hexToBytes(dataStr)))
            .show();
    }

    private void performWrite(SectorInfo info, int blockIndex, byte[] data) {
        if (currentTag == null) {
            Toast.makeText(this, "Долепи картата отново", Toast.LENGTH_SHORT).show();
            return;
        }
        MifareClassic mifare = MifareClassic.get(currentTag);
        if (mifare == null) {
            Toast.makeText(this, "Картата вече не е достъпна", Toast.LENGTH_SHORT).show();
            return;
        }
        try {
            mifare.connect();
            boolean auth = "Key A".equals(info.keyType)
                ? mifare.authenticateSectorWithKeyA(info.sector, info.key)
                : mifare.authenticateSectorWithKeyB(info.sector, info.key);
            if (!auth) {
                mifare.close();
                Toast.makeText(this, "Автентикацията отпадна — долепи картата по-близо и опитай пак", Toast.LENGTH_SHORT).show();
                return;
            }
            int absoluteBlock = mifare.sectorToBlock(info.sector) + blockIndex;
            mifare.writeBlock(absoluteBlock, data);
            info.blocks = readSectorBlocks(mifare, info.sector);
            mifare.close();
            Toast.makeText(this, "Записано успешно.", Toast.LENGTH_SHORT).show();
            renderScreen();
        } catch (IOException e) {
            Toast.makeText(this, "Грешка при запис: " + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private void copyUidToClipboard() {
        if (currentTag == null) {
            Toast.makeText(this, "Няма сканирана карта", Toast.LENGTH_SHORT).show();
            return;
        }
        String uidHex = KeyDictionary.bytesToHex(currentTag.getId());
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        cm.setPrimaryClip(ClipData.newPlainText("NFC UID", uidHex));
        Toast.makeText(this, "UID копиран: " + uidHex, Toast.LENGTH_SHORT).show();
    }

    private void copyFullDumpText() {
        if (currentTag == null || sectorInfos.isEmpty()) {
            Toast.makeText(this, "Няма сканирана карта", Toast.LENGTH_SHORT).show();
            return;
        }
        StringBuilder sb = new StringBuilder();
        sb.append(cardInfoText).append("\n\n");
        for (SectorInfo info : sectorInfos) {
            if (!info.unlocked) {
                sb.append("Сектор ").append(info.sector).append(": заключен\n");
                continue;
            }
            sb.append("Сектор ").append(info.sector).append(" [").append(info.keyType)
              .append(" = ").append(KeyDictionary.bytesToHex(info.key)).append("]\n");
            for (int b = 0; b < info.blocks.length; b++) {
                sb.append("  B").append(b).append(": ")
                  .append(KeyDictionary.bytesToHex(info.blocks[b])).append("\n");
            }
        }
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        cm.setPrimaryClip(ClipData.newPlainText("NFC dump", sb.toString()));
        Toast.makeText(this, "Целият dump е копиран в клипборда", Toast.LENGTH_SHORT).show();
    }

    private void exportDump() {
        if (currentTag == null || sectorInfos.isEmpty()) {
            Toast.makeText(this, "Няма сканирана карта за експорт", Toast.LENGTH_SHORT).show();
            return;
        }
        String uidHex = KeyDictionary.bytesToHex(currentTag.getId());
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("application/json");
        intent.putExtra(Intent.EXTRA_TITLE, "nfc_dump_" + uidHex + ".json");
        startActivityForResult(intent, REQUEST_EXPORT_DUMP);
    }

    private JSONObject buildDumpJson() throws JSONException {
        JSONObject root = new JSONObject();
        root.put("uid", KeyDictionary.bytesToHex(currentTag.getId()));

        NfcA nfcA = NfcA.get(currentTag);
        if (nfcA != null) {
            root.put("atqa", KeyDictionary.bytesToHex(nfcA.getAtqa()));
            root.put("sak", String.format("%02X", nfcA.getSak()));
        }

        JSONArray sectorsJson = new JSONArray();
        for (SectorInfo info : sectorInfos) {
            JSONObject sJson = new JSONObject();
            sJson.put("sector", info.sector);
            sJson.put("unlocked", info.unlocked);
            if (info.unlocked) {
                sJson.put("key", KeyDictionary.bytesToHex(info.key));
                sJson.put("keyType", info.keyType);
                JSONArray blocksJson = new JSONArray();
                for (byte[] block : info.blocks) {
                    blocksJson.put(KeyDictionary.bytesToHex(block));
                }
                sJson.put("blocks", blocksJson);
            }
            sectorsJson.put(sJson);
        }
        root.put("sectors", sectorsJson);
        return root;
    }

    private void importDump() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        startActivityForResult(intent, REQUEST_IMPORT_DUMP);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != Activity.RESULT_OK || data == null || data.getData() == null) return;
        Uri uri = data.getData();

        if (requestCode == REQUEST_EXPORT_DUMP) {
            try (OutputStream os = getContentResolver().openOutputStream(uri)) {
                JSONObject json = buildDumpJson();
                os.write(json.toString(2).getBytes(StandardCharsets.UTF_8));
                Toast.makeText(this, "Dump-ът е запазен успешно.", Toast.LENGTH_SHORT).show();
            } catch (IOException | JSONException e) {
                Toast.makeText(this, "Грешка при запазване: " + e.getMessage(), Toast.LENGTH_LONG).show();
            }
        } else if (requestCode == REQUEST_IMPORT_DUMP) {
            try (InputStream is = getContentResolver().openInputStream(uri)) {
                BufferedReader reader = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8));
                StringBuilder sb = new StringBuilder();
                String line;
                while ((line = reader.readLine()) != null) sb.append(line);
                importedDump = new JSONObject(sb.toString());
                String importedUid = importedDump.optString("uid", "?");
                Toast.makeText(this, "Dump импортиран (UID: " + importedUid + ")", Toast.LENGTH_SHORT).show();
                renderScreen();
            } catch (IOException | JSONException e) {
                Toast.makeText(this, "Грешка при импорт: " + e.getMessage(), Toast.LENGTH_LONG).show();
            }
        }
    }

    private void compareWithImported() {
        if (importedDump == null) {
            Toast.makeText(this, "Няма импортиран dump", Toast.LENGTH_SHORT).show();
            return;
        }
        if (currentTag == null || sectorInfos.isEmpty()) {
            Toast.makeText(this, "Долепи карта за текущо сравнение", Toast.LENGTH_SHORT).show();
            return;
        }

        StringBuilder sb = new StringBuilder();
        String importedUid = importedDump.optString("uid", "?");
        String currentUid = KeyDictionary.bytesToHex(currentTag.getId());
        sb.append("Импортиран UID: ").append(importedUid).append("\n");
        sb.append("Текущ UID: ").append(currentUid).append("\n");
        if (!importedUid.equals(currentUid)) {
            sb.append("⚠ Различни карти — сравнението може да не е смислено.\n");
        }
        sb.append("\n");

        try {
            JSONArray importedSectors = importedDump.optJSONArray("sectors");
            if (importedSectors == null) {
                sb.append("Импортираният файл няма данни за сектори.");
            } else {
                for (int i = 0; i < importedSectors.length(); i++) {
                    JSONObject impSector = importedSectors.getJSONObject(i);
                    int sectorNum = impSector.getInt("sector");
                    boolean impUnlocked = impSector.optBoolean("unlocked", false);

                    if (sectorNum >= sectorInfos.size()) continue;
                    SectorInfo current = sectorInfos.get(sectorNum);

                    if (!impUnlocked && !current.unlocked) continue;
                    if (impUnlocked != current.unlocked) {
                        sb.append("Сектор ").append(sectorNum).append(": статус се промени (")
                          .append(impUnlocked ? "беше отключен" : "беше заключен").append(" → ")
                          .append(current.unlocked ? "сега отключен" : "сега заключен").append(")\n");
                        continue;
                    }
                    if (!impUnlocked) continue;

                    JSONArray impBlocks = impSector.getJSONArray("blocks");
                    boolean anyDiff = false;
                    for (int b = 0; b < impBlocks.length() && b < current.blocks.length; b++) {
                        String impHex = impBlocks.getString(b);
                        String curHex = KeyDictionary.bytesToHex(current.blocks[b]);
                        if (!impHex.equals(curHex)) {
                            sb.append("Сектор ").append(sectorNum).append(" Блок ").append(b)
                              .append(": ").append(impHex).append(" → ").append(curHex).append("\n");
                            anyDiff = true;
                        }
                    }
                    if (!anyDiff) {
                        sb.append("Сектор ").append(sectorNum).append(": няма промяна\n");
                    }
                }
            }
        } catch (JSONException e) {
            sb.append("Грешка при разчитане на dump-а: ").append(e.getMessage());
        }

        TextView tv = new TextView(this);
        tv.setText(sb.toString());
        tv.setTextIsSelectable(true);
        tv.setPadding(32, 16, 32, 16);
        new AlertDialog.Builder(this)
            .setTitle("Сравнение с импортиран dump")
            .setView(tv)
            .setPositiveButton("Затвори", null)
            .show();
    }
}

package com.example.nfckey;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.PendingIntent;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.net.Uri;
import android.nfc.FormatException;
import android.nfc.NdefMessage;
import android.nfc.NdefRecord;
import android.nfc.NfcAdapter;
import android.nfc.Tag;
import android.nfc.tech.MifareClassic;
import android.nfc.tech.MifareUltralight;
import android.nfc.tech.Ndef;
import android.nfc.tech.NdefFormatable;
import android.nfc.tech.NfcA;
import android.os.Bundle;
import android.view.View;
import android.view.ViewGroup;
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
import java.util.Arrays;
import java.util.List;

public class MainActivity extends Activity {

    private static final int REQUEST_EXPORT_DUMP = 1001;
    private static final int REQUEST_IMPORT_DUMP = 1002;
    private static final int SCAN_TIMEOUT_MS = 150;

    private enum Tab { READ, WRITE, OTHER, TASKS }

    private NfcAdapter nfcAdapter;
    private LinearLayout tabBarRow;
    private LinearLayout tabContent;
    private Tab activeTab = Tab.READ;

    private SharedPreferences prefs;

    private Tag currentTag;
    private String cardInfoText = "";
    private String specialMessage = "Долепи NFC карта до телефона...";
    private List<SectorInfo> sectorInfos = new ArrayList<>();
    private String otherCardDumpText = null;
    private JSONObject importedDump = null;
    private boolean showOnlyUnlocked = false;

    private volatile boolean busy = false;
    private volatile boolean operationCancelled = false;
    private String busyLabel = "";
    private int busyDone = 0;
    private int busyTotal = 0;
    private int busyDetail = 0;
    private TextView busyStatusView;

    private interface PendingAction {
        String armMessage();
        void execute(Tag tag);
    }
    private PendingAction pendingAction = null;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences("nfckey_prefs", MODE_PRIVATE);

        LinearLayout outer = new LinearLayout(this);
        outer.setOrientation(LinearLayout.VERTICAL);

        tabBarRow = new LinearLayout(this);
        tabBarRow.setOrientation(LinearLayout.HORIZONTAL);
        outer.addView(tabBarRow);

        ScrollView scroll = new ScrollView(this);
        tabContent = new LinearLayout(this);
        tabContent.setOrientation(LinearLayout.VERTICAL);
        tabContent.setPadding(24, 24, 24, 24);
        scroll.addView(tabContent);
        outer.addView(scroll, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        setContentView(outer);

        KeyDictionary.load(this);
        nfcAdapter = NfcAdapter.getDefaultAdapter(this);
        if (nfcAdapter == null) {
            specialMessage = "Това устройство няма NFC.";
        } else {
            specialMessage = "Долепи NFC карта до телефона...\n\nРечник: "
                + KeyDictionary.standardKeyCount() + " стандартни ключа.";
        }

        buildTabBar();
        renderActiveTab();

        if (!prefs.getBoolean("disclaimer_accepted", false)) {
            showDisclaimer();
        }
    }

    private void showDisclaimer() {
        new AlertDialog.Builder(this)
            .setTitle("Отговорна употреба")
            .setMessage("Това приложение чете, анализира и записва NFC карти (MIFARE Classic, "
                + "Ultralight/NTAG и други). Използвай го само върху карти, които притежаваш, "
                + "или за които имаш изрично разрешение от собственика им. Използването му "
                + "върху чужди карти без съгласие може да е незаконно и носи наказателна "
                + "отговорност в повечето държави.\n\n"
                + "Натискайки \"Разбирам и приемам\", потвърждаваш, че ще го ползваш отговорно.")
            .setCancelable(false)
            .setPositiveButton("Разбирам и приемам", (d, w) ->
                prefs.edit().putBoolean("disclaimer_accepted", true).apply())
            .setNegativeButton("Отказ (затвори)", (d, w) -> finish())
            .show();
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
        if (pendingAction != null) {
            PendingAction action = pendingAction;
            pendingAction = null;
            action.execute(tag);
        } else if (activeTab == Tab.READ) {
            startScan(tag);
        } else {
            Toast.makeText(this, "Избери действие в този таб, после допри картата отново.", Toast.LENGTH_SHORT).show();
        }
    }

    private void arm(PendingAction action) {
        pendingAction = action;
        Toast.makeText(this, action.armMessage(), Toast.LENGTH_LONG).show();
    }

    private void showBusyOnReadTab(String label, int total) {
        activeTab = Tab.READ;
        buildTabBar();
        busy = true;
        operationCancelled = false;
        busyLabel = label;
        busyDone = 0;
        busyTotal = total;
        busyDetail = 0;
        renderReadPanel();
    }

    private void refreshReadPanelIfActive() {
        if (activeTab == Tab.READ) renderReadPanel();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);

        if (resultCode != Activity.RESULT_OK || data == null || data.getData() == null) return;
        Uri uri = data.getData();

        if (requestCode == REQUEST_EXPORT_DUMP) {
            try (OutputStream os = getContentResolver().openOutputStream(uri)) {
                if (os == null) throw new IOException("Неуспешен поток за запис");
                JSONObject json = buildDumpJson();
                os.write(json.toString(2).getBytes(StandardCharsets.UTF_8));
                Toast.makeText(this, "Dump-ът е запазен успешно.", Toast.LENGTH_SHORT).show();
            } catch (IOException | JSONException e) {
                Toast.makeText(this, "Грешка при запазване: " + e.getMessage(), Toast.LENGTH_LONG).show();
            }
        } else if (requestCode == REQUEST_IMPORT_DUMP) {
            try (InputStream is = getContentResolver().openInputStream(uri)) {
                if (is == null) throw new IOException("Неуспешен поток за четене");
                BufferedReader reader = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8));
                StringBuilder sb = new StringBuilder();
                String line;
                while ((line = reader.readLine()) != null) sb.append(line);
                importedDump = new JSONObject(sb.toString());
                String importedUid = importedDump.optString("uid", "?");
                Toast.makeText(this, "Dump импортиран (UID: " + importedUid + ")", Toast.LENGTH_SHORT).show();
                refreshReadPanelIfActive();
            } catch (IOException | JSONException e) {
                Toast.makeText(this, "Грешка при импорт: " + e.getMessage(), Toast.LENGTH_LONG).show();
            }
        }
    }

    private void buildTabBar() {
        tabBarRow.removeAllViews();
        addTabButton("ЧЕТЕНЕ", Tab.READ);
        addTabButton("ЗАПИС", Tab.WRITE);
        addTabButton("ДРУГИ", Tab.OTHER);
        addTabButton("ЗАДАЧИ", Tab.TASKS);
        addAboutButton();
    }

    private void addTabButton(String label, Tab t) {
        Button b = new Button(this);
        b.setText((activeTab == t ? "▶ " : "") + label);
        b.setOnClickListener(v -> {
            activeTab = t;
            buildTabBar();
            renderActiveTab();
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        tabBarRow.addView(b, lp);
    }

    private void addAboutButton() {
        Button b = new Button(this);
        b.setText("ⓘ");
        b.setOnClickListener(v -> showAboutDialog());
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tabBarRow.addView(b, lp);
    }

    private void showAboutDialog() {
        String versionName = "?";
        try {
            PackageInfo info = getPackageManager().getPackageInfo(getPackageName(), 0);
            versionName = info.versionName;
        } catch (PackageManager.NameNotFoundException ignored) { }

        String message = "NFC Key Tool  v" + versionName + "\n\n"
            + "Инструмент за четене, анализ и редактиране на NFC карти: MIFARE Classic "
            + "(речник от " + KeyDictionary.standardKeyCount() + " познати ключа), "
            + "MIFARE Ultralight/NTAG, и обикновени NDEF тагове.\n\n"
            + "Ръчно въвеждане на ключ, запис на блокове, NDEF четене/запис, "
            + "експорт/импорт на dump, клониране върху нова карта.\n\n"
            + "Направено за лична употреба върху собствени карти.\n\n"
            + "Използването върху карти без разрешение на собственика им може да е незаконно. "
            + "Приложението не изпраща данни извън устройството.";

        new AlertDialog.Builder(this)
            .setTitle("Относно")
            .setMessage(message)
            .setPositiveButton("Затвори", null)
            .show();
    }

    private void renderActiveTab() {
        tabContent.removeAllViews();
        switch (activeTab) {
            case READ:  renderReadPanel();  break;
            case WRITE: renderWritePanel(); break;
            case OTHER: renderOtherPanel(); break;
            case TASKS: renderTasksPanel(); break;
        }
    }

    private void addSpacing(LinearLayout container) {
        View spacer = new View(this);
        spacer.setMinimumHeight(24);
        container.addView(spacer);
    }

    private void addToolButton(LinearLayout container, String label, View.OnClickListener listener) {
        Button b = new Button(this);
        b.setText(label);
        b.setOnClickListener(listener);
        container.addView(b);
    }

    private void startScan(Tag tag) {
        currentTag = tag;
        specialMessage = null;
        cardInfoText = describeTag(tag);
        sectorInfos = new ArrayList<>();
        otherCardDumpText = null;

        MifareClassic mifare = MifareClassic.get(tag);
        if (mifare != null) {
            showBusyOnReadTab("Сканиране", 0);
            new Thread(() -> runScan(mifare)).start();
            return;
        }

        MifareUltralight ultralight = MifareUltralight.get(tag);
        if (ultralight != null) {
            showBusyOnReadTab("Четене на Ultralight/NTAG", 0);
            new Thread(() -> runUltralightRead(ultralight)).start();
            return;
        }

        Ndef ndef = Ndef.get(tag);
        if (ndef != null) {
            showBusyOnReadTab("Четене на NDEF", 1);
            new Thread(() -> runNdefRead(ndef)).start();
            return;
        }

        specialMessage = "Непознат тип таг — виж технологиите по-горе. "
            + "Можеш да опиташ \"Разширени NFC команди\" в таб ДРУГИ.";
        refreshReadPanelIfActive();
    }

    private void runUltralightRead(MifareUltralight ultralight) {
        List<byte[]> pages = new ArrayList<>();
        try {
            ultralight.connect();
            int page = 0;
            while (page < 256) {
                if (operationCancelled) break;
                byte[] four;
                try {
                    four = ultralight.readPages(page);
                } catch (IOException e) {
                    break;
                }
                for (int i = 0; i < 4; i++) {
                    pages.add(Arrays.copyOfRange(four, i * 4, i * 4 + 4));
                }
                page += 4;
                final int donePages = page;
                runOnUiThread(() -> { busyDone = donePages; busyTotal = donePages; refreshReadPanelIfActive(); });
            }
        } catch (IOException e) {
            final String msg = e.getMessage();
            runOnUiThread(() -> Toast.makeText(this, "Грешка: " + msg, Toast.LENGTH_LONG).show());
        } finally {
            try { ultralight.close(); } catch (IOException ignored) { }
        }

        StringBuilder dump = new StringBuilder();
        dump.append("Общо страници: ").append(pages.size()).append(" (по 4 байта всяка)\n\n");
        for (int i = 0; i < pages.size(); i++) {
            dump.append("Стр. ").append(i).append(": ").append(KeyDictionary.bytesToHex(pages.get(i))).append("\n");
        }
        final String dumpText = dump.toString();
        runOnUiThread(() -> {
            otherCardDumpText = dumpText;
            busy = false;
            refreshReadPanelIfActive();
        });
    }

    private void runNdefRead(Ndef ndef) {
        StringBuilder sb = new StringBuilder();
        try {
            ndef.connect();
            NdefMessage msg = ndef.getNdefMessage();
            if (msg == null) {
                sb.append("Тагът е NDEF, но няма записано съобщение.");
            } else {
                for (NdefRecord r : msg.getRecords()) {
                    sb.append(decodeNdefRecord(r)).append("\n");
                }
            }
        } catch (Exception e) {
            sb.append("Грешка при четене: ").append(e.getMessage());
        } finally {
            try { ndef.close(); } catch (IOException ignored) { }
        }
        final String text = sb.toString();
        runOnUiThread(() -> {
            otherCardDumpText = text;
            busy = false;
            refreshReadPanelIfActive();
        });
    }

    private String decodeNdefRecord(NdefRecord r) {
        try {
            if (r.getTnf() == NdefRecord.TNF_WELL_KNOWN && Arrays.equals(r.getType(), NdefRecord.RTD_TEXT)) {
                byte[] payload = r.getPayload();
                int langLength = payload[0] & 0x3F;
                String text = new String(payload, 1 + langLength, payload.length - 1 - langLength, StandardCharsets.UTF_8);
                return "Текст: " + text;
            }
            if (r.getTnf() == NdefRecord.TNF_WELL_KNOWN && Arrays.equals(r.getType(), NdefRecord.RTD_URI)) {
                Uri uri = r.toUri();
                return "URL: " + (uri != null ? uri.toString() : "?");
            }
            Uri uri2 = r.toUri();
            if (uri2 != null) return "URI: " + uri2.toString();
        } catch (Exception ignored) { }
        return "Суров запис: TNF=" + r.getTnf() + " данни=" + KeyDictionary.bytesToHex(r.getPayload());
    }

    private void copyOtherDumpText() {
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        cm.setPrimaryClip(ClipData.newPlainText("NFC dump", cardInfoText + "\n\n"
            + (otherCardDumpText == null ? "" : otherCardDumpText)));
        Toast.makeText(this, "Копирано в клипборда", Toast.LENGTH_SHORT).show();
    }

    private void runScan(MifareClassic mifare) {
        List<SectorInfo> collected = new ArrayList<>();
        int sectorCount = 0;
        try {
            mifare.connect();
            sectorCount = mifare.getSectorCount();
            final int totalSectors = sectorCount;
            runOnUiThread(() -> { busyTotal = totalSectors; refreshReadPanelIfActive(); });

            for (int sector = 0; sector < sectorCount; sector++) {
                if (operationCancelled) break;

                SectorInfo info = new SectorInfo(sector);
                KeyAttempt attempt = tryAllKeysCancelable(mifare, sector);
                if (attempt != null) {
                    info.unlocked = true;
                    info.key = attempt.key;
                    info.keyType = attempt.keyType;
                    KeyDictionary.addManualKey(attempt.key);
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
                    refreshReadPanelIfActive();
                });
            }

            for (int sector = collected.size(); sector < sectorCount; sector++) {
                SectorInfo info = new SectorInfo(sector);
                info.scanned = false;
                collected.add(info);
            }
        } catch (IOException e) {
            final String msg = e.getMessage();
            runOnUiThread(() -> Toast.makeText(this,
                "Връзката с картата прекъсна: " + msg + " — резултатите дотук са запазени.",
                Toast.LENGTH_LONG).show());
        } finally {
            try { mifare.close(); } catch (IOException ignored) { }
        }

        final List<SectorInfo> finalList = collected;
        runOnUiThread(() -> {
            sectorInfos = finalList;
            busy = false;
            refreshReadPanelIfActive();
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
            if (attempts % 50 == 0) {
                final int a = attempts;
                runOnUiThread(() -> {
                    busyDetail = a;
                    if (busyStatusView != null) {
                        busyStatusView.setText(busyLabel + "... " + busyDone + "/" + busyTotal
                            + " (опит " + a + ")"
                            + "\nДръж картата неподвижно на гърба на телефона.");
                    }
                });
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
        List<SectorInfo> source = new ArrayList<>();
        for (SectorInfo info : sectorInfos) {
            if (info.unlocked) source.add(info);
        }
        new AlertDialog.Builder(this)
            .setTitle("Клониране на карта")
            .setMessage("Ще запишеш данните на тази карта върху следващата карта, "
                + "която допреш. Използвай само собствена празна/презаписваема карта — "
                + "записът е необратим. Продължаваш ли?")
            .setNegativeButton("Отказ", null)
            .setPositiveButton("Да, готов съм", (d, w) -> arm(new PendingAction() {
                public String armMessage() { return "Сега допри НОВАТА (празна) карта до телефона"; }
                public void execute(Tag tag) { startClone(tag, source); }
            }))
            .show();
    }

    private void startClone(Tag tag, List<SectorInfo> source) {
        MifareClassic mifare = MifareClassic.get(tag);
        if (mifare == null) {
            Toast.makeText(this, "Новата карта не е MIFARE Classic", Toast.LENGTH_SHORT).show();
            return;
        }
        showBusyOnReadTab("Клониране", source.size());
        new Thread(() -> runClone(mifare, source)).start();
    }

    private void runClone(MifareClassic mifare, List<SectorInfo> source) {
        int written = 0;
        int failed = 0;
        try {
            mifare.connect();
            for (SectorInfo src : source) {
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
                int lastIndex = src.blocks.length - 1;
                for (int b = 0; b < src.blocks.length; b++) {
                    if (src.sector == 0 && b == 0) continue;
                    if (b == lastIndex) continue; // пропускаме trailer блока при масово клониране
                    try {
                        mifare.writeBlock(firstBlock + b, src.blocks[b]);
                    } catch (IOException ignored) { }
                }
                written++;
                final int w = written;
                runOnUiThread(() -> { busyDone = w; refreshReadPanelIfActive(); });
            }
        } catch (IOException e) {
            final String msg = e.getMessage();
            runOnUiThread(() -> Toast.makeText(this, "Грешка при клониране: " + msg, Toast.LENGTH_LONG).show());
        } finally {
            try { mifare.close(); } catch (IOException ignored) { }
        }

        final int w = written, f = failed;
        runOnUiThread(() -> {
            busy = false;
            Toast.makeText(this, "Клониране завършено: " + w + " сектора записани, "
                + f + " неуспешни.", Toast.LENGTH_LONG).show();
            refreshReadPanelIfActive();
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

        MifareUltralight ultralight = MifareUltralight.get(tag);
        if (ultralight != null) {
            sb.append("Ultralight тип: ").append(ultralightTypeName(ultralight.getType())).append("\n");
        }
        sb.append("=============================");
        return sb.toString();
    }

    private String ultralightTypeName(int type) {
        switch (type) {
            case MifareUltralight.TYPE_ULTRALIGHT:   return "Ultralight";
            case MifareUltralight.TYPE_ULTRALIGHT_C: return "Ultralight C";
            default:                                 return "неизвестен/NTAG (" + type + ")";
        }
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

    private void renderReadPanel() {
        tabContent.removeAllViews();

        TextView header = new TextView(this);
        header.setText(cardInfoText);
        header.setTextIsSelectable(true);
        tabContent.addView(header);

        if (specialMessage != null) {
            TextView msg = new TextView(this);
            msg.setText(specialMessage);
            tabContent.addView(msg);
            return;
        }

        addSpacing(tabContent);
        if (busy) {
            TextView status = new TextView(this);
            String detail = busyDetail > 0 ? " (опит " + busyDetail + ")" : "";
            status.setText(busyLabel + "... " + busyDone + "/" + busyTotal + detail
                + "\nДръж картата неподвижно на гърба на телефона.");
            tabContent.addView(status);
            busyStatusView = status;
            addToolButton(tabContent, "Спри", v -> operationCancelled = true);
        } else if (otherCardDumpText != null) {
            addToolButton(tabContent, "Копирай UID", v -> copyUidToClipboard());
            addToolButton(tabContent, "Копирай съдържанието (текст)", v -> copyOtherDumpText());
            addSpacing(tabContent);
            TextView dumpView = new TextView(this);
            dumpView.setText(otherCardDumpText);
            dumpView.setTextIsSelectable(true);
            tabContent.addView(dumpView);
            return;
        } else {
            addToolButton(tabContent, "Копирай UID", v -> copyUidToClipboard());
            addToolButton(tabContent, "Въведи ключ ръчно...", v -> showManualKeyDialog(-1));
            addToolButton(tabContent, "Копирай целия dump (текст)", v -> copyFullDumpText());
            addToolButton(tabContent, "Експортирай dump...", v -> exportDump());
            addToolButton(tabContent, "Импортирай dump...", v -> importDump());
            addToolButton(tabContent, showOnlyUnlocked ? "Покажи всички сектори" : "Покажи само отключените",
                v -> { showOnlyUnlocked = !showOnlyUnlocked; refreshReadPanelIfActive(); });
            if (importedDump != null) {
                addToolButton(tabContent, "Сравни с импортиран dump", v -> compareWithImported());
            }
            if (hasAnyUnlockedSector()) {
                addToolButton(tabContent, "Клонирай тази карта върху нова...", v -> armClone());
            }
        }

        addSpacing(tabContent);
        TextView sectorsLabel = new TextView(this);
        sectorsLabel.setText("Сектори:");
        tabContent.addView(sectorsLabel);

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
            tabContent.addView(b);
        }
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

        MifareClassic mifare = MifareClassic.get(currentTag);
        if (mifare == null) {
            Toast.makeText(this, "Картата вече не е достъпна — долепи я пак", Toast.LENGTH_SHORT).show();
            return;
        }

        byte[] key = KeyDictionary.hexToBytes(keyStr);
        new Thread(() -> {
            try {
                mifare.connect();
                boolean ok = asKeyA
                    ? mifare.authenticateSectorWithKeyA(sector, key)
                    : mifare.authenticateSectorWithKeyB(sector, key);
                if (ok) {
                    byte[][] blocks = readSectorBlocks(mifare, sector);
                    KeyDictionary.addManualKey(key);
                    runOnUiThread(() -> {
                        SectorInfo info = sectorInfos.get(sector);
                        info.unlocked = true;
                        info.scanned = true;
                        info.key = key;
                        info.keyType = asKeyA ? "Key A" : "Key B";
                        info.blocks = blocks;
                        Toast.makeText(this, "Успех! Секторът е отключен.", Toast.LENGTH_SHORT).show();
                        dialog.dismiss();
                        refreshReadPanelIfActive();
                    });
                } else {
                    runOnUiThread(() ->
                        Toast.makeText(this, "Ключът не съвпадна за този сектор", Toast.LENGTH_SHORT).show());
                }
            } catch (IOException e) {
                final String msg = e.getMessage();
                runOnUiThread(() ->
                    Toast.makeText(this, "Грешка: " + msg + " — долепи картата по-близо", Toast.LENGTH_SHORT).show());
            } finally {
                try { mifare.close(); } catch (IOException ignored) { }
            }
        }).start();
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
        new Thread(() -> {
            try {
                mifare.connect();
                boolean auth = "Key A".equals(info.keyType)
                    ? mifare.authenticateSectorWithKeyA(info.sector, info.key)
                    : mifare.authenticateSectorWithKeyB(info.sector, info.key);
                if (!auth) {
                    runOnUiThread(() ->
                        Toast.makeText(this, "Автентикацията отпадна — долепи картата по-близо и опитай пак", Toast.LENGTH_SHORT).show());
                    return;
                }
                int absoluteBlock = mifare.sectorToBlock(info.sector) + blockIndex;
                mifare.writeBlock(absoluteBlock, data);
                byte[][] updatedBlocks = readSectorBlocks(mifare, info.sector);
                runOnUiThread(() -> {
                    info.blocks = updatedBlocks;
                    Toast.makeText(this, "Записано успешно.", Toast.LENGTH_SHORT).show();
                    refreshReadPanelIfActive();
                });
            } catch (IOException e) {
                final String msg = e.getMessage();
                runOnUiThread(() ->
                    Toast.makeText(this, "Грешка при запис: " + msg, Toast.LENGTH_LONG).show());
            } finally {
                try { mifare.close(); } catch (IOException ignored) { }
            }
        }).start();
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

    private void renderWritePanel() {
        TextView title = new TextView(this);
        title.setText("Запис на NDEF съдържание върху таг");
        tabContent.addView(title);
        addSpacing(tabContent);

        final boolean[] urlMode = {false};
        TextView modeLabel = new TextView(this);
        modeLabel.setText("Тип съдържание: Текст");
        tabContent.addView(modeLabel);

        LinearLayout modeRow = new LinearLayout(this);
        modeRow.setOrientation(LinearLayout.HORIZONTAL);
        Button textBtn = new Button(this);
        textBtn.setText("Текст");
        Button urlBtn = new Button(this);
        urlBtn.setText("URL");
        textBtn.setOnClickListener(v -> { urlMode[0] = false; modeLabel.setText("Тип съдържание: Текст"); });
        urlBtn.setOnClickListener(v -> { urlMode[0] = true; modeLabel.setText("Тип съдържание: URL"); });
        modeRow.addView(textBtn);
        modeRow.addView(urlBtn);
        tabContent.addView(modeRow);

        addSpacing(tabContent);
        TextView contentLabel = new TextView(this);
        contentLabel.setText("Съдържание (текст или пълен URL, напр. https://...):");
        tabContent.addView(contentLabel);

        EditText contentInput = new EditText(this);
        tabContent.addView(contentInput);

        addSpacing(tabContent);
        addToolButton(tabContent, "Запиши при следващ допир", v -> {
            String content = contentInput.getText().toString().trim();
            if (content.isEmpty()) {
                Toast.makeText(this, "Въведи съдържание първо", Toast.LENGTH_SHORT).show();
                return;
            }
            boolean asUrl = urlMode[0];
            arm(new PendingAction() {
                public String armMessage() {
                    return "Допри тага, за да запишеш " + (asUrl ? "URL" : "текст");
                }
                public void execute(Tag tag) { doWriteNdef(tag, content, asUrl); }
            });
        });
    }

    private NdefRecord createTextRecord(String text, String languageCode) {
        byte[] langBytes = languageCode.getBytes(StandardCharsets.US_ASCII);
        byte[] textBytes = text.getBytes(StandardCharsets.UTF_8);
        byte[] payload = new byte[1 + langBytes.length + textBytes.length];
        payload[0] = (byte) langBytes.length;
        System.arraycopy(langBytes, 0, payload, 1, langBytes.length);
        System.arraycopy(textBytes, 0, payload, 1 + langBytes.length, textBytes.length);
        return new NdefRecord(NdefRecord.TNF_WELL_KNOWN, NdefRecord.RTD_TEXT, new byte[0], payload);
    }

    private void doWriteNdef(Tag tag, String content, boolean asUrl) {
        showBusyOnReadTab("Запис на NDEF", 1);
        new Thread(() -> {
            String result;
            try {
                NdefRecord record = asUrl ? NdefRecord.createUri(content) : createTextRecord(content, "bg");
                NdefMessage message = new NdefMessage(new NdefRecord[]{record});

                Ndef ndef = Ndef.get(tag);
                if (ndef != null) {
                    ndef.connect();
                    if (!ndef.isWritable()) {
                        result = "Тагът е само за четене.";
                    } else if (ndef.getMaxSize() < message.toByteArray().length) {
                        result = "Съобщението е твърде голямо за паметта на тага.";
                    } else {
                        ndef.writeNdefMessage(message);
                        result = "Записано успешно.";
                    }
                    try { ndef.close(); } catch (IOException ignored) { }
                } else {
                    NdefFormatable formatable = NdefFormatable.get(tag);
                    if (formatable != null) {
                        formatable.connect();
                        formatable.format(message);
                        result = "Тагът е форматиран и съдържанието е записано.";
                        try { formatable.close(); } catch (IOException ignored) { }
                    } else {
                        result = "Тагът не поддържа NDEF.";
                    }
                }
            } catch (IOException | FormatException e) {
                result = "Грешка: " + e.getMessage();
            }
            final String msg = result;
            runOnUiThread(() -> {
                busy = false;
                Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
                refreshReadPanelIfActive();
            });
        }).start();
    }

    private void renderOtherPanel() {
        TextView title = new TextView(this);
        title.setText("Допълнителни инструменти");
        tabContent.addView(title);
        addSpacing(tabContent);

        addToolButton(tabContent, "Четене на паметта (отваря таб ЧЕТЕНЕ)", v -> {
            activeTab = Tab.READ;
            buildTabBar();
            renderActiveTab();
        });

        addToolButton(tabContent, "Копиране на етикет (клониране)...", v -> armClone());

        addToolButton(tabContent, "Изтриване на NDEF съдържание...", v ->
            new AlertDialog.Builder(this)
                .setTitle("Изтриване на NDEF съдържание")
                .setMessage("Ще изпразниш NDEF съобщението на следващия допрян таг. "
                    + "MIFARE ключовете на сектора не се засягат. Продължаваш ли?")
                .setNegativeButton("Отказ", null)
                .setPositiveButton("Да", (d, w) -> arm(new PendingAction() {
                    public String armMessage() { return "Допри тага, за да изтриеш NDEF съдържанието"; }
                    public void execute(Tag tag) { doEraseOrFormat(tag, false); }
                }))
                .show());

        addToolButton(tabContent, "Форматиране на паметта...", v ->
            new AlertDialog.Builder(this)
                .setTitle("Форматиране на паметта")
                .setMessage("Ще форматираш следващия допрян таг за NDEF употреба, изтривайки "
                    + "текущото му съдържание. Продължаваш ли?")
                .setNegativeButton("Отказ", null)
                .setPositiveButton("Да", (d, w) -> arm(new PendingAction() {
                    public String armMessage() { return "Допри тага, за да го форматираш"; }
                    public void execute(Tag tag) { doEraseOrFormat(tag, true); }
                }))
                .show());

        addToolButton(tabContent, "Заключване на етикет (read-only)...", v ->
            new AlertDialog.Builder(this)
                .setTitle("⚠ НЕОБРАТИМО заключване")
                .setMessage("Това ще направи следващия допрян таг ПЕРМАНЕНТНО само за четене. "
                    + "Това действие НЕ МОЖЕ да бъде отменено от никое приложение или инструмент, "
                    + "никога. Използвай само ако си напълно сигурен.")
                .setNegativeButton("Отказ", null)
                .setPositiveButton("Разбирам, заключи", (d, w) ->
                    new AlertDialog.Builder(this)
                        .setTitle("Последно потвърждение")
                        .setMessage("Наистина ли искаш перманентно да заключиш следващия допрян таг?")
                        .setNegativeButton("Отказ", null)
                        .setPositiveButton("Да, заключи завинаги", (d2, w2) -> arm(new PendingAction() {
                            public String armMessage() { return "Допри тага, за да го заключиш ЗАВИНАГИ"; }
                            public void execute(Tag tag) { doMakeReadOnly(tag); }
                        }))
                        .show())
                .show());

        addSpacing(tabContent);
        TextView rawTitle = new TextView(this);
        rawTitle.setText("Разширени NFC команди (сурови байтове):");
        tabContent.addView(rawTitle);

        EditText rawInput = new EditText(this);
        rawInput.setHint("напр. 30 00");
        tabContent.addView(rawInput);

        addToolButton(tabContent, "Изпрати при следващ допир", v -> {
            String hex = rawInput.getText().toString().trim().replace(" ", "").toUpperCase();
            if (!hex.matches("([0-9A-F]{2})+")) {
                Toast.makeText(this, "Невалидни hex байтове", Toast.LENGTH_SHORT).show();
                return;
            }
            byte[] cmd = KeyDictionary.hexToBytes(hex);
            new AlertDialog.Builder(this)
                .setTitle("Внимание")
                .setMessage("Изпращането на непознати команди може да промени или повреди тага. "
                    + "Използвай само ако знаеш какво правиш. Продължаваш ли?")
                .setNegativeButton("Отказ", null)
                .setPositiveButton("Да", (d, w) -> arm(new PendingAction() {
                    public String armMessage() { return "Допри тага, за да изпратиш командата"; }
                    public void execute(Tag tag) { doSendRaw(tag, cmd); }
                }))
                .show();
        });
    }

    private void doEraseOrFormat(Tag tag, boolean fullFormat) {
        showBusyOnReadTab(fullFormat ? "Форматиране" : "Изтриване", 1);
        new Thread(() -> {
            String result;
            try {
                NdefRecord empty = new NdefRecord(NdefRecord.TNF_EMPTY, new byte[0], new byte[0], new byte[0]);
                NdefMessage emptyMsg = new NdefMessage(new NdefRecord[]{empty});

                if (fullFormat) {
                    NdefFormatable formatable = NdefFormatable.get(tag);
                    if (formatable != null) {
                        formatable.connect();
                        formatable.format(emptyMsg);
                        result = "Форматирането е успешно.";
                        try { formatable.close(); } catch (IOException ignored) { }
                    } else {
                        Ndef ndef = Ndef.get(tag);
                        if (ndef != null) {
                            ndef.connect();
                            ndef.writeNdefMessage(emptyMsg);
                            result = "Тагът вече е NDEF — съдържанието е изчистено.";
                            try { ndef.close(); } catch (IOException ignored) { }
                        } else {
                            result = "Тагът не поддържа форматиране.";
                        }
                    }
                } else {
                    Ndef ndef = Ndef.get(tag);
                    if (ndef != null) {
                        ndef.connect();
                        ndef.writeNdefMessage(emptyMsg);
                        result = "NDEF съдържанието е изтрито.";
                        try { ndef.close(); } catch (IOException ignored) { }
                    } else {
                        result = "Тагът не е NDEF форматиран — няма какво да се изтрие.";
                    }
                }
            } catch (IOException | FormatException e) {
                result = "Грешка: " + e.getMessage();
            }
            final String msg = result;
            runOnUiThread(() -> {
                busy = false;
                Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
                refreshReadPanelIfActive();
            });
        }).start();
    }

    private void doMakeReadOnly(Tag tag) {
        showBusyOnReadTab("Заключване", 1);
        new Thread(() -> {
            String result;
            try {
                Ndef ndef = Ndef.get(tag);
                if (ndef == null) {
                    result = "Тагът не е NDEF форматиран — не може да се заключи по този начин.";
                } else {
                    ndef.connect();
                    boolean ok = ndef.makeReadOnly();
                    result = ok ? "Тагът е заключен ЗАВИНАГИ (read-only)." : "Заключването не бе успешно.";
                    try { ndef.close(); } catch (IOException ignored) { }
                }
            } catch (IOException e) {
                result = "Грешка: " + e.getMessage();
            }
            final String msg = result;
            runOnUiThread(() -> {
                busy = false;
                Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
                refreshReadPanelIfActive();
            });
        }).start();
    }

    private void doSendRaw(Tag tag, byte[] cmd) {
        showBusyOnReadTab("Изпращане на команда", 1);
        new Thread(() -> {
            String result;
            try {
                NfcA nfcA = NfcA.get(tag);
                if (nfcA == null) {
                    result = "Тагът не поддържа NfcA.";
                } else {
                    nfcA.connect();
                    byte[] response = nfcA.transceive(cmd);
                    result = "Отговор: " + KeyDictionary.bytesToHex(response);
                    try { nfcA.close(); } catch (IOException ignored) { }
                }
            } catch (IOException e) {
                result = "Грешка: " + e.getMessage();
            }
            final String msg = result;
            runOnUiThread(() -> {
                busy = false;
                Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
                refreshReadPanelIfActive();
            });
        }).start();
    }

    // ==================== ТАБ: ЗАДАЧИ ====================

    private void renderTasksPanel() {
        TextView title = new TextView(this);
        title.setText("Бързи задачи — избери действие, после допри картата.\n"
            + "(опростена версия: без постоянна автоматизация на фон за конкретен таг)");
        tabContent.addView(title);
        addSpacing(tabContent);

        addToolButton(tabContent, "Прочети карта", v ->
            arm(new PendingAction() {
                public String armMessage() { return "Допри картата за четене"; }
                public void execute(Tag tag) { startScan(tag); }
            }));

        addToolButton(tabContent, "Клонирай от последен dump...", v -> armClone());

        addToolButton(tabContent, "Форматирай памет...", v ->
            new AlertDialog.Builder(this)
                .setTitle("Форматиране на паметта")
                .setMessage("Ще форматираш следващия допрян таг. Продължаваш ли?")
                .setNegativeButton("Отказ", null)
                .setPositiveButton("Да", (d, w) -> arm(new PendingAction() {
                    public String armMessage() { return "Допри тага, за да го форматираш"; }
                    public void execute(Tag tag) { doEraseOrFormat(tag, true); }
                }))
                .show());
    }
}

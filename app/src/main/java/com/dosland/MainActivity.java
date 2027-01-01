package com.dosland;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.provider.OpenableColumns;
import android.widget.Toast;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.os.Bundle;
import android.util.TypedValue;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;

import com.dosland.emu.DiskImage;
import com.dosland.emu.Fat16Entry;
import com.dosland.emu.Fat16Volume;
import com.dosland.emu.Machine;
import com.dosland.emu.Autoexec;
import com.dosland.emu.MouseDriver;
import com.dosland.emu.DriverFiles;
import com.dosland.emu.NetDriver;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * DOSland: a full-screen terminal running MS-DOS 6.22 on a built-in x86 PC emulator.
 * The emulator runs on its own thread; the screen and the extra-keys bar are native views.
 *
 * Note: this file uses lambdas instead of anonymous inner classes on purpose.
 * The d8 dexer in build-tools 34 crashes on the anonymous classes ("MainActivity$1.class").
 */
public class MainActivity extends Activity implements TerminalListener {

    private static final String FLOPPY_ASSET = "dos/dosland-boot.img";
    private static final String HARD_ASSET = "dos/dosland-c.img";   // C: with MS-DOS 6.22 installed
    private static final String DATA_ASSET = "dos/dosland-d.img";   // D: an empty data disk
    private static final String MOUSE_ASSET = "dos/MOUSE.COM";      // the mouse driver, loaded by AUTOEXEC.BAT
    private static final String XMS_ASSET = "dos/XMSDRV.COM";       // extended memory for DOS (XMS), also from AUTOEXEC.BAT
    private static final String NET_ASSET = "dos/NETDRV.COM";       // the packet driver for the network, also from AUTOEXEC.BAT
    private static final int STEPS_PER_SLICE = 300000;   // instructions per emulator slice
    private static final long DRAW_INTERVAL_MS = 33;      // about 30 screen updates per second

    private TerminalView term;
    private Button ctrlButton;
    private Button altButton;
    private volatile Machine machine;
    private volatile boolean emulating;
    private Thread emuThread;
    private volatile SoundOutput soundOut;
    private volatile boolean resumed;
    private SharedPreferences prefs;

    // Sticky modifiers from the extra-keys bar: apply to the next key only (Termux style).
    private boolean ctrlSticky;
    private boolean altSticky;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        prefs = getSharedPreferences("dosland", MODE_PRIVATE);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.BLACK);

        term = new TerminalView(this);
        term.setListener(this);
        term.setZoom(prefs.getFloat("zoom", 1f));
        root.addView(term, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        root.addView(buildKeyBar(), new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        setContentView(root);

        new Thread(() -> boot(), "dos-boot").start();
    }

    /**
     * Boots MS-DOS from the disks saved in the app's storage. The first time, the disks are
     * copied from the app's assets. Writes go straight to these files, so they are kept.
     */
    private void boot() {
        try {
            File floppyFile = diskFile(FLOPPY_ASSET);
            File hardFile = diskFile(HARD_ASSET);
            File dataFile = diskFile(DATA_ASSET);
            if (!floppyFile.exists() || !hardFile.exists() || !dataFile.exists()) {
                term.setMessage("Preparing the disks...");
            }
            if (!floppyFile.exists()) copyAsset(FLOPPY_ASSET, floppyFile);
            if (!hardFile.exists()) copyAsset(HARD_ASSET, hardFile);
            if (!dataFile.exists()) copyAsset(DATA_ASSET, dataFile);
            DiskImage driverDisk = DiskImage.ofFile(hardFile);
            try {
                MouseDriver.install(driverDisk, readAsset(MOUSE_ASSET));
                NetDriver.install(driverDisk, readAsset(NET_ASSET));
                DriverFiles.install(driverDisk, "XMSDRV.COM", readAsset(XMS_ASSET));
                // Sound Blaster programs find the card through this variable: A220 port, IRQ 5, DMA 1 and 5, SB16.
                Autoexec.ensureLine(driverDisk, "SET BLASTER=A220 I5 D1 H5 T6", "BLASTER=");
            } finally {
                driverDisk.close();
            }
            machine = new Machine(DiskImage.ofFile(floppyFile), DiskImage.ofFile(hardFile),
                    DiskImage.ofFile(dataFile));
            term.setMachine(machine);
            if (soundOut != null) soundOut.stop();
            soundOut = new SoundOutput(machine.sb);
            startSound();
            startEmulation();
        } catch (IOException | RuntimeException e) {
            term.setMessage("Could not start MS-DOS: " + e);
        }
    }

    /**
     * Starts the sound output if the activity is showing. Called from boot and from resume, which
     * can happen in either order, so the output always starts once both have happened. If the
     * device cannot play sound, a message says why.
     */
    private synchronized void startSound() {
        SoundOutput out = soundOut;
        if (out == null || !resumed) return;
        out.start();
        String problem = out.error();
        if (problem != null) toast("No sound: " + problem);
    }

    private File diskFile(String asset) {
        return new File(getFilesDir(), asset.substring(asset.lastIndexOf('/') + 1));
    }

    /** Copies an asset to a file, through a temporary name so a failed copy is not used. */
    private void copyAsset(String asset, File dest) throws IOException {
        File tmp = new File(dest.getPath() + ".part");
        InputStream in = getAssets().open(asset);
        OutputStream out = new FileOutputStream(tmp);
        try {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        } finally {
            out.close();
            in.close();
        }
        if (!tmp.renameTo(dest)) throw new IOException("could not save " + dest);
    }

    /** Deletes the saved disks and boots again from the originals in the app. */
    private void restoreDisks() {
        new Thread(() -> {
            emulating = false;
            Thread t = emuThread;
            if (t != null) {
                try {
                    t.join(2000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
            Machine old = machine;
            machine = null;
            if (old != null) old.close();
            diskFile(FLOPPY_ASSET).delete();
            diskFile(HARD_ASSET).delete();
            diskFile(DATA_ASSET).delete();
            boot();
        }, "dos-restore").start();
    }

    // ---- emulator thread ---------------------------------------------------------

    private synchronized void startEmulation() {
        if (emulating || machine == null) return;
        emulating = true;
        emuThread = new Thread(() -> emulationLoop(), "dos-cpu");
        emuThread.start();
    }

    private void emulationLoop() {
        long lastDraw = 0;
        while (emulating) {
            Machine m = machine;
            if (m == null) {
                sleepQuietly(20);
                continue;
            }
            m.run(STEPS_PER_SLICE);
            if (m.fatalError() != null || m.waitingForInput()) {
                sleepQuietly(4);
            }
            long now = System.currentTimeMillis();
            if (now - lastDraw >= DRAW_INTERVAL_MS) {
                term.postInvalidate();
                lastDraw = now;
            }
        }
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        emulating = false;
        resumed = false;
        if (soundOut != null) soundOut.stop();
        prefs.edit().putFloat("zoom", term.getZoom()).apply();
        Thread t = emuThread;
        if (t != null) {
            try {
                t.join(200);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    // ---- keyboard at startup ----------------------------------------------------

    /** The on-screen keyboard opens once per launch, when the window first has focus (it can't show before that). */
    private boolean keyboardOpenedAtStart;

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus && !keyboardOpenedAtStart) {
            keyboardOpenedAtStart = true;
            // Android ignores a show request made in the same frame as the focus change,
            // so it is posted to run once the terminal view is laid out and focused.
            term.postDelayed(() -> {
                term.requestFocus();
                InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
                if (imm != null) imm.showSoftInput(term, InputMethodManager.SHOW_FORCED);
            }, 300);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        startSound();
        startEmulation();
    }

    @Override
    public void onBackPressed() {
        if (hideKeyboard()) return;   // first Back hides the keyboard, as in Termux
        super.onBackPressed();
    }

    // ---- keyboard input ----------------------------------------------------------

    @Override
    public boolean onKey(KeyEvent event) {
        if (event.getAction() != KeyEvent.ACTION_DOWN) return false;
        pushShiftFlags((event.isShiftPressed() ? 0x03 : 0)
                | (event.isCtrlPressed() ? 0x04 : 0) | (event.isAltPressed() ? 0x08 : 0));
        int[] key = Keys.fromKeyEvent(event);
        if (key == null) return false;
        deliver(key[0], key[1]);
        return true;
    }

    @Override
    public void onCommit(CharSequence text) {
        // A single newline is the Enter key. Longer text is a paste. At the DOS prompt its line
        // breaks become spaces, so the whole paste is one command. In a program editor such as
        // QBasic, line breaks are kept as Enter, because the program needs them.
        // A keyboard may send several letters in one commit. While CTRL or ALT is latched they
        // are typed keys, so the latched modifier still applies to the first of them.
        boolean paste = text.length() > 1 && !ctrlSticky && !altSticky;
        Machine m = machine;
        boolean oneLine = paste && m != null && m.atDosPrompt();
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '\r' && i + 1 < text.length() && text.charAt(i + 1) == '\n') continue;
            if (c == '\r' || c == '\n') {
                if (!paste) deliver(13, KeyCodes.SCAN_ENTER);
                else if (oneLine) deliverPaste(' ', KeyCodes.scanOf(' '));
                else deliverPaste(13, KeyCodes.SCAN_ENTER);
            } else if (c < 0x80) {
                if (paste) deliverPaste(c, KeyCodes.scanOf(c));
                else deliver(c, KeyCodes.scanOf(c));
            }
        }
    }

    @Override
    public void onDeleteBefore(int count) {
        for (int i = 0; i < count; i++) deliver(8, KeyCodes.SCAN_BS);
    }

    @Override
    public void onTap() {
        showKeyboard();
    }

    /** Sends one pasted key to DOS. Pasted keys wait for room in the keyboard buffer instead of being lost. */
    private void deliverPaste(int ascii, int scan) {
        Machine m = machine;
        if (m != null) m.pushPasteKey(ascii, scan);
    }

    /** Sends one key to DOS, applying and clearing the sticky CTRL/ALT state. Every key path uses this. */
    private void deliver(int ascii, int scan) {
        Machine m = machine;
        if (m == null) return;
        boolean ctrl = ctrlSticky;
        boolean alt = altSticky;
        if (ctrl || alt) {
            ctrlSticky = false;
            altSticky = false;
            runOnUiThread(this::refreshModifierButtons);
        }
        int[] key = KeyCodes.withModifiers(ascii, scan, ctrl, alt);
        m.pushKey(key[0], key[1]);
    }

    /** Tells DOS which Ctrl, Alt and Shift keys are held (INT 16h shift status). */
    private void pushShiftFlags(int extra) {
        Machine m = machine;
        if (m != null) m.setShiftFlags(extra | (ctrlSticky ? 0x04 : 0) | (altSticky ? 0x08 : 0));
    }

    private byte[] readAsset(String asset) throws IOException {
        return readAll(getAssets().open(asset));
    }

    private void refreshModifierButtons() {
        pushShiftFlags(0);
        ctrlButton.setBackgroundColor(ctrlSticky ? 0xFFE6E6E6 : 0xFF1F1F1F);
        ctrlButton.setTextColor(ctrlSticky ? Color.BLACK : 0xFFD8D8D8);
        altButton.setBackgroundColor(altSticky ? 0xFFE6E6E6 : 0xFF1F1F1F);
        altButton.setTextColor(altSticky ? Color.BLACK : 0xFFD8D8D8);
    }

    // ---- soft keyboard -----------------------------------------------------------

    private void showKeyboard() {
        term.requestFocus();
        InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
        if (imm != null) imm.showSoftInput(term, InputMethodManager.SHOW_IMPLICIT);
    }

    private boolean hideKeyboard() {
        InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
        if (imm != null && imm.isActive(term)) {
            imm.hideSoftInputFromWindow(term.getWindowToken(), 0);
            return true;
        }
        return false;
    }

    private void toggleKeyboard() {
        if (!hideKeyboard()) showKeyboard();
    }

    // ---- key bar: Termux's extra-keys layout, plus MS-DOS keys and commands ----

    /** MS-DOS keys that phone keyboards lack: function keys, Ins/Del, Ctrl+C, reboot. */
    private static final String[] DOS_KEYS = {
        "F1", "F2", "F3", "F4", "F5", "F6", "F7", "F8", "F9", "F10",
        "INS", "DEL", "BRK", "REBOOT", "RESTORE", "FILES",
    };

    private View buildKeyBar() {
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.VERTICAL);
        bar.setBackgroundColor(0xFF0D0D0D);

        // Termux's two rows of equal-width keys.
        LinearLayout row1 = gridRow(bar);
        gridKey(row1, "ESC", press(27, KeyCodes.SCAN_ESC));
        gridKey(row1, "/", press('/', KeyCodes.scanOf('/')));
        gridKey(row1, "\\", press('\\', KeyCodes.scanOf('\\')));
        gridKey(row1, "-", press('-', KeyCodes.scanOf('-')));
        gridKey(row1, "HOME", press(0, KeyCodes.SCAN_HOME));
        gridKey(row1, "↑", press(0, KeyCodes.SCAN_UP));
        gridKey(row1, "END", press(0, KeyCodes.SCAN_END));
        gridKey(row1, "PGUP", press(0, KeyCodes.SCAN_PGUP));

        LinearLayout row2 = gridRow(bar);
        gridKey(row2, "TAB", press(9, KeyCodes.SCAN_TAB));
        ctrlButton = gridKey(row2, "CTRL", () -> {
            ctrlSticky = !ctrlSticky;
            refreshModifierButtons();
        });
        altButton = gridKey(row2, "ALT", () -> {
            altSticky = !altSticky;
            refreshModifierButtons();
        });
        gridKey(row2, "←", press(0, KeyCodes.SCAN_LEFT));
        gridKey(row2, "↓", press(0, KeyCodes.SCAN_DOWN));
        gridKey(row2, "→", press(0, KeyCodes.SCAN_RIGHT));
        gridKey(row2, "PGDN", press(0, KeyCodes.SCAN_PGDN));
        gridKey(row2, "⌨", () -> toggleKeyboard());

        // MS-DOS keys, scrolling sideways.
        LinearLayout dosRow = scrollRow(bar);
        for (String label : DOS_KEYS) {
            addKey(dosRow, label, dosKeyAction(label));
        }
        return bar;
    }

    private Runnable dosKeyAction(String label) {
        switch (label) {
            case "INS": return press(0, KeyCodes.SCAN_INS);
            case "DEL": return press(0, KeyCodes.SCAN_DEL);
            case "BRK": return press(3, KeyCodes.letterScan('c'));   // Ctrl+C
            case "REBOOT": return () -> {                       // Ctrl+Alt+Del: cold boot
                Machine m = machine;
                if (m != null) m.reset();
            };
            case "RESTORE": return () -> restoreDisks();
            case "FILES": return () -> showFilesMenu();
            default:
                // F1..F10
                int n = Integer.parseInt(label.substring(1));
                return press(0, KeyCodes.fnScan(n));
        }
    }

    private LinearLayout gridRow(LinearLayout bar) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(dp(2), dp(2), dp(2), 0);
        bar.addView(row, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return row;
    }

    private LinearLayout scrollRow(LinearLayout bar) {
        HorizontalScrollView scroll = new HorizontalScrollView(this);
        scroll.setHorizontalScrollBarEnabled(false);
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(dp(2), dp(2), dp(2), 0);
        scroll.addView(row);
        bar.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return row;
    }

    /** A key that shares its row equally with the others (Termux's grid). */
    private Button gridKey(LinearLayout row, String label, Runnable action) {
        Button b = styleKey(label, action);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setPadding(0, 0, 0, 0);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(38), 1f);
        lp.setMargins(dp(1), dp(1), dp(1), dp(1));
        row.addView(b, lp);
        return b;
    }

    private Runnable press(final int ascii, final int scan) {
        return () -> deliver(ascii, scan);
    }

    private Button addKey(LinearLayout row, String label, final Runnable action) {
        Button b = styleKey(label, action);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(38));
        lp.setMargins(dp(2), 0, dp(2), 0);
        row.addView(b, lp);
        return b;
    }

    private Button styleKey(String label, final Runnable action) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextColor(0xFFD8D8D8);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        b.setMinWidth(dp(40));
        b.setMinimumWidth(dp(40));
        b.setPadding(dp(8), 0, dp(8), 0);
        b.setBackgroundColor(0xFF1F1F1F);
        b.setFocusable(false);
        b.setFocusableInTouchMode(false);
        b.setContentDescription(describe(label));
        b.setOnClickListener(v -> action.run());
        return b;
    }

    // ---- files: import, export, backup and restore -------------------------------

    private static final int REQ_IMPORT = 1;
    private static final int REQ_EXPORT = 2;
    private static final int REQ_BACKUP = 3;
    private static final int REQ_RESTORE = 4;
    private static final int MODE_IMPORT = 0;
    private static final int MODE_EXPORT = 1;
    /** Drive names and the disk file behind each one: index 0 is C:, 1 is D:. */
    private static final String[] DRIVE_NAMES = {"C:", "D:"};
    private static final String[] DRIVE_ASSETS = {HARD_ASSET, DATA_ASSET};

    private int pendingMode;      // MODE_IMPORT or MODE_EXPORT, while the user chooses
    private int pendingDrive;     // index into DRIVE_NAMES
    /** Import: the folder to copy into ("" is the root). Export: the file to copy out. */
    private String pendingPath;

    private void showFilesMenu() {
        String[] items = {
            "Import a file into C: or D:",
            "Export a file from C: or D:",
            "Back up the C: disk",
            "Restore C: from a backup",
        };
        new AlertDialog.Builder(this)
                .setTitle("Files")
                .setItems(items, (dialog, which) -> {
                    switch (which) {
                        case 0: pendingMode = MODE_IMPORT; chooseDrive(); break;
                        case 1: pendingMode = MODE_EXPORT; chooseDrive(); break;
                        case 2: createDocument(REQ_BACKUP, "dosland-backup.img"); break;
                        default: openDocument(REQ_RESTORE); break;
                    }
                })
                .show();
    }

    private void chooseDrive() {
        new AlertDialog.Builder(this)
                .setTitle("Which disk?")
                .setItems(DRIVE_NAMES, (dialog, which) -> {
                    pendingDrive = which;
                    if (pendingMode == MODE_IMPORT) chooseFolder(which);
                    else chooseFile(which);
                })
                .show();
    }

    private void openDocument(int request) {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        startActivityForResult(i, request);
    }

    private void createDocument(int request, String suggestedName) {
        Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("application/octet-stream");
        i.putExtra(Intent.EXTRA_TITLE, suggestedName);
        startActivityForResult(i, request);
    }

    /** Lists the folders of a drive (up to three levels deep) and asks which one to import into. */
    private void chooseFolder(int drive) {
        new Thread(() -> {
            java.util.List<String> dirs;
            try {
                dirs = listDirectories(drive);
            } catch (IOException e) {
                toast("Cannot read " + DRIVE_NAMES[drive] + " " + e.getMessage());
                return;
            }
            final java.util.List<String> folders = dirs;
            final String[] labels = new String[folders.size()];
            for (int i = 0; i < labels.length; i++) {
                labels[i] = DRIVE_NAMES[drive] + "\\" + folders.get(i);
            }
            runOnUiThread(() -> new AlertDialog.Builder(this)
                    .setTitle("Import into which folder?")
                    .setItems(labels, (dialog, which) -> {
                        pendingPath = folders.get(which);
                        openDocument(REQ_IMPORT);
                    })
                    .show());
        }, "dos-files").start();
    }

    /** Lists every file on a drive (up to three folders deep) and asks which one to export. */
    private void chooseFile(int drive) {
        new Thread(() -> {
            final java.util.List<String> paths = new java.util.ArrayList<>();
            final java.util.List<String> labels = new java.util.ArrayList<>();
            DiskImage d = null;
            try {
                d = DiskImage.ofFile(diskFile(DRIVE_ASSETS[drive]));
                Fat16Volume v = Fat16Volume.open(d);
                for (String dir : v.directories(3)) {
                    for (Fat16Entry entry : v.list(dir)) {
                        if (entry.directory) continue;
                        String path = dir.isEmpty() ? entry.name : dir + "\\" + entry.name;
                        paths.add(path);
                        labels.add(DRIVE_NAMES[drive] + "\\" + path + "  (" + entry.size + " bytes)");
                    }
                }
            } catch (IOException e) {
                toast("Cannot read " + DRIVE_NAMES[drive] + " " + e.getMessage());
                return;
            } finally {
                if (d != null) d.close();
            }
            runOnUiThread(() -> new AlertDialog.Builder(this)
                    .setTitle("Export which file?")
                    .setItems(labels.toArray(new String[0]), (dialog, which) -> {
                        pendingPath = paths.get(which);
                        String name = pendingPath.substring(pendingPath.lastIndexOf('\\') + 1);
                        createDocument(REQ_EXPORT, name);
                    })
                    .show());
        }, "dos-files").start();
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (result != RESULT_OK || data == null || data.getData() == null) return;
        Uri uri = data.getData();
        new Thread(() -> {
            switch (request) {
                case REQ_IMPORT: importFile(uri); break;
                case REQ_EXPORT: exportFile(uri); break;
                case REQ_BACKUP: backupDisk(uri); break;
                case REQ_RESTORE: restoreFrom(uri); break;
                default: break;
            }
        }, "dos-files").start();
    }

    /** Folders of a drive, root first. Reads the disk while the emulator is paused. */
    private java.util.List<String> listDirectories(int drive) throws IOException {
        DiskImage d = DiskImage.ofFile(diskFile(DRIVE_ASSETS[drive]));
        try {
            return Fat16Volume.open(d).directories(3);
        } finally {
            d.close();
        }
    }

    /** Copies a file from the phone into the chosen folder, then restarts DOS so it sees it. */
    private void importFile(Uri uri) {
        pauseEmulation();
        DiskImage d = null;
        try {
            String dosName = Fat16Volume.suggestDosName(displayName(uri));
            byte[] data = readAll(getContentResolver().openInputStream(uri));
            d = DiskImage.ofFile(diskFile(DRIVE_ASSETS[pendingDrive]));
            Fat16Volume.open(d).write(pendingPath, dosName, data);
            Machine m = machine;
            if (m != null) m.reset();          // DOS reloads the disk, so it sees the new file
            toast("Copied " + dosName + " to " + DRIVE_NAMES[pendingDrive] + "\\" + pendingPath
                    + ". DOS restarted.");
        } catch (IOException e) {
            toast("Import failed: " + e.getMessage());
        } finally {
            if (d != null) d.close();
            startEmulation();
        }
    }

    /** Copies a file from C: or D: to the phone. */
    private void exportFile(Uri uri) {
        pauseEmulation();
        DiskImage d = null;
        try {
            d = DiskImage.ofFile(diskFile(DRIVE_ASSETS[pendingDrive]));
            byte[] data = Fat16Volume.open(d).read(pendingPath);
            OutputStream out = getContentResolver().openOutputStream(uri);
            try {
                out.write(data);
            } finally {
                out.close();
            }
            toast("Exported " + DRIVE_NAMES[pendingDrive] + "\\" + pendingPath);
        } catch (IOException e) {
            toast("Export failed: " + e.getMessage());
        } finally {
            if (d != null) d.close();
            startEmulation();
        }
    }

    /** Saves the C: disk to a file the user chooses. The emulator is paused while copying. */
    private void backupDisk(Uri uri) {
        pauseEmulation();
        try {
            copyFile(diskFile(HARD_ASSET), getContentResolver().openOutputStream(uri));
            toast("Backup saved.");
        } catch (IOException e) {
            toast("Backup failed: " + e.getMessage());
        } finally {
            startEmulation();
        }
    }

    /**
     * Replaces the C: disk with a backup. The backup is checked first: it must be a FAT16
     * disk, or the current disk is kept.
     */
    private void restoreFrom(Uri uri) {
        pauseEmulation();
        File hard = diskFile(HARD_ASSET);
        File tmp = new File(hard.getPath() + ".part");
        DiskImage check = null;
        try {
            copyFile(tmp, getContentResolver().openInputStream(uri));
            check = DiskImage.ofFile(tmp);
            Fat16Volume.open(check);
            check.close();
            check = null;
            Machine old = machine;
            machine = null;
            if (old != null) old.close();
            if (hard.exists() && !hard.delete()) throw new IOException("cannot replace the disk");
            if (!tmp.renameTo(hard)) throw new IOException("cannot replace the disk");
            toast("Restored C: from the backup.");
            boot();                            // boot() also restarts the emulator
        } catch (IOException e) {
            if (check != null) check.close();
            tmp.delete();
            toast("Restore failed: " + e.getMessage());
            startEmulation();
        }
    }

    /** Stops the emulator thread, so the disk files can be used safely. */
    private void pauseEmulation() {
        emulating = false;
        Thread t = emuThread;
        if (t != null) {
            try {
                t.join(2000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private String displayName(Uri uri) {
        String name = "file";
        Cursor c = getContentResolver().query(uri, null, null, null, null);
        if (c != null) {
            try {
                if (c.moveToFirst()) {
                    int col = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                    if (col >= 0) name = c.getString(col);
                }
            } finally {
                c.close();
            }
        }
        return name;
    }

    private void toast(String text) {
        runOnUiThread(() -> Toast.makeText(MainActivity.this, text, Toast.LENGTH_LONG).show());
    }

    private static byte[] readAll(InputStream in) throws IOException {
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return out.toByteArray();
        } finally {
            in.close();
        }
    }

    /** Copies a file to a stream, closing both. */
    private static void copyFile(File from, OutputStream to) throws IOException {
        InputStream in = new FileInputStream(from);
        try {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) to.write(buf, 0, n);
        } finally {
            in.close();
            to.close();
        }
    }

    /** Copies a stream into a file, closing both. */
    private static void copyFile(File to, InputStream from) throws IOException {
        OutputStream out = new FileOutputStream(to);
        try {
            byte[] buf = new byte[65536];
            int n;
            while ((n = from.read(buf)) > 0) out.write(buf, 0, n);
        } finally {
            from.close();
            out.close();
        }
    }

    /** Spoken name for a key whose label is a symbol or an abbreviation. */
    private static String describe(String label) {
        switch (label) {
            case "⌨": return "Show or hide keyboard";
            case "ESC": return "Escape";
            case "TAB": return "Tab";
            case "CTRL": return "Control, sticky: applies to the next key";
            case "ALT": return "Alt, sticky: applies to the next key";
            case "↑": return "Up arrow";
            case "↓": return "Down arrow";
            case "←": return "Left arrow";
            case "→": return "Right arrow";
            case "HOME": return "Home";
            case "END": return "End";
            case "PGUP": return "Page up";
            case "PGDN": return "Page down";
            case "INS": return "Insert";
            case "DEL": return "Delete";
            case "BRK": return "Break, Control C";
            case "REBOOT": return "Reboot MS-DOS";
            case "RESTORE": return "Restore the original disks, discarding all changes";
            case "FILES": return "Import, export and back up files on C:";
            case "\\": return "Backslash";
            case "/": return "Slash";
            case "-": return "Hyphen";
            case "CD\\": return "Change to the root directory";
            case "CD..": return "Change to the parent directory";
            default: return label;
        }
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}

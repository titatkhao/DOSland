package com.dosland.desktop;

import com.dosland.KeyCodes;
import com.dosland.emu.Machine;

import javax.swing.JFileChooser;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JMenu;
import javax.swing.JMenuBar;
import javax.swing.JMenuItem;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.SwingUtilities;
import javax.swing.Timer;
import javax.swing.UIManager;
import javax.swing.border.EmptyBorder;
import java.awt.BorderLayout;
import java.awt.event.KeyAdapter;
import java.awt.event.KeyEvent;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.io.File;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.prefs.Preferences;

/**
 * DOSland for Windows: a window with the MS-DOS 6.22 screen, the key bar, and the menus for
 * files, disks and the PC. The emulator runs on its own thread, as on Android.
 */
public final class DosLandApp extends JFrame {

    static final String VERSION = "1.5";
    private static final int STEPS_PER_SLICE = 300000;   // instructions per emulator slice

    private volatile Machine machine;
    private volatile boolean emulating;
    private Thread emuThread;
    private DosSound sound;
    private final DosScreen screen;
    private final DosKeys keys;
    private final JLabel status = new JLabel(" ");
    private final Preferences prefs = Preferences.userNodeForPackage(DosLandApp.class);

    public DosLandApp() {
        super("DOSland " + VERSION);
        setDefaultCloseOperation(DO_NOTHING_ON_CLOSE);
        keys = new DosKeys(() -> machine);
        screen = new DosScreen(() -> machine);
        screen.setZoom(prefsZoom());
        screen.setFocusTraversalKeysEnabled(false);   // Tab goes to DOS, not to the next control
        screen.addKeyListener(new KeyAdapter() {
            @Override
            public void keyPressed(KeyEvent e) {
                keys.keyPressed(e);
            }

            @Override
            public void keyReleased(KeyEvent e) {
                keys.keyReleased(e);
            }

            @Override
            public void keyTyped(KeyEvent e) {
                keys.keyTyped(e);
            }
        });

        setJMenuBar(buildMenus());
        JPanel root = new JPanel(new BorderLayout());
        root.add(screen, BorderLayout.CENTER);
        status.setBorder(new EmptyBorder(2, 6, 2, 6));
        status.getAccessibleContext().setAccessibleName("Status");
        root.add(status, BorderLayout.NORTH);
        setContentPane(root);

        addWindowListener(new WindowAdapter() {
            @Override
            public void windowClosing(WindowEvent e) {
                shutdown();
            }
        });
        // The screen's text is updated about 30 times a second, as on Android.
        new Timer(33, e -> screen.repaint()).start();
        setSize(900, 620);
        setLocationByPlatform(true);
        setMinimumSize(new java.awt.Dimension(480, 360));
        setVisible(true);
        screen.requestFocusInWindow();
        boot();
    }

    private float prefsZoom() {
        return prefs.getFloat("zoom", 1f);
    }

    public static void main(String[] args) {
        SwingUtilities.invokeLater(() -> {
            try {
                UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName());
            } catch (Exception e) {
                // The default look is fine.
            }
            new DosLandApp();
        });
    }

    // ---- menus and key bar -------------------------------------------------------

    private JMenuBar buildMenus() {
        JMenuBar bar = new JMenuBar();
        JMenu files = new JMenu("Files");
        files.add(menuItem("Import a file into C: or D:", this::importFlow));
        files.add(menuItem("Export a file from C: or D:", this::exportFlow));
        files.add(menuItem("Back up the C: disk", this::backupFlow));
        files.add(menuItem("Restore C: from a backup", this::restoreFlow));
        files.addSeparator();
        files.add(menuItem("Exit", this::shutdown));
        bar.add(files);

        JMenu edit = new JMenu("Edit");
        edit.add(menuItem("Paste from the clipboard (Ctrl+Shift+V)", () -> keys.pasteClipboard()));
        bar.add(edit);

        JMenu pc = new JMenu("PC");
        pc.add(menuItem("Reset the PC (cold boot)", this::reboot));
        pc.add(menuItem("Send Break (Ctrl+C)", () -> keys.sendBreak()));
        pc.add(menuItem("Restore the original disks, discarding all changes", this::restoreOriginals));
        pc.addSeparator();
        pc.add(menuItem("Larger text", () -> changeZoom(1.1f)));
        pc.add(menuItem("Smaller text", () -> changeZoom(1 / 1.1f)));
        bar.add(pc);

        JMenu help = new JMenu("Help");
        help.add(menuItem("About DOSland", () -> JOptionPane.showMessageDialog(this,
                "DOSland " + VERSION + "\nMS-DOS 6.22 on a built-in Intel 8086/80186 PC emulator.\n\n"
                + "Only use MS-DOS files you have the rights to.", "About DOSland", JOptionPane.INFORMATION_MESSAGE)));
        bar.add(help);
        return bar;
    }

    private static JMenuItem menuItem(String text, Runnable action) {
        JMenuItem item = new JMenuItem(text);
        item.addActionListener(e -> action.run());
        return item;
    }

    private void changeZoom(float factor) {
        screen.setZoom(screen.getZoom() * factor);
        prefs.putFloat("zoom", screen.getZoom());
        screen.requestFocusInWindow();
    }

    // ---- booting and the emulator thread ------------------------------------------

    private void setStatus(String text) {
        SwingUtilities.invokeLater(() -> status.setText(text));
    }

    /** Boots MS-DOS from the saved disks, copying the originals the first time. */
    private void boot() {
        setStatus("Preparing the disks...");
        new Thread(() -> {
            try {
                DosDisks.prepare();
                DosDisks.installDrivers();
                Machine m = DosDisks.openMachine();
                machine = m;
                if (sound != null) sound.stop();
                sound = new DosSound(m.sb);
                sound.start();
                startEmulation();
                String problem = sound.error();
                setStatus(problem != null ? "No sound: " + problem : "MS-DOS is starting.");
            } catch (IOException | RuntimeException e) {
                screen.setMessage("Could not start MS-DOS: " + e.getMessage());
                setStatus("Could not start MS-DOS.");
            }
        }, "dos-boot").start();
    }

    private synchronized void startEmulation() {
        if (emulating || machine == null) return;
        emulating = true;
        emuThread = new Thread(this::emulationLoop, "dos-cpu");
        emuThread.setDaemon(true);
        emuThread.start();
    }

    private void emulationLoop() {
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
        }
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Stops the emulator thread, so the disk files can be used safely. */
    private void stopEmulation() {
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

    private void closeMachine() {
        Machine old = machine;
        machine = null;
        if (old != null) old.close();
    }

    private void reboot() {
        Machine m = machine;
        if (m != null) m.reset();
    }

    private void shutdown() {
        stopEmulation();
        closeMachine();
        if (sound != null) sound.stop();
        dispose();
        System.exit(0);
    }

    // ---- files, disks and restores (run on their own threads; dialogs on the screen thread) ----

    /** Runs a disk task with the emulator stopped, so DOS and the task never touch the disk together. */
    private interface DiskTask<T> {
        T run() throws IOException;
    }

    private <T> T onDisk(DiskTask<T> task) throws IOException {
        boolean was = emulating;
        stopEmulation();
        try {
            return task.run();
        } finally {
            if (was) startEmulation();
        }
    }

    /** Shows a dialog on the screen thread and returns what it gives back, or null. */
    private <T> T ask(Supplier<T> dialog) {
        AtomicReference<T> out = new AtomicReference<>();
        try {
            SwingUtilities.invokeAndWait(() -> out.set(dialog.get()));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } catch (InvocationTargetException e) {
            return null;
        }
        return out.get();
    }

    private void error(String text) {
        SwingUtilities.invokeLater(() -> JOptionPane.showMessageDialog(this, text, "DOSland",
                JOptionPane.ERROR_MESSAGE));
    }

    private Integer chooseDrive(String title) {
        Object choice = JOptionPane.showOptionDialog(this, title, "DOSland", JOptionPane.DEFAULT_OPTION,
                JOptionPane.QUESTION_MESSAGE, null, new String[] {"C:", "D:", "Cancel"}, "C:");
        if (choice instanceof Integer && (Integer) choice < 2) return (Integer) choice;
        return null;
    }

    private void showFilesMenu() {
        new Thread(() -> {
            String[] items = {
                "Import a file into C: or D:",
                "Export a file from C: or D:",
                "Back up the C: disk",
                "Restore C: from a backup",
            };
            String pick = ask(() -> (String) JOptionPane.showInputDialog(this, "What do you want to do?",
                    "Files", JOptionPane.QUESTION_MESSAGE, null, items, items[0]));
            if (pick == null) return;
            if (pick.equals(items[0])) importFlow();
            else if (pick.equals(items[1])) exportFlow();
            else if (pick.equals(items[2])) backupFlow();
            else restoreFlow();
        }, "dos-files").start();
    }

    private void importFlow() {
        new Thread(() -> {
            try {
                Integer drive = ask(() -> chooseDrive("Import into which disk?"));
                if (drive == null) return;
                List<String> folders = onDisk(() -> DosDisks.folders(drive));
                String[] labels = new String[folders.size()];
                for (int i = 0; i < labels.length; i++) {
                    labels[i] = DosDisks.DRIVE_NAMES[drive] + "\\" + folders.get(i);
                }
                String label = ask(() -> (String) JOptionPane.showInputDialog(this,
                        "Import into which folder?", "Import", JOptionPane.QUESTION_MESSAGE, null,
                        labels, labels[0]));
                if (label == null) return;
                String folder = folders.get(indexOf(labels, label));
                File file = ask(() -> openChooser("Choose the file to copy"));
                if (file == null) return;
                String dosName = onDisk(() -> DosDisks.importFile(file, drive, folder));
                reboot();                               // DOS reloads the disk, so it sees the new file
                setStatus("Copied " + dosName + " to " + DosDisks.DRIVE_NAMES[drive] + "\\" + folder
                        + ". DOS restarted.");
            } catch (IOException e) {
                error("Import failed: " + e.getMessage());
            }
        }, "dos-files").start();
    }

    private void exportFlow() {
        new Thread(() -> {
            try {
                Integer drive = ask(() -> chooseDrive("Export from which disk?"));
                if (drive == null) return;
                List<String[]> files = onDisk(() -> DosDisks.files(drive));
                String[] labels = new String[files.size()];
                for (int i = 0; i < labels.length; i++) labels[i] = files.get(i)[1];
                String label = ask(() -> (String) JOptionPane.showInputDialog(this,
                        "Export which file?", "Export", JOptionPane.QUESTION_MESSAGE, null, labels, labels[0]));
                if (label == null) return;
                String path = files.get(indexOf(labels, label))[0];
                String name = path.substring(path.lastIndexOf('\\') + 1);
                File dest = ask(() -> saveChooser(name));
                if (dest == null) return;
                onDisk(() -> {
                    DosDisks.exportFile(drive, path, dest);
                    return null;
                });
                setStatus("Exported " + DosDisks.DRIVE_NAMES[drive] + "\\" + path + " to " + dest.getName());
            } catch (IOException e) {
                error("Export failed: " + e.getMessage());
            }
        }, "dos-files").start();
    }

    private void backupFlow() {
        new Thread(() -> {
            try {
                File dest = ask(() -> saveChooser("dosland-backup.img"));
                if (dest == null) return;
                onDisk(() -> {
                    DosDisks.backup(dest);
                    return null;
                });
                setStatus("Backup saved to " + dest.getPath());
            } catch (IOException e) {
                error("Backup failed: " + e.getMessage());
            }
        }, "dos-files").start();
    }

    private void restoreFlow() {
        new Thread(() -> {
            Boolean yes = ask(() -> JOptionPane.showConfirmDialog(this,
                    "Replace the C: disk with this backup? Everything on C: now will be lost.",
                    "Restore C:", JOptionPane.YES_NO_OPTION) == JOptionPane.YES_OPTION);
            if (yes == null || !yes) return;
            File file = ask(() -> openChooser("Choose a backup of the C: disk"));
            if (file == null) return;
            stopEmulation();
            closeMachine();
            try {
                DosDisks.restore(file);
                setStatus("Restored C: from the backup.");
            } catch (IOException e) {
                error("Restore failed: " + e.getMessage());
            }
            boot();
        }, "dos-files").start();
    }

    private void restoreOriginals() {
        new Thread(() -> {
            Boolean yes = ask(() -> JOptionPane.showConfirmDialog(this,
                    "Delete all changes and start again from the original disks?",
                    "Restore the original disks", JOptionPane.YES_NO_OPTION) == JOptionPane.YES_OPTION);
            if (yes == null || !yes) return;
            stopEmulation();
            closeMachine();
            DosDisks.deleteSaved();
            setStatus("Restored the original disks.");
            boot();
        }, "dos-files").start();
    }

    private File openChooser(String title) {
        JFileChooser chooser = new JFileChooser();
        chooser.setDialogTitle(title);
        return chooser.showOpenDialog(this) == JFileChooser.APPROVE_OPTION ? chooser.getSelectedFile() : null;
    }

    private File saveChooser(String suggested) {
        JFileChooser chooser = new JFileChooser();
        chooser.setDialogTitle("Save as");
        chooser.setSelectedFile(new File(suggested));
        if (chooser.showSaveDialog(this) != JFileChooser.APPROVE_OPTION) return null;
        File f = chooser.getSelectedFile();
        if (f.exists() && JOptionPane.showConfirmDialog(this, f.getName() + " already exists. Replace it?",
                "Save as", JOptionPane.YES_NO_OPTION) != JOptionPane.YES_OPTION) {
            return null;
        }
        return f;
    }

    private static int indexOf(String[] labels, String label) {
        for (int i = 0; i < labels.length; i++) {
            if (labels[i].equals(label)) return i;
        }
        return 0;
    }
}

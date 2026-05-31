package com.avantra.folderwatch.gui;

import com.avantra.folderwatch.FileEvent;
import com.avantra.folderwatch.Filter;
import com.avantra.folderwatch.FolderWatcher;
import com.avantra.folderwatch.StableEvent;
import com.avantra.folderwatch.StableFileWatcher;

import javax.swing.JButton;
import javax.swing.JComboBox;
import javax.swing.JFileChooser;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JSpinner;
import javax.swing.JTable;
import javax.swing.JTextField;
import javax.swing.SpinnerNumberModel;
import javax.swing.SwingUtilities;
import javax.swing.UIManager;
import javax.swing.border.EmptyBorder;
import javax.swing.table.DefaultTableCellRenderer;
import javax.swing.table.DefaultTableModel;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Font;
import java.awt.GridLayout;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;

/**
 * A small Swing harness for exercising {@link FolderWatcher} / {@link StableFileWatcher} on a real
 * machine: pick a folder, start/stop the watch, see whether it is active, and watch events stream
 * in (created, renamed, deleted, …).
 *
 * <p>Run it with:
 * <pre>{@code  mvn -q package
 *  java --enable-native-access=ALL-UNNAMED -jar target/folderwatch-0.1.0.jar}</pre>
 */
public final class WatchGui {

    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm:ss.SSS");
    private static final String[] COLUMNS = {"#", "Time", "Source", "Event", "Path", "From (rename)"};

    // View modes.
    private static final String VIEW_SETTLED = "Settled events (READY / RENAMED / DELETED)";
    private static final String VIEW_RAW = "Raw events (CREATED / MODIFIED / …)";
    private static final String VIEW_BOTH = "Both";

    private final JFrame frame = new JFrame("FolderWatch — monitor");
    private final JTextField pathField = new JTextField();
    private final JButton chooseButton = new JButton("Choose folder…");
    private final JButton startStopButton = new JButton("Start watching");
    private final JButton clearButton = new JButton("Clear");
    private final JSpinner quietSpinner = new JSpinner(new SpinnerNumberModel(2000, 0, 600_000, 100));
    private final JComboBox<String> viewCombo = new JComboBox<>(new String[]{VIEW_SETTLED, VIEW_RAW, VIEW_BOTH});
    private final JLabel statusLabel = new JLabel();
    private final JLabel countLabel = new JLabel("0 events");

    private final DefaultTableModel model = new DefaultTableModel(COLUMNS, 0) {
        @Override
        public boolean isCellEditable(int row, int column) {
            return false;
        }
    };
    private final JTable table = new JTable(model);

    private volatile FolderWatcher watcher;
    private volatile StableFileWatcher stableWatcher;
    private int eventCount;

    private WatchGui() {
        build();
    }

    public static void main(String[] args) {
        SwingUtilities.invokeLater(() -> {
            try {
                UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName());
            } catch (Exception ignored) {
                // fall back to default look and feel
            }
            new WatchGui().frame.setVisible(true);
        });
    }

    private void build() {
        pathField.setEditable(false);
        pathField.setColumns(40);

        // --- folder row ---
        JPanel folderRow = new JPanel(new BorderLayout(8, 0));
        folderRow.add(new JLabel("Folder:"), BorderLayout.WEST);
        folderRow.add(pathField, BorderLayout.CENTER);
        folderRow.add(chooseButton, BorderLayout.EAST);

        // --- controls row ---
        JPanel controls = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 0));
        controls.add(startStopButton);
        controls.add(new JLabel("   Quiet period (ms):"));
        controls.add(quietSpinner);
        controls.add(new JLabel("   View:"));
        controls.add(viewCombo);
        controls.add(clearButton);

        JPanel top = new JPanel(new GridLayout(2, 1, 0, 6));
        top.setBorder(new EmptyBorder(8, 8, 8, 8));
        top.add(folderRow);
        top.add(controls);

        // --- table ---
        table.setAutoResizeMode(JTable.AUTO_RESIZE_LAST_COLUMN);
        table.getColumnModel().getColumn(0).setMaxWidth(50);
        table.getColumnModel().getColumn(1).setMaxWidth(110);
        table.getColumnModel().getColumn(2).setMaxWidth(70);
        table.getColumnModel().getColumn(3).setMaxWidth(90);
        table.getColumnModel().getColumn(3).setCellRenderer(new EventCellRenderer());
        table.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));

        // --- status bar ---
        JPanel status = new JPanel(new BorderLayout());
        status.setBorder(new EmptyBorder(4, 8, 4, 8));
        status.add(statusLabel, BorderLayout.WEST);
        status.add(countLabel, BorderLayout.EAST);
        setActive(false, null);

        frame.setLayout(new BorderLayout());
        frame.add(top, BorderLayout.NORTH);
        frame.add(new JScrollPane(table), BorderLayout.CENTER);
        frame.add(status, BorderLayout.SOUTH);
        frame.setPreferredSize(new Dimension(820, 520));
        frame.setDefaultCloseOperation(JFrame.DO_NOTHING_ON_CLOSE);
        frame.addWindowListener(new WindowAdapter() {
            @Override
            public void windowClosing(WindowEvent e) {
                stopWatching();
                frame.dispose();
                System.exit(0);
            }
        });
        frame.pack();
        frame.setLocationRelativeTo(null);

        chooseButton.addActionListener(e -> chooseFolder());
        startStopButton.addActionListener(e -> toggleWatching());
        clearButton.addActionListener(e -> clearTable());
        startStopButton.setEnabled(false); // until a folder is picked
    }

    private void chooseFolder() {
        JFileChooser chooser = new JFileChooser();
        chooser.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
        chooser.setDialogTitle("Pick a folder to watch (recursively)");
        if (chooser.showOpenDialog(frame) == JFileChooser.APPROVE_OPTION) {
            pathField.setText(chooser.getSelectedFile().getAbsolutePath());
            startStopButton.setEnabled(true);
        }
    }

    private void toggleWatching() {
        if (watcher == null) {
            startWatching();
        } else {
            stopWatching();
        }
    }

    private void startWatching() {
        String text = pathField.getText().trim();
        if (text.isEmpty()) {
            return;
        }
        Path root = Path.of(text);
        String view = (String) viewCombo.getSelectedItem();
        boolean wantsStable = !VIEW_RAW.equals(view);
        boolean wantsRaw = !VIEW_SETTLED.equals(view);
        int quietMs = (Integer) quietSpinner.getValue();

        setControlsEnabled(false);
        runOffEdt(() -> {
            FolderWatcher fw = FolderWatcher.create();
            StableFileWatcher sw = null;
            if (wantsStable) {
                sw = StableFileWatcher.builder(this::onStableEvent)
                        .quietPeriod(Duration.ofMillis(quietMs))
                        .build();
            }
            final StableFileWatcher stable = sw;
            fw.setListener(ev -> {
                if (wantsRaw) {
                    onRawEvent(ev);
                }
                if (stable != null) {
                    stable.accept(ev);
                }
            });
            fw.watch(root, Filter.defaults()); // recursive; throws if the path is unusable
            this.watcher = fw;
            this.stableWatcher = stable;
        }, () -> {
            startStopButton.setText("Stop watching");
            startStopButton.setEnabled(true);
            setActive(true, root);
        }, error -> {
            cleanup();
            setControlsEnabled(true);
            setActive(false, null);
            JOptionPane.showMessageDialog(frame,
                    "Could not start watching:\n" + error.getMessage(),
                    "Watch failed", JOptionPane.ERROR_MESSAGE);
        });
    }

    private void stopWatching() {
        if (watcher == null) {
            return;
        }
        setControlsEnabled(false);
        startStopButton.setEnabled(false);
        runOffEdt(this::cleanup, () -> {
            startStopButton.setText("Start watching");
            setControlsEnabled(true);
            startStopButton.setEnabled(true);
            setActive(false, null);
        }, error -> { /* cleanup never throws meaningfully */ });
    }

    private void cleanup() {
        StableFileWatcher sw = stableWatcher;
        FolderWatcher fw = watcher;
        stableWatcher = null;
        watcher = null;
        if (sw != null) {
            sw.close();
        }
        if (fw != null) {
            fw.close();
        }
    }

    // --- event sinks (called off the EDT) -------------------------------------------------------

    private void onRawEvent(FileEvent ev) {
        addRow("RAW", ev.kind().name(), str(ev.relativePath()), str(ev.oldRelativePath()));
    }

    private void onStableEvent(StableEvent ev) {
        addRow("STABLE", ev.kind().name(), str(ev.relativePath()), str(ev.oldRelativePath()));
    }

    private static String str(Path p) {
        return p == null ? "" : p.toString();
    }

    private void addRow(String source, String kind, String path, String from) {
        String time = LocalTime.now().format(TIME);
        SwingUtilities.invokeLater(() -> {
            int n = ++eventCount;
            model.addRow(new Object[]{n, time, source, kind, path, from});
            countLabel.setText(n + " events");
            int last = table.getRowCount() - 1;
            table.scrollRectToVisible(table.getCellRect(last, 0, true));
        });
    }

    private void clearTable() {
        model.setRowCount(0);
        eventCount = 0;
        countLabel.setText("0 events");
    }

    // --- UI state helpers -----------------------------------------------------------------------

    private void setActive(boolean active, Path root) {
        if (active) {
            statusLabel.setText("●  Watching: " + root);
            statusLabel.setForeground(new Color(0x1B7F2E));
        } else {
            statusLabel.setText("○  Inactive");
            statusLabel.setForeground(Color.GRAY);
        }
    }

    private void setControlsEnabled(boolean enabled) {
        chooseButton.setEnabled(enabled);
        quietSpinner.setEnabled(enabled);
        viewCombo.setEnabled(enabled);
    }

    /**
     * Run {@code work} on a background thread, then {@code onSuccess} (or {@code onError}) on the EDT.
     * Keeps the UI responsive across the native start/stop calls.
     */
    private void runOffEdt(ThrowingRunnable work, Runnable onSuccess, java.util.function.Consumer<Throwable> onError) {
        Thread t = new Thread(() -> {
            try {
                work.run();
                SwingUtilities.invokeLater(onSuccess);
            } catch (Throwable ex) {
                SwingUtilities.invokeLater(() -> onError.accept(ex));
            }
        }, "folderwatch-gui-worker");
        t.setDaemon(true);
        t.start();
    }

    @FunctionalInterface
    private interface ThrowingRunnable {
        void run() throws Exception;
    }

    /** Colours the Event column by kind so activity is easy to scan. */
    private static final class EventCellRenderer extends DefaultTableCellRenderer {
        @Override
        public Component getTableCellRendererComponent(JTable t, Object value, boolean selected,
                                                       boolean focused, int row, int column) {
            Component c = super.getTableCellRendererComponent(t, value, selected, focused, row, column);
            if (!selected) {
                c.setForeground(colorFor(String.valueOf(value)));
            }
            return c;
        }

        private static Color colorFor(String kind) {
            return switch (kind) {
                case "READY" -> new Color(0x1B7F2E);
                case "RENAMED" -> new Color(0x1554B8);
                case "DELETED" -> new Color(0xB00020);
                case "OVERFLOW" -> new Color(0xB36B00);
                case "CREATED" -> new Color(0x4A4A4A);
                default -> Color.GRAY; // MODIFIED and others
            };
        }
    }
}

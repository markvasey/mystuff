package com.tapoviewer.ui;

import com.tapoviewer.math.SeizureDetector;
import com.tapoviewer.math.YoloPoseDetector;
import com.tapoviewer.model.PersonSnapshot;
import com.tapoviewer.model.TrackedPerson;
import com.tapoviewer.model.ZoneStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.swing.*;
import java.awt.*;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Dynamic multi-camera grid panel supporting:
 * <ul>
 *   <li>Non-blocking background ONNX/CUDA model initialization (zero EDT freeze).</li>
 *   <li>Grid layout presets ({@code AUTO_FIT}, {@code 1×1}, {@code 2×2}, {@code 3×3}) with pagination.</li>
 *   <li>Continuous background AI monitoring for off-page cameras + automatic jump-to-camera on alarm.</li>
 *   <li>Double-click maximize/focus on any tile.</li>
 *   <li>Live hot-adding newly discovered or reconnected cameras without interrupting active streams.</li>
 * </ul>
 */
public class VideoGridPanel extends JPanel {
    private static final Logger logger = LoggerFactory.getLogger(VideoGridPanel.class);

    public enum GridMode {
        AUTO_FIT("Auto-Fit", 0, 0, 0),
        SINGLE_1X1("1×1", 1, 1, 1),
        GRID_2X2("2×2", 4, 2, 2),
        GRID_3X3("3×3", 9, 3, 3);

        private final String label;
        private final int maxPerPage;
        private final int fixedRows;
        private final int fixedCols;

        GridMode(String label, int maxPerPage, int fixedRows, int fixedCols) {
            this.label = label;
            this.maxPerPage = maxPerPage;
            this.fixedRows = fixedRows;
            this.fixedCols = fixedCols;
        }

        public int getMaxPerPage() { return maxPerPage; }
        public int getFixedRows() { return fixedRows; }
        public int getFixedCols() { return fixedCols; }

        @Override
        public String toString() { return label; }
    }

    public record PageState(int currentPage, int totalPages, int totalCameras, GridMode mode, String focusedCamera) {}

    private final List<VideoPanel> videoPanels = new ArrayList<>();
    private volatile YoloPoseDetector sharedDetector;
    private volatile SeizureDetector sharedSeizureDetector;
    private volatile boolean modelsReady = false;

    private Consumer<PersonSnapshot> snapshotListener;
    private Consumer<String> selectionListener;
    private Consumer<String> onModelsReadyListener;
    private Consumer<PageState> pageStateListener;
    private AlarmManager alarmManager;
    private SystemTelemetryPanel telemetryPanel;

    private String selectedCameraName = null;
    private VideoPanel focusedPanel = null;
    private GridMode gridMode = GridMode.AUTO_FIT;
    private int currentPage = 0;

    // Shared overlay & zone editing states
    private boolean showSkeleton = true;
    private boolean showDebugStats = true;
    private boolean showSparkline = true;
    private VideoPanel.ZoneDrawMode zoneDrawMode = VideoPanel.ZoneDrawMode.NONE;
    private TrackedPerson.TransformerMode transformerMode = TrackedPerson.TransformerMode.CORROBORATE;
    private final ZoneStore zoneStore = new ZoneStore();

    private final JLabel statusLabel;

    public VideoGridPanel() {
        setLayout(new BorderLayout());
        setBackground(DarkTheme.BG_DARKEST);

        statusLabel = new JLabel("Initializing GPU Pose & Seizure Transformer models...", SwingConstants.CENTER);
        statusLabel.setForeground(DarkTheme.ACCENT_SKY);
        statusLabel.setFont(new Font("SansSerif", Font.BOLD, 16));
        add(statusLabel, BorderLayout.CENTER);

        initModelsAsync();
    }

    private void initModelsAsync() {
        SwingWorker<String, Void> loader = new SwingWorker<>() {
            @Override
            protected String doInBackground() {
                long t0 = System.currentTimeMillis();
                YoloPoseDetector yolo = new YoloPoseDetector();
                SeizureDetector tx = new SeizureDetector();
                sharedDetector = yolo;
                sharedSeizureDetector = tx;
                modelsReady = true;
                long elapsedMs = System.currentTimeMillis() - t0;
                String yoloEp = yolo.isCudaEnabled() ? "CUDA" : "CPU";
                String txEp = tx.isCudaEnabled() ? "CUDA" : "CPU";
                String summary = String.format("AI Ready (%dms) | YOLO: %s | TX: %s (%d-D)",
                        elapsedMs, yoloEp, txEp, tx.getExpectedFeatureDim());
                logger.info(summary);
                return summary;
            }

            @Override
            protected void done() {
                try {
                    String summary = get();
                    statusLabel.setText("Models ready. Discovering cameras...");
                    if (onModelsReadyListener != null) {
                        onModelsReadyListener.accept(summary);
                    }
                } catch (Exception e) {
                    logger.error("Failed to initialize AI models", e);
                    statusLabel.setForeground(DarkTheme.STATUS_ALARM);
                    statusLabel.setText("AI initialization failed: " + e.getMessage());
                    if (onModelsReadyListener != null) {
                        onModelsReadyListener.accept("AI Init Error");
                    }
                }
            }
        };
        loader.execute();
    }

    public boolean isModelsReady() { return modelsReady; }

    public void setOnModelsReadyListener(Consumer<String> listener) {
        this.onModelsReadyListener = listener;
        if (modelsReady && listener != null && sharedDetector != null && sharedSeizureDetector != null) {
            String summary = String.format("AI Ready | YOLO: %s | TX: %s (%d-D)",
                    sharedDetector.isCudaEnabled() ? "CUDA" : "CPU",
                    sharedSeizureDetector.isCudaEnabled() ? "CUDA" : "CPU",
                    sharedSeizureDetector.getExpectedFeatureDim());
            SwingUtilities.invokeLater(() -> listener.accept(summary));
        }
    }

    public void setPageStateListener(Consumer<PageState> listener) {
        this.pageStateListener = listener;
        notifyPageState();
    }

    public void setAlarmManager(AlarmManager alarmManager) {
        this.alarmManager = alarmManager;
        for (VideoPanel panel : videoPanels) {
            panel.setAlarmManager(alarmManager);
        }
    }

    public void setTelemetryMonitor(SystemTelemetryMonitor monitor) {
        this.telemetryPanel = (monitor != null) ? new SystemTelemetryPanel(monitor) : null;
        if (!videoPanels.isEmpty()) {
            rebuildVisibleGrid();
        }
    }

    public void setSnapshotListener(Consumer<PersonSnapshot> listener) {
        this.snapshotListener = listener;
        for (VideoPanel panel : videoPanels) {
            panel.setSnapshotListener(listener);
        }
    }

    public void setSelectionListener(Consumer<String> listener) {
        this.selectionListener = listener;
    }

    public void setShowSkeleton(boolean show) {
        this.showSkeleton = show;
        for (VideoPanel p : videoPanels) p.setShowSkeleton(show);
    }

    public void setShowDebugStats(boolean show) {
        this.showDebugStats = show;
        for (VideoPanel p : videoPanels) p.setShowDebugStats(show);
    }

    public void setShowSparkline(boolean show) {
        this.showSparkline = show;
        for (VideoPanel p : videoPanels) p.setShowSparkline(show);
    }

    public void setZoneDrawMode(VideoPanel.ZoneDrawMode mode) {
        this.zoneDrawMode = mode;
        for (VideoPanel p : videoPanels) p.setZoneDrawMode(mode);
    }

    public void setTransformerMode(TrackedPerson.TransformerMode mode) {
        if (mode == null) return;
        this.transformerMode = mode;
        for (VideoPanel p : videoPanels) p.setTransformerMode(mode);
    }

    public void clearSelectedCameraZones() {
        for (VideoPanel p : videoPanels) {
            if (selectedCameraName == null || p.getCameraName().equals(selectedCameraName)) {
                p.clearZones();
            }
        }
    }

    public boolean isSelectedCameraAiEnabled() {
        for (VideoPanel p : videoPanels) {
            if (p.getCameraName().equals(selectedCameraName)) {
                return p.isAiMonitoringEnabled();
            }
        }
        return selectedCameraName == null || zoneStore.isAiMonitoringEnabled(selectedCameraName);
    }

    public void setSelectedCameraAiEnabled(boolean enabled) {
        if (selectedCameraName == null) return;
        zoneStore.setAiMonitoringEnabled(selectedCameraName, enabled);
        for (VideoPanel p : videoPanels) {
            if (p.getCameraName().equals(selectedCameraName)) {
                p.setAiMonitoringEnabled(enabled);
            }
        }
    }

    // ── Grid Mode & Pagination API ────────────────────────────────────────────

    public GridMode getGridMode() { return gridMode; }

    public void setGridMode(GridMode mode) {
        if (mode == null) return;
        this.gridMode = mode;
        this.focusedPanel = null;
        this.currentPage = 0;
        rebuildVisibleGrid();
    }

    public void prevPage() {
        if (focusedPanel != null) {
            focusedPanel = null;
        }
        int totalPages = computePageCount(videoPanels.size(), gridMode);
        if (totalPages <= 1) return;
        currentPage = (currentPage - 1 + totalPages) % totalPages;
        rebuildVisibleGrid();
    }

    public void nextPage() {
        if (focusedPanel != null) {
            focusedPanel = null;
        }
        int totalPages = computePageCount(videoPanels.size(), gridMode);
        if (totalPages <= 1) return;
        currentPage = (currentPage + 1) % totalPages;
        rebuildVisibleGrid();
    }

    /**
     * Ensures the specified camera is visible (jumping to its page if paged, or switching
     * focus if maximized). Used automatically when an off-page camera triggers a seizure alarm.
     */
    public boolean jumpToCamera(String cameraName) {
        if (cameraName == null) return false;
        for (int i = 0; i < videoPanels.size(); i++) {
            VideoPanel p = videoPanels.get(i);
            if (cameraName.equals(p.getCameraName())) {
                if (focusedPanel != null && focusedPanel != p) {
                    focusedPanel = p;
                } else if (gridMode.getMaxPerPage() > 0) {
                    currentPage = i / gridMode.getMaxPerPage();
                }
                setSelectedCamera(cameraName);
                rebuildVisibleGrid();
                return true;
            }
        }
        return false;
    }

    public boolean hasCamera(String cameraName) {
        for (VideoPanel p : videoPanels) {
            if (p.getCameraName().equals(cameraName)) return true;
        }
        return false;
    }

    public static int computePageCount(int totalCameras, GridMode mode) {
        if (totalCameras <= 0 || mode == null || mode.getMaxPerPage() <= 0) {
            return 1;
        }
        return (int) Math.ceil((double) totalCameras / mode.getMaxPerPage());
    }

    /** Returns {rows, cols} for the current visible tile count and grid mode. */
    public static int[] computeGridDimensions(int visibleCount, GridMode mode) {
        if (visibleCount <= 1) return new int[]{1, 1};
        if (mode != null && mode.getMaxPerPage() > 0) {
            return new int[]{mode.getFixedRows(), mode.getFixedCols()};
        }
        // Auto-Fit balanced grid: prefer wider-than-tall on widescreen monitors (e.g. 4x2 for 8, 3x2 for 6)
        int cols = (int) Math.ceil(Math.sqrt(visibleCount));
        int rows = (int) Math.ceil((double) visibleCount / cols);
        return new int[]{rows, cols};
    }

    // ── Camera Playback & Hot-Add ─────────────────────────────────────────────

    public void playCameras(Map<String, String> cameras, String stream,
                            String username, String password, boolean useGpu) {
        stop();
        videoPanels.clear();
        focusedPanel = null;
        currentPage = 0;

        for (Map.Entry<String, String> entry : cameras.entrySet()) {
            createAndStartPanel(entry.getKey(), entry.getValue(), stream, username, password, useGpu);
        }
        rebuildVisibleGrid();
    }

    /**
     * Dynamically adds a newly reachable or newly discovered camera without disturbing
     * currently running camera streams.
     */
    public void addLiveCamera(String name, String ip, String stream,
                              String username, String password, boolean useGpu) {
        if (hasCamera(name)) return;
        createAndStartPanel(name, ip, stream, username, password, useGpu);
        rebuildVisibleGrid();
    }

    private void createAndStartPanel(String name, String ip, String stream,
                                     String username, String password, boolean useGpu) {
        VideoPanel panel = new VideoPanel(sharedDetector, sharedSeizureDetector);
        panel.setSnapshotListener(snapshotListener);
        panel.setAlarmManager(alarmManager);
        panel.setZoneStore(zoneStore);
        panel.setTransformerMode(transformerMode);
        panel.setShowSkeleton(showSkeleton);
        panel.setShowDebugStats(showDebugStats);
        panel.setShowSparkline(showSparkline);
        panel.setZoneDrawMode(zoneDrawMode);

        panel.addMouseListener(new MouseAdapter() {
            @Override
            public void mousePressed(MouseEvent e) {
                setSelectedCamera(name);
                if (selectionListener != null) {
                    selectionListener.accept(name);
                }
            }

            @Override
            public void mouseClicked(MouseEvent e) {
                if (e.getClickCount() == 2 && zoneDrawMode == VideoPanel.ZoneDrawMode.NONE) {
                    toggleFocusPanel(panel);
                }
            }
        });

        videoPanels.add(panel);
        panel.play(name, ip, 554, stream, username, password, useGpu);
    }

    private void rebuildVisibleGrid() {
        removeAll();
        int total = videoPanels.size();

        if (total == 0) {
            setLayout(new BorderLayout());
            statusLabel.setText("No active cameras connected.");
            add(statusLabel, BorderLayout.CENTER);
            revalidate();
            repaint();
            notifyPageState();
            return;
        }

        if (focusedPanel != null && videoPanels.contains(focusedPanel)) {
            setLayout(new BorderLayout());
            add(focusedPanel, BorderLayout.CENTER);
            revalidate();
            repaint();
            notifyPageState();
            return;
        }
        focusedPanel = null;

        int totalPages = computePageCount(total, gridMode);
        if (currentPage >= totalPages) currentPage = totalPages - 1;
        if (currentPage < 0) currentPage = 0;

        int startIdx;
        int endIdx;
        if (gridMode.getMaxPerPage() <= 0) {
            startIdx = 0;
            endIdx = total;
        } else {
            startIdx = currentPage * gridMode.getMaxPerPage();
            endIdx = Math.min(total, startIdx + gridMode.getMaxPerPage());
        }

        int visibleCount = endIdx - startIdx;
        int[] dims = computeGridDimensions(visibleCount, gridMode);
        setLayout(new GridLayout(dims[0], dims[1], 5, 5));

        for (int i = startIdx; i < endIdx; i++) {
            add(videoPanels.get(i));
        }

        // Fill spare grid slot(s): place live CPU/GPU System Telemetry in the first spare cell!
        int totalCells = dims[0] * dims[1];
        for (int pad = visibleCount; pad < totalCells; pad++) {
            if (pad == visibleCount && telemetryPanel != null) {
                add(telemetryPanel);
            } else {
                JPanel emptySlot = new JPanel();
                emptySlot.setBackground(DarkTheme.BG_DARKEST);
                add(emptySlot);
            }
        }

        revalidate();
        repaint();
        notifyPageState();
    }

    private void toggleFocusPanel(VideoPanel target) {
        if (videoPanels.size() <= 1) return;
        focusedPanel = (focusedPanel == target) ? null : target;
        rebuildVisibleGrid();
    }

    private void notifyPageState() {
        Consumer<PageState> listener = this.pageStateListener;
        if (listener != null) {
            int total = videoPanels.size();
            int pages = computePageCount(total, gridMode);
            String focusName = (focusedPanel != null) ? focusedPanel.getCameraName() : null;
            listener.accept(new PageState(currentPage + 1, pages, total, gridMode, focusName));
        }
    }

    public void setSelectedCamera(String cameraName) {
        this.selectedCameraName = cameraName;
        for (VideoPanel panel : videoPanels) {
            panel.setSelected(panel.getCameraName().equals(cameraName));
        }
    }

    public void stop() {
        for (VideoPanel panel : videoPanels) {
            panel.stop();
        }
    }

    public void release() {
        stop();
        for (VideoPanel panel : videoPanels) {
            panel.release();
        }
        videoPanels.clear();
        if (sharedDetector != null) {
            sharedDetector.close();
        }
        if (sharedSeizureDetector != null) {
            sharedSeizureDetector.close();
        }
    }
}

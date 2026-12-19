package com.tapoviewer.ui;

import com.tapoviewer.math.FaceIdentityDetector;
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
import java.util.HashMap;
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

    /** Single-axis strip layout used when docked along a monitor edge (Issue #13). */
    public enum StripOrientation {
        NONE,
        VERTICAL,
        HORIZONTAL
    }

    public record PageState(
            int currentPage,
            int totalPages,
            int visibleCameras,
            int totalCameras,
            GridMode mode,
            String focusedCamera,
            boolean occupiedOnly
    ) {}

    /**
     * Per-camera presence hysteresis state machine for {@code Occupied Only} mode:
     * <ul>
     *   <li>Shows a hidden camera after {@code showDelayMs} (default 3 s) of sustained presence
     *       (tolerating brief &le; 1 s detection dips without resetting).</li>
     *   <li>Hides a visible camera after {@code hideDelayMs} (default 60 s) with no people detected.</li>
     *   <li>Shows immediately on urgent activity (seizure warning/alarm or active clip recording)
     *       and never hides while urgent activity continues.</li>
     * </ul>
     */
    public static class OccupancyState {
        public static final long DEFAULT_SHOW_DELAY_MS = 3_000L;
        public static final long DEFAULT_DIP_TOLERANCE_MS = 1_000L;
        public static final long DEFAULT_HIDE_DELAY_MS = 60_000L;
        public static final int DEFAULT_MIN_SHOW_HITS = 5;
        public static final int DEFAULT_MIN_KEEPALIVE_HITS = 2;

        private final long showDelayMs;
        private final long dipToleranceMs;
        private final long hideDelayMs;
        private final int minShowHits;
        private final int minKeepAliveHits;

        private boolean visible = false;
        private long presenceStartMs = -1L;
        private long lastPositivePollMs = -1L;
        private long lastConfirmedPresenceMs = -1L;
        private int positiveHitsInStreak = 0;
        private int consecutivePositivePolls = 0;

        public OccupancyState() {
            this(DEFAULT_SHOW_DELAY_MS, DEFAULT_DIP_TOLERANCE_MS, DEFAULT_HIDE_DELAY_MS,
                    DEFAULT_MIN_SHOW_HITS, DEFAULT_MIN_KEEPALIVE_HITS);
        }

        public OccupancyState(long showDelayMs, long dipToleranceMs, long hideDelayMs) {
            this(showDelayMs, dipToleranceMs, hideDelayMs,
                    DEFAULT_MIN_SHOW_HITS, DEFAULT_MIN_KEEPALIVE_HITS);
        }

        public OccupancyState(long showDelayMs, long dipToleranceMs, long hideDelayMs,
                              int minShowHits, int minKeepAliveHits) {
            this.showDelayMs = Math.max(0L, showDelayMs);
            this.dipToleranceMs = Math.max(0L, dipToleranceMs);
            this.hideDelayMs = Math.max(0L, hideDelayMs);
            this.minShowHits = Math.max(1, minShowHits);
            this.minKeepAliveHits = Math.max(1, minKeepAliveHits);
        }

        /** Updates state at {@code nowMs} and returns {@code true} if visibility changed. */
        public boolean update(boolean personPresent, boolean urgentOverride, long nowMs) {
            boolean wasVisible = this.visible;
            if (urgentOverride) {
                this.visible = true;
                this.lastPositivePollMs = nowMs;
                this.lastConfirmedPresenceMs = nowMs;
                if (this.presenceStartMs < 0L) {
                    this.presenceStartMs = nowMs;
                    this.positiveHitsInStreak = 0;
                }
                this.positiveHitsInStreak++;
                this.consecutivePositivePolls++;
            } else if (personPresent) {
                this.lastPositivePollMs = nowMs;
                if (this.presenceStartMs < 0L) {
                    this.presenceStartMs = nowMs;
                    this.positiveHitsInStreak = 0;
                }
                this.positiveHitsInStreak++;
                this.consecutivePositivePolls++;

                if (!this.visible
                        && (nowMs - this.presenceStartMs) >= showDelayMs
                        && this.positiveHitsInStreak >= minShowHits) {
                    this.visible = true;
                    this.lastConfirmedPresenceMs = nowMs;
                } else if (this.visible && this.consecutivePositivePolls >= minKeepAliveHits) {
                    this.lastConfirmedPresenceMs = nowMs;
                }
            } else {
                this.consecutivePositivePolls = 0;
                if (this.presenceStartMs >= 0L && this.lastPositivePollMs >= 0L
                        && (nowMs - this.lastPositivePollMs) > dipToleranceMs) {
                    this.presenceStartMs = -1L;
                    this.positiveHitsInStreak = 0;
                }
                if (this.visible
                        && (this.lastConfirmedPresenceMs < 0L
                            || (nowMs - this.lastConfirmedPresenceMs) >= hideDelayMs)) {
                    this.visible = false;
                    this.presenceStartMs = -1L;
                    this.positiveHitsInStreak = 0;
                }
            }
            return this.visible != wasVisible;
        }

        public void forceVisible(long nowMs) {
            this.visible = true;
            this.lastPositivePollMs = nowMs;
            this.lastConfirmedPresenceMs = nowMs;
            if (this.presenceStartMs < 0L) {
                this.presenceStartMs = nowMs;
            }
        }

        public boolean isVisible() {
            return visible;
        }
    }

    public static final boolean DEFAULT_OCCUPIED_ONLY = true;

    private final List<VideoPanel> videoPanels = new ArrayList<>();
    private final Map<String, OccupancyState> occupancyStates = new HashMap<>();
    private boolean occupiedOnlyMode = DEFAULT_OCCUPIED_ONLY;
    private final javax.swing.Timer occupancyTimer;
    private volatile YoloPoseDetector sharedDetector;
    private volatile SeizureDetector sharedSeizureDetector;
    private volatile FaceIdentityDetector sharedIdentityDetector;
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
    private StripOrientation stripOrientation = StripOrientation.NONE;
    private int currentPage = 0;

    // Shared overlay & zone editing states
    private boolean showSkeleton = true;
    private boolean showDebugStats = true;
    private boolean showSparkline = true;
    private VideoPanel.ZoneDrawMode zoneDrawMode = VideoPanel.ZoneDrawMode.NONE;
    private TrackedPerson.TransformerMode transformerMode = TrackedPerson.TransformerMode.CORROBORATE;
    private double warningDelaySec = TrackedPerson.DEFAULT_WARNING_DELAY_SEC;
    private double confirmAfterWarningSec = TrackedPerson.DEFAULT_CONFIRM_AFTER_WARNING_SEC;
    private volatile boolean suppressFamilyAlerts = true;
    private volatile boolean screenLocked = false;
    private volatile Map<String, WhatsAppStatusReporter.CameraStatus> cameraStatusCache = Map.of();
    private final ZoneStore zoneStore = new ZoneStore();

    private final JLabel statusLabel;

    public VideoGridPanel() {
        setLayout(new BorderLayout());
        setBackground(DarkTheme.BG_DARKEST);

        statusLabel = new JLabel("Initializing GPU Pose & Seizure Transformer models...", SwingConstants.CENTER);
        statusLabel.setForeground(DarkTheme.ACCENT_SKY);
        statusLabel.setFont(new Font("SansSerif", Font.BOLD, 16));
        add(statusLabel, BorderLayout.CENTER);

        occupancyTimer = new javax.swing.Timer(500, e -> pollOccupancyStates());
        occupancyTimer.setRepeats(true);
        occupancyTimer.start();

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
                String summary = String.format("AI Ready (%dms) | YOLO11s: %s | TX: %s (%d-D)",
                        elapsedMs, yoloEp, txEp, tx.getExpectedFeatureDim());
                logger.info(summary);
                initFaceIdentityAsync();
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

    /** Loads optional household face recognition off the critical startup path so live cameras connect immediately. */
    private void initFaceIdentityAsync() {
        Thread t = new Thread(() -> {
            try {
                FaceIdentityDetector idDet = new FaceIdentityDetector();
                if (!idDet.isReady()) {
                    idDet.close();
                    return;
                }
                sharedIdentityDetector = idDet;
                SwingUtilities.invokeLater(() -> {
                    for (VideoPanel p : videoPanels) {
                        p.setFaceIdentityDetector(idDet);
                    }
                    Consumer<String> listener = onModelsReadyListener;
                    if (listener != null && sharedDetector != null && sharedSeizureDetector != null) {
                        String summary = String.format("AI Ready | YOLO11s: %s | TX: %s (%d-D) | ID: %d",
                                sharedDetector.isCudaEnabled() ? "CUDA" : "CPU",
                                sharedSeizureDetector.isCudaEnabled() ? "CUDA" : "CPU",
                                sharedSeizureDetector.getExpectedFeatureDim(),
                                idDet.getProfileCount());
                        listener.accept(summary);
                    }
                });
            } catch (Exception e) {
                logger.warn("Background FaceIdentityDetector load failed: {}", e.getMessage());
            }
        }, "face-id-init");
        t.setDaemon(true);
        t.start();
    }

    public boolean isModelsReady() { return modelsReady; }

    public void setOnModelsReadyListener(Consumer<String> listener) {
        this.onModelsReadyListener = listener;
        if (modelsReady && listener != null && sharedDetector != null && sharedSeizureDetector != null) {
            FaceIdentityDetector idDet = sharedIdentityDetector;
            String idPart = (idDet != null && idDet.isReady()) ? (" | ID: " + idDet.getProfileCount()) : "";
            String summary = String.format("AI Ready | YOLO11s: %s | TX: %s (%d-D)%s",
                    sharedDetector.isCudaEnabled() ? "CUDA" : "CPU",
                    sharedSeizureDetector.isCudaEnabled() ? "CUDA" : "CPU",
                    sharedSeizureDetector.getExpectedFeatureDim(),
                    idPart);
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

    public void setEscalationDelays(double warningDelaySec, double confirmAfterWarningSec) {
        this.warningDelaySec = Math.max(0.0, warningDelaySec);
        this.confirmAfterWarningSec = Math.max(0.0, confirmAfterWarningSec);
        for (VideoPanel p : videoPanels) {
            p.setEscalationDelays(this.warningDelaySec, this.confirmAfterWarningSec);
        }
    }

    public void setSuppressFamilyAlerts(boolean suppress) {
        this.suppressFamilyAlerts = suppress;
        for (VideoPanel p : videoPanels) {
            p.setSuppressFamilyAlerts(suppress);
        }
    }

    public boolean isSuppressFamilyAlerts() {
        return suppressFamilyAlerts;
    }

    public void setScreenLocked(boolean locked) {
        this.screenLocked = locked;
        for (VideoPanel p : videoPanels) {
            p.setScreenLocked(locked);
        }
        if (!locked) {
            repaint();
        }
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

    public StripOrientation getStripOrientation() {
        return stripOrientation;
    }

    /** Switches between normal grid mode ({@link StripOrientation#NONE}) and 1-column/1-row dock strip layout. */
    public void setStripOrientation(StripOrientation orientation) {
        StripOrientation next = (orientation != null) ? orientation : StripOrientation.NONE;
        if (this.stripOrientation == next) return;
        this.stripOrientation = next;
        this.focusedPanel = null;
        this.currentPage = 0;
        boolean compact = (next != StripOrientation.NONE);
        for (VideoPanel p : videoPanels) {
            p.setCompactOverlayMode(compact);
        }
        rebuildVisibleGrid();
    }

    /** Computes {@code [rows, cols]} for docked edge-strip layout. */
    public static int[] computeStripDimensions(int count, StripOrientation orientation) {
        int n = Math.max(1, count);
        if (orientation == StripOrientation.VERTICAL) {
            return new int[]{n, 1};
        }
        if (orientation == StripOrientation.HORIZONTAL) {
            return new int[]{1, n};
        }
        return computeGridDimensions(n, GridMode.AUTO_FIT);
    }

    /**
     * Computes tightly packed 16:9 tile dimensions {@code [tileW, tileH]} for docked edge-strip
     * layout so 1–4 cameras stack cleanly without large black letterbox gaps while larger camera
     * counts automatically shrink to fit the full strip.
     */
    public static int[] computeStripTileSize(int containerW, int containerH, int count,
                                             StripOrientation orientation, int gap) {
        int n = Math.max(1, count);
        int g = Math.max(0, gap);
        int availW = Math.max(1, containerW);
        int availH = Math.max(1, containerH);
        if (orientation == StripOrientation.VERTICAL) {
            int maxEvenH = Math.max(1, (availH - g * (n - 1)) / n);
            int ideal16x9H = Math.max(1, (int) Math.round(availW * 9.0 / 16.0));
            return new int[]{availW, Math.min(ideal16x9H, maxEvenH)};
        }
        if (orientation == StripOrientation.HORIZONTAL) {
            int maxEvenW = Math.max(1, (availW - g * (n - 1)) / n);
            int ideal16x9W = Math.max(1, (int) Math.round(availH * 16.0 / 9.0));
            return new int[]{Math.min(ideal16x9W, maxEvenW), availH};
        }
        return new int[]{availW, availH};
    }

    /** Custom single-axis strip layout packing tiles at 16:9 from the top/left with no letterbox voids. */
    private static final class StripLayoutManager implements LayoutManager {
        private final StripOrientation orientation;
        private final int gap;

        StripLayoutManager(StripOrientation orientation, int gap) {
            this.orientation = orientation;
            this.gap = gap;
        }

        @Override public void addLayoutComponent(String name, Component comp) {}
        @Override public void removeLayoutComponent(Component comp) {}
        @Override public Dimension preferredLayoutSize(Container parent) { return new Dimension(240, 180); }
        @Override public Dimension minimumLayoutSize(Container parent) { return new Dimension(120, 90); }

        @Override
        public void layoutContainer(Container parent) {
            int n = parent.getComponentCount();
            if (n == 0) return;
            Insets ins = parent.getInsets();
            int x0 = ins.left;
            int y0 = ins.top;
            int availW = Math.max(1, parent.getWidth() - ins.left - ins.right);
            int availH = Math.max(1, parent.getHeight() - ins.top - ins.bottom);
            int[] sz = computeStripTileSize(availW, availH, n, orientation, gap);
            int tileW = sz[0];
            int tileH = sz[1];

            for (int i = 0; i < n; i++) {
                Component c = parent.getComponent(i);
                if (orientation == StripOrientation.VERTICAL) {
                    c.setBounds(x0, y0 + i * (tileH + gap), tileW, tileH);
                } else {
                    c.setBounds(x0 + i * (tileW + gap), y0, tileW, tileH);
                }
            }
        }
    }

    public void prevPage() {
        if (focusedPanel != null) {
            focusedPanel = null;
        }
        int totalPages = computePageCount(getDisplayedPanels().size(), gridMode);
        if (totalPages <= 1) return;
        currentPage = (currentPage - 1 + totalPages) % totalPages;
        rebuildVisibleGrid();
    }

    public void nextPage() {
        if (focusedPanel != null) {
            focusedPanel = null;
        }
        int totalPages = computePageCount(getDisplayedPanels().size(), gridMode);
        if (totalPages <= 1) return;
        currentPage = (currentPage + 1) % totalPages;
        rebuildVisibleGrid();
    }

    public boolean isOccupiedOnlyMode() {
        return occupiedOnlyMode;
    }

    /**
     * Enables or disables {@code Occupied Only} filtering. Hidden cameras continue running
     * RTSP decode + AI inference in the background and appear automatically after 3 s of
     * sustained presence (or immediately on alarm/recording), hiding after 60 s empty.
     */
    public void setOccupiedOnlyMode(boolean enabled) {
        if (this.occupiedOnlyMode == enabled) return;
        this.occupiedOnlyMode = enabled;
        this.currentPage = 0;
        if (enabled && focusedPanel != null) {
            OccupancyState st = occupancyStates.get(focusedPanel.getCameraName());
            if (st == null || !st.isVisible()) {
                focusedPanel = null;
            }
        }
        if (!modelsReady && videoPanels.isEmpty()) {
            notifyPageState();
            return;
        }
        pollOccupancyStates();
        rebuildVisibleGrid();
    }

    private void pollOccupancyStates() {
        refreshCameraStatusCache();
        if (videoPanels.isEmpty()) return;
        long nowMs = System.currentTimeMillis();
        boolean anyVisibilityChanged = false;
        for (VideoPanel panel : videoPanels) {
            OccupancyState state = occupancyStates.computeIfAbsent(
                    panel.getCameraName(), k -> new OccupancyState());
            boolean changed = state.update(panel.hasActivePerson(), panel.hasUrgentActivity(), nowMs);
            if (changed) {
                anyVisibilityChanged = true;
            }
        }
        if (occupiedOnlyMode && anyVisibilityChanged) {
            if (focusedPanel != null) {
                OccupancyState focusedState = occupancyStates.get(focusedPanel.getCameraName());
                if (focusedState == null || !focusedState.isVisible()) {
                    focusedPanel = null;
                }
            }
            rebuildVisibleGrid();
        }
    }

    /**
     * Rebuilds the thread-safe per-camera status cache read by the WhatsApp status reporter
     * (Issue #16). Runs on the EDT every 500 ms alongside occupancy polling.
     */
    private void refreshCameraStatusCache() {
        Map<String, WhatsAppStatusReporter.CameraStatus> next = new java.util.LinkedHashMap<>();
        for (VideoPanel p : videoPanels) {
            if (!p.isMonitoringActive()) {
                continue;
            }
            boolean live = p.isStreamLive();
            next.put(p.getCameraName(), new WhatsAppStatusReporter.CameraStatus(
                    p.getCameraName(),
                    live,
                    live ? "" : p.getConnectionStatusText(),
                    live && p.hasRecentActivePerson(VideoPanel.RECENT_ACTIVITY_LOOKBACK_MS),
                    live ? p.getRecentRecognizedNames(VideoPanel.RECENT_ACTIVITY_LOOKBACK_MS) : java.util.Set.of()));
        }
        this.cameraStatusCache = java.util.Collections.unmodifiableMap(next);
    }

    /** Thread-safe snapshot of connected camera tiles (online state, presence, recognised names). */
    public Map<String, WhatsAppStatusReporter.CameraStatus> getCameraStatusSnapshot() {
        return cameraStatusCache;
    }

    private List<VideoPanel> getDisplayedPanels() {
        if (!occupiedOnlyMode) {
            return videoPanels;
        }
        List<VideoPanel> active = new ArrayList<>(videoPanels.size());
        for (VideoPanel panel : videoPanels) {
            OccupancyState state = occupancyStates.get(panel.getCameraName());
            if (state != null && state.isVisible()) {
                active.add(panel);
            }
        }
        return active;
    }

    /**
     * Ensures the specified camera is visible (jumping to its page if paged, or switching
     * focus if maximized). Used automatically when an off-page camera triggers a seizure alarm.
     */
    public boolean jumpToCamera(String cameraName) {
        if (cameraName == null) return false;
        OccupancyState state = occupancyStates.computeIfAbsent(cameraName, k -> new OccupancyState());
        state.forceVisible(System.currentTimeMillis());

        List<VideoPanel> displayed = getDisplayedPanels();
        for (int i = 0; i < displayed.size(); i++) {
            VideoPanel p = displayed.get(i);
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
        occupancyStates.clear();
        focusedPanel = null;
        currentPage = 0;

        for (Map.Entry<String, String> entry : cameras.entrySet()) {
            createAndStartPanel(entry.getKey(), entry.getValue(), stream, username, password, useGpu);
        }
        refreshCameraStatusCache();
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
        refreshCameraStatusCache();
        rebuildVisibleGrid();
    }

    private void createAndStartPanel(String name, String ip, String stream,
                                     String username, String password, boolean useGpu) {
        VideoPanel panel = new VideoPanel(sharedDetector, sharedSeizureDetector);
        panel.setSnapshotListener(snapshotListener);
        panel.setAlarmManager(alarmManager);
        panel.setZoneStore(zoneStore);
        panel.setTransformerMode(transformerMode);
        panel.setEscalationDelays(warningDelaySec, confirmAfterWarningSec);
        panel.setFaceIdentityDetector(sharedIdentityDetector);
        panel.setSuppressFamilyAlerts(suppressFamilyAlerts);
        panel.setScreenLocked(screenLocked);
        panel.setCompactOverlayMode(stripOrientation != StripOrientation.NONE);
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
        occupancyStates.putIfAbsent(name, new OccupancyState());
        panel.play(name, ip, 554, stream, username, password, useGpu);
    }

    private void rebuildVisibleGrid() {
        removeAll();
        int totalConnected = videoPanels.size();

        if (totalConnected == 0) {
            setLayout(new BorderLayout());
            statusLabel.setBorder(null);
            statusLabel.setForeground(DarkTheme.TEXT_MUTED);
            statusLabel.setText("No active cameras connected.");
            add(statusLabel, BorderLayout.CENTER);
            revalidate();
            repaint();
            notifyPageState();
            return;
        }

        List<VideoPanel> displayed = getDisplayedPanels();
        int totalDisplayed = displayed.size();

        if (occupiedOnlyMode && totalDisplayed == 0) {
            focusedPanel = null;
            statusLabel.setForeground(DarkTheme.TEXT_MUTED);
            if (stripOrientation != StripOrientation.NONE) {
                setLayout(new BorderLayout());
                statusLabel.setFont(new Font("SansSerif", Font.BOLD, 12));
                statusLabel.setText(stripOrientation == StripOrientation.VERTICAL
                        ? String.format("<html><center>Occupied Only<br/>0 / %d active<br/>Monitoring...</center></html>", totalConnected)
                        : String.format("Occupied Only — 0 / %d active (monitoring in background)", totalConnected));
                statusLabel.setBorder(BorderFactory.createEmptyBorder(8, 8, 8, 8));
                add(statusLabel, BorderLayout.CENTER);
            } else {
                setLayout(new BorderLayout(0, 12));
                statusLabel.setFont(new Font("SansSerif", Font.BOLD, 16));
                statusLabel.setText(String.format(
                        "Occupied Only — monitoring %d camera%s in background (no people detected)",
                        totalConnected, totalConnected == 1 ? "" : "s"));
                statusLabel.setBorder(BorderFactory.createEmptyBorder(18, 12, 6, 12));
                add(statusLabel, BorderLayout.NORTH);
                if (telemetryPanel != null) {
                    JPanel centerWrap = new JPanel(new GridBagLayout());
                    centerWrap.setBackground(DarkTheme.BG_DARKEST);
                    telemetryPanel.setPreferredSize(new Dimension(460, 280));
                    centerWrap.add(telemetryPanel);
                    add(centerWrap, BorderLayout.CENTER);
                }
            }
            revalidate();
            repaint();
            notifyPageState();
            return;
        }

        if (focusedPanel != null && displayed.contains(focusedPanel)) {
            setLayout(new BorderLayout());
            add(focusedPanel, BorderLayout.CENTER);
            revalidate();
            repaint();
            notifyPageState();
            return;
        }
        focusedPanel = null;

        // Docked strip layout: single column (Left/Right) or single row (Top/Bottom), 16:9 packed
        if (stripOrientation != StripOrientation.NONE) {
            setLayout(new StripLayoutManager(stripOrientation, 4));
            for (VideoPanel p : displayed) {
                add(p);
            }
            revalidate();
            repaint();
            notifyPageState();
            return;
        }

        int totalPages = computePageCount(totalDisplayed, gridMode);
        if (currentPage >= totalPages) currentPage = totalPages - 1;
        if (currentPage < 0) currentPage = 0;

        int startIdx;
        int endIdx;
        if (gridMode.getMaxPerPage() <= 0) {
            startIdx = 0;
            endIdx = totalDisplayed;
        } else {
            startIdx = currentPage * gridMode.getMaxPerPage();
            endIdx = Math.min(totalDisplayed, startIdx + gridMode.getMaxPerPage());
        }

        int visibleCount = endIdx - startIdx;
        int[] dims = computeGridDimensions(visibleCount, gridMode);
        setLayout(new GridLayout(dims[0], dims[1], 5, 5));

        for (int i = startIdx; i < endIdx; i++) {
            add(displayed.get(i));
        }

        // Fill spare grid slot(s): place live CPU/GPU System Telemetry in the first spare cell!
        int totalCells = dims[0] * dims[1];
        for (int pad = visibleCount; pad < totalCells; pad++) {
            if (pad == visibleCount && telemetryPanel != null) {
                telemetryPanel.setPreferredSize(null);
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
        if (getDisplayedPanels().size() <= 1) return;
        focusedPanel = (focusedPanel == target) ? null : target;
        rebuildVisibleGrid();
    }

    private void notifyPageState() {
        Consumer<PageState> listener = this.pageStateListener;
        if (listener != null) {
            int totalConnected = videoPanels.size();
            int totalDisplayed = getDisplayedPanels().size();
            int pages = computePageCount(totalDisplayed, gridMode);
            String focusName = (focusedPanel != null) ? focusedPanel.getCameraName() : null;
            listener.accept(new PageState(
                    currentPage + 1, pages, totalDisplayed, totalConnected, gridMode, focusName, occupiedOnlyMode));
        }
    }

    public void setSelectedCamera(String cameraName) {
        this.selectedCameraName = cameraName;
        for (VideoPanel panel : videoPanels) {
            panel.setSelected(panel.getCameraName().equals(cameraName));
        }
    }

    /**
     * Stops all active cameras in parallel using two-phase shutdown (non-blocking signal
     * to all feeds first, then a shared 500 ms total join budget instead of serial 1.2 s/cam waits).
     */
    public void stop() {
        this.cameraStatusCache = Map.of();
        if (videoPanels.isEmpty()) return;
        List<VideoPanel> snapshot = new ArrayList<>(videoPanels);
        for (VideoPanel panel : snapshot) {
            panel.signalStopAsync();
        }
        long deadlineMs = System.currentTimeMillis() + 500L;
        for (VideoPanel panel : snapshot) {
            long rem = Math.max(10L, deadlineMs - System.currentTimeMillis());
            panel.awaitStop(rem, rem, 2500L);
        }
    }

    public boolean hasActiveRecording() {
        for (VideoPanel panel : videoPanels) {
            if (panel.isRecording()) return true;
        }
        return false;
    }

    public void release() {
        if (occupancyTimer != null) {
            occupancyTimer.stop();
        }
        stop();
        List<VideoPanel> snapshot = new ArrayList<>(videoPanels);
        videoPanels.clear();
        occupancyStates.clear();
        this.cameraStatusCache = Map.of();
        for (VideoPanel panel : snapshot) {
            panel.release();
        }
        if (sharedDetector != null) {
            sharedDetector.close();
            sharedDetector = null;
        }
        if (sharedSeizureDetector != null) {
            sharedSeizureDetector.close();
            sharedSeizureDetector = null;
        }
        if (sharedIdentityDetector != null) {
            sharedIdentityDetector.close();
            sharedIdentityDetector = null;
        }
    }
}

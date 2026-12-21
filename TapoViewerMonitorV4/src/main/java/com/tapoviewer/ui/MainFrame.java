package com.tapoviewer.ui;

import com.tapoviewer.model.AppConfigStore;
import com.tapoviewer.model.TrackedPerson;
import io.github.hyeonmo.models.ptz.PtzType;

import javax.swing.*;
import java.awt.*;
import java.awt.event.ActionEvent;
import java.awt.event.KeyEvent;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.awt.image.BufferedImage;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Main application window with dark monitoring toolbar, grid layout &amp; pagination controls,
 * offline camera status/retry/LAN-scan bar, active seizure alarm banner (with automatic
 * jump-to-camera), and collapsible right sidebar.
 */
public class MainFrame extends JFrame {
    private final VideoGridPanel videoGridPanel;
    private final ControlPanel controlPanel;
    private final AlarmManager alarmManager = new AlarmManager();
    private final WhatsAppAlertService whatsAppAlertService = new WhatsAppAlertService();
    private final AppConfigStore appConfigStore = new AppConfigStore();
    private final SystemTelemetryMonitor telemetryMonitor = new SystemTelemetryMonitor();
    private final WhatsAppStatusReporter statusReporter;
    private volatile String latestAiSummary = "";
    private final ScreenLockMonitor screenLockMonitor = new ScreenLockMonitor();
    private final DockManager dockManager = new DockManager();
    private final JSplitPane splitPane;
    private final JPanel topToolbar;
    private final JPanel gridControlBar;
    private final JPanel sidebarWrapper;
    private final JPanel sidebarColumn;
    private final JPanel dockHeaderBar;

    // WhatsApp status feed controls (Issue #16)
    private record IntervalOption(int minutes) {
        @Override public String toString() { return minutes <= 0 ? "Off" : (minutes / 60) + "h"; }
    }
    private final JComboBox<IntervalOption> statusIntervalCombo = new JComboBox<>();
    private final JCheckBox quietHoursCheck = new JCheckBox("Quiet 23–07", true);
    private final JButton sendStatusBtn = new JButton("Send Status");
    private final JLabel whatsAppFeedLabel = new JLabel("WhatsApp off");

    // Dock Strip Mode controls & state (Issue #13)
    private final JComboBox<DockManager.DockEdge> dockEdgeCombo =
            new JComboBox<>(DockManager.DockEdge.values());
    private final JComboBox<DockManager.StripSize> dockSizeCombo =
            new JComboBox<>(DockManager.StripSize.values());
    private final JCheckBox dockReserveSpaceCheck = new JCheckBox("Reserve Space", true);
    private final JButton dockUndockBtn = new JButton("⤢");
    private final JButton dockEdgeCycleBtn = new JButton("R");
    private final JButton dockSizeCycleBtn = new JButton("M");
    private final JToggleButton dockReserveToggleBtn = new JToggleButton("Pin", true);
    private final JLabel dockStatusLabel = new JLabel("● OK");
    private final JButton dockAckBtn = new JButton("Ack");
    private final JToggleButton dockMuteBtn = new JToggleButton("🔇");

    private DockManager.DockEdge activeDockEdge = DockManager.DockEdge.OFF;
    private DockManager.DockEdge lastDockedEdge = DockManager.DockEdge.RIGHT;
    private DockManager.StripSize activeDockSize = DockManager.StripSize.MEDIUM;
    private boolean dockReserveSpace = true;
    private boolean updatingDockControls = false;
    private boolean dockRestorePending = false;
    private boolean whatsAppRestoreDone = false;
    private boolean hasOfflineCameras = false;
    private boolean alarmActive = false;
    private boolean dockFlashBright = false;
    private String lastAlarmCamera = null;
    private String lastAlarmReason = null;
    private VideoGridPanel.PageState lastPageState = null;
    private Rectangle savedNormalBounds = new Rectangle(100, 80, 1380, 860);
    private int savedNormalExtendedState = JFrame.NORMAL;
    private boolean savedNormalSidebarVisible = true;
    private Rectangle baseScreenBounds = null;
    private Insets baseScreenInsets = null;
    private final javax.swing.Timer dockAlertFlashTimer;

    // Top alert & AI status toolbar
    private final JLabel aiStatusLabel = new JLabel("Loading AI Models...");
    private final JLabel sysTelemetryBadge = new JLabel("CPU --% | GPU --%");
    private final JLabel alarmBannerLabel = new JLabel("  MONITORING — NORMAL  ");
    private final JButton ackBtn = new JButton("Acknowledge");
    private final JToggleButton muteBtn = new JToggleButton("Mute");
    private final JCheckBox occupiedOnlyCheck = new JCheckBox("Occupied Only", VideoGridPanel.DEFAULT_OCCUPIED_ONLY);
    private final JCheckBox ignoreFamilyCheck = new JCheckBox("Ignore Family", true);
    private final JCheckBox popupAlertsCheck = new JCheckBox("Popup Alerts", false);
    private final JCheckBox whatsAppAlertsCheck = new JCheckBox("WhatsApp", false);
    private final JButton snoozeBtn = new JButton("Snooze 2m");
    private final JButton testAlarmBtn = new JButton("Test Alarm");
    private JButton sidebarChevronBtn;
    private boolean sidebarVisible = true;

    // Grid layout & pagination strip
    private record DelayOption(int seconds) {
        @Override public String toString() { return seconds + "s"; }
    }
    private final JComboBox<VideoGridPanel.GridMode> gridModeCombo =
            new JComboBox<>(VideoGridPanel.GridMode.values());
    private final JComboBox<TrackedPerson.TransformerMode> aiModeCombo =
            new JComboBox<>(TrackedPerson.TransformerMode.values());
    private final JComboBox<DelayOption> warnDelayCombo = new JComboBox<>();
    private final JComboBox<DelayOption> confirmDelayCombo = new JComboBox<>();
    private final JButton prevPageBtn = new JButton("◀ Prev");
    private final JLabel pageInfoLabel = new JLabel("Page 1 / 1");
    private final JButton nextPageBtn = new JButton("Next ▶");
    private final JCheckBox showOfflineCheck = new JCheckBox("Show Offline Tiles", false);

    // Bottom offline-cameras notification strip
    private final JPanel offlineBar = new JPanel(new BorderLayout(8, 0));
    private final JLabel offlineLabel = new JLabel("");
    private final JButton retryOfflineBtn = new JButton("Retry Offline");
    private final JButton scanLanBtn = new JButton("Scan LAN");

    private int lastDividerLocation = 1040;
    private final javax.swing.Timer snoozeDisplayTimer;
    private final boolean liveSession;
    private volatile boolean shuttingDown = false;

    public MainFrame() {
        this(true);
    }

    MainFrame(boolean liveSession) {
        this.liveSession = liveSession;
        setTitle("TapoViewerMonitor V4 — eGPU Seizure Monitor");
        setDefaultCloseOperation(JFrame.DO_NOTHING_ON_CLOSE);
        setAutoRequestFocus(false);
        setSize(1380, 860);
        setMinimumSize(new Dimension(980, 640));
        setLayout(new BorderLayout());
        setIconImage(createWindowIcon());

        alarmManager.setWhatsAppAlertService(whatsAppAlertService);
        whatsAppAlertService.setAlertsGroupName(appConfigStore.getWhatsAppAlertsGroup());
        whatsAppAlertService.setStatusGroupName(appConfigStore.getWhatsAppStatusGroup());
        videoGridPanel = new VideoGridPanel();
        videoGridPanel.setAlarmManager(alarmManager);
        videoGridPanel.setTelemetryMonitor(telemetryMonitor);
        videoGridPanel.setEscalationDelays(
                appConfigStore.getWarningDelaySeconds(),
                appConfigStore.getConfirmDelaySeconds());
        videoGridPanel.setSuppressFamilyAlerts(appConfigStore.isSuppressFamilyAlerts());
        controlPanel = new ControlPanel(videoGridPanel);

        // WhatsApp status & health feed to the "Monitor Status" group (Issue #16)
        statusReporter = new WhatsAppStatusReporter(whatsAppAlertService, this::buildMonitorSnapshot);
        statusReporter.setHeartbeatIntervalMinutes(appConfigStore.getWhatsAppStatusIntervalMinutes());
        statusReporter.setQuietHoursEnabled(appConfigStore.isWhatsAppQuietHoursEnabled());
        alarmManager.setStatusReporter(statusReporter);
        if (liveSession) {
            statusReporter.start();
        }

        telemetryMonitor.addListener(snap -> SwingUtilities.invokeLater(() -> {
            sysTelemetryBadge.setText(snap.toCompactBadge());
            double peak = Math.max(snap.cpuPercent(), snap.gpuUtilPercent());
            sysTelemetryBadge.setForeground(peak >= 88.0 ? DarkTheme.STATUS_ALARM
                    : (peak >= 70.0 ? DarkTheme.STATUS_WARN : DarkTheme.TEXT_MUTED));
        }));
        if (liveSession) {
            telemetryMonitor.start();
        }

        screenLockMonitor.addListener(locked -> SwingUtilities.invokeLater(() -> {
            videoGridPanel.setScreenLocked(locked);
        }));
        if (liveSession) {
            screenLockMonitor.start();
        }

        // Load saved dock preferences (applied after window opens if saved as docked)
        DockManager.DockEdge savedDockEdge = DockManager.DockEdge.fromName(appConfigStore.getDockEdge());
        activeDockSize = DockManager.StripSize.fromName(appConfigStore.getDockSize());
        dockReserveSpace = appConfigStore.isDockReserveSpace();
        if (savedDockEdge.isDocked()) {
            lastDockedEdge = savedDockEdge;
            dockRestorePending = true;
            setFocusableWindowState(false);
        }

        // Left pane: Grid/Pagination bar + VideoGridPanel + Offline camera bar
        JPanel leftWorkspace = new JPanel(new BorderLayout());
        leftWorkspace.setBackground(DarkTheme.BG_DARKEST);
        gridControlBar = buildGridControlBar();
        leftWorkspace.add(gridControlBar, BorderLayout.NORTH);
        leftWorkspace.add(videoGridPanel, BorderLayout.CENTER);
        leftWorkspace.add(buildOfflineBar(), BorderLayout.SOUTH);

        topToolbar = buildTopToolbar();
        dockHeaderBar = buildDockHeaderBar();
        dockHeaderBar.setVisible(false);

        JPanel northContainer = new JPanel();
        northContainer.setLayout(new BoxLayout(northContainer, BoxLayout.Y_AXIS));
        northContainer.setBackground(DarkTheme.BG_DARKEST);
        northContainer.add(topToolbar);
        northContainer.add(dockHeaderBar);
        add(northContainer, BorderLayout.NORTH);

        sidebarWrapper = new JPanel(new BorderLayout());
        sidebarWrapper.setBackground(DarkTheme.BG_DARKEST);
        sidebarWrapper.add(buildSidebarChevronStrip(), BorderLayout.WEST);
        sidebarColumn = new JPanel(new BorderLayout());
        sidebarColumn.setBackground(DarkTheme.BG_SURFACE);
        sidebarColumn.add(controlPanel, BorderLayout.CENTER);
        sidebarColumn.add(buildWhatsAppStatusCard(), BorderLayout.SOUTH);
        sidebarWrapper.add(sidebarColumn, BorderLayout.CENTER);

        splitPane = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT, leftWorkspace, sidebarWrapper);
        splitPane.setResizeWeight(1.0);
        splitPane.setDividerSize(5);
        splitPane.setBorder(null);
        add(splitPane, BorderLayout.CENTER);

        dockAlertFlashTimer = new javax.swing.Timer(450, e -> {
            if (!alarmActive || !activeDockEdge.isDocked()) {
                return;
            }
            dockFlashBright = !dockFlashBright;
            Color borderColor = dockFlashBright ? DarkTheme.STATUS_ALARM : new Color(110, 20, 20);
            getRootPane().setBorder(BorderFactory.createLineBorder(borderColor, 3));
        });

        // Wire AI model readiness (controlPanel.onModelsReady() runs exactly once)
        final boolean[] initialConnectTriggered = {false};
        videoGridPanel.setOnModelsReadyListener(statusText -> {
            latestAiSummary = statusText;
            aiStatusLabel.setText(statusText);
            aiStatusLabel.setForeground(statusText.contains("Error") ? DarkTheme.STATUS_ALARM : DarkTheme.STATUS_OK);
            if (liveSession && !statusText.contains("Error") && !initialConnectTriggered[0]) {
                initialConnectTriggered[0] = true;
                controlPanel.onModelsReady();
            }
        });

        // Wire pagination state updates
        videoGridPanel.setPageStateListener(state -> SwingUtilities.invokeLater(() -> {
            lastPageState = state;
            if (state.focusedCamera() != null) {
                pageInfoLabel.setText("Focus: " + state.focusedCamera() + " (double-click to exit)");
                prevPageBtn.setEnabled(false);
                nextPageBtn.setEnabled(false);
            } else if (state.occupiedOnly()) {
                pageInfoLabel.setText(String.format("Page %d / %d (%d / %d occupied)",
                        state.currentPage(), state.totalPages(), state.visibleCameras(), state.totalCameras()));
                boolean multiPage = state.totalPages() > 1;
                prevPageBtn.setEnabled(multiPage);
                nextPageBtn.setEnabled(multiPage);
            } else {
                pageInfoLabel.setText(String.format("Page %d / %d (%d cams)",
                        state.currentPage(), state.totalPages(), state.totalCameras()));
                boolean multiPage = state.totalPages() > 1;
                prevPageBtn.setEnabled(multiPage);
                nextPageBtn.setEnabled(multiPage);
            }
            updateDockHeaderState();
        }));

        // Wire offline camera status strip
        controlPanel.setCameraStatusListener((onlineCount, offlineMap) -> SwingUtilities.invokeLater(() -> {
            hasOfflineCameras = !offlineMap.isEmpty();
            if (offlineMap.isEmpty()) {
                offlineBar.setVisible(false);
            } else {
                String summary = offlineMap.entrySet().stream()
                        .map(e -> {
                            String reason = controlPanel.getOfflineReason(e.getKey());
                            String detail = (reason != null && !reason.isBlank())
                                    ? shortIp(e.getValue()) + ": " + reason
                                    : shortIp(e.getValue());
                            return e.getKey() + " (" + detail + ")";
                        })
                        .collect(Collectors.joining(", "));
                offlineLabel.setText("  Offline (" + offlineMap.size() + "): " + summary);
                offlineLabel.setToolTipText("LAN/ARP unreachable = camera not answering on local LAN (try rebooting camera in Tapo app or checking Wi-Fi booster); RTSP closed = check Privacy Mode or Third-Party Compatibility.");
                offlineBar.setVisible(!activeDockEdge.isDocked());
            }
        }));

        // Wire live alarm banner + auto-jump to off-page alarm camera (never steals window focus)
        alarmManager.setUiAlertListener((cam, reason) -> SwingUtilities.invokeLater(() -> handleUiAlert(cam, reason)));

        snoozeDisplayTimer = new javax.swing.Timer(1000, e -> updateSnoozeButtonText());
        snoozeDisplayTimer.start();

        installKeyboardShortcuts();

        addWindowListener(new WindowAdapter() {
            @Override
            public void windowOpened(WindowEvent e) {
                // Restore persisted WhatsApp toggle once at initial launch (Issue #16 bonus)
                if (!whatsAppRestoreDone) {
                    whatsAppRestoreDone = true;
                    if (appConfigStore.isWhatsAppEnabled() && !whatsAppAlertsCheck.isSelected()) {
                        whatsAppAlertsCheck.setSelected(true);
                        applyWhatsAppToggle(true, false);
                    }
                }
                if (dockRestorePending) {
                    dockRestorePending = false;
                    DockManager.DockEdge target = DockManager.DockEdge.fromName(appConfigStore.getDockEdge());
                    if (target.isDocked()) {
                        SwingUtilities.invokeLater(() -> applyDockMode(target, activeDockSize, dockReserveSpace, false));
                    }
                }
            }

            @Override
            public void windowClosing(WindowEvent e) {
                initiateFastShutdown();
            }
        });
    }

    /** Releases timers, background workers, and window peer without exiting the JVM (for unit tests). */
    void releaseForTest() {
        shuttingDown = true;
        dockAlertFlashTimer.stop();
        snoozeDisplayTimer.stop();
        dispose();
        statusReporter.shutdown();
        dockManager.shutdown();
        screenLockMonitor.stop();
        telemetryMonitor.shutdown();
        controlPanel.release();
        alarmManager.shutdown();
        videoGridPanel.release();
    }

    private void initiateFastShutdown() {
        if (shuttingDown) return;
        shuttingDown = true;

        // 1. Release any active X11 edge strut immediately before hiding/disposing the window
        dockAlertFlashTimer.stop();
        if (activeDockEdge.isDocked()) {
            dockManager.clearX11StrutSync(getTitle());
        }

        // 2. Immediately hide & dispose window on EDT so clicking 'X' feels instantaneous
        boolean recordingActive = videoGridPanel.hasActiveRecording();
        snoozeDisplayTimer.stop();
        setVisible(false);
        dispose();

        // 3. Fail-safe watchdog in case native FFmpeg/CUDA/ONNX teardown stalls on a dead RTSP socket
        long watchdogMs = recordingActive ? 4500L : 3000L;
        Thread watchdog = new Thread(() -> {
            try {
                Thread.sleep(watchdogMs);
            } catch (InterruptedException ignored) {
                return;
            }
            Runtime.getRuntime().halt(0);
        }, "shutdown-watchdog");
        watchdog.setDaemon(true);
        watchdog.start();

        // 4. Release resources cleanly off the EDT (parallel camera stop + ONNX + GOWA cleanup)
        Thread cleanup = new Thread(() -> {
            try {
                // Best-effort 1-line "stopped" notice to Monitor Status (bounded so exit stays fast)
                statusReporter.sendShutdownNotice(1200L);
                statusReporter.shutdown();
                dockManager.shutdown();
                screenLockMonitor.stop();
                telemetryMonitor.shutdown();
                controlPanel.release();
                alarmManager.shutdown();
                videoGridPanel.release();
            } finally {
                System.exit(0);
            }
        }, "app-shutdown");
        cleanup.setDaemon(true);
        cleanup.start();
    }

    private JPanel buildTopToolbar() {
        JPanel bar = new JPanel(new BorderLayout(8, 0));
        bar.setBackground(DarkTheme.BG_DARKEST);
        bar.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(0, 0, 1, 0, DarkTheme.BORDER_SUBTLE),
                BorderFactory.createEmptyBorder(5, 10, 5, 10)));

        JPanel leftStatus = new JPanel(new FlowLayout(FlowLayout.LEFT, 10, 0));
        leftStatus.setOpaque(false);
        aiStatusLabel.setFont(new Font("Monospaced", Font.BOLD, 12));
        aiStatusLabel.setForeground(DarkTheme.ACCENT_SKY);
        sysTelemetryBadge.setFont(new Font("Monospaced", Font.PLAIN, 11));
        sysTelemetryBadge.setForeground(DarkTheme.TEXT_MUTED);
        leftStatus.add(aiStatusLabel);
        leftStatus.add(sysTelemetryBadge);
        bar.add(leftStatus, BorderLayout.WEST);

        JPanel centerPanel = new JPanel(new FlowLayout(FlowLayout.CENTER, 6, 0));
        centerPanel.setOpaque(false);
        alarmBannerLabel.setOpaque(true);
        alarmBannerLabel.setBackground(DarkTheme.BG_ELEVATED);
        alarmBannerLabel.setForeground(DarkTheme.STATUS_OK);
        alarmBannerLabel.setFont(new Font("SansSerif", Font.BOLD, 12));
        alarmBannerLabel.setBorder(BorderFactory.createEmptyBorder(4, 10, 4, 10));

        ackBtn.setFocusable(false);
        ackBtn.setVisible(false);
        ackBtn.addActionListener(e -> resetAlarmBanner());
        centerPanel.add(alarmBannerLabel);
        centerPanel.add(ackBtn);
        bar.add(centerPanel, BorderLayout.CENTER);

        JPanel rightPanel = new JPanel(new FlowLayout(FlowLayout.RIGHT, 5, 0));
        rightPanel.setOpaque(false);

        muteBtn.setFocusable(false);
        muteBtn.setToolTipText("Mute or unmute audible seizure alarms");
        muteBtn.addActionListener(e -> setMutedState(muteBtn.isSelected()));

        occupiedOnlyCheck.setOpaque(false);
        occupiedOnlyCheck.setToolTipText("Only display cameras with people (shows after 3 s sustained presence, hides after 60 s empty; hidden cameras stay monitored in background)");
        occupiedOnlyCheck.addActionListener(e -> videoGridPanel.setOccupiedOnlyMode(occupiedOnlyCheck.isSelected()));

        ignoreFamilyCheck.setSelected(appConfigStore.isSuppressFamilyAlerts());
        ignoreFamilyCheck.setOpaque(false);
        ignoreFamilyCheck.setToolTipText("Suppress seizure alerts for enrolled non-epileptic family members (Dad/Mum/Sam) on shared cameras; Ollie, unidentified people, and Ollie's Room always alert normally");
        ignoreFamilyCheck.addActionListener(e -> {
            boolean suppress = ignoreFamilyCheck.isSelected();
            videoGridPanel.setSuppressFamilyAlerts(suppress);
            appConfigStore.setSuppressFamilyAlerts(suppress);
        });

        popupAlertsCheck.setOpaque(false);
        popupAlertsCheck.setToolTipText("Show desktop popup notifications on confirmed seizure alerts (off by default)");
        popupAlertsCheck.addActionListener(e -> alarmManager.setDesktopPopupEnabled(popupAlertsCheck.isSelected()));

        whatsAppAlertsCheck.setOpaque(false);
        whatsAppAlertsCheck.setToolTipText("Send WhatsApp seizure alerts (Monitor Alerts) and status feed (Monitor Status) via GOWA; saved across restarts");
        whatsAppAlertsCheck.addActionListener(e -> applyWhatsAppToggle(whatsAppAlertsCheck.isSelected(), true));

        snoozeBtn.setFocusable(false);
        snoozeBtn.setToolTipText("Temporarily silence audible alarms for 2 minutes");
        snoozeBtn.addActionListener(e -> {
            if (alarmManager.isSnoozed()) {
                alarmManager.clearSnooze();
            } else {
                alarmManager.snoozeMinutes(2);
            }
            updateSnoozeButtonText();
        });

        testAlarmBtn.setFocusable(false);
        testAlarmBtn.setToolTipText("Play a test alarm chime to verify speaker volume");
        testAlarmBtn.addActionListener(e -> alarmManager.playTestAlarm());

        rightPanel.add(occupiedOnlyCheck);
        rightPanel.add(ignoreFamilyCheck);
        rightPanel.add(popupAlertsCheck);
        rightPanel.add(whatsAppAlertsCheck);
        rightPanel.add(muteBtn);
        rightPanel.add(snoozeBtn);
        rightPanel.add(testAlarmBtn);
        bar.add(rightPanel, BorderLayout.EAST);

        return bar;
    }

    /**
     * Enables/disables WhatsApp seizure alerts (Monitor Alerts group) and the status feed
     * (Monitor Status group), auto-starting GOWA if needed and optionally persisting the toggle.
     */
    private void applyWhatsAppToggle(boolean wantEnabled, boolean persist) {
        if (persist) {
            appConfigStore.setWhatsAppEnabled(wantEnabled);
        }
        if (wantEnabled) {
            whatsAppAlertsCheck.setForeground(DarkTheme.STATUS_WARN);
            whatsAppAlertsCheck.setToolTipText("Checking / starting GOWA server...");
            whatsAppFeedLabel.setText("Connecting to GOWA...");
            whatsAppFeedLabel.setForeground(DarkTheme.STATUS_WARN);
        } else {
            whatsAppAlertsCheck.setForeground(DarkTheme.TEXT_PRIMARY);
            whatsAppAlertsCheck.setToolTipText("Send WhatsApp seizure alerts (Monitor Alerts) and status feed (Monitor Status) via GOWA; saved across restarts");
            whatsAppFeedLabel.setText("WhatsApp off");
            whatsAppFeedLabel.setForeground(DarkTheme.TEXT_MUTED);
        }
        sendStatusBtn.setEnabled(wantEnabled);
        whatsAppAlertService.setEnabledAsync(wantEnabled, status -> SwingUtilities.invokeLater(() -> {
            if (!whatsAppAlertsCheck.isSelected()) {
                whatsAppAlertsCheck.setForeground(DarkTheme.TEXT_PRIMARY);
                return;
            }
            String alertsGrp = whatsAppAlertService.getAlertsGroupName();
            String statusGrp = whatsAppAlertService.getStatusGroupName();
            boolean alertsOk = whatsAppAlertService.isGroupResolved(alertsGrp);
            boolean statusOk = whatsAppAlertService.isGroupResolved(statusGrp);
            if (status.ready()) {
                whatsAppAlertsCheck.setForeground(alertsOk ? DarkTheme.STATUS_OK : DarkTheme.STATUS_WARN);
                String alertsTarget = alertsOk
                        ? "'" + alertsGrp + "'"
                        : whatsAppAlertService.getRecipients().size() + " direct contact(s) (group '" + alertsGrp + "' not found)";
                whatsAppAlertsCheck.setToolTipText(String.format(
                        "WhatsApp ON — GOWA Connected | Seizure alerts → %s (max 1/min with snapshot) | Status → %s",
                        alertsTarget, statusOk ? "'" + statusGrp + "'" : "group '" + statusGrp + "' not found"));
                whatsAppFeedLabel.setText(statusOk ? "→ " + statusGrp : "Group '" + statusGrp + "' not found");
                whatsAppFeedLabel.setForeground(statusOk ? DarkTheme.STATUS_OK : DarkTheme.STATUS_WARN);
            } else if (status.reachable()) {
                whatsAppAlertsCheck.setForeground(DarkTheme.STATUS_WARN);
                whatsAppAlertsCheck.setToolTipText("WhatsApp ON — " + status.detail());
                whatsAppFeedLabel.setText("GOWA: " + status.detail());
                whatsAppFeedLabel.setForeground(DarkTheme.STATUS_WARN);
            } else {
                whatsAppAlertsCheck.setForeground(DarkTheme.STATUS_ALARM);
                whatsAppAlertsCheck.setToolTipText("WhatsApp ON (GOWA offline) — " + status.detail());
                whatsAppFeedLabel.setText("GOWA offline");
                whatsAppFeedLabel.setForeground(DarkTheme.STATUS_ALARM);
            }
        }));
    }

    /** Compact sidebar card: heartbeat interval, quiet hours, and on-demand "Send Status" (Issue #16). */
    private JPanel buildWhatsAppStatusCard() {
        JPanel card = new JPanel(new GridLayout(2, 1, 2, 2));
        card.setBackground(DarkTheme.BG_SURFACE);
        javax.swing.border.TitledBorder border = BorderFactory.createTitledBorder(
                BorderFactory.createLineBorder(DarkTheme.BORDER_SUBTLE), "WhatsApp Status Feed");
        border.setTitleColor(DarkTheme.ACCENT_SKY);
        card.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createEmptyBorder(0, 6, 6, 6), border));

        int savedInterval = appConfigStore.getWhatsAppStatusIntervalMinutes();
        IntervalOption selected = null;
        for (int m : AppConfigStore.STATUS_INTERVAL_OPTIONS_MIN) {
            IntervalOption opt = new IntervalOption(m);
            statusIntervalCombo.addItem(opt);
            if (m == savedInterval) selected = opt;
        }
        if (selected == null) {
            selected = new IntervalOption(savedInterval);
            statusIntervalCombo.addItem(selected);
        }
        statusIntervalCombo.setSelectedItem(selected);
        statusIntervalCombo.setToolTipText("Periodic health digest interval to the Monitor Status group (saved to app_config.json)");
        statusIntervalCombo.addActionListener(e -> {
            IntervalOption opt = (IntervalOption) statusIntervalCombo.getSelectedItem();
            if (opt != null) {
                statusReporter.setHeartbeatIntervalMinutes(opt.minutes());
                appConfigStore.setWhatsAppStatusIntervalMinutes(opt.minutes());
            }
        });

        quietHoursCheck.setSelected(appConfigStore.isWhatsAppQuietHoursEnabled());
        quietHoursCheck.setOpaque(false);
        quietHoursCheck.setToolTipText("Skip routine digests 23:00–07:00 (camera offline, eGPU and seizure alerts still send)");
        quietHoursCheck.addActionListener(e -> {
            boolean q = quietHoursCheck.isSelected();
            statusReporter.setQuietHoursEnabled(q);
            appConfigStore.setWhatsAppQuietHoursEnabled(q);
        });

        sendStatusBtn.setEnabled(false);
        sendStatusBtn.setToolTipText("Send a health & activity digest to the Monitor Status group now");
        sendStatusBtn.addActionListener(e -> {
            if (!whatsAppAlertService.isEnabled()) {
                whatsAppFeedLabel.setText("Enable WhatsApp first");
                whatsAppFeedLabel.setForeground(DarkTheme.STATUS_WARN);
                return;
            }
            sendStatusBtn.setEnabled(false);
            whatsAppFeedLabel.setText("Sending...");
            whatsAppFeedLabel.setForeground(DarkTheme.STATUS_WARN);
            boolean queued = statusReporter.sendStatusNowAsync(delivered -> SwingUtilities.invokeLater(() -> {
                sendStatusBtn.setEnabled(whatsAppAlertsCheck.isSelected());
                if (Boolean.TRUE.equals(delivered)) {
                    whatsAppFeedLabel.setText("Status sent " + java.time.LocalTime.now().format(
                            java.time.format.DateTimeFormatter.ofPattern("HH:mm")));
                    whatsAppFeedLabel.setForeground(DarkTheme.STATUS_OK);
                } else {
                    whatsAppFeedLabel.setText("Send failed (check GOWA)");
                    whatsAppFeedLabel.setForeground(DarkTheme.STATUS_ALARM);
                }
            }));
            if (!queued) {
                sendStatusBtn.setEnabled(whatsAppAlertsCheck.isSelected());
                whatsAppFeedLabel.setText("Waiting for GOWA...");
                whatsAppFeedLabel.setForeground(DarkTheme.STATUS_WARN);
            }
        });

        whatsAppFeedLabel.setFont(new Font("SansSerif", Font.PLAIN, 11));
        whatsAppFeedLabel.setForeground(DarkTheme.TEXT_MUTED);

        JPanel row1 = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 0));
        row1.setOpaque(false);
        JLabel everyLbl = new JLabel("Digest:");
        everyLbl.setForeground(DarkTheme.TEXT_MUTED);
        row1.add(everyLbl);
        row1.add(statusIntervalCombo);
        row1.add(quietHoursCheck);

        JPanel row2 = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 0));
        row2.setOpaque(false);
        row2.add(sendStatusBtn);
        row2.add(whatsAppFeedLabel);

        card.add(row1);
        card.add(row2);
        return card;
    }

    /**
     * Builds the status snapshot read by {@link WhatsAppStatusReporter} on its own thread:
     * live camera tiles merged with cameras that failed discovery / are offline in background.
     */
    private WhatsAppStatusReporter.MonitorSnapshot buildMonitorSnapshot() {
        Map<String, WhatsAppStatusReporter.CameraStatus> cams = new java.util.LinkedHashMap<>();
        if (controlPanel.isConnectedSessionActive() || !controlPanel.getOfflineCamerasSnapshot().isEmpty()) {
            cams.putAll(videoGridPanel.getCameraStatusSnapshot());
            for (Map.Entry<String, String> off : controlPanel.getOfflineCamerasSnapshot().entrySet()) {
                String name = off.getKey();
                if (!cams.containsKey(name) || !cams.get(name).online()) {
                    String reason = controlPanel.getOfflineReason(name);
                    cams.put(name, new WhatsAppStatusReporter.CameraStatus(name, false, reason, false, java.util.Set.of()));
                }
            }
        }
        return new WhatsAppStatusReporter.MonitorSnapshot(
                cams,
                telemetryMonitor.getLatest(),
                latestAiSummary,
                videoGridPanel.isSuppressFamilyAlerts());
    }

    private JPanel buildSidebarChevronStrip() {
        JPanel strip = new JPanel(new GridBagLayout());
        strip.setBackground(DarkTheme.BG_DARKEST);
        strip.setPreferredSize(new Dimension(20, 0));
        strip.setMinimumSize(new Dimension(20, 0));
        strip.setBorder(BorderFactory.createMatteBorder(0, 1, 0, 0, DarkTheme.BORDER_SUBTLE));

        sidebarChevronBtn = new JButton(chevronSymbol(sidebarVisible)) {
            @Override
            protected void paintComponent(Graphics g) {
                Graphics2D g2 = (Graphics2D) g.create();
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                int w = getWidth();
                int h = getHeight();
                boolean hover = getModel().isRollover();

                g2.setColor(hover ? DarkTheme.BG_ELEVATED : DarkTheme.BG_SURFACE);
                g2.fillRoundRect(1, 0, w - 2, h - 1, 8, 8);
                g2.setColor(hover ? DarkTheme.ACCENT_SKY : DarkTheme.BORDER_SUBTLE);
                g2.drawRoundRect(1, 0, w - 2, h - 1, 8, 8);

                g2.setFont(new Font("Monospaced", Font.BOLD, 11));
                g2.setColor(hover ? DarkTheme.ACCENT_SKY : DarkTheme.TEXT_PRIMARY);
                FontMetrics fm = g2.getFontMetrics();
                String txt = getText();
                int tx = (w - fm.stringWidth(txt)) / 2;
                int ty = (h - fm.getHeight()) / 2 + fm.getAscent();
                g2.drawString(txt, tx, ty);
                g2.dispose();
            }
        };
        sidebarChevronBtn.setOpaque(false);
        sidebarChevronBtn.setContentAreaFilled(false);
        sidebarChevronBtn.setBorderPainted(false);
        sidebarChevronBtn.setFocusPainted(false);
        sidebarChevronBtn.setFocusable(false);
        sidebarChevronBtn.setPreferredSize(new Dimension(18, 60));
        sidebarChevronBtn.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        sidebarChevronBtn.setToolTipText("Hide sidebar");
        sidebarChevronBtn.addActionListener(e -> toggleSidebar(!sidebarVisible));

        strip.add(sidebarChevronBtn);
        return strip;
    }

    /** Returns {@code ">>"} when sidebar is visible (click to hide) or {@code "<<"} when collapsed (click to show). */
    public static String chevronSymbol(boolean sidebarVisible) {
        return sidebarVisible ? ">>" : "<<";
    }

    private JPanel buildGridControlBar() {
        JPanel strip = new JPanel(new BorderLayout(8, 0));
        strip.setBackground(DarkTheme.BG_SURFACE);
        strip.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(0, 0, 1, 0, DarkTheme.BORDER_SUBTLE),
                BorderFactory.createEmptyBorder(4, 8, 4, 8)));

        JPanel left = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 0));
        left.setOpaque(false);
        JLabel layoutLbl = new JLabel("Layout:");
        layoutLbl.setForeground(DarkTheme.TEXT_MUTED);
        gridModeCombo.setToolTipText("Auto-Fit all cameras to screen, or use paged 1×1 / 2×2 / 3×3 tiles");
        gridModeCombo.addActionListener(e -> {
            VideoGridPanel.GridMode selected = (VideoGridPanel.GridMode) gridModeCombo.getSelectedItem();
            if (selected != null) {
                videoGridPanel.setGridMode(selected);
            }
        });
        prevPageBtn.addActionListener(e -> videoGridPanel.prevPage());
        nextPageBtn.addActionListener(e -> videoGridPanel.nextPage());
        prevPageBtn.setEnabled(false);
        nextPageBtn.setEnabled(false);
        pageInfoLabel.setForeground(DarkTheme.TEXT_PRIMARY);
        pageInfoLabel.setFont(new Font("Monospaced", Font.PLAIN, 12));

        left.add(layoutLbl);
        left.add(gridModeCombo);
        left.add(prevPageBtn);
        left.add(pageInfoLabel);
        left.add(nextPageBtn);

        // Built-in Dock Strip Mode controls (Issue #13)
        JLabel dockLbl = new JLabel("  Dock:");
        dockLbl.setForeground(DarkTheme.TEXT_MUTED);
        dockEdgeCombo.setSelectedItem(DockManager.DockEdge.OFF);
        dockEdgeCombo.setToolTipText("Dock as a thin edge strip (Left/Right/Top/Bottom) while working in other apps (Alt+D)");
        dockSizeCombo.setSelectedItem(activeDockSize);
        dockSizeCombo.setToolTipText("Strip thickness: Compact (220×/160px), Medium (280×/210px), Large (340×/260px)");
        dockReserveSpaceCheck.setSelected(dockReserveSpace);
        dockReserveSpaceCheck.setOpaque(false);
        dockReserveSpaceCheck.setToolTipText("Reserve screen edge on X11 so maximized apps never go behind the strip; uncheck to float over fullscreen apps");

        java.awt.event.ActionListener dockChanged = e -> {
            if (updatingDockControls) return;
            DockManager.DockEdge edge = (DockManager.DockEdge) dockEdgeCombo.getSelectedItem();
            DockManager.StripSize size = (DockManager.StripSize) dockSizeCombo.getSelectedItem();
            boolean reserve = dockReserveSpaceCheck.isSelected();
            if (edge != null && size != null) {
                applyDockMode(edge, size, reserve, true);
            }
        };
        dockEdgeCombo.addActionListener(dockChanged);
        dockSizeCombo.addActionListener(dockChanged);
        dockReserveSpaceCheck.addActionListener(dockChanged);

        left.add(dockLbl);
        left.add(dockEdgeCombo);
        left.add(dockSizeCombo);
        left.add(dockReserveSpaceCheck);

        JPanel right = new JPanel(new FlowLayout(FlowLayout.RIGHT, 6, 0));
        right.setOpaque(false);
        JLabel aiLbl = new JLabel("Engine:");
        aiLbl.setForeground(DarkTheme.TEXT_MUTED);
        aiModeCombo.setToolTipText("FFT + TX Assist (recommended: motion-gated), FFT + TX Full, or FFT Only");
        aiModeCombo.addActionListener(e -> {
            TrackedPerson.TransformerMode selected = (TrackedPerson.TransformerMode) aiModeCombo.getSelectedItem();
            if (selected != null) {
                videoGridPanel.setTransformerMode(selected);
            }
        });

        int savedWarnSec = appConfigStore.getWarningDelaySeconds();
        populateDelayCombo(warnDelayCombo, AppConfigStore.WARNING_DELAY_OPTIONS_SEC, savedWarnSec);
        warnDelayCombo.setToolTipText("Sustained motion duration before Green → Yellow Warning (saved to app_config.json)");

        int savedConfirmSec = appConfigStore.getConfirmDelaySeconds();
        populateDelayCombo(confirmDelayCombo, AppConfigStore.CONFIRM_DELAY_OPTIONS_SEC, savedConfirmSec);
        confirmDelayCombo.setToolTipText("Sustained warning duration before Yellow → Red Seizure Alarm (saved to app_config.json)");

        java.awt.event.ActionListener delayChanged = e -> {
            DelayOption w = (DelayOption) warnDelayCombo.getSelectedItem();
            DelayOption c = (DelayOption) confirmDelayCombo.getSelectedItem();
            if (w != null && c != null) {
                videoGridPanel.setEscalationDelays(w.seconds(), c.seconds());
                appConfigStore.setEscalationDelays(w.seconds(), c.seconds());
            }
        };
        warnDelayCombo.addActionListener(delayChanged);
        confirmDelayCombo.addActionListener(delayChanged);

        JLabel warnLbl = new JLabel("Warn:");
        warnLbl.setForeground(DarkTheme.TEXT_MUTED);
        JLabel confirmLbl = new JLabel("Alert:");
        confirmLbl.setForeground(DarkTheme.TEXT_MUTED);

        showOfflineCheck.setOpaque(false);
        showOfflineCheck.setToolTipText("Include offline cameras as auto-reconnecting tiles in the grid");
        showOfflineCheck.addActionListener(e -> controlPanel.setShowOfflineTiles(showOfflineCheck.isSelected()));
        JButton quickScanBtn = new JButton("Scan LAN");
        quickScanBtn.setToolTipText("Scan local subnet for Tapo cameras whose DHCP IP changed");
        quickScanBtn.addActionListener(e -> controlPanel.scanLanForUnlistedCameras(this));
        right.add(aiLbl);
        right.add(aiModeCombo);
        right.add(warnLbl);
        right.add(warnDelayCombo);
        right.add(confirmLbl);
        right.add(confirmDelayCombo);
        right.add(showOfflineCheck);
        right.add(quickScanBtn);

        strip.add(left, BorderLayout.WEST);
        strip.add(right, BorderLayout.EAST);
        return strip;
    }

    private JPanel buildOfflineBar() {
        offlineBar.setBackground(new Color(45, 28, 16));
        offlineBar.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(1, 0, 0, 0, DarkTheme.STATUS_WARN),
                BorderFactory.createEmptyBorder(4, 8, 4, 8)));

        offlineLabel.setForeground(DarkTheme.STATUS_WARN);
        offlineLabel.setFont(new Font("SansSerif", Font.BOLD, 12));

        JPanel actions = new JPanel(new FlowLayout(FlowLayout.RIGHT, 5, 0));
        actions.setOpaque(false);
        retryOfflineBtn.setToolTipText("Immediately probe offline cameras in parallel (also retries automatically every 15s)");
        retryOfflineBtn.addActionListener(e -> controlPanel.retryOfflineCamerasNow());
        scanLanBtn.setToolTipText("Scan LAN for Tapo cameras that received a new DHCP IP");
        scanLanBtn.addActionListener(e -> controlPanel.scanLanForUnlistedCameras(this));

        actions.add(retryOfflineBtn);
        actions.add(scanLanBtn);

        offlineBar.add(offlineLabel, BorderLayout.CENTER);
        offlineBar.add(actions, BorderLayout.EAST);
        offlineBar.setVisible(false);
        return offlineBar;
    }

    private static void populateDelayCombo(JComboBox<DelayOption> combo, int[] presets, int selectedSec) {
        combo.removeAllItems();
        boolean found = false;
        for (int sec : presets) {
            DelayOption opt = new DelayOption(sec);
            combo.addItem(opt);
            if (sec == selectedSec) {
                combo.setSelectedItem(opt);
                found = true;
            }
        }
        if (!found) {
            DelayOption custom = new DelayOption(selectedSec);
            combo.addItem(custom);
            combo.setSelectedItem(custom);
        }
    }

    private static String shortIp(String ip) {
        if (ip == null) return "?";
        int idx = ip.lastIndexOf('.');
        return idx >= 0 ? ip.substring(idx) : ip;
    }

    /**
     * Updates the in-window seizure alarm banner, jumps to the alerting camera, and flashes the
     * docked border without ever raising or requesting keyboard focus (preserving active typing
     * in other applications).
     */
    void handleUiAlert(String cam, String reason) {
        alarmActive = true;
        lastAlarmCamera = cam;
        lastAlarmReason = reason;
        alarmBannerLabel.setText("  SEIZURE ALERT: " + cam + " (" + reason + ")  ");
        alarmBannerLabel.setBackground(DarkTheme.STATUS_ALARM);
        alarmBannerLabel.setForeground(Color.WHITE);
        ackBtn.setVisible(true);
        videoGridPanel.jumpToCamera(cam);
        updateDockHeaderState();
        if (activeDockEdge.isDocked()) {
            dockFlashBright = true;
            getRootPane().setBorder(BorderFactory.createLineBorder(DarkTheme.STATUS_ALARM, 3));
            if (!dockAlertFlashTimer.isRunning()) {
                dockAlertFlashTimer.start();
            }
        }
    }

    /** Returns whether {@link MainFrame} should accept OS keyboard focus for the given dock state. */
    static boolean shouldAllowWindowFocus(DockManager.DockEdge edge) {
        return edge == null || !edge.isDocked();
    }

    private void resetAlarmBanner() {
        alarmActive = false;
        lastAlarmCamera = null;
        lastAlarmReason = null;
        dockAlertFlashTimer.stop();
        alarmBannerLabel.setText("  MONITORING — NORMAL  ");
        alarmBannerLabel.setBackground(DarkTheme.BG_ELEVATED);
        alarmBannerLabel.setForeground(DarkTheme.STATUS_OK);
        ackBtn.setVisible(false);
        if (activeDockEdge.isDocked()) {
            getRootPane().setBorder(BorderFactory.createLineBorder(DarkTheme.BORDER_SUBTLE, 1));
        }
        updateDockHeaderState();
    }

    private void setMutedState(boolean muted) {
        alarmManager.setMuted(muted);
        muteBtn.setSelected(muted);
        muteBtn.setText(muted ? "Muted" : "Mute");
        dockMuteBtn.setSelected(muted);
        dockMuteBtn.setForeground(muted ? DarkTheme.STATUS_WARN : DarkTheme.TEXT_PRIMARY);
        updateDockHeaderState();
    }

    private JPanel buildDockHeaderBar() {
        JPanel bar = new JPanel(new BorderLayout(2, 0));
        bar.setBackground(DarkTheme.BG_SURFACE);
        bar.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(0, 0, 1, 0, DarkTheme.BORDER_SUBTLE),
                BorderFactory.createEmptyBorder(3, 3, 3, 3)));

        Insets tight = new Insets(1, 3, 1, 3);
        Font miniFont = new Font("SansSerif", Font.BOLD, 10);

        for (AbstractButton b : new AbstractButton[]{
                dockUndockBtn, dockEdgeCycleBtn, dockSizeCycleBtn, dockReserveToggleBtn, dockAckBtn, dockMuteBtn}) {
            b.setMargin(tight);
            b.setFont(miniFont);
            b.setFocusable(false);
            b.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        }

        dockUndockBtn.setToolTipText("Undock back to full window (Alt+D)");
        dockUndockBtn.addActionListener(e -> applyDockMode(DockManager.DockEdge.OFF, activeDockSize, dockReserveSpace, true));

        dockEdgeCycleBtn.setToolTipText("Switch dock edge (Left → Right → Top → Bottom)");
        dockEdgeCycleBtn.addActionListener(e -> applyDockMode(activeDockEdge.nextDockedEdge(), activeDockSize, dockReserveSpace, true));

        dockSizeCycleBtn.setToolTipText("Cycle strip size (Compact / Medium / Large)");
        dockSizeCycleBtn.addActionListener(e -> applyDockMode(activeDockEdge, activeDockSize.next(), dockReserveSpace, true));

        dockReserveToggleBtn.setToolTipText("Reserve X11 screen space so maximized windows don't overlap the strip");
        dockReserveToggleBtn.addActionListener(e -> applyDockMode(activeDockEdge, activeDockSize, dockReserveToggleBtn.isSelected(), true));

        dockAckBtn.setVisible(false);
        dockAckBtn.setBackground(DarkTheme.STATUS_ALARM);
        dockAckBtn.setForeground(Color.WHITE);
        dockAckBtn.setToolTipText("Acknowledge seizure alert");
        dockAckBtn.addActionListener(e -> resetAlarmBanner());

        dockMuteBtn.setToolTipText("Mute or unmute audible seizure alarms");
        dockMuteBtn.addActionListener(e -> setMutedState(dockMuteBtn.isSelected()));

        dockStatusLabel.setFont(new Font("Monospaced", Font.BOLD, 11));
        dockStatusLabel.setForeground(DarkTheme.STATUS_OK);
        dockStatusLabel.setHorizontalAlignment(SwingConstants.CENTER);

        JPanel leftControls = new JPanel(new FlowLayout(FlowLayout.LEFT, 2, 0));
        leftControls.setOpaque(false);
        leftControls.add(dockUndockBtn);
        leftControls.add(dockEdgeCycleBtn);
        leftControls.add(dockSizeCycleBtn);
        leftControls.add(dockReserveToggleBtn);

        JPanel rightControls = new JPanel(new FlowLayout(FlowLayout.RIGHT, 2, 0));
        rightControls.setOpaque(false);
        rightControls.add(dockAckBtn);
        rightControls.add(dockMuteBtn);

        bar.add(leftControls, BorderLayout.WEST);
        bar.add(dockStatusLabel, BorderLayout.CENTER);
        bar.add(rightControls, BorderLayout.EAST);
        return bar;
    }

    private void updateDockHeaderState() {
        boolean horizontal = activeDockEdge.isHorizontal();
        DockManager.DockEdge nextEdge = activeDockEdge.nextDockedEdge();
        DockManager.StripSize nextSize = activeDockSize.next();
        dockUndockBtn.setText(horizontal ? "⤢ Undock" : "⤢");
        dockEdgeCycleBtn.setText(DockManager.formatMoveEdgeLabel(activeDockEdge, horizontal));
        dockEdgeCycleBtn.setToolTipText("Move dock to " + nextEdge + " edge (currently " + activeDockEdge + ")");
        dockSizeCycleBtn.setText(DockManager.formatNextSizeLabel(activeDockSize, horizontal));
        dockSizeCycleBtn.setToolTipText("Switch strip size to " + nextSize + " (currently " + activeDockSize + ")");
        dockReserveToggleBtn.setSelected(dockReserveSpace);
        dockReserveToggleBtn.setText(horizontal ? (dockReserveSpace ? "Reserve: ON" : "Float") : (dockReserveSpace ? "Pin" : "Flt"));
        dockReserveToggleBtn.setForeground(dockReserveSpace ? DarkTheme.ACCENT_SKY : DarkTheme.TEXT_MUTED);
        dockAckBtn.setVisible(alarmActive);
        dockAckBtn.setText(horizontal ? "Acknowledge" : "Ack");
        dockMuteBtn.setText(horizontal ? (alarmManager.isMuted() ? "Muted" : "Mute") : (alarmManager.isMuted() ? "🔇" : "🔊"));

        if (alarmActive) {
            dockStatusLabel.setForeground(DarkTheme.STATUS_ALARM);
            dockStatusLabel.setText(horizontal
                    ? ("SEIZURE ALERT: " + (lastAlarmCamera != null ? lastAlarmCamera : "")
                            + (lastAlarmReason != null ? " (" + lastAlarmReason + ")" : ""))
                    : "ALERT!");
        } else if (lastPageState != null) {
            dockStatusLabel.setForeground(DarkTheme.STATUS_OK);
            if (horizontal) {
                dockStatusLabel.setText(lastPageState.occupiedOnly()
                        ? String.format("MONITORING — %d / %d occupied", lastPageState.visibleCameras(), lastPageState.totalCameras())
                        : String.format("MONITORING — %d cameras", lastPageState.totalCameras()));
            } else {
                dockStatusLabel.setText(lastPageState.occupiedOnly()
                        ? String.format("%d/%d", lastPageState.visibleCameras(), lastPageState.totalCameras())
                        : String.format("%dc", lastPageState.totalCameras()));
            }
        } else {
            dockStatusLabel.setForeground(DarkTheme.STATUS_OK);
            dockStatusLabel.setText(horizontal ? "MONITORING — NORMAL" : "OK");
        }
    }

    /**
     * Switches between normal full-window layout ({@link DockManager.DockEdge#OFF}) and
     * compact edge-docked strip mode ({@code LEFT / RIGHT / TOP / BOTTOM}), persisting
     * preferences to {@code app_config.json} and applying/clearing X11 screen struts.
     */
    public void applyDockMode(DockManager.DockEdge edge, DockManager.StripSize size,
                              boolean reserveSpace, boolean persist) {
        DockManager.DockEdge targetEdge = (edge != null) ? edge : DockManager.DockEdge.OFF;
        DockManager.StripSize targetSize = (size != null) ? size : DockManager.StripSize.MEDIUM;

        boolean wasDocked = activeDockEdge.isDocked();
        boolean willDock = targetEdge.isDocked();

        if (!wasDocked && willDock) {
            // Snapshot normal window geometry & monitor workarea BEFORE applying any X11 strut
            savedNormalExtendedState = getExtendedState();
            if ((savedNormalExtendedState & Frame.MAXIMIZED_BOTH) == 0 && getWidth() > 0 && getHeight() > 0) {
                savedNormalBounds = getBounds();
            }
            savedNormalSidebarVisible = sidebarVisible;
            GraphicsConfiguration gc = getGraphicsConfiguration();
            if (gc == null) {
                gc = GraphicsEnvironment.getLocalGraphicsEnvironment()
                        .getDefaultScreenDevice().getDefaultConfiguration();
            }
            baseScreenBounds = gc.getBounds();
            baseScreenInsets = Toolkit.getDefaultToolkit().getScreenInsets(gc);
        }

        if (wasDocked && liveSession) {
            // Clear prior X11 strut before repositioning, resizing, or undocking.
            // Only restore _NET_WM_WINDOW_TYPE_NORMAL when staying on the same undecorated window;
            // on undock, dispose() destroys the old X11 window immediately (avoids duplicate dock icon).
            boolean stayingOnSameWindow = willDock && isUndecorated();
            dockManager.clearX11StrutSync(getTitle(), stayingOnSameWindow && !reserveSpace);
        }

        activeDockEdge = targetEdge;
        activeDockSize = targetSize;
        dockReserveSpace = reserveSpace;
        if (willDock) {
            lastDockedEdge = targetEdge;
        }

        updatingDockControls = true;
        try {
            dockEdgeCombo.setSelectedItem(activeDockEdge);
            dockSizeCombo.setSelectedItem(activeDockSize);
            dockReserveSpaceCheck.setSelected(dockReserveSpace);
        } finally {
            updatingDockControls = false;
        }

        if (persist) {
            appConfigStore.setDockSettings(activeDockEdge.name(), activeDockSize.name(), dockReserveSpace);
        }

        if (willDock) {
            Rectangle screenBounds = (baseScreenBounds != null)
                    ? baseScreenBounds
                    : GraphicsEnvironment.getLocalGraphicsEnvironment()
                            .getDefaultScreenDevice().getDefaultConfiguration().getBounds();
            Insets screenInsets = (baseScreenInsets != null) ? baseScreenInsets : new Insets(0, 0, 0, 0);
            Rectangle dockBounds = DockManager.computeDockBounds(activeDockEdge, activeDockSize, screenBounds, screenInsets);

            topToolbar.setVisible(false);
            gridControlBar.setVisible(false);
            offlineBar.setVisible(false);
            sidebarWrapper.setVisible(false);
            splitPane.setDividerSize(0);
            dockHeaderBar.setVisible(true);

            videoGridPanel.setStripOrientation(activeDockEdge.isVertical()
                    ? VideoGridPanel.StripOrientation.VERTICAL
                    : VideoGridPanel.StripOrientation.HORIZONTAL);

            setMinimumSize(new Dimension(180, 140));
            setAutoRequestFocus(false);
            setFocusableWindowState(shouldAllowWindowFocus(activeDockEdge));
            setAlwaysOnTop(true);
            getRootPane().setBorder(BorderFactory.createLineBorder(
                    alarmActive ? DarkTheme.STATUS_ALARM : DarkTheme.BORDER_SUBTLE,
                    alarmActive ? 3 : 1));
            if (alarmActive && !dockAlertFlashTimer.isRunning()) {
                dockAlertFlashTimer.start();
            }

            updateDockHeaderState();

            if (!isUndecorated()) {
                boolean wasVisible = isVisible();
                if (isDisplayable()) {
                    dispose();
                }
                setUndecorated(true);
                setExtendedState(JFrame.NORMAL);
                setBounds(dockBounds);
                if (wasVisible) {
                    setVisible(true);
                }
            } else {
                setExtendedState(JFrame.NORMAL);
                setBounds(dockBounds);
            }

            if (liveSession) {
                dockManager.applyX11StrutAsync(getTitle(), activeDockEdge, dockReserveSpace, dockBounds, screenBounds);
            }
        } else {
            dockAlertFlashTimer.stop();
            getRootPane().setBorder(null);

            dockHeaderBar.setVisible(false);
            topToolbar.setVisible(true);
            gridControlBar.setVisible(true);
            offlineBar.setVisible(hasOfflineCameras);
            sidebarWrapper.setVisible(true);
            videoGridPanel.setStripOrientation(VideoGridPanel.StripOrientation.NONE);
            toggleSidebar(savedNormalSidebarVisible);

            setMinimumSize(new Dimension(980, 640));
            setAutoRequestFocus(false);
            setFocusableWindowState(shouldAllowWindowFocus(activeDockEdge));
            setAlwaysOnTop(false);

            if (isUndecorated()) {
                boolean wasVisible = isVisible();
                if (isDisplayable()) {
                    dispose();
                }
                setUndecorated(false);
                if (savedNormalBounds != null) {
                    setBounds(savedNormalBounds);
                }
                setExtendedState(savedNormalExtendedState);
                if (wasVisible) {
                    setVisible(true);
                }
            } else if (wasDocked && savedNormalBounds != null) {
                setBounds(savedNormalBounds);
                setExtendedState(savedNormalExtendedState);
            }
        }

        revalidate();
        repaint();
    }

    public DockManager.DockEdge getActiveDockEdge() {
        return activeDockEdge;
    }

    public DockManager.StripSize getActiveDockSize() {
        return activeDockSize;
    }

    public boolean isDockReserveSpace() {
        return dockReserveSpace;
    }

    private void updateSnoozeButtonText() {
        if (alarmManager.isSnoozed()) {
            long rem = alarmManager.getSnoozeRemainingSeconds();
            snoozeBtn.setText(String.format("Snoozed (%ds)", rem));
        } else {
            snoozeBtn.setText("Snooze 2m");
        }
    }

    private void toggleSidebar(boolean show) {
        this.sidebarVisible = show;
        if (sidebarChevronBtn != null) {
            sidebarChevronBtn.setText(chevronSymbol(show));
            sidebarChevronBtn.setToolTipText(show ? "Hide sidebar" : "Show sidebar");
            sidebarChevronBtn.repaint();
        }
        if (show) {
            sidebarColumn.setVisible(true);
            splitPane.setDividerSize(5);
            int targetLoc = Math.max(400, Math.min(lastDividerLocation, splitPane.getWidth() - 315));
            splitPane.setDividerLocation(targetLoc);
        } else {
            lastDividerLocation = splitPane.getDividerLocation();
            sidebarColumn.setVisible(false);
            splitPane.setDividerSize(0);
            splitPane.resetToPreferredSizes();
        }
        revalidate();
        repaint();
    }

    private void installKeyboardShortcuts() {
        JRootPane root = getRootPane();
        InputMap im = root.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW);
        ActionMap am = root.getActionMap();

        bindKey(im, am, KeyStroke.getKeyStroke(KeyEvent.VK_UP, KeyEvent.ALT_DOWN_MASK), "ptz-up",
                () -> controlPanel.nudgePtz(PtzType.UP));
        bindKey(im, am, KeyStroke.getKeyStroke(KeyEvent.VK_DOWN, KeyEvent.ALT_DOWN_MASK), "ptz-down",
                () -> controlPanel.nudgePtz(PtzType.DOWN));
        bindKey(im, am, KeyStroke.getKeyStroke(KeyEvent.VK_LEFT, KeyEvent.ALT_DOWN_MASK), "ptz-left",
                () -> controlPanel.nudgePtz(PtzType.LEFT));
        bindKey(im, am, KeyStroke.getKeyStroke(KeyEvent.VK_RIGHT, KeyEvent.ALT_DOWN_MASK), "ptz-right",
                () -> controlPanel.nudgePtz(PtzType.RIGHT));
        bindKey(im, am, KeyStroke.getKeyStroke(KeyEvent.VK_PAGE_UP, 0), "grid-prev", videoGridPanel::prevPage);
        bindKey(im, am, KeyStroke.getKeyStroke(KeyEvent.VK_PAGE_DOWN, 0), "grid-next", videoGridPanel::nextPage);
        bindKey(im, am, KeyStroke.getKeyStroke(KeyEvent.VK_D, KeyEvent.ALT_DOWN_MASK), "toggle-dock", () -> {
            if (activeDockEdge.isDocked()) {
                applyDockMode(DockManager.DockEdge.OFF, activeDockSize, dockReserveSpace, true);
            } else {
                applyDockMode(lastDockedEdge.isDocked() ? lastDockedEdge : DockManager.DockEdge.RIGHT,
                        activeDockSize, dockReserveSpace, true);
            }
        });
    }

    private static void bindKey(InputMap im, ActionMap am, KeyStroke ks, String name, Runnable action) {
        im.put(ks, name);
        am.put(name, new AbstractAction() {
            @Override
            public void actionPerformed(ActionEvent e) {
                action.run();
            }
        });
    }

    /** Generates a crisp 64×64 window/taskbar icon matching assets/icon.svg. */
    private static Image createWindowIcon() {
        BufferedImage img = new BufferedImage(64, 64, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = img.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setColor(DarkTheme.BG_DARKEST);
        g.fillRoundRect(2, 2, 60, 60, 14, 14);
        g.setColor(DarkTheme.ACCENT_SKY);
        g.setStroke(new BasicStroke(3f));
        g.drawOval(16, 10, 32, 32);
        g.setColor(DarkTheme.STATUS_ALARM);
        g.fillOval(46, 12, 7, 7);
        g.setColor(DarkTheme.STATUS_OK);
        g.setStroke(new BasicStroke(2.5f));
        int[] xs = {8, 18, 23, 28, 33, 39, 44, 56};
        int[] ys = {50, 50, 42, 56, 38, 56, 50, 50};
        g.drawPolyline(xs, ys, xs.length);
        g.dispose();
        return img;
    }
}

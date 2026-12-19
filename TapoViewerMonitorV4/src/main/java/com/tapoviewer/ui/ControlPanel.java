package com.tapoviewer.ui;

import com.tapoviewer.camera.CameraClient;
import com.tapoviewer.model.CameraSettings;
import io.github.hyeonmo.models.ptz.PtzType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

import javax.swing.*;
import javax.swing.border.TitledBorder;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import java.awt.*;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.io.InputStream;
import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.NoRouteToHostException;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.*;
import java.util.List;
import java.util.concurrent.*;
import java.util.function.BiConsumer;

/**
 * Right-hand control sidebar managing camera discovery/connection, background offline-camera
 * auto-retry, LAN RTSP camera scanning, press-and-hold ONVIF PTZ, overlay toggles,
 * ROI/Dead-Zone editing, and seizure detection snapshot history.
 */
public class ControlPanel extends JPanel {
    private static final Logger logger = LoggerFactory.getLogger(ControlPanel.class);

    private final JComboBox<String> houseCombo = new JComboBox<>();
    private final JComboBox<String> cameraCombo = new JComboBox<>();
    private final JLabel ipLabel = new JLabel("0.0.0.0");

    private final JTextField userField = new JTextField("", 10);
    private final JPasswordField passField = new JPasswordField("", 10);
    public static final boolean DEFAULT_GPU_DECODE = false;
    public static final int STARTUP_PROBE_TIMEOUT_MS = 3_000;
    public static final int BACKGROUND_PROBE_TIMEOUT_MS = 2_500;

    /** Result of probing a camera's RTSP (and fallback Tapo control) port. */
    public record ProbeOutcome(boolean reachable, String reason) {}

    private final JCheckBox lowResCheck = new JCheckBox("Low Res (stream2)", false);
    private final JCheckBox gpuDecodeCheck = new JCheckBox("GPU Decode (NVDEC)", DEFAULT_GPU_DECODE);
    private final JButton connectBtn = new JButton("Waiting for AI...");

    private final JButton upBtn = new JButton("▲");
    private final JButton downBtn = new JButton("▼");
    private final JButton leftBtn = new JButton("◀");
    private final JButton rightBtn = new JButton("▶");
    private final JButton zoomInBtn = new JButton("Zoom +");
    private final JButton zoomOutBtn = new JButton("Zoom -");

    private final JCheckBox skeletonCheck = new JCheckBox("Skeleton", true);
    private final JCheckBox statsCheck = new JCheckBox("FFT / TX HUD", true);
    private final JCheckBox sparklineCheck = new JCheckBox("Sparkline", true);
    private final JCheckBox camAiEnabledCheck = new JCheckBox("Seizure AI (This Cam)", true);

    private final JToggleButton roiDrawBtn = new JToggleButton("Bed ROI");
    private final JToggleButton deadZoneBtn = new JToggleButton("Dead Zone");
    private final JButton clearZonesBtn = new JButton("Clear");

    private CameraClient client;
    private final VideoGridPanel videoGridPanel;
    private final DetectionHistoryPanel historyPanel = new DetectionHistoryPanel();
    private boolean isAutoConnecting = false;

    private final Map<String, Map<String, String>> houseData = new LinkedHashMap<>();
    private final Map<String, String> offlineCameras = new ConcurrentHashMap<>();
    private final Map<String, String> offlineReasons = new ConcurrentHashMap<>();
    private final Set<String> activeCameraIps = ConcurrentHashMap.newKeySet();
    private volatile boolean showOfflineTiles = false;
    private volatile boolean connectedSessionActive = false;

    private String defaultHouse = null;
    private String defaultCamera = null;
    private BiConsumer<Integer, Map<String, String>> cameraStatusListener;

    private final ScheduledExecutorService retryScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "offline-camera-retry");
        t.setDaemon(true);
        return t;
    });

    public ControlPanel(VideoGridPanel videoGridPanel) {
        this.videoGridPanel = videoGridPanel;
        setLayout(new BorderLayout(6, 6));
        setBackground(DarkTheme.BG_SURFACE);
        setBorder(BorderFactory.createEmptyBorder(6, 6, 6, 6));
        setPreferredSize(new Dimension(295, 760));

        loadCameraXml();
        loadSecrets();
        setupCombos();

        boolean gpuPresent = isNvidiaGpuPresent();
        gpuDecodeCheck.setSelected(DEFAULT_GPU_DECODE);
        gpuDecodeCheck.setEnabled(gpuPresent);
        gpuDecodeCheck.setToolTipText(gpuPresent
                ? "Hardware H.264 decoding via NVIDIA NVDEC (off by default: CPU decode is faster and uses far less RAM/VRAM on PCIe x4 eGPUs)."
                : "NVIDIA GPU not detected. Software CPU decoding will be used.");

        videoGridPanel.setSnapshotListener(historyPanel::addSnapshot);

        // ── 1. Connection Settings Card ───────────────────────────────────────
        JPanel settingsPanel = new JPanel(new GridLayout(7, 2, 4, 4));
        settingsPanel.setBackground(DarkTheme.BG_SURFACE);
        settingsPanel.setBorder(styledTitle("Camera Connection"));
        settingsPanel.add(new JLabel("House:"));
        settingsPanel.add(houseCombo);
        settingsPanel.add(new JLabel("Camera:"));
        settingsPanel.add(cameraCombo);
        settingsPanel.add(new JLabel("IP:"));
        ipLabel.setForeground(DarkTheme.ACCENT_SKY);
        settingsPanel.add(ipLabel);
        settingsPanel.add(new JLabel("Username:"));
        settingsPanel.add(userField);
        settingsPanel.add(new JLabel("Password:"));
        settingsPanel.add(passField);
        settingsPanel.add(lowResCheck);
        settingsPanel.add(gpuDecodeCheck);
        settingsPanel.add(new JLabel(""));
        connectBtn.setEnabled(false);
        settingsPanel.add(connectBtn);

        // ── 2. Overlays & ROI/Dead-Zone Tools ─────────────────────────────────
        JPanel viewPanel = new JPanel(new GridLayout(3, 1, 4, 4));
        viewPanel.setBackground(DarkTheme.BG_SURFACE);
        viewPanel.setBorder(styledTitle("Overlays & Zones"));

        JPanel overlayChecks = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 0));
        overlayChecks.setBackground(DarkTheme.BG_SURFACE);
        overlayChecks.add(skeletonCheck);
        overlayChecks.add(statsCheck);
        overlayChecks.add(sparklineCheck);

        JPanel camAiRow = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 0));
        camAiRow.setBackground(DarkTheme.BG_SURFACE);
        camAiEnabledCheck.setToolTipText("Enable or disable seizure AI monitoring on the currently selected camera (saved per camera)");
        camAiEnabledCheck.addActionListener(e -> videoGridPanel.setSelectedCameraAiEnabled(camAiEnabledCheck.isSelected()));
        camAiRow.add(camAiEnabledCheck);

        JPanel zoneRow = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 0));
        zoneRow.setBackground(DarkTheme.BG_SURFACE);
        roiDrawBtn.setToolTipText("Drag on a camera tile to restrict detection to the bed area");
        deadZoneBtn.setToolTipText("Drag on a camera tile to mask out ceiling fans, wall stars, TVs, or doorways");
        clearZonesBtn.setToolTipText("Clear ROI and dead zones on the selected camera");
        zoneRow.add(roiDrawBtn);
        zoneRow.add(deadZoneBtn);
        zoneRow.add(clearZonesBtn);

        viewPanel.add(overlayChecks);
        viewPanel.add(camAiRow);
        viewPanel.add(zoneRow);

        skeletonCheck.addActionListener(e -> videoGridPanel.setShowSkeleton(skeletonCheck.isSelected()));
        statsCheck.addActionListener(e -> videoGridPanel.setShowDebugStats(statsCheck.isSelected()));
        sparklineCheck.addActionListener(e -> videoGridPanel.setShowSparkline(sparklineCheck.isSelected()));

        roiDrawBtn.addActionListener(e -> {
            if (roiDrawBtn.isSelected()) {
                deadZoneBtn.setSelected(false);
                videoGridPanel.setZoneDrawMode(VideoPanel.ZoneDrawMode.MONITORING_ROI);
            } else {
                videoGridPanel.setZoneDrawMode(VideoPanel.ZoneDrawMode.NONE);
            }
        });
        deadZoneBtn.addActionListener(e -> {
            if (deadZoneBtn.isSelected()) {
                roiDrawBtn.setSelected(false);
                videoGridPanel.setZoneDrawMode(VideoPanel.ZoneDrawMode.EXCLUSION_ZONE);
            } else {
                videoGridPanel.setZoneDrawMode(VideoPanel.ZoneDrawMode.NONE);
            }
        });
        clearZonesBtn.addActionListener(e -> {
            roiDrawBtn.setSelected(false);
            deadZoneBtn.setSelected(false);
            videoGridPanel.setZoneDrawMode(VideoPanel.ZoneDrawMode.NONE);
            videoGridPanel.clearSelectedCameraZones();
        });

        // ── 3. Press-and-Hold PTZ Panel ───────────────────────────────────────
        JPanel ptzPanel = new JPanel(new GridBagLayout());
        ptzPanel.setBackground(DarkTheme.BG_SURFACE);
        ptzPanel.setBorder(styledTitle("PTZ Control (Press & Hold)"));
        GridBagConstraints gbc = new GridBagConstraints();
        gbc.fill = GridBagConstraints.BOTH;
        gbc.insets = new Insets(3, 3, 3, 3);

        gbc.gridx = 1; gbc.gridy = 0; ptzPanel.add(upBtn, gbc);
        gbc.gridx = 0; gbc.gridy = 1; ptzPanel.add(leftBtn, gbc);
        gbc.gridx = 2; gbc.gridy = 1; ptzPanel.add(rightBtn, gbc);
        gbc.gridx = 1; gbc.gridy = 2; ptzPanel.add(downBtn, gbc);
        gbc.gridx = 0; gbc.gridy = 3; ptzPanel.add(zoomInBtn, gbc);
        gbc.gridx = 2; gbc.gridy = 3; ptzPanel.add(zoomOutBtn, gbc);

        bindPressAndHold(upBtn, PtzType.UP);
        bindPressAndHold(downBtn, PtzType.DOWN);
        bindPressAndHold(leftBtn, PtzType.LEFT);
        bindPressAndHold(rightBtn, PtzType.RIGHT);
        bindPressAndHold(zoomInBtn, PtzType.ZOOM_IN);
        bindPressAndHold(zoomOutBtn, PtzType.ZOOM_OUT);

        JPanel topStack = new JPanel();
        topStack.setLayout(new BoxLayout(topStack, BoxLayout.Y_AXIS));
        topStack.setBackground(DarkTheme.BG_SURFACE);
        topStack.add(settingsPanel);
        topStack.add(Box.createVerticalStrut(4));
        topStack.add(viewPanel);
        topStack.add(Box.createVerticalStrut(4));
        topStack.add(ptzPanel);

        add(topStack, BorderLayout.NORTH);
        add(historyPanel, BorderLayout.CENTER);

        // Camera selection from grid click
        videoGridPanel.setSelectionListener(cameraName -> {
            isAutoConnecting = true;
            cameraCombo.setSelectedItem(cameraName);
            camAiEnabledCheck.setSelected(videoGridPanel.isSelectedCameraAiEnabled());
            isAutoConnecting = false;

            String ip = resolveIpForCamera(cameraName);
            if (ip != null) {
                ipLabel.setText(ip);
                connectPtz(cameraName, ip);
            }
        });

        connectBtn.addActionListener(e -> {
            if ("Disconnect".equals(connectBtn.getText())) {
                disconnect();
            } else {
                connect();
            }
        });

        setPtzEnabled(false, false);

        // Background auto-retry every 15s so offline cameras (e.g., Ollie's Room) auto-join when powered on
        retryScheduler.scheduleWithFixedDelay(this::probeOfflineCamerasBackground, 15, 15, TimeUnit.SECONDS);
    }

    public void setCameraStatusListener(BiConsumer<Integer, Map<String, String>> listener) {
        this.cameraStatusListener = listener;
    }

    public void setShowOfflineTiles(boolean show) {
        this.showOfflineTiles = show;
        if (connectedSessionActive) {
            if (show && !offlineCameras.isEmpty()) {
                String stream = lowResCheck.isSelected() ? "stream2" : "stream1";
                boolean useGpu = gpuDecodeCheck.isSelected();
                String username = userField.getText().trim();
                String password = new String(passField.getPassword()).trim();
                for (Map.Entry<String, String> entry : offlineCameras.entrySet()) {
                    videoGridPanel.addLiveCamera(entry.getKey(), entry.getValue(), stream, username, password, useGpu);
                }
            } else {
                connect();
            }
        }
    }

    /** Manually triggers an immediate reachability probe of all offline cameras. */
    public void retryOfflineCamerasNow() {
        CompletableFuture.runAsync(this::probeOfflineCamerasBackground);
    }

    /**
     * Scans the local /24 subnet for any unlisted Tapo cameras with RTSP port 554 open
     * (e.g., cameras whose DHCP IP moved) and offers to add them to the live grid immediately.
     */
    public void scanLanForUnlistedCameras(Component dialogParent) {
        String subnetPrefix = detectSubnetPrefix();
        CompletableFuture.supplyAsync(() -> {
            ExecutorService pool = Executors.newFixedThreadPool(48);
            List<Future<String>> futures = new ArrayList<>();
            for (int i = 1; i <= 254; i++) {
                final String ip = subnetPrefix + i;
                if (activeCameraIps.contains(ip)) continue;
                futures.add(pool.submit(() -> isPortReachable(ip, 554, 500) ? ip : null));
            }
            List<String> found = new ArrayList<>();
            for (Future<String> f : futures) {
                try {
                    String ip = f.get();
                    if (ip != null) found.add(ip);
                } catch (Exception ignored) {
                }
            }
            pool.shutdownNow();
            return found;
        }).thenAccept(foundIps -> SwingUtilities.invokeLater(() -> {
            if (foundIps.isEmpty()) {
                JOptionPane.showMessageDialog(dialogParent,
                        "No additional RTSP (port 554) cameras found on " + subnetPrefix + "0/24.\n"
                                + "Offline cameras may be powered off, in Privacy Mode, or on another VLAN.",
                        "LAN Camera Scan", JOptionPane.INFORMATION_MESSAGE);
                return;
            }
            String listText = String.join("\n  • ", foundIps);
            int choice = JOptionPane.showConfirmDialog(dialogParent,
                    "Found " + foundIps.size() + " unlisted RTSP camera(s) on " + subnetPrefix + "0/24:\n  • " + listText
                            + "\n\nAdd them to the live monitoring grid now?",
                    "Unlisted Tapo Cameras Found", JOptionPane.YES_NO_OPTION);
            if (choice == JOptionPane.YES_OPTION) {
                String stream = lowResCheck.isSelected() ? "stream2" : "stream1";
                boolean useGpu = gpuDecodeCheck.isSelected();
                String username = userField.getText().trim();
                String password = new String(passField.getPassword()).trim();
                String selectedHouse = (String) houseCombo.getSelectedItem();

                for (String ip : foundIps) {
                    String camName = "Discovered (" + ip.substring(ip.lastIndexOf('.') + 1) + ")";
                    activeCameraIps.add(ip);
                    if (selectedHouse != null && houseData.containsKey(selectedHouse)) {
                        houseData.get(selectedHouse).put(camName, ip);
                        isAutoConnecting = true;
                        cameraCombo.addItem(camName);
                        isAutoConnecting = false;
                    }
                    videoGridPanel.addLiveCamera(camName, ip, stream, username, password, useGpu);
                }
                notifyCameraStatus();
            }
        }));
    }

    private String detectSubnetPrefix() {
        String selectedHouse = (String) houseCombo.getSelectedItem();
        if (selectedHouse != null && houseData.containsKey(selectedHouse)) {
            for (String ip : houseData.get(selectedHouse).values()) {
                int lastDot = ip.lastIndexOf('.');
                if (lastDot > 0) return ip.substring(0, lastDot + 1);
            }
        }
        return "192.168.1.";
    }

    private void probeOfflineCamerasBackground() {
        if (!connectedSessionActive || offlineCameras.isEmpty()) return;
        List<Map.Entry<String, String>> snapshot = new ArrayList<>(offlineCameras.entrySet());
        List<CompletableFuture<Map.Entry<Map.Entry<String, String>, ProbeOutcome>>> futures = new ArrayList<>(snapshot.size());
        for (Map.Entry<String, String> entry : snapshot) {
            futures.add(CompletableFuture.supplyAsync(
                    () -> Map.entry(entry, probeCamera(entry.getValue(), BACKGROUND_PROBE_TIMEOUT_MS))));
        }

        List<Map.Entry<String, String>> newlyOnline = new ArrayList<>();
        boolean reasonChanged = false;
        for (var f : futures) {
            try {
                var res = f.get();
                Map.Entry<String, String> entry = res.getKey();
                ProbeOutcome outcome = res.getValue();
                if (outcome.reachable()) {
                    newlyOnline.add(entry);
                } else {
                    String prev = offlineReasons.put(entry.getKey(), outcome.reason());
                    if (!outcome.reason().equals(prev)) {
                        reasonChanged = true;
                        logger.info("Offline camera status update: {} ({}) — {}",
                                entry.getKey(), entry.getValue(), outcome.reason());
                    }
                }
            } catch (Exception ignored) {
            }
        }

        if (!newlyOnline.isEmpty()) {
            SwingUtilities.invokeLater(() -> {
                String stream = lowResCheck.isSelected() ? "stream2" : "stream1";
                boolean useGpu = gpuDecodeCheck.isSelected();
                String username = userField.getText().trim();
                String password = new String(passField.getPassword()).trim();
                for (Map.Entry<String, String> entry : newlyOnline) {
                    offlineCameras.remove(entry.getKey());
                    offlineReasons.remove(entry.getKey());
                    activeCameraIps.add(entry.getValue());
                    logger.info("Offline camera came online: {} ({})", entry.getKey(), entry.getValue());
                    videoGridPanel.addLiveCamera(entry.getKey(), entry.getValue(), stream, username, password, useGpu);
                }
                notifyCameraStatus();
            });
        } else if (reasonChanged) {
            SwingUtilities.invokeLater(this::notifyCameraStatus);
        }
    }

    public String getOfflineReason(String cameraName) {
        return cameraName != null ? offlineReasons.get(cameraName) : null;
    }

    /** Thread-safe copy of cameras currently unreachable (name → IP), for the WhatsApp status feed. */
    public Map<String, String> getOfflineCamerasSnapshot() {
        return new LinkedHashMap<>(offlineCameras);
    }

    /** {@code true} once camera discovery has connected a monitoring session. */
    public boolean isConnectedSessionActive() {
        return connectedSessionActive;
    }

    private void notifyCameraStatus() {
        BiConsumer<Integer, Map<String, String>> listener = this.cameraStatusListener;
        if (listener != null) {
            listener.accept(activeCameraIps.size(), new LinkedHashMap<>(offlineCameras));
        }
    }

    private String resolveIpForCamera(String cameraName) {
        String selectedHouse = (String) houseCombo.getSelectedItem();
        if (selectedHouse != null && houseData.containsKey(selectedHouse)) {
            return houseData.get(selectedHouse).get(cameraName);
        }
        return null;
    }

    /** Called by MainFrame once GPU/ONNX models finish initializing in the background. */
    public void onModelsReady() {
        connectBtn.setText("Connect");
        connectBtn.setEnabled(true);
        connect();
    }

    private TitledBorder styledTitle(String title) {
        TitledBorder b = BorderFactory.createTitledBorder(
                BorderFactory.createLineBorder(DarkTheme.BORDER_SUBTLE), title);
        b.setTitleColor(DarkTheme.ACCENT_SKY);
        return b;
    }

    private void bindPressAndHold(JButton btn, PtzType type) {
        btn.addMouseListener(new MouseAdapter() {
            @Override
            public void mousePressed(MouseEvent e) {
                if (btn.isEnabled() && client != null) {
                    client.ptzStartMove(type).exceptionally(ex -> {
                        logger.error("PTZ start move failed", ex);
                        return null;
                    });
                }
            }

            @Override
            public void mouseReleased(MouseEvent e) {
                if (btn.isEnabled() && client != null) {
                    client.ptzStop().exceptionally(ex -> {
                        logger.debug("PTZ stop failed: {}", ex.getMessage());
                        return null;
                    });
                }
            }
        });
    }

    public void nudgePtz(PtzType type) {
        if (client != null && client.isConnected()) {
            client.ptzMove(type).exceptionally(ex -> {
                logger.error("PTZ nudge failed", ex);
                return null;
            });
        }
    }

    private void setPtzEnabled(boolean ptzEnabled, boolean zoomEnabled) {
        upBtn.setEnabled(ptzEnabled);
        downBtn.setEnabled(ptzEnabled);
        leftBtn.setEnabled(ptzEnabled);
        rightBtn.setEnabled(ptzEnabled);
        zoomInBtn.setEnabled(ptzEnabled && zoomEnabled);
        zoomOutBtn.setEnabled(ptzEnabled && zoomEnabled);
    }

    private void loadCameraXml() {
        // Prefer external cameras.xml in the workspace so IP edits take effect without re-shading the JAR
        InputStream opened = null;
        String sourceDesc = "classpath:cameras.xml";
        try {
            java.io.File[] candidates = {
                    new java.io.File("cameras.xml"),
                    new java.io.File("src/main/resources/cameras.xml")
            };
            for (java.io.File f : candidates) {
                if (f.isFile() && f.canRead()) {
                    opened = new java.io.FileInputStream(f);
                    sourceDesc = f.getPath();
                    break;
                }
            }
            if (opened == null) {
                opened = getClass().getClassLoader().getResourceAsStream("cameras.xml");
            }
            if (opened == null) {
                logger.warn("cameras.xml not found on disk or in resources");
                return;
            }
            try (InputStream input = opened) {
                DocumentBuilderFactory dbFactory = DocumentBuilderFactory.newInstance();
                DocumentBuilder dBuilder = dbFactory.newDocumentBuilder();
                Document doc = dBuilder.parse(input);
                doc.getDocumentElement().normalize();

                NodeList houseList = doc.getElementsByTagName("House");
                for (int i = 0; i < houseList.getLength(); i++) {
                    Element houseEl = (Element) houseList.item(i);
                    String houseName = houseEl.getAttribute("name");
                    if ("true".equals(houseEl.getAttribute("default"))) {
                        defaultHouse = houseName;
                    }
                    Map<String, String> cameras = new LinkedHashMap<>();

                    NodeList camList = houseEl.getElementsByTagName("Camera");
                    for (int j = 0; j < camList.getLength(); j++) {
                        Element camEl = (Element) camList.item(j);
                        String camName = camEl.getAttribute("name");
                        cameras.put(camName, camEl.getAttribute("ip"));
                        if ("true".equals(camEl.getAttribute("default"))) {
                            defaultCamera = camName;
                        }
                    }
                    houseData.put(houseName, cameras);
                }
                logger.info("Loaded {} houses from {}", houseData.size(), sourceDesc);
            }
        } catch (Exception ex) {
            logger.error("Error loading cameras.xml", ex);
        }
    }

    private void setupCombos() {
        isAutoConnecting = true;
        for (String house : houseData.keySet()) {
            houseCombo.addItem(house);
        }

        houseCombo.addActionListener(e -> {
            isAutoConnecting = true;
            String selectedHouse = (String) houseCombo.getSelectedItem();
            cameraCombo.removeAllItems();
            if (selectedHouse != null && houseData.containsKey(selectedHouse)) {
                Map<String, String> cameras = houseData.get(selectedHouse);
                for (String cam : cameras.keySet()) {
                    cameraCombo.addItem(cam);
                }
            }
            isAutoConnecting = false;
        });

        cameraCombo.addActionListener(e -> {
            if (isAutoConnecting) return;
            String selectedCam = (String) cameraCombo.getSelectedItem();
            if (selectedCam != null) {
                String ip = resolveIpForCamera(selectedCam);
                if (ip != null) ipLabel.setText(ip);

                if ("Disconnect".equals(connectBtn.getText()) || "Connected".equals(connectBtn.getText())) {
                    videoGridPanel.jumpToCamera(selectedCam);
                    camAiEnabledCheck.setSelected(videoGridPanel.isSelectedCameraAiEnabled());
                    if (ip != null) connectPtz(selectedCam, ip);
                }
            }
        });

        if (defaultHouse != null && houseData.containsKey(defaultHouse)) {
            houseCombo.setSelectedItem(defaultHouse);
            if (defaultCamera != null && houseData.get(defaultHouse).containsKey(defaultCamera)) {
                cameraCombo.setSelectedItem(defaultCamera);
            }
        } else if (houseCombo.getItemCount() > 0) {
            houseCombo.setSelectedIndex(0);
        }
        isAutoConnecting = false;
    }

    private void loadSecrets() {
        try (InputStream input = getClass().getClassLoader().getResourceAsStream("secret.txt")) {
            if (input == null) return;
            Properties prop = new Properties();
            prop.load(input);
            userField.setText(prop.getProperty("username", ""));
            passField.setText(prop.getProperty("password", ""));
        } catch (Exception ex) {
            logger.error("Error loading secret.txt", ex);
        }
    }

    private boolean isPortReachable(String ip, int port, int timeoutMs) {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(ip, port), timeoutMs);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Probes a Tapo camera on RTSP port 554 and, on failure, checks Tapo control port 443
     * to distinguish Layer-2 LAN/ARP unreachability from RTSP being closed/timed out.
     */
    public static ProbeOutcome probeCamera(String ip, int timeoutMs) {
        return probeCamera(ip, 554, 443, timeoutMs);
    }

    public static ProbeOutcome probeCamera(String ip, int rtspPort, int controlPort, int timeoutMs) {
        if (ip == null || ip.isBlank()) {
            return new ProbeOutcome(false, "Invalid IP");
        }
        int clampedTimeout = Math.max(200, timeoutMs);
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(ip.trim(), rtspPort), clampedTimeout);
            return new ProbeOutcome(true, "Online");
        } catch (NoRouteToHostException e) {
            return new ProbeOutcome(false, "LAN/ARP unreachable");
        } catch (ConnectException e) {
            int secondaryTimeout = Math.min(clampedTimeout, 1000);
            if (controlPort > 0 && isHostPortOpen(ip.trim(), controlPort, secondaryTimeout)) {
                return new ProbeOutcome(false, "RTSP closed (Tapo alive on " + controlPort + ")");
            }
            return new ProbeOutcome(false, "RTSP refused");
        } catch (SocketTimeoutException e) {
            if (controlPort > 0) {
                int secondaryTimeout = Math.min(clampedTimeout, 1000);
                try (Socket ctrl = new Socket()) {
                    ctrl.connect(new InetSocketAddress(ip.trim(), controlPort), secondaryTimeout);
                    return new ProbeOutcome(false, "RTSP timeout (Tapo alive on " + controlPort + ")");
                } catch (NoRouteToHostException nrth) {
                    return new ProbeOutcome(false, "LAN/ARP unreachable");
                } catch (Exception ignored) {
                }
            }
            return new ProbeOutcome(false, "LAN/Wi-Fi timeout");
        } catch (Exception e) {
            String msg = e.getMessage();
            return new ProbeOutcome(false, (msg != null && !msg.isBlank()) ? msg : e.getClass().getSimpleName());
        }
    }

    private static boolean isHostPortOpen(String ip, int port, int timeoutMs) {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(ip, port), timeoutMs);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private void connectPtz(String cameraName, String ip) {
        if (client != null) {
            client.release();
            client = null;
        }
        setPtzEnabled(false, false);

        CameraSettings settings = new CameraSettings();
        settings.setIp(ip.trim());
        settings.setRtspUsername(userField.getText().trim());
        settings.setRtspPassword(new String(passField.getPassword()).trim());
        settings.setOnvifUsername(userField.getText().trim());
        settings.setOnvifPassword(new String(passField.getPassword()).trim());

        CameraClient nextClient = new CameraClient(settings);
        this.client = nextClient;
        nextClient.connect().thenAccept(zoomSupported -> SwingUtilities.invokeLater(() -> {
            if (this.client == nextClient) {
                setPtzEnabled(true, zoomSupported);
                logger.info("PTZ connected for camera: {}", cameraName);
            }
        })).exceptionally(ex -> {
            logger.warn("ONVIF PTZ Connection Failed for camera {}: {}", cameraName, ex.getMessage());
            SwingUtilities.invokeLater(() -> {
                if (this.client == nextClient) {
                    setPtzEnabled(false, false);
                }
            });
            return null;
        });
    }

    private record DiscoveryResult(Map<String, String> online, Map<String, String> offline,
                                   Map<String, String> reasons) {}

    private void connect() {
        if (!videoGridPanel.isModelsReady()) {
            return;
        }
        if (client != null) {
            client.release();
            client = null;
        }
        videoGridPanel.stop();
        setPtzEnabled(false, false);
        offlineCameras.clear();
        offlineReasons.clear();
        activeCameraIps.clear();

        String selectedHouse = (String) houseCombo.getSelectedItem();
        if (selectedHouse == null) return;

        Map<String, String> houseCameras = houseData.get(selectedHouse);
        if (houseCameras == null || houseCameras.isEmpty()) {
            JOptionPane.showMessageDialog(this, "No cameras configured for this house.");
            return;
        }

        connectBtn.setEnabled(false);
        connectBtn.setText("Discovering...");

        CompletableFuture.supplyAsync(() -> {
            Map<String, String> online = new LinkedHashMap<>();
            Map<String, String> offline = new LinkedHashMap<>();
            Map<String, String> reasons = new LinkedHashMap<>();
            List<CompletableFuture<Map.Entry<Map.Entry<String, String>, ProbeOutcome>>> futures = new ArrayList<>();
            for (Map.Entry<String, String> entry : houseCameras.entrySet()) {
                futures.add(CompletableFuture.supplyAsync(() ->
                        Map.entry(entry, probeCamera(entry.getValue(), STARTUP_PROBE_TIMEOUT_MS))));
            }
            for (var f : futures) {
                try {
                    var res = f.get();
                    String camName = res.getKey().getKey();
                    String ip = res.getKey().getValue();
                    ProbeOutcome outcome = res.getValue();
                    if (outcome.reachable()) {
                        online.put(camName, ip);
                    } else {
                        offline.put(camName, ip);
                        reasons.put(camName, outcome.reason());
                        logger.warn("Camera offline during discovery: {} ({}) — {}", camName, ip, outcome.reason());
                    }
                } catch (Exception ignored) {
                }
            }
            return new DiscoveryResult(online, offline, reasons);
        }).thenAccept(result -> SwingUtilities.invokeLater(() -> {
            offlineCameras.clear();
            offlineCameras.putAll(result.offline());
            offlineReasons.clear();
            offlineReasons.putAll(result.reasons());
            activeCameraIps.clear();
            activeCameraIps.addAll(result.online().values());

            Map<String, String> toDisplay = new LinkedHashMap<>(result.online());
            if (showOfflineTiles) {
                toDisplay.putAll(result.offline());
            }

            if (toDisplay.isEmpty()) {
                connectedSessionActive = false;
                connectBtn.setText("Connect");
                connectBtn.setEnabled(true);
                notifyCameraStatus();
                JOptionPane.showMessageDialog(this, "No connectable cameras discovered on port 554.");
                return;
            }

            String stream = lowResCheck.isSelected() ? "stream2" : "stream1";
            boolean useGpu = gpuDecodeCheck.isSelected();
            String username = userField.getText().trim();
            String password = new String(passField.getPassword()).trim();

            connectedSessionActive = true;
            videoGridPanel.playCameras(toDisplay, stream, username, password, useGpu);
            notifyCameraStatus();

            connectBtn.setText("Connected");
            connectBtn.setEnabled(true);

            String firstCam = toDisplay.keySet().iterator().next();
            isAutoConnecting = true;
            try {
                cameraCombo.setSelectedItem(firstCam);
            } finally {
                isAutoConnecting = false;
            }
            String firstIp = resolveIpForCamera(firstCam);
            if (firstIp != null) {
                ipLabel.setText(firstIp);
                connectPtz(firstCam, firstIp);
            }
            camAiEnabledCheck.setSelected(videoGridPanel.isSelectedCameraAiEnabled());

            javax.swing.Timer timer = new javax.swing.Timer(1000, evt -> connectBtn.setText("Disconnect"));
            timer.setRepeats(false);
            timer.start();
        })).exceptionally(ex -> {
            logger.error("Connection discovery failed: {}", ex.getMessage());
            SwingUtilities.invokeLater(() -> {
                connectBtn.setEnabled(true);
                connectBtn.setText("Connect");
                JOptionPane.showMessageDialog(this, "Failed to connect: " + ex.getMessage());
            });
            return null;
        });
    }

    private void disconnect() {
        connectedSessionActive = false;
        offlineCameras.clear();
        offlineReasons.clear();
        activeCameraIps.clear();
        if (client != null) {
            client.release();
            client = null;
        }
        videoGridPanel.stop();
        notifyCameraStatus();
        connectBtn.setText("Connect");
        setPtzEnabled(false, false);
    }

    public void release() {
        connectedSessionActive = false;
        retryScheduler.shutdownNow();
        if (client != null) {
            client.release();
        }
    }

    private boolean isNvidiaGpuPresent() {
        if (new java.io.File("/dev/nvidia0").exists()) {
            return true;
        }
        try {
            Process process = new ProcessBuilder("nvidia-smi").start();
            return process.waitFor() == 0;
        } catch (Exception e) {
            return false;
        }
    }
}

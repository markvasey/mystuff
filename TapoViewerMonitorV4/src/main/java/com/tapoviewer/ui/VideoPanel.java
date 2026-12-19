package com.tapoviewer.ui;

import com.tapoviewer.camera.ClipRecorder;
import com.tapoviewer.math.FaceIdentityDetector;
import com.tapoviewer.math.SeizureDetector;
import com.tapoviewer.math.TrackingPipeline;
import com.tapoviewer.math.YoloPoseDetector;
import com.tapoviewer.math.YoloPoseDetector.PoseDetection;
import com.tapoviewer.model.PersonSnapshot;
import com.tapoviewer.model.TrackedPerson;
import com.tapoviewer.model.ZoneStore;
import org.bytedeco.javacv.FFmpegFrameGrabber;
import org.bytedeco.javacv.Frame;
import org.bytedeco.javacv.Java2DFrameConverter;
import org.bytedeco.javacv.OpenCVFrameConverter;
import org.bytedeco.opencv.opencv_core.Mat;
import org.bytedeco.opencv.opencv_core.Rect;
import org.bytedeco.opencv.opencv_core.Scalar;
import org.bytedeco.opencv.opencv_core.Size;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.imageio.ImageIO;
import javax.swing.*;
import java.awt.*;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.geom.Rectangle2D;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferByte;
import java.io.File;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.bytedeco.opencv.global.opencv_core.absdiff;
import static org.bytedeco.opencv.global.opencv_core.mean;
import static org.bytedeco.opencv.global.opencv_imgproc.COLOR_BGR2GRAY;
import static org.bytedeco.opencv.global.opencv_imgproc.INTER_AREA;
import static org.bytedeco.opencv.global.opencv_imgproc.INTER_LINEAR;
import static org.bytedeco.opencv.global.opencv_imgproc.cvtColor;

/**
 * Low-latency RTSP camera tile with decoupled AI inference, automatic exponential-backoff
 * reconnection, NVDEC→CPU graceful fallback, interactive ROI/Dead-Zone masking, live
 * telemetry sparklines, and dual-engine seizure overlays.
 */
public class VideoPanel extends JPanel {
    private static final Logger logger = LoggerFactory.getLogger(VideoPanel.class);

    public enum ZoneDrawMode { NONE, MONITORING_ROI, EXCLUSION_ZONE }

    // Cached rendering primitives (zero per-frame allocations in paintComponent)
    private static final Font FONT_HUD_TITLE  = new Font("SansSerif", Font.BOLD, 12);
    private static final Font FONT_HUD_META   = new Font("Monospaced", Font.PLAIN, 11);
    private static final Font FONT_ALARM      = new Font("SansSerif", Font.BOLD, 13);
    private static final Font FONT_WARN       = new Font("SansSerif", Font.BOLD, 12);
    private static final Font FONT_STATS      = new Font("Monospaced", Font.PLAIN, 11);
    private static final Font FONT_OFFLINE    = new Font("SansSerif", Font.BOLD, 14);
    private static final BasicStroke STROKE_THIN   = new BasicStroke(1.5f);
    private static final BasicStroke STROKE_MED    = new BasicStroke(2.2f);
    private static final BasicStroke STROKE_ALARM  = new BasicStroke(3.2f);
    private static final BasicStroke STROKE_SELECT = new BasicStroke(3.5f);
    private static final BasicStroke STROKE_DASHED = new BasicStroke(
            2.0f, BasicStroke.CAP_BUTT, BasicStroke.JOIN_MITER, 10.0f, new float[]{6.0f, 4.0f}, 0.0f);
    private static final Color COLOR_HUD_BG       = new Color(10, 15, 26, 185);
    private static final Color COLOR_PILL_BG      = new Color(10, 15, 26, 200);
    private static final Color COLOR_SKELETON     = new Color(52, 211, 153, 200);
    private static final Color COLOR_ROI_FILL     = new Color(16, 185, 129, 28);
    private static final Color COLOR_ROI_BORDER   = new Color(16, 185, 129, 210);
    private static final Color COLOR_EXCL_FILL    = new Color(148, 163, 184, 55);
    private static final Color COLOR_EXCL_BORDER  = new Color(248, 113, 113, 210);
    private static final Color COLOR_SPARK_BG     = new Color(10, 15, 26, 195);
    private static final Color COLOR_REC_IDLE_BG  = new Color(10, 15, 26, 205);
    private static final Color COLOR_REC_HOVER_BG = new Color(30, 41, 59, 230);
    private static final Color COLOR_REC_ACTIVE   = new Color(220, 38, 38, 235);
    private static final Color COLOR_REC_BORDER   = new Color(252, 165, 165, 220);
    private static final Font FONT_REC_BTN        = new Font("SansSerif", Font.BOLD, 11);
    private static final Font FONT_ID_TAG_FULL    = new Font("SansSerif", Font.BOLD, 10);
    private static final Font FONT_ID_TAG_COMPACT = new Font("SansSerif", Font.BOLD, 9);
    public static final int COMPACT_OVERLAY_WIDTH_THRESHOLD = 420;
    public static final int COMPACT_REC_BTN_SIZE = 22;
    public static final int FULL_REC_BTN_W = 86;
    public static final int FULL_REC_BTN_H = 26;
    private static final int[][] SKELETON_EDGES   = {
        {5, 6}, {5, 7}, {7, 9}, {6, 8}, {8, 10},
        {11, 12}, {11, 13}, {13, 15}, {12, 14}, {14, 16},
        {5, 11}, {6, 12}
    };
    private static final DateTimeFormatter FILE_TS_FMT = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss");

    private record PendingFrame(Mat mat, long timestampNs) {}

    /**
     * Detects frozen camera streams where decoded frames stop changing (including the
     * ticking Tapo timestamp clock at the top of the frame) or stop arriving altogether.
     * Samples once per second (&lt; 0.05 ms) to avoid per-frame overhead.
     */
    public static class StreamFreezeDetector {
        public static final long DEFAULT_SAMPLE_INTERVAL_MS = 1_000L;
        public static final long DEFAULT_FROZEN_TIMEOUT_MS  = 8_000L;
        public static final long DEFAULT_STALL_TIMEOUT_MS   = 8_000L;
        private static final double MIN_TOP_STRIP_DIFF      = 0.05;
        private static final double MIN_FULL_FRAME_DIFF     = 0.02;

        private final long sampleIntervalMs;
        private final long frozenTimeoutMs;
        private long lastSampleMs = -1L;
        private long unchangedSinceMs = -1L;
        private Mat prevFullThumb;
        private Mat prevTopThumb;

        public StreamFreezeDetector() {
            this(DEFAULT_SAMPLE_INTERVAL_MS, DEFAULT_FROZEN_TIMEOUT_MS);
        }

        public StreamFreezeDetector(long sampleIntervalMs, long frozenTimeoutMs) {
            this.sampleIntervalMs = Math.max(100L, sampleIntervalMs);
            this.frozenTimeoutMs = Math.max(500L, frozenTimeoutMs);
        }

        public boolean needsSample(long nowMs) {
            return lastSampleMs < 0L || (nowMs - lastSampleMs) >= sampleIntervalMs;
        }

        /**
         * Inspects a BGR frame if the sample interval has elapsed.
         *
         * @return {@code true} if both the full frame and the top 12% clock strip have
         *         remained virtually identical for at least {@code frozenTimeoutMs}.
         */
        public boolean checkFrame(Mat bgrMat, long nowMs) {
            if (bgrMat == null || bgrMat.empty()) return false;
            if (!needsSample(nowMs)) return false;
            lastSampleMs = nowMs;

            Mat fullThumb = makeGrayThumb(bgrMat, 64, 36);
            int topH = Math.max(8, (int) Math.round(bgrMat.rows() * 0.12));
            Mat topCrop = new Mat(bgrMat, new Rect(0, 0, bgrMat.cols(), Math.min(topH, bgrMat.rows())));
            Mat topThumb;
            try {
                topThumb = makeGrayThumb(topCrop, 160, 24);
            } finally {
                topCrop.release();
            }

            boolean frozen = false;
            if (prevFullThumb != null && prevTopThumb != null
                    && prevFullThumb.rows() == fullThumb.rows() && prevFullThumb.cols() == fullThumb.cols()
                    && prevTopThumb.rows() == topThumb.rows() && prevTopThumb.cols() == topThumb.cols()) {
                double fullDiff = meanAbsDiff(prevFullThumb, fullThumb);
                double topDiff = meanAbsDiff(prevTopThumb, topThumb);
                if (topDiff >= MIN_TOP_STRIP_DIFF || fullDiff >= MIN_FULL_FRAME_DIFF) {
                    unchangedSinceMs = -1L;
                } else {
                    if (unchangedSinceMs < 0L) {
                        unchangedSinceMs = nowMs;
                    }
                    if ((nowMs - unchangedSinceMs) >= frozenTimeoutMs) {
                        frozen = true;
                    }
                }
            }

            if (prevFullThumb != null) prevFullThumb.release();
            if (prevTopThumb != null) prevTopThumb.release();
            prevFullThumb = fullThumb;
            prevTopThumb = topThumb;
            return frozen;
        }

        public static boolean isStalled(long lastFrameWallMs, long nowMs, long stallTimeoutMs) {
            return lastFrameWallMs > 0L && (nowMs - lastFrameWallMs) >= stallTimeoutMs;
        }

        public void release() {
            if (prevFullThumb != null) { prevFullThumb.release(); prevFullThumb = null; }
            if (prevTopThumb != null) { prevTopThumb.release(); prevTopThumb = null; }
            lastSampleMs = -1L;
            unchangedSinceMs = -1L;
        }

        private static Mat makeGrayThumb(Mat src, int w, int h) {
            Mat resized = new Mat();
            Mat gray = new Mat();
            try {
                org.bytedeco.opencv.global.opencv_imgproc.resize(
                        src, resized, new Size(w, h), 0, 0, INTER_AREA);
                if (resized.channels() > 1) {
                    cvtColor(resized, gray, COLOR_BGR2GRAY);
                } else {
                    resized.copyTo(gray);
                }
                return gray;
            } finally {
                resized.release();
            }
        }

        private static double meanAbsDiff(Mat a, Mat b) {
            Mat diff = new Mat();
            Scalar sc = null;
            try {
                absdiff(a, b, diff);
                sc = mean(diff);
                return sc.get(0);
            } finally {
                if (sc != null) sc.close();
                diff.release();
            }
        }
    }

    private volatile boolean running = false;
    private volatile BufferedImage currentFrame;
    private volatile String connectionError = null;
    private volatile String activeDecodeMode = "CPU";
    private volatile double liveStreamFps = 0.0;
    private volatile int frameWidth = 0;
    private volatile int frameHeight = 0;
    private volatile long lastFrameWallMs = 0L;
    private volatile long lastActivePersonWallMs = 0L;
    private final java.util.Map<String, Long> recentRecognizedNamesMs = new java.util.concurrent.ConcurrentHashMap<>();
    private volatile long lastForcedReconnectMs = 0L;
    private volatile boolean screenLocked = false;
    private volatile boolean compactOverlayMode = false;
    private volatile String activeMrl = null;
    private volatile boolean activePreferGpuDecode = false;
    private final AtomicLong streamGeneration = new AtomicLong(0L);
    private Timer streamWatchdogTimer;

    private static final long FORCED_RECONNECT_COOLDOWN_MS = 15_000L;
    private static final int RTSP_PRE_PROBE_TIMEOUT_MS = 1_500;
    private static final int MAX_RECONNECT_BACKOFF_SEC = 30;

    private Thread grabberThread;
    private Thread inferenceThread;
    private final AtomicReference<PendingFrame> latestForInference = new AtomicReference<>();
    private final Object inferenceSignal = new Object();

    private final YoloPoseDetector yoloDetector;
    private final SeizureDetector seizureDetector;
    private final boolean ownsDetector;
    private final boolean ownsSeizureDetector;

    private final TrackingPipeline trackingPipeline = new TrackingPipeline(true);
    private final List<TrackedPerson> renderList = new CopyOnWriteArrayList<>();

    private String cameraName = "Tapo Camera";
    private boolean selected = false;
    private volatile boolean showSkeleton = true;
    private volatile boolean showDebugStats = true;
    private volatile boolean showSparkline = true;
    private volatile boolean aiMonitoringEnabled = true;
    private volatile boolean autoSaveAlertSnapshots = true;
    private volatile ZoneDrawMode zoneDrawMode = ZoneDrawMode.NONE;

    private Consumer<PersonSnapshot> snapshotListener;
    private AlarmManager alarmManager;
    private ZoneStore zoneStore;
    private LocalDateTime lastSnapshotTime = LocalDateTime.MIN;

    // Interactive ROI/Dead-Zone drag state (panel pixel coordinates)
    private Point dragStart = null;
    private Point dragCurrent = null;
    private volatile Rectangle lastVideoDrawRect = new Rectangle(0, 0, 1, 1);

    // 30-second clip recording state & bottom-right overlay control
    private volatile ClipRecorder activeRecorder = null;
    private volatile boolean stoppingRecorder = false;
    private volatile String statusToastMessage = null;
    private volatile long statusToastExpiresMs = 0L;
    private JButton recordButton;
    private Timer recordingUiTimer;

    public VideoPanel() {
        this(new YoloPoseDetector(), new SeizureDetector(), true, true);
    }

    public VideoPanel(YoloPoseDetector yoloDetector) {
        this(yoloDetector, new SeizureDetector(), false, true);
    }

    public VideoPanel(YoloPoseDetector yoloDetector, SeizureDetector seizureDetector) {
        this(yoloDetector, seizureDetector, false, false);
    }

    private VideoPanel(YoloPoseDetector yoloDetector, SeizureDetector seizureDetector,
                       boolean ownsDetector, boolean ownsSeizureDetector) {
        this.yoloDetector = yoloDetector;
        this.seizureDetector = seizureDetector;
        this.ownsDetector = ownsDetector;
        this.ownsSeizureDetector = ownsSeizureDetector;
        if (yoloDetector != null) {
            this.trackingPipeline.setUseCudaMotion(yoloDetector.isCudaEnabled());
        }
        setBackground(DarkTheme.BG_DARKEST);
        setLayout(null);
        setToolTipText(cameraName);
        installRecordButtonOverlay();
        installZoneDrawingMouseHandler();
    }

    @Override
    public String getToolTipText(MouseEvent event) {
        StringBuilder sb = new StringBuilder(cameraName);
        TrackedPerson primary = null;
        for (TrackedPerson p : renderList) {
            if (primary == null || p.isSeizureConfirmed() || p.isSeizureWarning()) {
                primary = p;
            }
        }
        if (primary != null) {
            String idPrefix = (primary.getIdentityName() != null) ? (primary.getIdentityName() + " — ") : "";
            if (primary.isSeizureConfirmed()) {
                sb.append(" — ").append(idPrefix).append("SEIZURE ALARM: ").append(primary.getTriggerReason());
            } else if (primary.isSeizureWarning()) {
                int elapsed = (int) Math.floor(primary.getWarningElapsedSeconds());
                int target = Math.max(1, (int) Math.round(primary.getConfirmAfterWarningSec()));
                sb.append(String.format(" — %sWARNING (%ds/%ds): %s",
                        idPrefix, Math.min(elapsed, target), target, primary.getTriggerReason()));
            } else {
                sb.append(String.format(" — %s%s | TX P=%.2f",
                        idPrefix,
                        primary.isUprightSeatedCalm() ? "SEATED" : "OK",
                        primary.getTransformerSeizureProb()));
            }
        } else if (connectionError != null) {
            sb.append(" — ").append(connectionError);
        } else if (liveStreamFps > 0.0) {
            sb.append(String.format(" — %.1f fps | %s", liveStreamFps, activeDecodeMode));
        }
        return sb.toString();
    }

    private void installRecordButtonOverlay() {
        recordButton = new JButton("REC") {
            @Override
            protected void paintComponent(Graphics g) {
                Graphics2D g2 = (Graphics2D) g.create();
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);

                int w = getWidth();
                int h = getHeight();
                ClipRecorder rec = activeRecorder;
                boolean isRec = (rec != null && rec.isRecording()) || stoppingRecorder;
                boolean streamReady = (currentFrame != null && frameWidth > 0 && frameHeight > 0);
                boolean hover = getModel().isRollover();
                boolean compact = isCompactOverlayEffective();

                if (compact) {
                    // Minimal circular REC icon button (22x22) so video stays unobstructed
                    Color bg = isRec ? COLOR_REC_ACTIVE
                            : (!streamReady ? new Color(10, 15, 26, 130)
                            : (hover ? COLOR_REC_HOVER_BG : COLOR_REC_IDLE_BG));
                    g2.setColor(bg);
                    g2.fillOval(0, 0, w - 1, h - 1);
                    g2.setColor(isRec ? COLOR_REC_BORDER : DarkTheme.BORDER_SUBTLE);
                    g2.setStroke(STROKE_THIN);
                    g2.drawOval(0, 0, w - 1, h - 1);

                    if (isRec) {
                        g2.setColor(Color.WHITE);
                        g2.fillRoundRect((w - 8) / 2, (h - 8) / 2, 8, 8, 2, 2);
                    } else {
                        g2.setColor(streamReady ? DarkTheme.STATUS_ALARM : DarkTheme.TEXT_MUTED);
                        g2.fillOval((w - 10) / 2, (h - 10) / 2, 10, 10);
                    }
                    g2.dispose();
                    return;
                }

                Color bg;
                if (isRec) {
                    bg = COLOR_REC_ACTIVE;
                } else if (!streamReady) {
                    bg = new Color(10, 15, 26, 130);
                } else {
                    bg = hover ? COLOR_REC_HOVER_BG : COLOR_REC_IDLE_BG;
                }

                g2.setColor(bg);
                g2.fillRoundRect(0, 0, w - 1, h - 1, 14, 14);
                g2.setColor(isRec ? COLOR_REC_BORDER : DarkTheme.BORDER_SUBTLE);
                g2.setStroke(STROKE_THIN);
                g2.drawRoundRect(0, 0, w - 1, h - 1, 14, 14);

                // Icon: white stop square when recording, red/grey dot when idle
                if (isRec) {
                    g2.setColor(Color.WHITE);
                    g2.fillRoundRect(10, (h - 8) / 2, 8, 8, 2, 2);
                } else {
                    g2.setColor(streamReady ? DarkTheme.STATUS_ALARM : DarkTheme.TEXT_MUTED);
                    g2.fillOval(10, (h - 9) / 2, 9, 9);
                }

                // Label text
                g2.setFont(FONT_REC_BTN);
                g2.setColor(isRec ? Color.WHITE : (streamReady ? DarkTheme.TEXT_PRIMARY : DarkTheme.TEXT_MUTED));
                FontMetrics fm = g2.getFontMetrics();
                String label = getText();
                int textX = 24;
                int textY = (h - fm.getHeight()) / 2 + fm.getAscent();
                g2.drawString(label, textX, textY);
                g2.dispose();
            }
        };
        recordButton.setOpaque(false);
        recordButton.setContentAreaFilled(false);
        recordButton.setBorderPainted(false);
        recordButton.setFocusPainted(false);
        recordButton.setFocusable(false);
        recordButton.setPreferredSize(new Dimension(86, 26));
        recordButton.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        recordButton.setToolTipText("Record 30s clip to TestVideos/Recorded");
        recordButton.addActionListener(e -> toggleRecording());

        add(recordButton);
        positionRecordButton();

        recordingUiTimer = new Timer(250, e -> updateRecordButtonState());
        recordingUiTimer.setRepeats(true);

        streamWatchdogTimer = new Timer(1000, e -> checkStreamStallWatchdog());
        streamWatchdogTimer.setRepeats(true);
    }

    @Override
    public void doLayout() {
        positionRecordButton();
    }

    /**
     * Computes bottom-right overlay bounds for the {@code REC} button anchored to the actual
     * drawn video rectangle (avoiding floating in letterbox margins on tall/wide tiles).
     */
    public static Rectangle computeRecordButtonBounds(int panelW, int panelH, Rectangle videoDrawRect,
                                                      int btnW, int btnH, int margin) {
        int anchorX;
        int anchorY;
        if (videoDrawRect != null && videoDrawRect.width > 0 && videoDrawRect.height > 0) {
            anchorX = videoDrawRect.x + videoDrawRect.width - btnW - margin;
            anchorY = videoDrawRect.y + videoDrawRect.height - btnH - margin;
        } else {
            anchorX = panelW - btnW - margin;
            anchorY = panelH - btnH - margin;
        }
        int x = Math.max(0, Math.min(anchorX, Math.max(0, panelW - btnW)));
        int y = Math.max(0, Math.min(anchorY, Math.max(0, panelH - btnH)));
        return new Rectangle(x, y, btnW, btnH);
    }

    /** Returns {@code true} when minimal strip overlays (status circle + dot REC) should be used. */
    public static boolean shouldUseCompactOverlay(boolean explicitCompact, int videoWidthPx) {
        return explicitCompact || (videoWidthPx > 0 && videoWidthPx < COMPACT_OVERLAY_WIDTH_THRESHOLD);
    }

    public boolean isCompactOverlayMode() {
        return compactOverlayMode;
    }

    public void setCompactOverlayMode(boolean compact) {
        if (this.compactOverlayMode == compact) return;
        this.compactOverlayMode = compact;
        positionRecordButton();
        if (recordButton != null) recordButton.repaint();
        repaint();
    }

    private boolean isCompactOverlayEffective() {
        int refW = (lastVideoDrawRect != null && lastVideoDrawRect.width > 0)
                ? lastVideoDrawRect.width
                : getWidth();
        return shouldUseCompactOverlay(compactOverlayMode, refW);
    }

    private void positionRecordButton() {
        if (recordButton == null) return;
        boolean compact = isCompactOverlayEffective();
        int btnW = compact ? COMPACT_REC_BTN_SIZE : FULL_REC_BTN_W;
        int btnH = compact ? COMPACT_REC_BTN_SIZE : FULL_REC_BTN_H;
        int margin = compact ? 6 : 8;
        Rectangle target = computeRecordButtonBounds(getWidth(), getHeight(), lastVideoDrawRect, btnW, btnH, margin);
        if (!target.equals(recordButton.getBounds())) {
            recordButton.setBounds(target);
        }
    }

    private void checkStreamStallWatchdog() {
        if (!running) return;
        long lastMs = this.lastFrameWallMs;
        if (lastMs <= 0L) return;

        long silenceMs = System.currentTimeMillis() - lastMs;
        if (StreamFreezeDetector.isStalled(lastMs, System.currentTimeMillis(),
                StreamFreezeDetector.DEFAULT_STALL_TIMEOUT_MS)) {
            logger.warn("[{}] Stream stalled (no frames received for {}s) — forcing reconnect.",
                    cameraName, silenceMs / 1000L);
            forceGrabberReconnect("Stream stalled — reconnecting...");
        } else if (silenceMs >= 3_000L) {
            // Repaint HUD so live dot turns amber and shows STALLED indicator immediately
            repaint();
        }
    }

    private void forceGrabberReconnect(String statusMessage) {
        if (!running) return;
        String mrl = this.activeMrl;
        if (mrl == null) return;

        long nowMs = System.currentTimeMillis();
        if ((nowMs - lastForcedReconnectMs) < FORCED_RECONNECT_COOLDOWN_MS) {
            return;
        }
        lastForcedReconnectMs = nowMs;

        long nextGen = streamGeneration.incrementAndGet();
        lastFrameWallMs = 0L;
        liveStreamFps = 0.0;
        currentFrame = null;
        connectionError = statusMessage;
        trackingPipeline.reset();
        renderList.clear();
        if (!screenLocked) {
            repaint();
        }

        Thread oldGrabber = this.grabberThread;
        if (oldGrabber != null) {
            oldGrabber.interrupt();
        }

        Thread fresh = new Thread(() -> runGrabberLoop(mrl, activePreferGpuDecode, nextGen),
                "rtsp-grabber-" + cameraName);
        fresh.setDaemon(true);
        this.grabberThread = fresh;
        fresh.start();
    }

    /** Starts a 30-second clip recording, or stops an in-progress recording early. */
    public void toggleRecording() {
        ClipRecorder current = this.activeRecorder;
        if (current != null && current.isRecording()) {
            stoppingRecorder = true;
            current.stopAsync();
            updateRecordButtonState();
            return;
        }
        if (stoppingRecorder) return;

        if (currentFrame == null || frameWidth <= 0 || frameHeight <= 0) {
            showStatusToast("Camera offline — cannot record");
            return;
        }

        double fps = (liveStreamFps >= 5.0 && liveStreamFps <= 60.0) ? liveStreamFps : 15.0;
        ClipRecorder recorder = new ClipRecorder(
                cameraName, frameWidth, frameHeight, fps, this::handleRecordingFinished);
        this.activeRecorder = recorder;
        recorder.start();
        if (recordingUiTimer != null && !recordingUiTimer.isRunning()) {
            recordingUiTimer.start();
        }
        updateRecordButtonState();
    }

    public boolean isRecording() {
        ClipRecorder rec = this.activeRecorder;
        return rec != null && rec.isRecording();
    }

    /**
     * Returns {@code true} if at least one non-static person was actively detected by YOLO
     * in the most recent AI frame (excluding 15-frame carried-forward occlusion ghosts so
     * single-frame cobweb/fence glitches cannot look like 2 seconds of continuous presence).
     */
    public boolean hasActivePerson() {
        for (TrackedPerson p : renderList) {
            if (p.isDetectedInCurrentFrame() && !p.isLikelyStaticObject()) {
                return true;
            }
        }
        return false;
    }

    /** Live-stream threshold: a camera counts as online if a frame arrived within this window. */
    public static final long STREAM_LIVE_WINDOW_MS = 10_000L;
    /** Lookback window for status-feed activity sampling (3× the 5 s reporter tick so fast walk-throughs aren't missed). */
    public static final long RECENT_ACTIVITY_LOOKBACK_MS = 15_000L;

    /** Returns {@code true} while this panel's monitoring session is active (as opposed to explicitly stopped). */
    public boolean isMonitoringActive() {
        return running;
    }

    /** Returns {@code true} if the stream is running and delivered a frame within the last 10 s. */
    public boolean isStreamLive() {
        return isStreamLive(running, lastFrameWallMs, System.currentTimeMillis());
    }

    public static boolean isStreamLive(boolean running, long lastFrameWallMs, long nowMs) {
        return running && lastFrameWallMs > 0L && (nowMs - lastFrameWallMs) < STREAM_LIVE_WINDOW_MS;
    }

    /** Current connection status text (e.g. "Reconnecting in 4s..."), or {@code null} when streaming. */
    public String getConnectionStatusText() {
        return connectionError;
    }

    /** Returns {@code true} if a non-static person was detected currently or within {@code withinMs}. */
    public boolean hasRecentActivePerson(long withinMs) {
        if (hasActivePerson()) return true;
        long last = this.lastActivePersonWallMs;
        return last > 0L && (System.currentTimeMillis() - last) <= Math.max(0L, withinMs);
    }

    /** Names of household members identified on this camera currently or within {@code withinMs}. */
    public java.util.Set<String> getRecentRecognizedNames(long withinMs) {
        long nowMs = System.currentTimeMillis();
        long cutoff = nowMs - Math.max(0L, withinMs);
        java.util.Set<String> names = new java.util.LinkedHashSet<>();
        for (TrackedPerson p : renderList) {
            String n = p.getIdentityName();
            if (n != null && !n.isBlank() && p.isDetectedInCurrentFrame() && !p.isLikelyStaticObject()) {
                names.add(n);
                recentRecognizedNamesMs.put(n, nowMs);
            }
        }
        recentRecognizedNamesMs.entrySet().removeIf(e -> e.getValue() < cutoff);
        names.addAll(recentRecognizedNamesMs.keySet());
        return names;
    }

    /** Names of household members currently identified on this camera (Issue #15/#16). */
    public java.util.Set<String> getRecognizedNames() {
        java.util.Set<String> names = new java.util.LinkedHashSet<>();
        for (TrackedPerson p : renderList) {
            String n = p.getIdentityName();
            if (n != null && !n.isBlank() && p.isDetectedInCurrentFrame() && !p.isLikelyStaticObject()) {
                names.add(n);
            }
        }
        return names;
    }

    /**
     * Returns {@code true} if this camera should be displayed immediately regardless of
     * occupancy show/hide hysteresis (active clip recording or active seizure warning/alarm).
     */
    public boolean hasUrgentActivity() {
        if (isRecording() || stoppingRecorder) return true;
        for (TrackedPerson p : renderList) {
            if (p.isSeizureConfirmed() || p.isSeizureWarning()) {
                return true;
            }
        }
        return false;
    }

    private void updateRecordButtonState() {
        if (recordButton == null) return;
        ClipRecorder rec = this.activeRecorder;
        if (stoppingRecorder) {
            recordButton.setText("SAVE...");
            recordButton.setToolTipText("Finalizing recorded clip...");
        } else if (rec != null && rec.isRecording()) {
            int remSec = Math.max(0, rec.getRemainingSecondsCeil());
            recordButton.setText(String.format("REC %ds", remSec));
            recordButton.setToolTipText("Recording (" + remSec + "s left) — click to stop early");
        } else {
            recordButton.setText("REC");
            recordButton.setToolTipText("Record 30s clip to TestVideos/Recorded");
            if (recordingUiTimer != null && recordingUiTimer.isRunning()) {
                recordingUiTimer.stop();
            }
        }
        recordButton.repaint();
    }

    private void handleRecordingFinished(ClipRecorder.RecordingResult result) {
        SwingUtilities.invokeLater(() -> {
            activeRecorder = null;
            stoppingRecorder = false;
            updateRecordButtonState();

            if (result.stoppedByShutdown()) {
                return;
            }
            if (!result.isSuccess()) {
                String reason = (result.errorMessage() != null)
                        ? result.errorMessage()
                        : "no frames captured";
                showStatusToast("Recording failed: " + reason);
                return;
            }

            Window owner = SwingUtilities.getWindowAncestor(this);
            RecordingSaveDialog dialog = new RecordingSaveDialog(owner, result, this::showStatusToast);
            dialog.setVisible(true);
            dialog.toFront();
        });
    }

    private void showStatusToast(String message) {
        statusToastMessage = message;
        statusToastExpiresMs = System.currentTimeMillis() + 3500L;
        repaint();
        Timer clearTimer = new Timer(3600, e -> {
            if (System.currentTimeMillis() >= statusToastExpiresMs) {
                statusToastMessage = null;
                repaint();
            }
        });
        clearTimer.setRepeats(false);
        clearTimer.start();
    }

    private void installZoneDrawingMouseHandler() {
        MouseAdapter adapter = new MouseAdapter() {
            @Override
            public void mousePressed(MouseEvent e) {
                if (zoneDrawMode == ZoneDrawMode.NONE) return;
                dragStart = e.getPoint();
                dragCurrent = e.getPoint();
                repaint();
            }

            @Override
            public void mouseDragged(MouseEvent e) {
                if (zoneDrawMode == ZoneDrawMode.NONE || dragStart == null) return;
                dragCurrent = e.getPoint();
                repaint();
            }

            @Override
            public void mouseReleased(MouseEvent e) {
                if (zoneDrawMode == ZoneDrawMode.NONE || dragStart == null) return;
                dragCurrent = e.getPoint();
                Rectangle vr = lastVideoDrawRect;
                if (vr.width > 10 && vr.height > 10) {
                    int x1 = Math.max(vr.x, Math.min(dragStart.x, dragCurrent.x));
                    int y1 = Math.max(vr.y, Math.min(dragStart.y, dragCurrent.y));
                    int x2 = Math.min(vr.x + vr.width, Math.max(dragStart.x, dragCurrent.x));
                    int y2 = Math.min(vr.y + vr.height, Math.max(dragStart.y, dragCurrent.y));
                    if (x2 - x1 > 12 && y2 - y1 > 12) {
                        double nx = (double) (x1 - vr.x) / vr.width;
                        double ny = (double) (y1 - vr.y) / vr.height;
                        double nw = (double) (x2 - x1) / vr.width;
                        double nh = (double) (y2 - y1) / vr.height;
                        Rectangle2D.Double normRect = new Rectangle2D.Double(nx, ny, nw, nh);
                        if (zoneDrawMode == ZoneDrawMode.MONITORING_ROI) {
                            trackingPipeline.setMonitoringRoi(normRect);
                            if (zoneStore != null) zoneStore.setMonitoringRoi(cameraName, normRect);
                            logger.info("[{}] Monitoring ROI set & saved: {}", cameraName, normRect);
                        } else if (zoneDrawMode == ZoneDrawMode.EXCLUSION_ZONE) {
                            trackingPipeline.addExclusionZone(normRect);
                            if (zoneStore != null) zoneStore.addExclusionZone(cameraName, normRect);
                            logger.info("[{}] Exclusion dead-zone added & saved: {}", cameraName, normRect);
                        }
                    }
                }
                dragStart = null;
                dragCurrent = null;
                repaint();
            }
        };
        addMouseListener(adapter);
        addMouseMotionListener(adapter);
    }

    public String getCameraName() { return cameraName; }

    public void setSelected(boolean selected) {
        this.selected = selected;
        repaint();
    }

    public void setSnapshotListener(Consumer<PersonSnapshot> listener) {
        this.snapshotListener = listener;
    }

    public void setAlarmManager(AlarmManager alarmManager) {
        this.alarmManager = alarmManager;
    }

    public void setZoneStore(ZoneStore zoneStore) {
        this.zoneStore = zoneStore;
        applySavedZones();
    }

    public void setTransformerMode(TrackedPerson.TransformerMode mode) {
        trackingPipeline.setTransformerMode(mode);
    }

    public void setEscalationDelays(double warningDelaySec, double confirmAfterWarningSec) {
        trackingPipeline.setEscalationDelays(warningDelaySec, confirmAfterWarningSec);
    }

    public void setFaceIdentityDetector(FaceIdentityDetector detector) {
        trackingPipeline.setFaceIdentityDetector(detector);
    }

    public void setSuppressFamilyAlerts(boolean suppress) {
        trackingPipeline.setSuppressFamilyAlerts(suppress);
    }

    /**
     * Pauses unnecessary Swing display scaling and X11 repaints while the desktop screen
     * is locked, keeping RTSP decoding, YOLO inference, seizure escalation, and alerts live.
     */
    public void setScreenLocked(boolean locked) {
        boolean prev = this.screenLocked;
        this.screenLocked = locked;
        if (prev && !locked) {
            repaint();
        }
    }

    public boolean isScreenLocked() {
        return screenLocked;
    }

    public boolean isAiMonitoringEnabled() {
        return aiMonitoringEnabled;
    }

    public void setAiMonitoringEnabled(boolean enabled) {
        this.aiMonitoringEnabled = enabled;
        if (zoneStore != null && cameraName != null) {
            zoneStore.setAiMonitoringEnabled(cameraName, enabled);
        }
        if (!enabled) {
            trackingPipeline.reset();
            renderList.clear();
        }
        repaint();
    }

    private void applySavedZones() {
        if (zoneStore == null || cameraName == null) return;
        ZoneStore.CameraZones saved = zoneStore.getZones(cameraName);
        if (saved == null) return;
        this.aiMonitoringEnabled = saved.aiMonitoringEnabled;
        trackingPipeline.setMonitoringRoi(saved.monitoringRoi != null ? saved.monitoringRoi.toRect2D() : null);
        trackingPipeline.clearExclusionZones();
        if (saved.exclusionZones != null) {
            for (ZoneStore.NormRect nr : saved.exclusionZones) {
                trackingPipeline.addExclusionZone(nr.toRect2D());
            }
        }
    }

    public void setShowSkeleton(boolean show) { this.showSkeleton = show; repaint(); }
    public void setShowDebugStats(boolean show) { this.showDebugStats = show; repaint(); }
    public void setShowSparkline(boolean show) { this.showSparkline = show; repaint(); }
    public void setAutoSaveAlertSnapshots(boolean save) { this.autoSaveAlertSnapshots = save; }

    public void setZoneDrawMode(ZoneDrawMode mode) {
        this.zoneDrawMode = (mode != null) ? mode : ZoneDrawMode.NONE;
        setCursor(this.zoneDrawMode == ZoneDrawMode.NONE
                ? Cursor.getDefaultCursor()
                : Cursor.getPredefinedCursor(Cursor.CROSSHAIR_CURSOR));
        repaint();
    }

    public void clearZones() {
        trackingPipeline.setMonitoringRoi(null);
        trackingPipeline.clearExclusionZones();
        if (zoneStore != null) {
            zoneStore.clearZones(cameraName);
        }
        repaint();
    }

    public void play(String cameraName, String ip, int port, String stream,
                     String username, String password, boolean useGpuDecode) {
        this.cameraName = cameraName;
        trackingPipeline.setCameraName(cameraName);
        applySavedZones();
        play(ip, port, stream, username, password, useGpuDecode);
    }

    public void play(String ip, int port, String stream, String username, String password) {
        play(ip, port, stream, username, password, false);
    }

    public void play(String ip, int port, String stream, String username, String password, boolean useGpuDecode) {
        stop();
        this.connectionError = "Connecting...";
        repaint();

        org.bytedeco.ffmpeg.global.avutil.av_log_set_level(org.bytedeco.ffmpeg.global.avutil.AV_LOG_ERROR);

        String mrl = String.format("rtsp://%s:%s@%s:%d/%s", username, password, ip, port, stream);
        logger.info("[{}] Connecting to RTSP: rtsp://{}:****@{}:{}/{}", cameraName, username, ip, port, stream);

        this.activeMrl = mrl;
        this.activePreferGpuDecode = useGpuDecode;
        this.lastFrameWallMs = 0L;
        long gen = streamGeneration.incrementAndGet();
        running = true;

        SwingUtilities.invokeLater(() -> {
            if (running && streamWatchdogTimer != null && !streamWatchdogTimer.isRunning()) {
                streamWatchdogTimer.start();
            }
        });

        // Dedicated AI inference worker thread (decoupled from RTSP decode/display via drop-oldest slot)
        inferenceThread = new Thread(this::runInferenceLoop, "ai-worker-" + cameraName);
        inferenceThread.setDaemon(true);
        inferenceThread.start();

        // Dedicated RTSP grabber thread with automatic exponential-backoff reconnect & NVDEC fallback
        grabberThread = new Thread(() -> runGrabberLoop(mrl, useGpuDecode, gen), "rtsp-grabber-" + cameraName);
        grabberThread.setDaemon(true);
        grabberThread.start();
    }

    private void runInferenceLoop() {
        while (running) {
            PendingFrame pending = latestForInference.getAndSet(null);
            if (pending == null) {
                synchronized (inferenceSignal) {
                    if (!running) break;
                    try {
                        inferenceSignal.wait(100);
                    } catch (InterruptedException e) {
                        if (!running) break;
                    }
                }
                continue;
            }

            Mat mat = pending.mat();
            try {
                if (mat != null && !mat.empty() && yoloDetector != null) {
                    List<PoseDetection> detections = yoloDetector.detect(mat, 0.55f, 0.45f);
                    List<TrackedPerson> visible = trackingPipeline.processFrame(
                            mat, detections, seizureDetector, pending.timestampNs());

                    renderList.clear();
                    renderList.addAll(visible);

                    long frameWallNowMs = System.currentTimeMillis();
                    for (TrackedPerson person : visible) {
                        if (person.isDetectedInCurrentFrame() && !person.isLikelyStaticObject()) {
                            lastActivePersonWallMs = frameWallNowMs;
                            String idName = person.getIdentityName();
                            if (idName != null && !idName.isBlank()) {
                                recentRecognizedNamesMs.put(idName, frameWallNowMs);
                            }
                        }
                    }

                    // Count family-suppressed episodes only when clinical escalation would genuinely have confirmed
                    AlarmManager amForStats = this.alarmManager;
                    if (amForStats != null) {
                        for (TrackedPerson person : visible) {
                            if (person.isSuppressedConfirmedEpisode()) {
                                amForStats.recordFamilySuppressed(cameraName, person.getIdentityName());
                            }
                        }
                    }

                    // Fire audible/desktop/WhatsApp alert if any tracked person has a confirmed seizure
                    for (TrackedPerson person : visible) {
                        if (person.isSeizureConfirmed()) {
                            AlarmManager am = this.alarmManager;
                            if (am != null) {
                                byte[] snapshotJpeg = am.shouldCaptureWhatsAppSnapshot()
                                        ? encodeMatToJpeg(mat)
                                        : null;
                                String idName = person.getIdentityName();
                                String reason = (idName != null && !idName.isBlank())
                                        ? ("[" + idName + "] " + person.getTriggerReason())
                                        : person.getTriggerReason();
                                am.triggerAlarm(cameraName, reason, snapshotJpeg);
                            }
                            break;
                        }
                    }
                    if (!screenLocked) {
                        repaint();
                    }
                }
            } catch (Exception e) {
                logger.warn("[{}] AI inference frame error: {}", cameraName, e.getMessage());
            } finally {
                if (mat != null) {
                    mat.release();
                }
            }
        }
        // Drain any unconsumed pending Mat on exit
        PendingFrame leftover = latestForInference.getAndSet(null);
        if (leftover != null && leftover.mat() != null) {
            leftover.mat().release();
        }
    }

    private void runGrabberLoop(String mrl, boolean preferGpuDecode, long myGen) {
        int backoffSec = 2;
        int consecutiveFailures = 0;
        boolean allowGpuAttempt = preferGpuDecode;

        while (running && myGen == streamGeneration.get()) {
            FFmpegFrameGrabber localGrabber = null;
            try {
                // Fast lock-free TCP pre-probe before FFmpegFrameGrabber.start() so an offline
                // camera never enters avformat_open_input() holding JavaCV's global avcodec.class lock.
                if (!isRtspEndpointReachable(mrl, RTSP_PRE_PROBE_TIMEOUT_MS)) {
                    consecutiveFailures++;
                    if (consecutiveFailures == 1 || consecutiveFailures % 10 == 0) {
                        logger.warn("[{}] RTSP port unreachable (attempt #{}) — skipping FFmpeg open until reachable.",
                                cameraName, consecutiveFailures);
                    }
                    connectionError = "Camera unreachable — retrying...";
                    throw new java.net.SocketTimeoutException("RTSP port unreachable (pre-probe)");
                }

                localGrabber = createConfiguredGrabber(mrl, allowGpuAttempt);
                try {
                    localGrabber.start();
                    activeDecodeMode = allowGpuAttempt ? "NVDEC" : "CPU";
                } catch (Exception startEx) {
                    String safeMsg = sanitizeCredentials(startEx.getMessage());
                    if (allowGpuAttempt && !isNetworkOpenError(safeMsg)) {
                        logger.warn("[{}] NVDEC start failed ({}), falling back to CPU decode.",
                                cameraName, safeMsg);
                        safeReleaseGrabber(localGrabber);
                        allowGpuAttempt = false;
                        localGrabber = createConfiguredGrabber(mrl, false);
                        localGrabber.start();
                        activeDecodeMode = "CPU";
                    } else {
                        throw startEx;
                    }
                }

                if (!running || myGen != streamGeneration.get()) break;

                backoffSec = 2; // Reset backoff on successful connect
                consecutiveFailures = 0;
                frameWidth = localGrabber.getImageWidth();
                frameHeight = localGrabber.getImageHeight();
                lastFrameWallMs = System.currentTimeMillis();
                logger.info("[{}] Stream started ({}x{}, decode={})",
                        cameraName, frameWidth, frameHeight, activeDecodeMode);

                OpenCVFrameConverter.ToMat toMatConverter = new OpenCVFrameConverter.ToMat();
                Java2DFrameConverter java2DConverter = new Java2DFrameConverter();
                StreamFreezeDetector freezeDetector = new StreamFreezeDetector();
                Mat displayMat = new Mat();
                BufferedImage[] displayBufs = new BufferedImage[2];
                int bufSlot = 0;

                int frameIdx = 0;
                long fpsWindowStartNs = System.nanoTime();
                int fpsFrameCount = 0;

                try {
                    while (running && myGen == streamGeneration.get()) {
                        Frame frame = localGrabber.grabImage();
                        if (frame == null) {
                            logger.warn("[{}] Stream ended (EOF), will reconnect.", cameraName);
                            break;
                        }
                        if (myGen != streamGeneration.get()) break;

                        long nowWallMs = System.currentTimeMillis();
                        lastFrameWallMs = nowWallMs;
                        connectionError = null;
                        frameIdx++;
                        fpsFrameCount++;

                        long nowNs = System.nanoTime();
                        if (nowNs - fpsWindowStartNs >= 1_000_000_000L) {
                            liveStreamFps = fpsFrameCount * 1_000_000_000.0 / (nowNs - fpsWindowStartNs);
                            fpsFrameCount = 0;
                            fpsWindowStartNs = nowNs;
                        }

                        ClipRecorder rec = this.activeRecorder;
                        boolean needRec = rec != null && rec.isRecording();
                        boolean needAi = aiMonitoringEnabled && (frameIdx == 1 || frameIdx % 2 != 0);
                        boolean visibleOnScreen = !screenLocked && isShowing() && getWidth() > 16 && getHeight() > 16;
                        boolean needFreezeCheck = freezeDetector.needsSample(nowWallMs);
                        boolean needSnapshotCheck = !renderList.isEmpty();

                        Mat rawMat = (needAi || visibleOnScreen || needRec || needFreezeCheck)
                                ? toMatConverter.convert(frame) : null;

                        // Detect frozen encoder/decoder frames (image & top Tapo clock unchanged for 8s)
                        if (needFreezeCheck && rawMat != null && !rawMat.empty()) {
                            if (freezeDetector.checkFrame(rawMat, nowWallMs)) {
                                logger.warn("[{}] Frozen image detected (no pixel/clock change for {}s) — reconnecting.",
                                        cameraName, StreamFreezeDetector.DEFAULT_FROZEN_TIMEOUT_MS / 1000L);
                                connectionError = "Frozen image — reconnecting...";
                                break;
                            }
                        }

                        // Feed clean raw decoded frame (no UI overlays) to active clip recorder
                        if (needRec && rawMat != null && !rawMat.empty()) {
                            rec.offerFrame(rawMat, nowNs);
                        }

                        // Hand off every odd frame to decoupled AI worker when AI monitoring is enabled
                        if (needAi && rawMat != null && !rawMat.empty()) {
                            Mat cloned = rawMat.clone();
                            PendingFrame dropped = latestForInference.getAndSet(new PendingFrame(cloned, nowNs));
                            if (dropped != null && dropped.mat() != null) {
                                dropped.mat().release();
                            }
                            synchronized (inferenceSignal) {
                                inferenceSignal.notify();
                            }
                        }

                        // Off-EDT SIMD pre-scaling into a zero-allocation double-buffered BufferedImage
                        // (skips display work completely for off-page cameras while AI keeps running!)
                        if (visibleOnScreen && rawMat != null && !rawMat.empty()) {
                            int srcW = rawMat.cols();
                            int srcH = rawMat.rows();
                            int pw = getWidth();
                            int ph = getHeight();
                            double scale = Math.min((double) pw / srcW, (double) ph / srcH);
                            int dstW = Math.max(160, Math.min(srcW, (int) Math.round(srcW * scale)));
                            int dstH = Math.max(90, Math.min(srcH, (int) Math.round(srcH * scale)));

                            Mat sourceForCopy;
                            if (dstW < srcW - 16 || dstH < srcH - 16) {
                                org.bytedeco.opencv.global.opencv_imgproc.resize(
                                        rawMat, displayMat, new Size(dstW, dstH), 0, 0, INTER_LINEAR);
                                sourceForCopy = displayMat;
                            } else {
                                dstW = srcW;
                                dstH = srcH;
                                sourceForCopy = rawMat;
                            }

                            BufferedImage target = displayBufs[bufSlot];
                            if (target == null || target.getWidth() != dstW || target.getHeight() != dstH) {
                                target = new BufferedImage(dstW, dstH, BufferedImage.TYPE_3BYTE_BGR);
                                displayBufs[bufSlot] = target;
                            }
                            copyMatBgrToBufferedImage(sourceForCopy, target);
                            if (myGen == streamGeneration.get()) {
                                currentFrame = target;
                                bufSlot ^= 1;
                                repaint();
                            }
                        }

                        // Capture full-HD snapshot only when a confirmed seizure alert is active
                        if (needSnapshotCheck && hasConfirmedSeizureReadyForSnapshot()) {
                            BufferedImage fullImg = java2DConverter.getBufferedImage(frame);
                            if (fullImg != null) {
                                maybeCaptureSnapshot(fullImg);
                            }
                        }
                    }
                } finally {
                    freezeDetector.release();
                    displayMat.release();
                }
            } catch (Exception e) {
                if (!running || myGen != streamGeneration.get()) break;
                consecutiveFailures++;
                String safeErr = sanitizeCredentials(e.getMessage());
                if (!(e instanceof java.net.SocketTimeoutException && "RTSP port unreachable (pre-probe)".equals(e.getMessage()))) {
                    if (consecutiveFailures <= 2 || consecutiveFailures % 10 == 0) {
                        logger.warn("[{}] Stream error (attempt #{}): {}", cameraName, consecutiveFailures, safeErr);
                    }
                    connectionError = formatConnectionError(safeErr);
                }
            } finally {
                safeReleaseGrabber(localGrabber);
            }

            if (!running || myGen != streamGeneration.get()) break;

            // Immediately clear stale frame on EOF/freeze/error so a frozen image never looks live
            currentFrame = null;
            liveStreamFps = 0.0;
            lastFrameWallMs = 0L;
            trackingPipeline.reset();
            renderList.clear();
            if (!screenLocked) {
                repaint();
            }

            // Exponential backoff reconnect loop (2s → 4s → 8s → 16s → 30s)
            for (int s = backoffSec; s > 0 && running && myGen == streamGeneration.get(); s--) {
                connectionError = "Reconnecting in " + s + "s...";
                if (!screenLocked) {
                    repaint();
                }
                try {
                    Thread.sleep(1000);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            backoffSec = Math.min(MAX_RECONNECT_BACKOFF_SEC, backoffSec * 2);
        }

        // Clean panel visual state when stopped (only if still the active stream generation)
        if (myGen == streamGeneration.get()) {
            currentFrame = null;
            liveStreamFps = 0.0;
            lastFrameWallMs = 0L;
            trackingPipeline.reset();
            renderList.clear();
            if (!screenLocked) {
                repaint();
            }
        }
    }

    /**
     * Performs a fast lock-free TCP connect probe against the RTSP host:port in {@code mrl}.
     * Prevents offline/unreachable cameras from calling {@code FFmpegFrameGrabber.start()}
     * and holding JavaCV's JVM-wide {@code synchronized (avcodec.class)} lock across all cameras.
     */
    public static boolean isRtspEndpointReachable(String mrl, int timeoutMs) {
        if (mrl == null || !mrl.startsWith("rtsp://")) {
            return true; // Non-RTSP local file / test input — allow FFmpeg to open directly
        }
        try {
            java.net.URI uri = java.net.URI.create(mrl);
            String host = uri.getHost();
            int port = (uri.getPort() > 0) ? uri.getPort() : 554;
            if (host == null || host.isBlank()) {
                return true;
            }
            try (java.net.Socket socket = new java.net.Socket()) {
                socket.connect(new java.net.InetSocketAddress(host, port), Math.max(100, timeoutMs));
                return true;
            }
        } catch (IllegalArgumentException e) {
            return true; // Unparseable credentials/characters — let FFmpeg handle it
        } catch (Exception e) {
            return false;
        }
    }

    private FFmpegFrameGrabber createConfiguredGrabber(String mrl, boolean useGpuDecode) {
        FFmpegFrameGrabber g = new FFmpegFrameGrabber(mrl);
        g.setOption("rtsp_transport", "tcp");
        g.setOption("fflags", "nobuffer");
        g.setOption("flags", "low_delay");
        g.setOption("max_delay", "500000");
        g.setOption("probesize", "32768");
        g.setOption("analyzeduration", "500000");
        g.setOption("reorder_queue_size", "0");
        g.setOption("rw_timeout", "5000000");
        g.setOption("timeout", "5000000");
        g.setOption("stimeout", "5000000");
        if (useGpuDecode) {
            g.setVideoCodecName("h264_cuvid");
        }
        g.setVideoBitrate(0);
        return g;
    }

    private void safeReleaseGrabber(FFmpegFrameGrabber g) {
        if (g == null) return;
        try { g.stop(); } catch (Exception ignored) {}
        try { g.release(); } catch (Exception ignored) {}
    }

    private static byte[] encodeMatToJpeg(Mat mat) {
        if (mat == null || mat.empty()) return null;
        org.bytedeco.javacpp.BytePointer buf = new org.bytedeco.javacpp.BytePointer();
        try {
            if (org.bytedeco.opencv.global.opencv_imgcodecs.imencode(".jpg", mat, buf)) {
                int len = (int) buf.limit();
                if (len > 0) {
                    byte[] bytes = new byte[len];
                    buf.get(bytes);
                    return bytes;
                }
            }
        } catch (Exception e) {
            logger.debug("Could not encode Mat to JPEG for WhatsApp snapshot: {}", e.getMessage());
        } finally {
            buf.deallocate();
        }
        return null;
    }

    private static void copyMatBgrToBufferedImage(Mat bgrMat, BufferedImage dest) {
        if (bgrMat.channels() != 3) return;
        byte[] destBytes = ((DataBufferByte) dest.getRaster().getDataBuffer()).getData();
        int rows = bgrMat.rows();
        int rowBytes = bgrMat.cols() * 3;
        int step = (int) bgrMat.step();
        if (step == rowBytes) {
            bgrMat.data().get(destBytes, 0, rows * rowBytes);
        } else {
            for (int r = 0; r < rows; r++) {
                bgrMat.data().position((long) r * step).get(destBytes, r * rowBytes, rowBytes);
            }
            bgrMat.data().position(0);
        }
    }

    private boolean hasConfirmedSeizureReadyForSnapshot() {
        LocalDateTime now = LocalDateTime.now();
        if (!now.isAfter(lastSnapshotTime.plusSeconds(1))) return false;
        for (TrackedPerson person : renderList) {
            if (person.isSeizureConfirmed()) return true;
        }
        return false;
    }

    private void maybeCaptureSnapshot(BufferedImage img) {
        if (renderList.isEmpty()) return;
        LocalDateTime now = LocalDateTime.now();
        if (!now.isAfter(lastSnapshotTime.plusSeconds(1))) return;

        for (TrackedPerson person : renderList) {
            if (!person.isSeizureConfirmed()) continue;

            Rectangle rect = person.getBounds();
            int x = Math.max(0, rect.x);
            int y = Math.max(0, rect.y);
            int w = Math.min(rect.width, img.getWidth() - x);
            int h = Math.min(rect.height, img.getHeight() - y);

            if (w > 0 && h > 0) {
                BufferedImage crop = img.getSubimage(x, y, w, h);
                BufferedImage copy = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
                Graphics2D g2 = copy.createGraphics();
                g2.drawImage(crop, 0, 0, null);
                g2.dispose();

                String reason = person.getTriggerReason();
                Consumer<PersonSnapshot> listener = this.snapshotListener;
                if (listener != null) {
                    listener.accept(new PersonSnapshot(copy, now, cameraName, reason));
                }
                if (autoSaveAlertSnapshots) {
                    saveAlertSnapshotToDisk(img, now);
                }
                lastSnapshotTime = now;
                break;
            }
        }
    }

    private void saveAlertSnapshotToDisk(BufferedImage fullFrame, LocalDateTime ts) {
        try {
            File dir = new File("alerts");
            if (!dir.exists()) dir.mkdirs();
            String safeCam = cameraName.replaceAll("[^a-zA-Z0-9_-]", "_");
            File out = new File(dir, safeCam + "_" + ts.format(FILE_TS_FMT) + ".jpg");
            ImageIO.write(fullFrame, "jpg", out);
        } catch (Exception e) {
            logger.debug("Could not write alert snapshot to disk: {}", e.getMessage());
        }
    }

    @Override
    protected void paintComponent(Graphics g) {
        super.paintComponent(g);
        Graphics2D g2 = (Graphics2D) g;
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g2.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);

        BufferedImage frame = this.currentFrame;
        boolean anyConfirmedAlarm = false;
        boolean anyWarning = false;

        if (frame != null) {
            int panelW = getWidth();
            int panelH = getHeight();
            int imgW = frame.getWidth();
            int imgH = frame.getHeight();

            double ratio = Math.min((double) panelW / imgW, (double) panelH / imgH);
            int newW = (int) Math.round(imgW * ratio);
            int newH = (int) Math.round(imgH * ratio);
            int vx = (panelW - newW) / 2;
            int vy = (panelH - newH) / 2;
            lastVideoDrawRect = new Rectangle(vx, vy, newW, newH);
            positionRecordButton();

            // Fast 1:1 blit when pre-scaled to exact tile size; bilinear only if panel just resized
            if (newW == imgW && newH == imgH) {
                g2.drawImage(frame, vx, vy, null);
            } else {
                g2.drawImage(frame, vx, vy, newW, newH, null);
            }

            // Map YOLO source-frame coordinates (frameWidth x frameHeight) to drawn tile rect
            int srcW = (frameWidth > 0) ? frameWidth : imgW;
            int srcH = (frameHeight > 0) ? frameHeight : imgH;
            double overlayRatio = Math.min((double) newW / srcW, (double) newH / srcH);

            // Draw Monitoring ROI & Exclusion Dead Zones
            drawZones(g2, vx, vy, newW, newH);

            boolean compact = shouldUseCompactOverlay(compactOverlayMode, newW);

            // Draw tracked people overlays
            TrackedPerson primaryPerson = null;
            for (TrackedPerson person : renderList) {
                if (primaryPerson == null || person.isSeizureConfirmed() || person.isSeizureWarning()) {
                    primaryPerson = person;
                }
                if (person.isSeizureConfirmed()) anyConfirmedAlarm = true;
                else if (person.isSeizureWarning()) anyWarning = true;

                drawPersonOverlay(g2, person, overlayRatio, vx, vy, newW, newH, compact);
            }

            // Draw Top HUD Status (minimal green/amber/red circle in compact mode, full pill otherwise)
            drawTopHud(g2, vx, vy, anyConfirmedAlarm, anyWarning, compact);

            // In compact warning mode, show a sleek 3px amber progress bar along the bottom edge
            if (compact && anyWarning && !anyConfirmedAlarm && primaryPerson != null
                    && primaryPerson.getConfirmAfterWarningSec() > 0.0) {
                int barH = 3;
                int barY = vy + newH - barH;
                int fillW = Math.max(2, (int) Math.round(newW * primaryPerson.getWarningProgressFraction()));
                g2.setColor(new Color(0, 0, 0, 140));
                g2.fillRect(vx, barY, newW, barH);
                g2.setColor(DarkTheme.STATUS_WARN);
                g2.fillRect(vx, barY, Math.min(newW, fillW), barH);
            }

            // Draw Bottom-Right Sparkline Telemetry Widget (hidden in compact strip mode)
            if (!compact && showSparkline && primaryPerson != null && primaryPerson.getSparklineCount() > 2) {
                int sparkW = 146;
                int sparkH = 48;
                int sparkX = (newW >= 270) ? (vx + newW - sparkW - 104) : (vx + newW - sparkW - 10);
                int sparkY = (newW >= 270) ? (vy + newH - sparkH - 10) : (vy + newH - sparkH - 42);
                drawSparkline(g2, primaryPerson, Math.max(vx + 6, sparkX), Math.max(vy + 38, sparkY), sparkW, sparkH);
            }
        } else {
            g2.setColor(DarkTheme.BG_SURFACE);
            g2.fillRect(0, 0, getWidth(), getHeight());
            g2.setColor(DarkTheme.TEXT_MUTED);
            g2.setFont(FONT_OFFLINE);
            String err = this.connectionError;
            String fallbackState = (this.lastFrameWallMs > 0L) ? "Live — loading frame..." : "Offline";
            String status = cameraName + " (" + (err != null ? err : fallbackState) + ")";
            FontMetrics fm = g2.getFontMetrics();
            int sx = (getWidth() - fm.stringWidth(status)) / 2;
            int sy = (getHeight() - fm.getHeight()) / 2 + fm.getAscent();
            g2.drawString(status, sx, sy);
        }

        // Draw transient save/discard/offline toast next to the bottom-right Record button
        String toast = this.statusToastMessage;
        if (toast != null && System.currentTimeMillis() < statusToastExpiresMs) {
            g2.setFont(FONT_HUD_META);
            FontMetrics fm = g2.getFontMetrics();
            int tw = fm.stringWidth(toast) + 16;
            int th = 22;
            int tx = Math.max(8, getWidth() - tw - 104);
            int ty = Math.max(38, getHeight() - th - 10);
            g2.setColor(COLOR_HUD_BG);
            g2.fillRoundRect(tx, ty, tw, th, 8, 8);
            g2.setColor(DarkTheme.ACCENT_SKY);
            g2.setStroke(STROKE_THIN);
            g2.drawRoundRect(tx, ty, tw, th, 8, 8);
            g2.setColor(DarkTheme.TEXT_PRIMARY);
            g2.drawString(toast, tx + 8, ty + 15);
        }

        // Draw active drag preview when editing ROI / Dead Zone
        if (zoneDrawMode != ZoneDrawMode.NONE && dragStart != null && dragCurrent != null) {
            int dx = Math.min(dragStart.x, dragCurrent.x);
            int dy = Math.min(dragStart.y, dragCurrent.y);
            int dw = Math.abs(dragCurrent.x - dragStart.x);
            int dh = Math.abs(dragCurrent.y - dragStart.y);
            g2.setColor(zoneDrawMode == ZoneDrawMode.MONITORING_ROI ? COLOR_ROI_BORDER : COLOR_EXCL_BORDER);
            g2.setStroke(STROKE_DASHED);
            g2.drawRect(dx, dy, dw, dh);
        }

        // Border highlight: Red alarm border > Amber warning border (compact) > Sky Blue selection
        if (anyConfirmedAlarm) {
            g2.setColor(DarkTheme.STATUS_ALARM);
            g2.setStroke(STROKE_ALARM);
            g2.drawRect(2, 2, getWidth() - 5, getHeight() - 5);
        } else if (anyWarning && isCompactOverlayEffective()) {
            g2.setColor(DarkTheme.STATUS_WARN);
            g2.setStroke(STROKE_MED);
            g2.drawRect(1, 1, getWidth() - 3, getHeight() - 3);
        } else if (selected) {
            g2.setColor(DarkTheme.ACCENT_SKY);
            g2.setStroke(STROKE_SELECT);
            g2.drawRect(2, 2, getWidth() - 5, getHeight() - 5);
        }
    }

    private void drawTopHud(Graphics2D g2, int vx, int vy, boolean alarm, boolean warn, boolean compact) {
        long lastMs = this.lastFrameWallMs;
        long silenceSec = (lastMs > 0L) ? Math.max(0L, (System.currentTimeMillis() - lastMs) / 1000L) : 0L;
        boolean stalled = silenceSec >= 3L;

        // Live status indicator dot (amber when warning/stalled, red on alarm, green when normal)
        Color dotColor = alarm ? DarkTheme.STATUS_ALARM
                : ((warn || stalled) ? DarkTheme.STATUS_WARN : DarkTheme.STATUS_OK);

        if (compact) {
            // Minimal single green/amber/red circle top-left with subtle dark halo
            int haloSize = 18;
            int dotSize = 12;
            int hx = vx + 6;
            int hy = vy + 6;
            g2.setColor(COLOR_HUD_BG);
            g2.fillOval(hx, hy, haloSize, haloSize);
            g2.setColor(dotColor);
            g2.fillOval(hx + (haloSize - dotSize) / 2, hy + (haloSize - dotSize) / 2, dotSize, dotSize);
            return;
        }

        String meta = String.format("%.1f fps | %s%s", liveStreamFps, activeDecodeMode,
                aiMonitoringEnabled ? "" : " | VIEW ONLY");
        if (stalled) {
            meta += " | STALLED (" + silenceSec + "s)";
        }
        if (zoneDrawMode != ZoneDrawMode.NONE) {
            meta += (zoneDrawMode == ZoneDrawMode.MONITORING_ROI ? " | DRAW ROI" : " | DRAW DEAD-ZONE");
        }
        g2.setFont(FONT_HUD_TITLE);
        int nameW = g2.getFontMetrics().stringWidth(cameraName);
        g2.setFont(FONT_HUD_META);
        int metaW = g2.getFontMetrics().stringWidth(meta);
        int pillW = Math.max(nameW + metaW + 38, 175);

        g2.setColor(COLOR_HUD_BG);
        g2.fillRoundRect(vx + 8, vy + 8, pillW, 24, 10, 10);

        g2.setColor(dotColor);
        g2.fillOval(vx + 15, vy + 16, 8, 8);

        g2.setFont(FONT_HUD_TITLE);
        g2.setColor(Color.WHITE);
        g2.drawString(cameraName, vx + 28, vy + 24);

        g2.setFont(FONT_HUD_META);
        g2.setColor(DarkTheme.TEXT_MUTED);
        g2.drawString(meta, vx + 36 + nameW, vy + 24);
    }

    private void drawZones(Graphics2D g2, int vx, int vy, int vw, int vh) {
        Rectangle2D.Double roi = trackingPipeline.getMonitoringRoi();
        if (roi != null) {
            int rx = vx + (int) (roi.x * vw);
            int ry = vy + (int) (roi.y * vh);
            int rw = (int) (roi.width * vw);
            int rh = (int) (roi.height * vh);
            g2.setColor(COLOR_ROI_FILL);
            g2.fillRect(rx, ry, rw, rh);
            g2.setColor(COLOR_ROI_BORDER);
            g2.setStroke(STROKE_DASHED);
            g2.drawRect(rx, ry, rw, rh);
            g2.setFont(FONT_STATS);
            g2.drawString("BED ROI", rx + 4, ry + 13);
        }
        for (Rectangle2D.Double z : trackingPipeline.getExclusionZones()) {
            int rx = vx + (int) (z.x * vw);
            int ry = vy + (int) (z.y * vh);
            int rw = (int) (z.width * vw);
            int rh = (int) (z.height * vh);
            g2.setColor(COLOR_EXCL_FILL);
            g2.fillRect(rx, ry, rw, rh);
            g2.setColor(COLOR_EXCL_BORDER);
            g2.setStroke(STROKE_DASHED);
            g2.drawRect(rx, ry, rw, rh);
            g2.setFont(FONT_STATS);
            g2.drawString("DEAD ZONE", rx + 4, ry + 13);
        }
    }

    private void drawPersonOverlay(Graphics2D g2, TrackedPerson person,
                                   double ratio, int vx, int vy, int vw, int vh, boolean compact) {
        Rectangle rect = person.getBounds();
        int rx = vx + (int) (rect.x * ratio);
        int ry = vy + (int) (rect.y * ratio);
        int rw = (int) (rect.width * ratio);
        int rh = (int) (rect.height * ratio);

        boolean confirmed = person.isSeizureConfirmed();
        boolean warning = person.isSeizureWarning();

        Color boxColor = confirmed ? DarkTheme.STATUS_ALARM
                : (warning ? DarkTheme.STATUS_WARN : DarkTheme.STATUS_OK);
        g2.setColor(boxColor);
        g2.setStroke(confirmed ? STROKE_ALARM : STROKE_MED);
        g2.drawRect(rx, ry, rw, rh);

        // Draw identified person's name in crisp small text at top-left of the skeletal person square
        int nameBadgeBottomY = -1;
        String idName = person.getIdentityName();
        if (idName != null && !idName.isBlank()) {
            Font idFont = compact ? FONT_ID_TAG_COMPACT : FONT_ID_TAG_FULL;
            g2.setFont(idFont);
            FontMetrics fmId = g2.getFontMetrics();
            int padX = compact ? 4 : 5;
            int tagW = fmId.stringWidth(idName) + padX * 2;
            int tagH = fmId.getHeight() + 2;
            int nx = Math.max(vx + 2, Math.min(rx + 2, vx + vw - tagW - 2));
            int ny = Math.max(vy + 2, Math.min(ry + 2, vy + vh - tagH - 2));

            g2.setColor(COLOR_PILL_BG);
            g2.fillRoundRect(nx, ny, tagW, tagH, 4, 4);
            Color nameColor = (person.getIdentityRole() == FaceIdentityDetector.IdentityRole.PRIMARY)
                    ? boxColor
                    : DarkTheme.TEXT_PRIMARY;
            g2.setColor(nameColor);
            g2.drawString(idName, nx + padX, ny + fmId.getAscent() + 1);
            nameBadgeBottomY = ny + tagH;
        }

        // In compact strip mode, omit multi-line text boxes so the video stays clear
        if (!compact && (confirmed || warning || showDebugStats)) {
            // Build label text and clamp strictly inside the visible video frame
            String primaryLabel;
            if (confirmed) {
                primaryLabel = "SEIZURE ALARM: " + person.getTriggerReason();
            } else if (warning) {
                int elapsed = (int) Math.floor(person.getWarningElapsedSeconds());
                int target = Math.max(1, (int) Math.round(person.getConfirmAfterWarningSec()));
                String prefix = person.isTonicWarning() ? "TONIC WARNING" : "WARNING";
                primaryLabel = String.format("%s (%ds/%ds): %s",
                        prefix, Math.min(elapsed, target), target, person.getTriggerReason());
            } else {
                String postureTag = person.isUprightSeatedCalm() ? "SEATED" : "OK";
                double esc = person.getEscalationSeconds();
                if (esc >= 1.0 && person.getWarningDelaySec() > 0.0) {
                    primaryLabel = String.format("%s | TX P=%.2f (%.0f/%.0fs)",
                            postureTag, person.getTransformerSeizureProb(), esc, person.getWarningDelaySec());
                } else {
                    primaryLabel = String.format("%s | TX P=%.2f", postureTag, person.getTransformerSeizureProb());
                }
            }

            String statsLine = String.format("FFT %.1fHz Amp:%.0f PAPR:%.1f (%.1ffps)",
                    person.getPeakFrequencyHz(), person.getPeakAmplitude(),
                    person.getPapr(), person.getEffectiveFps());

            g2.setFont(confirmed ? FONT_ALARM : (warning ? FONT_WARN : FONT_STATS));
            FontMetrics fmPrimary = g2.getFontMetrics();
            int line1W = fmPrimary.stringWidth(primaryLabel);
            g2.setFont(FONT_STATS);
            FontMetrics fmStats = g2.getFontMetrics();
            int line2W = showDebugStats ? fmStats.stringWidth(statsLine) : 0;

            boolean drawWarnBar = warning && !confirmed && person.getConfirmAfterWarningSec() > 0.0;
            int boxW = Math.max(line1W, line2W) + 12;
            int boxH = (showDebugStats ? 32 : 18) + (drawWarnBar ? 5 : 0);
            int lx = Math.max(vx + 4, Math.min(rx, vx + vw - boxW - 4));
            int insideTopY = (nameBadgeBottomY > 0) ? (nameBadgeBottomY + 2) : (ry + 4);
            int ly = (ry - boxH - 4 >= vy + 36) ? (ry - boxH - 4) : insideTopY;
            ly = Math.max(vy + 36, Math.min(ly, vy + vh - boxH - 4));

            g2.setColor(COLOR_PILL_BG);
            g2.fillRoundRect(lx, ly, boxW, boxH, 6, 6);

            g2.setFont(confirmed ? FONT_ALARM : (warning ? FONT_WARN : FONT_STATS));
            g2.setColor(boxColor);
            g2.drawString(primaryLabel, lx + 6, ly + 13);

            if (showDebugStats) {
                g2.setFont(FONT_STATS);
                g2.setColor(DarkTheme.TEXT_PRIMARY);
                g2.drawString(statsLine, lx + 6, ly + 27);
            }

            if (drawWarnBar) {
                int barY = ly + boxH - 4;
                int barW = boxW - 12;
                int fillW = (int) Math.round(barW * person.getWarningProgressFraction());
                g2.setColor(new Color(255, 255, 255, 40));
                g2.fillRoundRect(lx + 6, barY, barW, 3, 2, 2);
                if (fillW > 0) {
                    g2.setColor(DarkTheme.STATUS_WARN);
                    g2.fillRoundRect(lx + 6, barY, fillW, 3, 2, 2);
                }
            }
        }

        if (showSkeleton && person.getLastKeypoints() != null) {
            drawSkeleton(g2, person.getLastKeypoints(), ratio, vx, vy);
        }
    }

    private void drawSparkline(Graphics2D g2, TrackedPerson person, int x, int y, int w, int h) {
        float[] motion = person.getMotionSparkline();
        float[] txProb = person.getTxProbSparkline();
        int n = motion.length;
        if (n < 2) return;

        g2.setColor(COLOR_SPARK_BG);
        g2.fillRoundRect(x, y, w, h, 8, 8);
        g2.setColor(DarkTheme.BORDER_SUBTLE);
        g2.setStroke(STROKE_THIN);
        g2.drawRoundRect(x, y, w, h, 8, 8);

        // Transformer 0.72 alarm threshold reference line
        int threshY = y + h - 4 - (int) ((h - 14) * 0.72f);
        g2.setColor(new Color(239, 68, 68, 90));
        g2.drawLine(x + 4, threshY, x + w - 4, threshY);

        int plotW = w - 8;
        int plotH = h - 16;
        int baseY = y + h - 4;

        // Motion curve (cyan)
        g2.setColor(DarkTheme.ACCENT_SKY);
        g2.setStroke(STROKE_THIN);
        for (int i = 1; i < n; i++) {
            int x1 = x + 4 + (i - 1) * plotW / (n - 1);
            int x2 = x + 4 + i * plotW / (n - 1);
            int y1 = baseY - (int) (Math.min(1.0f, motion[i - 1] / 60.0f) * plotH);
            int y2 = baseY - (int) (Math.min(1.0f, motion[i] / 60.0f) * plotH);
            g2.drawLine(x1, y1, x2, y2);
        }

        // Transformer P(seizure) curve (amber/red)
        g2.setColor(DarkTheme.STATUS_WARN);
        for (int i = 1; i < n; i++) {
            int x1 = x + 4 + (i - 1) * plotW / (n - 1);
            int x2 = x + 4 + i * plotW / (n - 1);
            int y1 = baseY - (int) (Math.min(1.0f, Math.max(0.0f, txProb[i - 1])) * plotH);
            int y2 = baseY - (int) (Math.min(1.0f, Math.max(0.0f, txProb[i])) * plotH);
            g2.drawLine(x1, y1, x2, y2);
        }

        g2.setFont(FONT_STATS);
        g2.setColor(DarkTheme.TEXT_MUTED);
        g2.drawString("MOT / TX", x + 5, y + 11);
    }

    private void drawSkeleton(Graphics2D g2, float[][] keypoints, double ratio, int vx, int vy) {
        g2.setColor(COLOR_SKELETON);
        g2.setStroke(STROKE_MED);
        for (int[] conn : SKELETON_EDGES) {
            float[] p1 = keypoints[conn[0]];
            float[] p2 = keypoints[conn[1]];
            if (p1[2] > 0.45f && p2[2] > 0.45f) {
                int x1 = vx + (int) (p1[0] * ratio);
                int y1 = vy + (int) (p1[1] * ratio);
                int x2 = vx + (int) (p2[0] * ratio);
                int y2 = vy + (int) (p2[1] * ratio);
                g2.drawLine(x1, y1, x2, y2);
            }
        }

        g2.setColor(Color.YELLOW);
        for (int i = 0; i < 17; i++) {
            float[] pt = keypoints[i];
            if (pt[2] > 0.45f) {
                int kx = vx + (int) (pt[0] * ratio);
                int ky = vy + (int) (pt[1] * ratio);
                g2.fillOval(kx - 3, ky - 3, 6, 6);
            }
        }
    }

    /**
     * Phase 1 of fast parallel shutdown: signals RTSP grabber, AI inference worker,
     * and any active clip recorder to stop without blocking.
     */
    public void signalStopAsync() {
        running = false;
        streamGeneration.incrementAndGet();
        lastFrameWallMs = 0L;
        if (streamWatchdogTimer != null) {
            streamWatchdogTimer.stop();
        }
        ClipRecorder rec = this.activeRecorder;
        if (rec != null) {
            rec.requestShutdownStop();
        }
        synchronized (inferenceSignal) {
            inferenceSignal.notifyAll();
        }
        Thread iThread = this.inferenceThread;
        if (iThread != null) {
            iThread.interrupt();
        }
        Thread gThread = this.grabberThread;
        if (gThread != null) {
            gThread.interrupt();
        }
    }

    /**
     * Phase 2 of fast parallel shutdown: waits up to the given bounded timeouts for
     * background threads and any active MP4 recorder to finalize, then clears UI state.
     */
    public void awaitStop(long grabberTimeoutMs, long inferenceTimeoutMs, long recorderTimeoutMs) {
        ClipRecorder rec = this.activeRecorder;
        if (rec != null) {
            rec.stopAndAwait(true, recorderTimeoutMs);
            this.activeRecorder = null;
            this.stoppingRecorder = false;
        }
        SwingUtilities.invokeLater(this::updateRecordButtonState);

        Thread iThread = this.inferenceThread;
        Thread gThread = this.grabberThread;
        this.inferenceThread = null;
        this.grabberThread = null;

        if (iThread != null && inferenceTimeoutMs > 0) {
            try { iThread.join(inferenceTimeoutMs); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
        if (gThread != null && grabberTimeoutMs > 0) {
            try { gThread.join(grabberTimeoutMs); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }

        currentFrame = null;
        trackingPipeline.reset();
        renderList.clear();
        repaint();
    }

    public void stop() {
        signalStopAsync();
        awaitStop(400L, 400L, 2500L);
    }

    /** Masks passwords embedded in {@code rtsp://user:pass@host} URLs before logging or UI display. */
    public static String sanitizeCredentials(String msg) {
        if (msg == null) return null;
        return msg.replaceAll("(rtsp://[^:@/\\s]+:)[^@/\\s]+(@)", "$1****$2");
    }

    /**
     * Returns {@code true} when an FFmpeg grabber start failure is caused by a network/auth/input
     * open problem rather than a GPU NVDEC codec failure, so transient Wi-Fi drops do not
     * permanently downgrade a camera to CPU decode.
     */
    public static boolean isNetworkOpenError(String msg) {
        if (msg == null) return false;
        String lower = msg.toLowerCase();
        return lower.contains("avformat_open_input")
                || lower.contains("timed out")
                || lower.contains("timeout")
                || lower.contains("-110")
                || lower.contains("-111")
                || lower.contains("-113")
                || lower.contains("connection refused")
                || lower.contains("no route to host")
                || lower.contains("host is unreachable")
                || lower.contains("401")
                || lower.contains("unauthorized")
                || lower.contains("404");
    }

    private String formatConnectionError(String msg) {
        if (msg == null) return "Offline";
        msg = sanitizeCredentials(msg);
        if (msg.contains("-808465656") || msg.contains("-825242872") || msg.contains("401 Unauthorized") || msg.contains("Unauthorized")) {
            return "Unauthorized (401)";
        }
        if (msg.contains("Connection timed out") || msg.contains("-110") || msg.contains("timeout")) {
            return "Timeout";
        }
        if (msg.contains("Connection refused") || msg.contains("-111")) {
            return "Connection Refused";
        }
        if (msg.contains("Host is unreachable") || msg.contains("No route to host") || msg.contains("-113")) {
            return "Host Unreachable";
        }
        if (msg.contains("404 Not Found") || msg.contains("Server returned 404")) {
            return "Stream Not Found (404)";
        }
        if (msg.contains("400 Bad Request") || msg.contains("Server returned 400")) {
            return "Bad Request (400)";
        }
        if (msg.contains("avformat_open_input() error")) {
            int idx = msg.indexOf("avformat_open_input()");
            return msg.substring(idx);
        }
        return msg;
    }

    public void release() {
        stop();
        if (recordingUiTimer != null) {
            recordingUiTimer.stop();
        }
        if (streamWatchdogTimer != null) {
            streamWatchdogTimer.stop();
        }
        if (yoloDetector != null && ownsDetector) {
            yoloDetector.close();
        }
        if (seizureDetector != null && ownsSeizureDetector) {
            seizureDetector.close();
        }
    }
}

package com.tapoviewer.ui;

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
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.bytedeco.opencv.global.opencv_imgproc.INTER_LINEAR;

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
    private static final int[][] SKELETON_EDGES   = {
        {5, 6}, {5, 7}, {7, 9}, {6, 8}, {8, 10},
        {11, 12}, {11, 13}, {13, 15}, {12, 14}, {14, 16},
        {5, 11}, {6, 12}
    };
    private static final DateTimeFormatter FILE_TS_FMT = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss");

    private record PendingFrame(Mat mat, long timestampNs) {}

    private volatile boolean running = false;
    private volatile BufferedImage currentFrame;
    private volatile String connectionError = null;
    private volatile String activeDecodeMode = "CPU";
    private volatile double liveStreamFps = 0.0;
    private volatile int frameWidth = 0;
    private volatile int frameHeight = 0;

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
        setLayout(new BorderLayout());
        installZoneDrawingMouseHandler();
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

        running = true;

        // Dedicated AI inference worker thread (decoupled from RTSP decode/display via drop-oldest slot)
        inferenceThread = new Thread(this::runInferenceLoop, "ai-worker-" + cameraName);
        inferenceThread.setDaemon(true);
        inferenceThread.start();

        // Dedicated RTSP grabber thread with automatic exponential-backoff reconnect & NVDEC fallback
        grabberThread = new Thread(() -> runGrabberLoop(mrl, useGpuDecode), "rtsp-grabber-" + cameraName);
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

                    // Fire audible/desktop alert if any tracked person has a confirmed seizure
                    for (TrackedPerson person : visible) {
                        if (person.isSeizureConfirmed()) {
                            AlarmManager am = this.alarmManager;
                            if (am != null) {
                                am.triggerAlarm(cameraName, person.getTriggerReason());
                            }
                            break;
                        }
                    }
                    repaint();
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

    private void runGrabberLoop(String mrl, boolean preferGpuDecode) {
        int backoffSec = 2;
        boolean allowGpuAttempt = preferGpuDecode;

        while (running) {
            FFmpegFrameGrabber localGrabber = null;
            try {
                localGrabber = createConfiguredGrabber(mrl, allowGpuAttempt);
                try {
                    localGrabber.start();
                    activeDecodeMode = allowGpuAttempt ? "NVDEC" : "CPU";
                } catch (Exception startEx) {
                    if (allowGpuAttempt) {
                        logger.warn("[{}] NVDEC start failed ({}), falling back to CPU decode.",
                                cameraName, startEx.getMessage());
                        safeReleaseGrabber(localGrabber);
                        allowGpuAttempt = false;
                        localGrabber = createConfiguredGrabber(mrl, false);
                        localGrabber.start();
                        activeDecodeMode = "CPU";
                    } else {
                        throw startEx;
                    }
                }

                backoffSec = 2; // Reset backoff on successful connect
                frameWidth = localGrabber.getImageWidth();
                frameHeight = localGrabber.getImageHeight();
                logger.info("[{}] Stream started ({}x{}, decode={})",
                        cameraName, frameWidth, frameHeight, activeDecodeMode);

                OpenCVFrameConverter.ToMat toMatConverter = new OpenCVFrameConverter.ToMat();
                Java2DFrameConverter java2DConverter = new Java2DFrameConverter();
                Mat displayMat = new Mat();
                BufferedImage[] displayBufs = new BufferedImage[2];
                int bufSlot = 0;

                int frameIdx = 0;
                long fpsWindowStartNs = System.nanoTime();
                int fpsFrameCount = 0;

                try {
                    while (running) {
                        Frame frame = localGrabber.grabImage();
                        if (frame == null) {
                            logger.warn("[{}] Stream ended (EOF), will reconnect.", cameraName);
                            break;
                        }
                        connectionError = null;
                        frameIdx++;
                        fpsFrameCount++;

                        long nowNs = System.nanoTime();
                        if (nowNs - fpsWindowStartNs >= 1_000_000_000L) {
                            liveStreamFps = fpsFrameCount * 1_000_000_000.0 / (nowNs - fpsWindowStartNs);
                            fpsFrameCount = 0;
                            fpsWindowStartNs = nowNs;
                        }

                        boolean needAi = aiMonitoringEnabled && (frameIdx == 1 || frameIdx % 2 != 0);
                        boolean visibleOnScreen = isShowing() && getWidth() > 16 && getHeight() > 16;
                        boolean needSnapshotCheck = !renderList.isEmpty();

                        Mat rawMat = (needAi || visibleOnScreen) ? toMatConverter.convert(frame) : null;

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
                            currentFrame = target;
                            bufSlot ^= 1;
                            repaint();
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
                    displayMat.release();
                }
            } catch (Exception e) {
                if (!running) break;
                logger.warn("[{}] Stream error: {}", cameraName, e.getMessage());
                connectionError = formatConnectionError(e.getMessage());
                repaint();
            } finally {
                safeReleaseGrabber(localGrabber);
            }

            if (!running) break;

            // Exponential backoff reconnect loop (2s → 4s → 8s → 15s)
            for (int s = backoffSec; s > 0 && running; s--) {
                connectionError = "Reconnecting in " + s + "s...";
                repaint();
                try {
                    Thread.sleep(1000);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            backoffSec = Math.min(15, backoffSec * 2);
        }

        // Clean panel visual state when stopped
        currentFrame = null;
        trackingPipeline.reset();
        renderList.clear();
        repaint();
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
        g.setOption("stimeout", "4000000");
        g.setOption("timeout", "4000000");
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

            // Draw tracked people overlays
            TrackedPerson primaryPerson = null;
            for (TrackedPerson person : renderList) {
                if (primaryPerson == null || person.isSeizureConfirmed() || person.isSeizureWarning()) {
                    primaryPerson = person;
                }
                if (person.isSeizureConfirmed()) anyConfirmedAlarm = true;
                else if (person.isSeizureWarning()) anyWarning = true;

                drawPersonOverlay(g2, person, overlayRatio, vx, vy, newW, newH);
            }

            // Draw Top HUD Status Pill (Camera Name + FPS + Decode Mode + Live Dot)
            drawTopHud(g2, vx, vy, anyConfirmedAlarm, anyWarning);

            // Draw Bottom-Right Sparkline Telemetry Widget
            if (showSparkline && primaryPerson != null && primaryPerson.getSparklineCount() > 2) {
                drawSparkline(g2, primaryPerson, vx + newW - 156, vy + newH - 58, 146, 48);
            }
        } else {
            g2.setColor(DarkTheme.BG_SURFACE);
            g2.fillRect(0, 0, getWidth(), getHeight());
            g2.setColor(DarkTheme.TEXT_MUTED);
            g2.setFont(FONT_OFFLINE);
            String err = this.connectionError;
            String status = cameraName + " (" + (err != null ? err : "Offline") + ")";
            FontMetrics fm = g2.getFontMetrics();
            int sx = (getWidth() - fm.stringWidth(status)) / 2;
            int sy = (getHeight() - fm.getHeight()) / 2 + fm.getAscent();
            g2.drawString(status, sx, sy);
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

        // Border highlight: Red alarm border takes priority, else Sky Blue selection border
        if (anyConfirmedAlarm) {
            g2.setColor(DarkTheme.STATUS_ALARM);
            g2.setStroke(STROKE_ALARM);
            g2.drawRect(2, 2, getWidth() - 5, getHeight() - 5);
        } else if (selected) {
            g2.setColor(DarkTheme.ACCENT_SKY);
            g2.setStroke(STROKE_SELECT);
            g2.drawRect(2, 2, getWidth() - 5, getHeight() - 5);
        }
    }

    private void drawTopHud(Graphics2D g2, int vx, int vy, boolean alarm, boolean warn) {
        String meta = String.format("%.1f fps | %s%s", liveStreamFps, activeDecodeMode,
                aiMonitoringEnabled ? "" : " | VIEW ONLY");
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

        // Live status indicator dot
        Color dotColor = alarm ? DarkTheme.STATUS_ALARM : (warn ? DarkTheme.STATUS_WARN : DarkTheme.STATUS_OK);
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
                                   double ratio, int vx, int vy, int vw, int vh) {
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

        // Build label text and clamp strictly inside the visible video frame
        String primaryLabel;
        if (confirmed) {
            primaryLabel = "SEIZURE ALARM: " + person.getTriggerReason();
        } else if (warning) {
            primaryLabel = (person.isTonicWarning() ? "TONIC WARNING: " : "WARNING: ") + person.getTriggerReason();
        } else {
            String postureTag = person.isUprightSeatedCalm() ? "SEATED" : "OK";
            primaryLabel = String.format("%s | TX P=%.2f", postureTag, person.getTransformerSeizureProb());
        }

        String statsLine = String.format("FFT %.1fHz Amp:%.0f PAPR:%.1f (%.1ffps)",
                person.getPeakFrequencyHz(), person.getPeakAmplitude(),
                person.getPapr(), person.getEffectiveFps());

        if (confirmed || warning || showDebugStats) {
            g2.setFont(confirmed ? FONT_ALARM : (warning ? FONT_WARN : FONT_STATS));
            FontMetrics fmPrimary = g2.getFontMetrics();
            int line1W = fmPrimary.stringWidth(primaryLabel);
            g2.setFont(FONT_STATS);
            FontMetrics fmStats = g2.getFontMetrics();
            int line2W = showDebugStats ? fmStats.stringWidth(statsLine) : 0;

            int boxW = Math.max(line1W, line2W) + 12;
            int boxH = showDebugStats ? 32 : 18;
            int lx = Math.max(vx + 4, Math.min(rx, vx + vw - boxW - 4));
            int ly = (ry - boxH - 4 >= vy + 36) ? (ry - boxH - 4) : (ry + 4);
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

    public void stop() {
        running = false;
        synchronized (inferenceSignal) {
            inferenceSignal.notifyAll();
        }

        Thread gThread = this.grabberThread;
        Thread iThread = this.inferenceThread;
        this.grabberThread = null;
        this.inferenceThread = null;

        if (gThread != null) {
            gThread.interrupt();
            try { gThread.join(1200); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
        if (iThread != null) {
            iThread.interrupt();
            try { iThread.join(1200); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }

        currentFrame = null;
        trackingPipeline.reset();
        renderList.clear();
        repaint();
    }

    private String formatConnectionError(String msg) {
        if (msg == null) return "Offline";
        if (msg.contains("-808465656") || msg.contains("-825242872") || msg.contains("401 Unauthorized") || msg.contains("Unauthorized")) {
            return "Unauthorized (401)";
        }
        if (msg.contains("Connection timed out") || msg.contains("-110") || msg.contains("timeout")) {
            return "Timeout";
        }
        if (msg.contains("Connection refused") || msg.contains("-111")) {
            return "Connection Refused";
        }
        if (msg.contains("Host is unreachable") || msg.contains("-113")) {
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
        if (yoloDetector != null && ownsDetector) {
            yoloDetector.close();
        }
        if (seizureDetector != null && ownsSeizureDetector) {
            seizureDetector.close();
        }
    }
}

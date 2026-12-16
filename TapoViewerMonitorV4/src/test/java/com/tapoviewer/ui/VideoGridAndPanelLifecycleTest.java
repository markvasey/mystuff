package com.tapoviewer.ui;

import com.tapoviewer.model.TrackedPerson;
import com.tapoviewer.model.ZoneStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.swing.*;
import java.awt.*;
import java.awt.geom.Rectangle2D;
import java.awt.image.BufferedImage;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Lifecycle, timing, grid-layout, and headless rendering tests for
 * {@link VideoGridPanel} and {@link VideoPanel} (Issues #2, #3, #4, #5, #9).
 */
public class VideoGridAndPanelLifecycleTest {

    @Test
    public void testVideoGridModeAndPageCalculations() {
        assertEquals(1, VideoGridPanel.computePageCount(0, VideoGridPanel.GridMode.GRID_2X2));
        assertEquals(1, VideoGridPanel.computePageCount(8, VideoGridPanel.GridMode.AUTO_FIT));
        assertEquals(2, VideoGridPanel.computePageCount(5, VideoGridPanel.GridMode.GRID_2X2));
        assertEquals(8, VideoGridPanel.computePageCount(8, VideoGridPanel.GridMode.SINGLE_1X1));
        assertEquals(1, VideoGridPanel.computePageCount(9, VideoGridPanel.GridMode.GRID_3X3));
        assertEquals(2, VideoGridPanel.computePageCount(10, VideoGridPanel.GridMode.GRID_3X3));

        assertArrayEquals(new int[]{1, 1}, VideoGridPanel.computeGridDimensions(1, VideoGridPanel.GridMode.AUTO_FIT));
        assertArrayEquals(new int[]{2, 2}, VideoGridPanel.computeGridDimensions(4, VideoGridPanel.GridMode.AUTO_FIT));
        assertArrayEquals(new int[]{2, 3}, VideoGridPanel.computeGridDimensions(6, VideoGridPanel.GridMode.AUTO_FIT));
        assertArrayEquals(new int[]{3, 3}, VideoGridPanel.computeGridDimensions(8, VideoGridPanel.GridMode.AUTO_FIT));
        assertArrayEquals(new int[]{2, 2}, VideoGridPanel.computeGridDimensions(2, VideoGridPanel.GridMode.GRID_2X2));
        assertArrayEquals(new int[]{3, 3}, VideoGridPanel.computeGridDimensions(4, VideoGridPanel.GridMode.GRID_3X3));
    }

    @Test
    public void testVideoGridMultiCameraHotAddPaginationOccupancyAndFastParallelStop() throws Exception {
        VideoGridPanel grid = new VideoGridPanel();
        SystemTelemetryMonitor telemetry = new SystemTelemetryMonitor();
        AlarmManager alarmManager = new AlarmManager();
        try {
            // Wait up to 8s for background model init to complete cleanly
            CountDownLatch readyLatch = new CountDownLatch(1);
            grid.setOnModelsReadyListener(summary -> readyLatch.countDown());
            assertTrue(readyLatch.await(8, TimeUnit.SECONDS), "Models should initialize cleanly.");
            assertTrue(grid.isModelsReady());

            grid.setAlarmManager(alarmManager);
            grid.setTelemetryMonitor(telemetry);
            grid.setSnapshotListener(snap -> {});
            grid.setSelectionListener(cam -> {});

            AtomicReference<VideoGridPanel.PageState> lastPageState = new AtomicReference<>();
            grid.setPageStateListener(lastPageState::set);

            // Issue #4: Occupied Only defaults to true
            assertTrue(grid.isOccupiedOnlyMode());

            // Start 4 cameras (using closed local IP so grabber stays lightweight without network)
            Map<String, String> cams = new LinkedHashMap<>();
            cams.put("Cam1", "127.0.0.1");
            cams.put("Cam2", "127.0.0.1");
            cams.put("Cam3", "127.0.0.1");
            cams.put("Cam4", "127.0.0.1");

            SwingUtilities.invokeAndWait(() -> {
                grid.playCameras(cams, "stream1", "user", "pass", false);
                // Hot-add 5th camera + duplicate guard
                grid.addLiveCamera("Cam5", "127.0.0.1", "stream1", "user", "pass", false);
                grid.addLiveCamera("Cam5", "127.0.0.1", "stream1", "user", "pass", false);
            });

            assertTrue(grid.hasCamera("Cam1"));
            assertTrue(grid.hasCamera("Cam5"));
            assertFalse(grid.hasCamera("NonExistent"));

            // In Occupied Only with 0 occupied cameras, displayed=0 while total=5
            assertNotNull(lastPageState.get());
            assertEquals(5, lastPageState.get().totalCameras());
            assertEquals(0, lastPageState.get().visibleCameras());

            // Disable Occupied Only -> all 5 cameras visible, test GRID_2X2 pagination + jumpToCamera
            SwingUtilities.invokeAndWait(() -> {
                grid.setOccupiedOnlyMode(false);
                grid.setGridMode(VideoGridPanel.GridMode.GRID_2X2);
            });
            assertEquals(VideoGridPanel.GridMode.GRID_2X2, grid.getGridMode());
            assertEquals(2, lastPageState.get().totalPages());
            assertEquals(1, lastPageState.get().currentPage());

            SwingUtilities.invokeAndWait(grid::nextPage);
            assertEquals(2, lastPageState.get().currentPage());

            SwingUtilities.invokeAndWait(grid::prevPage);
            assertEquals(1, lastPageState.get().currentPage());

            // Jump to Cam5 -> switches to page 2 and selects Cam5
            AtomicReference<Boolean> jumped = new AtomicReference<>(false);
            SwingUtilities.invokeAndWait(() -> jumped.set(grid.jumpToCamera("Cam5")));
            assertTrue(jumped.get());
            assertEquals(2, lastPageState.get().currentPage());

            // Overlay / AI / Zone setters propagate cleanly to all camera panels
            SwingUtilities.invokeAndWait(() -> {
                grid.setShowSkeleton(false);
                grid.setShowDebugStats(false);
                grid.setShowSparkline(false);
                grid.setTransformerMode(TrackedPerson.TransformerMode.OFF);
                grid.setZoneDrawMode(VideoPanel.ZoneDrawMode.MONITORING_ROI);
                grid.setSelectedCameraAiEnabled(false);
                assertFalse(grid.isSelectedCameraAiEnabled());
                grid.setSelectedCameraAiEnabled(true);
                grid.clearSelectedCameraZones();
                grid.setZoneDrawMode(VideoPanel.ZoneDrawMode.NONE);
                grid.setOccupiedOnlyMode(true);
                assertFalse(grid.hasActiveRecording());
            });

            // Issue #3: Parallel two-phase shutdown across 5 cameras must complete swiftly (< 1.5s)
            long stopStart = System.currentTimeMillis();
            grid.stop();
            long stopElapsed = System.currentTimeMillis() - stopStart;
            assertTrue(stopElapsed < 1_500L,
                    "Parallel two-phase stop across 5 cameras should finish well under 1.5s, took " + stopElapsed + "ms");
        } finally {
            grid.release();
            telemetry.shutdown();
            alarmManager.shutdown();
        }
    }

    @Test
    public void testVideoPanelHeadlessPaintAllStatesAndErrorFormatters(@TempDir Path tempDir) throws Exception {
        // Construct lightweight VideoPanel with null detectors (no heavy ONNX init needed for UI/render tests)
        VideoPanel panel = new VideoPanel(null, null);
        ZoneStore zoneStore = new ZoneStore(tempDir.resolve("zones.json").toFile());
        zoneStore.setMonitoringRoi("Ollie's Room", new Rectangle2D.Double(0.1, 0.1, 0.8, 0.8));
        zoneStore.addExclusionZone("Ollie's Room", new Rectangle2D.Double(0.0, 0.0, 0.15, 0.15));

        Field camNameField = VideoPanel.class.getDeclaredField("cameraName");
        camNameField.setAccessible(true);
        camNameField.set(panel, "Ollie's Room");
        panel.setZoneStore(zoneStore);
        panel.setSize(640, 360);
        panel.setSelected(true);
        panel.setShowSkeleton(true);
        panel.setShowDebugStats(true);
        panel.setShowSparkline(true);
        panel.setAutoSaveAlertSnapshots(false);

        BufferedImage canvas = new BufferedImage(640, 360, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g2 = canvas.createGraphics();
        try {
            // 1. Offline placeholder paint
            panel.paintComponent(g2);

            // 2. Live frame + normal / seated / warning / confirmed alarm people + skeleton + sparkline + toast + drag preview
            Field frameField = VideoPanel.class.getDeclaredField("currentFrame");
            Field frameWField = VideoPanel.class.getDeclaredField("frameWidth");
            Field frameHField = VideoPanel.class.getDeclaredField("frameHeight");
            Field lastWallField = VideoPanel.class.getDeclaredField("lastFrameWallMs");
            Field renderListField = VideoPanel.class.getDeclaredField("renderList");
            Field toastMsgField = VideoPanel.class.getDeclaredField("statusToastMessage");
            Field toastExpField = VideoPanel.class.getDeclaredField("statusToastExpiresMs");
            Field dragStartField = VideoPanel.class.getDeclaredField("dragStart");
            Field dragCurrField = VideoPanel.class.getDeclaredField("dragCurrent");
            for (Field f : new Field[]{frameField, frameWField, frameHField, lastWallField, renderListField,
                    toastMsgField, toastExpField, dragStartField, dragCurrField}) {
                f.setAccessible(true);
            }

            frameField.set(panel, new BufferedImage(640, 360, BufferedImage.TYPE_3BYTE_BGR));
            frameWField.set(panel, 1920);
            frameHField.set(panel, 1080);
            lastWallField.set(panel, System.currentTimeMillis() - 5_000L); // triggers STALLED HUD indicator
            toastMsgField.set(panel, "Saved clip.mp4");
            toastExpField.set(panel, System.currentTimeMillis() + 5_000L);
            dragStartField.set(panel, new Point(50, 50));
            dragCurrField.set(panel, new Point(200, 180));
            panel.setZoneDrawMode(VideoPanel.ZoneDrawMode.MONITORING_ROI);

            @SuppressWarnings("unchecked")
            CopyOnWriteArrayList<TrackedPerson> people = (CopyOnWriteArrayList<TrackedPerson>) renderListField.get(panel);
            TrackedPerson okPerson = new TrackedPerson(new Rectangle(200, 200, 300, 600), true);
            float[][] kpts = new float[17][3];
            for (int k = 0; k < 17; k++) kpts[k] = new float[]{300f + k * 5f, 300f + k * 10f, 0.9f};
            okPerson.setLastKeypoints(kpts);
            okPerson.setUprightSeatedCalm(true);
            for (int i = 0; i < 6; i++) okPerson.addMotion(5.0 + i);
            people.add(okPerson);

            assertTrue(panel.hasActivePerson());
            assertFalse(panel.hasUrgentActivity());
            panel.paintComponent(g2);

            // Also render with drag mode = EXCLUSION_ZONE and debug stats off
            panel.setZoneDrawMode(VideoPanel.ZoneDrawMode.EXCLUSION_ZONE);
            panel.setShowDebugStats(false);
            panel.paintComponent(g2);

            // Test error formatting branches via reflection
            Method fmt = VideoPanel.class.getDeclaredMethod("formatConnectionError", String.class);
            fmt.setAccessible(true);
            assertEquals("Offline", fmt.invoke(panel, new Object[]{null}));
            assertEquals("Timeout", fmt.invoke(panel, "avformat_open_input() error -110 timed out"));
            assertEquals("Unauthorized (401)", fmt.invoke(panel, "401 Unauthorized"));
            assertEquals("Connection Refused", fmt.invoke(panel, "Connection refused"));
            assertEquals("Host Unreachable", fmt.invoke(panel, "No route to host"));
            assertEquals("Stream Not Found (404)", fmt.invoke(panel, "404 Not Found"));
            assertEquals("Bad Request (400)", fmt.invoke(panel, "400 Bad Request"));
            assertTrue(((String) fmt.invoke(panel, "prefix avformat_open_input() error -5")).startsWith("avformat_open_input()"));
            assertEquals("Some other stream error", fmt.invoke(panel, "Some other stream error"));

            // Test credential redaction & network error classifier
            assertEquals("rtsp://admin:****@192.168.1.41:554/stream1",
                    VideoPanel.sanitizeCredentials("rtsp://admin:SuperSecret@192.168.1.41:554/stream1"));
            assertNull(VideoPanel.sanitizeCredentials(null));
            assertTrue(VideoPanel.isNetworkOpenError("No route to host"));
            assertTrue(VideoPanel.isNetworkOpenError("avformat_open_input() error -110"));
            assertFalse(VideoPanel.isNetworkOpenError("h264_cuvid codec unsupported"));
            assertFalse(VideoPanel.isNetworkOpenError(null));

            // Test AI disable clears tracked people
            panel.setAiMonitoringEnabled(false);
            assertFalse(panel.isAiMonitoringEnabled());
            assertFalse(panel.hasActivePerson());

            // Test screen-lock rendering pause flag
            assertFalse(panel.isScreenLocked());
            panel.setScreenLocked(true);
            assertTrue(panel.isScreenLocked());
            panel.setScreenLocked(false);
            assertFalse(panel.isScreenLocked());

            panel.clearZones();
        } finally {
            g2.dispose();
            panel.release();
        }
    }

    @Test
    public void testScreenLockMonitorParsingAndTransitions() {
        assertTrue(ScreenLockMonitor.parseScreenSaverOutput("(true,)"));
        assertTrue(ScreenLockMonitor.parseScreenSaverOutput("  (TRUE,) \n"));
        assertTrue(ScreenLockMonitor.parseScreenSaverOutput("true"));
        assertFalse(ScreenLockMonitor.parseScreenSaverOutput("(false,)"));
        assertFalse(ScreenLockMonitor.parseScreenSaverOutput("false"));
        assertFalse(ScreenLockMonitor.parseScreenSaverOutput(""));
        assertFalse(ScreenLockMonitor.parseScreenSaverOutput(null));

        ScreenLockMonitor monitor = new ScreenLockMonitor();
        List<Boolean> events = new ArrayList<>();
        monitor.addListener(events::add);

        assertFalse(monitor.isScreenLocked());
        monitor.updateLockedState(false); // no change -> no event
        assertTrue(events.isEmpty());

        monitor.updateLockedState(true);
        assertTrue(monitor.isScreenLocked());
        assertEquals(List.of(true), events);

        monitor.updateLockedState(true); // duplicate -> ignored
        assertEquals(List.of(true), events);

        monitor.updateLockedState(false);
        assertFalse(monitor.isScreenLocked());
        assertEquals(List.of(true, false), events);

        // stop() is safe even when never started
        monitor.stop();
        assertFalse(monitor.isScreenLocked());
    }

    @Test
    public void testRtspEndpointReachabilityPreProbe() throws Exception {
        int port;
        try (java.net.ServerSocket server = new java.net.ServerSocket(0, 5, java.net.InetAddress.getByName("127.0.0.1"))) {
            port = server.getLocalPort();
            String liveMrl = "rtsp://admin:secret@127.0.0.1:" + port + "/stream1";
            assertTrue(VideoPanel.isRtspEndpointReachable(liveMrl, 500),
                    "Listening local TCP port should be reported reachable");
        }
        // After closing the ServerSocket, the same port should fail quickly
        String closedMrl = "rtsp://admin:secret@127.0.0.1:" + port + "/stream1";
        assertFalse(VideoPanel.isRtspEndpointReachable(closedMrl, 500),
                "Closed local TCP port should be reported unreachable");

        // Non-RTSP paths pass through untouched so local file playback still works
        assertTrue(VideoPanel.isRtspEndpointReachable("/tmp/sample.mp4", 500));
        assertTrue(VideoPanel.isRtspEndpointReachable(null, 500));
    }

    @Test
    public void testVideoGridScreenLockPropagation() throws Exception {
        VideoGridPanel grid = new VideoGridPanel();
        try {
            SwingUtilities.invokeAndWait(() -> {
                grid.setScreenLocked(true);
                grid.setScreenLocked(false);
            });
        } finally {
            grid.release();
        }
    }

    @Test
    public void testVideoPanelZoneMouseDraggingJpegEncodeAndSnapshotCapture(@TempDir Path tempDir) throws Exception {
        VideoPanel panel = new VideoPanel(null, null);
        ZoneStore zoneStore = new ZoneStore(tempDir.resolve("mouse_zones.json").toFile());
        Field camNameField = VideoPanel.class.getDeclaredField("cameraName");
        Field lastRectField = VideoPanel.class.getDeclaredField("lastVideoDrawRect");
        Field renderListField = VideoPanel.class.getDeclaredField("renderList");
        camNameField.setAccessible(true);
        lastRectField.setAccessible(true);
        renderListField.setAccessible(true);

        camNameField.set(panel, "Cinema Room");
        panel.setZoneStore(zoneStore);
        panel.setAutoSaveAlertSnapshots(false);
        panel.setSize(640, 360);
        lastRectField.set(panel, new Rectangle(0, 0, 640, 360));

        try {
            // 1. Drag a Bed ROI via MouseEvents
            panel.setZoneDrawMode(VideoPanel.ZoneDrawMode.MONITORING_ROI);
            dispatchMouse(panel, java.awt.event.MouseEvent.MOUSE_PRESSED, 64, 36);
            dispatchMouse(panel, java.awt.event.MouseEvent.MOUSE_DRAGGED, 320, 216);
            dispatchMouse(panel, java.awt.event.MouseEvent.MOUSE_RELEASED, 320, 216);
            assertNotNull(zoneStore.getZones("Cinema Room"));
            assertNotNull(zoneStore.getZones("Cinema Room").monitoringRoi);

            // 2. Drag an Exclusion Dead Zone via MouseEvents
            panel.setZoneDrawMode(VideoPanel.ZoneDrawMode.EXCLUSION_ZONE);
            dispatchMouse(panel, java.awt.event.MouseEvent.MOUSE_PRESSED, 400, 40);
            dispatchMouse(panel, java.awt.event.MouseEvent.MOUSE_DRAGGED, 520, 140);
            dispatchMouse(panel, java.awt.event.MouseEvent.MOUSE_RELEASED, 520, 140);
            assertEquals(1, zoneStore.getZones("Cinema Room").exclusionZones.size());

            // 3. Tiny accidental click (< 12px) is ignored
            panel.setZoneDrawMode(VideoPanel.ZoneDrawMode.EXCLUSION_ZONE);
            dispatchMouse(panel, java.awt.event.MouseEvent.MOUSE_PRESSED, 10, 10);
            dispatchMouse(panel, java.awt.event.MouseEvent.MOUSE_RELEASED, 14, 14);
            assertEquals(1, zoneStore.getZones("Cinema Room").exclusionZones.size());

            // 4. encodeMatToJpeg produces valid JPEG SOI header (0xFF 0xD8)
            Method encJpeg = VideoPanel.class.getDeclaredMethod("encodeMatToJpeg", org.bytedeco.opencv.opencv_core.Mat.class);
            encJpeg.setAccessible(true);
            org.bytedeco.opencv.opencv_core.Mat mat = new org.bytedeco.opencv.opencv_core.Mat(
                    120, 160, org.bytedeco.opencv.global.opencv_core.CV_8UC3,
                    new org.bytedeco.opencv.opencv_core.Scalar(40, 80, 120, 0));
            try {
                byte[] jpeg = (byte[]) encJpeg.invoke(null, mat);
                assertNotNull(jpeg);
                assertTrue(jpeg.length > 100);
                assertEquals((byte) 0xFF, jpeg[0]);
                assertEquals((byte) 0xD8, jpeg[1]);
                assertNull(encJpeg.invoke(null, new Object[]{null}));
            } finally {
                mat.release();
            }

            // 5. maybeCaptureSnapshot crops confirmed seizure person and notifies listener (rate-limited 1/s)
            List<com.tapoviewer.model.PersonSnapshot> captured = new ArrayList<>();
            panel.setSnapshotListener(captured::add);
            @SuppressWarnings("unchecked")
            CopyOnWriteArrayList<TrackedPerson> people = (CopyOnWriteArrayList<TrackedPerson>) renderListField.get(panel);
            TrackedPerson confirmedPerson = new TrackedPerson(new Rectangle(40, 30, 100, 120), true);
            confirmedPerson.setTransformerMode(TrackedPerson.TransformerMode.INDEPENDENT);
            confirmedPerson.setEscalationDelays(0.0, 0.0);
            for (int i = 0; i < 10; i++) {
                confirmedPerson.updateTransformerProbability(0.95f);
            }
            assertTrue(confirmedPerson.isSeizureConfirmed());
            people.add(confirmedPerson);

            Method readySnap = VideoPanel.class.getDeclaredMethod("hasConfirmedSeizureReadyForSnapshot");
            Method captureSnap = VideoPanel.class.getDeclaredMethod("maybeCaptureSnapshot", BufferedImage.class);
            readySnap.setAccessible(true);
            captureSnap.setAccessible(true);

            assertTrue((Boolean) readySnap.invoke(panel));
            BufferedImage fullFrame = new BufferedImage(320, 240, BufferedImage.TYPE_3BYTE_BGR);
            captureSnap.invoke(panel, fullFrame);
            assertEquals(1, captured.size());
            assertEquals("Cinema Room", captured.get(0).cameraName());
            assertEquals(100, captured.get(0).image().getWidth());

            // Immediate second call within 1s is rate-limited
            assertFalse((Boolean) readySnap.invoke(panel));
            captureSnap.invoke(panel, fullFrame);
            assertEquals(1, captured.size());
        } finally {
            panel.release();
        }
    }

    private static void dispatchMouse(Component c, int id, int x, int y) {
        c.dispatchEvent(new java.awt.event.MouseEvent(
                c, id, System.currentTimeMillis(), 0, x, y, 1, false, java.awt.event.MouseEvent.BUTTON1));
    }
}

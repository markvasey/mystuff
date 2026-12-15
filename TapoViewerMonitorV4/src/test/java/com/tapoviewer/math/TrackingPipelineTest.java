package com.tapoviewer.math;

import com.tapoviewer.cli.DatasetExtractor;
import com.tapoviewer.model.TrackedPerson;
import com.tapoviewer.model.ZoneStore;
import com.tapoviewer.ui.AlarmManager;
import com.tapoviewer.ui.MainFrame;
import com.tapoviewer.ui.SystemTelemetryMonitor;
import com.tapoviewer.ui.VideoGridPanel;
import com.tapoviewer.ui.VideoPanel;
import org.bytedeco.opencv.opencv_core.Mat;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.awt.Rectangle;
import java.awt.geom.Rectangle2D;
import java.io.File;
import java.nio.file.Path;
import java.util.List;

import static org.bytedeco.opencv.global.opencv_core.CV_8UC3;
import static org.junit.jupiter.api.Assertions.*;

public class TrackingPipelineTest {

    @Test
    public void testCalculateIoUExactAndPartialOverlap() {
        Rectangle a = new Rectangle(0, 0, 100, 100);
        Rectangle b = new Rectangle(0, 0, 100, 100);
        Rectangle c = new Rectangle(50, 0, 100, 100);
        Rectangle d = new Rectangle(200, 200, 50, 50);

        assertEquals(1.0, TrackingPipeline.calculateIoU(a, b), 0.0001);
        assertEquals(5000.0 / 15000.0, TrackingPipeline.calculateIoU(a, c), 0.0001);
        assertEquals(0.0, TrackingPipeline.calculateIoU(a, d), 0.0001);
    }

    @Test
    public void testRoiAndExclusionZoneManagement() {
        TrackingPipeline pipeline = new TrackingPipeline(true);
        assertNull(pipeline.getMonitoringRoi());
        assertTrue(pipeline.getExclusionZones().isEmpty());

        Rectangle2D.Double bedRoi = new Rectangle2D.Double(0.1, 0.2, 0.8, 0.7);
        Rectangle2D.Double fanZone = new Rectangle2D.Double(0.0, 0.0, 0.2, 0.2);
        pipeline.setMonitoringRoi(bedRoi);
        pipeline.addExclusionZone(fanZone);

        assertEquals(bedRoi, pipeline.getMonitoringRoi());
        assertEquals(1, pipeline.getExclusionZones().size());

        pipeline.clearExclusionZones();
        assertTrue(pipeline.getExclusionZones().isEmpty());
    }

    @Test
    public void testAlarmManagerMuteAndSnoozeLifecycle() {
        AlarmManager am = new AlarmManager();
        try {
            assertFalse(am.isMuted());
            assertFalse(am.isSnoozed());
            assertFalse(am.isDesktopPopupEnabled(), "Desktop seizure alert popups must be off by default.");

            am.setDesktopPopupEnabled(true);
            assertTrue(am.isDesktopPopupEnabled());
            am.setDesktopPopupEnabled(false);
            assertFalse(am.isDesktopPopupEnabled());

            am.setMuted(true);
            assertTrue(am.isMuted());

            am.snoozeMinutes(2);
            assertTrue(am.isSnoozed());
            assertTrue(am.getSnoozeRemainingSeconds() > 100);

            am.clearSnooze();
            assertFalse(am.isSnoozed());
            assertEquals(0L, am.getSnoozeRemainingSeconds());
        } finally {
            am.shutdown();
        }
    }

    @Test
    public void testYoloPoseDetectorInitializesAndRunsWithCpuFallback() {
        try (YoloPoseDetector detector = new YoloPoseDetector()) {
            Mat blankFrame = Mat.zeros(360, 640, CV_8UC3).asMat();
            try {
                List<YoloPoseDetector.PoseDetection> detections = detector.detect(blankFrame, 0.5f, 0.45f);
                assertNotNull(detections, "YOLO detect() must succeed cleanly on CUDA or CPU fallback.");
            } finally {
                blankFrame.release();
            }
        }
    }

    @Test
    public void testGridModePaginationAndDimensions() {
        assertEquals(1, VideoGridPanel.computePageCount(8, VideoGridPanel.GridMode.AUTO_FIT));
        assertEquals(8, VideoGridPanel.computePageCount(8, VideoGridPanel.GridMode.SINGLE_1X1));
        assertEquals(2, VideoGridPanel.computePageCount(8, VideoGridPanel.GridMode.GRID_2X2));
        assertEquals(2, VideoGridPanel.computePageCount(5, VideoGridPanel.GridMode.GRID_2X2));
        assertEquals(1, VideoGridPanel.computePageCount(8, VideoGridPanel.GridMode.GRID_3X3));
        assertEquals(2, VideoGridPanel.computePageCount(10, VideoGridPanel.GridMode.GRID_3X3));

        assertArrayEquals(new int[]{2, 2}, VideoGridPanel.computeGridDimensions(4, VideoGridPanel.GridMode.AUTO_FIT));
        assertArrayEquals(new int[]{2, 3}, VideoGridPanel.computeGridDimensions(6, VideoGridPanel.GridMode.AUTO_FIT));
        assertArrayEquals(new int[]{3, 3}, VideoGridPanel.computeGridDimensions(8, VideoGridPanel.GridMode.AUTO_FIT));
        assertArrayEquals(new int[]{2, 2}, VideoGridPanel.computeGridDimensions(2, VideoGridPanel.GridMode.GRID_2X2));
    }

    @Test
    public void testWallStarSmallJitterSuppressedAndFilteredAsStatic() {
        // Reproduces the 20-inch wall LED star false detection: small 80x80 bbox with ~1.5px jitter
        TrackingPipeline pipeline = new TrackingPipeline(true);
        pipeline.setUseCudaMotion(false);
        Mat blank = Mat.zeros(720, 1280, CV_8UC3).asMat();
        try {
            long ts = 100_000_000L;
            List<TrackedPerson> visible = List.of();
            for (int f = 0; f < 45; f++) {
                float jitter = (f % 2 == 0) ? 0.0f : 1.5f;
                float[][] kpts = new float[17][3];
                // 5 star vertices mis-assigned to joints
                kpts[0]  = new float[]{240 + jitter, 110 + jitter, 0.7f};
                kpts[5]  = new float[]{220 + jitter, 130, 0.7f};
                kpts[6]  = new float[]{260, 130 + jitter, 0.7f};
                kpts[9]  = new float[]{205 + jitter, 145, 0.6f};
                kpts[10] = new float[]{275, 145 + jitter, 0.6f};
                var det = new YoloPoseDetector.PoseDetection(new Rectangle(200, 100, 80, 80), 0.62f, kpts);
                visible = pipeline.processFrame(blank, List.of(det), null, ts);
                ts += 100_000_000L;
            }
            assertTrue(visible.isEmpty(),
                    "Stationary wall LED star with 1.5px jitter must be zeroed and hidden as a static object.");
        } finally {
            pipeline.reset();
            blank.release();
        }
    }

    @Test
    public void testSeatedDeskTypingAndDiningTableSuppressed() {
        // Upright person seated at desk/table: nose above level shoulders, steady torso, rhythmic wrist typing
        float[][] prev = buildSeatedKeypoints(500, 300, 0.0f);
        float[][] curr = buildSeatedKeypoints(500, 300, 8.0f); // hands moving while shoulders steady
        assertTrue(TrackingPipeline.isUprightSeatedCalm(curr, prev),
                "Upright head+shoulders with steady torso must be recognized as calm seated posture.");

        // Verify mild typing/writing 3 Hz motion + high Transformer false positive does NOT alarm
        TrackedPerson seated = new TrackedPerson(new Rectangle(380, 200, 240, 260), true);
        seated.setUprightSeatedCalm(true);
        for (int t = 0; t < 60; t++) {
            double typing = 8.0 * Math.sin(2.0 * Math.PI * 3.0 * (t / 10.0));
            seated.addSignedMotion(typing, 0.0, Math.abs(typing), 2);
            seated.updateTransformerProbability(0.95f);
        }
        assertFalse(seated.isSeizureConfirmed(),
                "Calm upright seated typing/writing must NOT trigger a seizure alarm.");
    }

    @Test
    public void testSideProfileDeskTypingRecognizedAsSeated() {
        // Side-view camera at a desk: only one shoulder visible, ear/eye above shoulder even while looking down
        float[][] sideKpts = new float[17][3];
        sideKpts[3] = new float[]{400, 245, 0.85f}; // Left ear
        sideKpts[5] = new float[]{405, 295, 0.90f}; // Left shoulder only (right shoulder occluded)
        sideKpts[7] = new float[]{425, 365, 0.85f}; // Left elbow
        sideKpts[9] = new float[]{465, 385, 0.90f}; // Left wrist typing
        sideKpts[11] = new float[]{410, 415, 0.75f}; // Left hip below shoulder
        Rectangle sideBox = new Rectangle(360, 210, 140, 240);

        assertTrue(TrackingPipeline.isUprightSeatedCalm(sideKpts, sideKpts, sideBox),
                "Side-profile desk posture with single visible shoulder must be recognized as calm seated.");
    }

    @Test
    public void testSeatedViolentUpperBodyThrashingNotSuppressed() {
        // If head/shoulders themselves thrash >= 7px/frame coherently, seated guard must stand down!
        float[][] prev = buildSeatedKeypoints(500, 300, 0.0f);
        float[][] curr = buildSeatedKeypoints(512, 305, 15.0f); // 13px torso/head displacement across nose + shoulders
        assertFalse(TrackingPipeline.isUprightSeatedCalm(curr, prev),
                "Violent upper-body thrashing while seated must NOT be suppressed.");
    }

    @Test
    public void testSingleJointSideProfileNoseJitterDoesNotBreakSeatedGuard() {
        // Reproduces Hallway side-profile desk pose: nose (j0) hops 18px between cheek and temple
        // while both shoulders (j5, j6) stay steady -> must NOT break seated-desk guard.
        float[][] prev = buildSeatedKeypoints(500, 300, 0.0f);
        float[][] curr = buildSeatedKeypoints(500, 300, 0.0f);
        curr[0] = new float[]{518, 245, 0.85f}; // 18px single-joint nose jump only
        assertFalse(TrackingPipeline.hasVigorousTorsoMotion(curr, prev),
                "Single-joint side-profile nose jump with steady shoulders must not count as vigorous torso motion.");
        assertTrue(TrackingPipeline.isUprightSeatedCalm(curr, prev),
                "Calm seated posture must survive single-joint nose jitter.");
    }

    @Test
    public void testIsolatedSingleFrameTorsoSpikePreservesStickySeatedHold() {
        TrackedPerson person = new TrackedPerson(new Rectangle(400, 200, 180, 250), true);
        person.setUprightSeatedCalm(true);
        assertTrue(person.isUprightSeatedCalm());

        // Single isolated torso-shift frame must NOT wipe the sticky seated hold
        person.recordVigorousTorsoMotion();
        assertTrue(person.isUprightSeatedCalm(),
                "Isolated 1-frame torso glitch must not immediately clear sticky seated hold.");

        // 2nd consecutive vigorous torso frame DOES clear the hold immediately
        person.recordVigorousTorsoMotion();
        assertFalse(person.isUprightSeatedCalm(),
                "2 consecutive frames of vigorous torso motion must clear seated hold for real convulsions.");
    }

    @Test
    public void testOccludedFramesPreserveSeatedState() {
        TrackingPipeline pipeline = new TrackingPipeline(true);
        pipeline.setUseCudaMotion(false);
        Mat frame = Mat.zeros(720, 1280, CV_8UC3).asMat();
        try {
            float[][] kpts = buildSeatedKeypoints(500, 300, 0.0f);
            var det = new YoloPoseDetector.PoseDetection(new Rectangle(400, 200, 180, 250), 0.80f, kpts);

            // Establish calm seated person over 3 detected frames
            long ts = 100_000_000L;
            List<TrackedPerson> people = List.of();
            for (int f = 0; f < 3; f++) {
                people = pipeline.processFrame(frame, List.of(det), null, ts);
                ts += 140_000_000L;
            }
            assertEquals(1, people.size());
            assertTrue(people.get(0).isUprightSeatedCalm());

            // 5 occluded frames (YOLO drops detection behind doorway) must preserve seated state
            for (int f = 0; f < 5; f++) {
                people = pipeline.processFrame(frame, List.of(), null, ts);
                ts += 140_000_000L;
                assertEquals(1, people.size());
                assertTrue(people.get(0).isUprightSeatedCalm(),
                        "Occluded carry-forward frame " + f + " must preserve calm seated guard.");
            }
        } finally {
            pipeline.reset();
            frame.release();
        }
    }

    @Test
    public void testMotionlessTransformerFalsePositiveBlocked() {
        TrackedPerson person = new TrackedPerson(new Rectangle(100, 100, 200, 100), true);
        for (int t = 0; t < 50; t++) {
            person.addMotion(0.0);
            person.updateTransformerProbability(0.98f);
        }
        assertFalse(person.isSeizureConfirmed(),
                "Transformer must not trigger a convulsive seizure alarm on a motionless person.");
    }

    @Test
    public void testZoneStorePersistsRoiAndDeadZones(@TempDir Path tempDir) {
        File file = tempDir.resolve("test_zones.json").toFile();
        ZoneStore writer = new ZoneStore(file);
        writer.setMonitoringRoi("Ollie's Room", new Rectangle2D.Double(0.2, 0.3, 0.6, 0.5));
        writer.addExclusionZone("Cinema Room", new Rectangle2D.Double(0.7, 0.1, 0.15, 0.15));

        ZoneStore reader = new ZoneStore(file);
        ZoneStore.CameraZones ollie = reader.getZones("Ollie's Room");
        ZoneStore.CameraZones cinema = reader.getZones("Cinema Room");
        assertNotNull(ollie);
        assertNotNull(ollie.monitoringRoi);
        assertEquals(0.2, ollie.monitoringRoi.x, 0.001);
        assertNotNull(cinema);
        assertEquals(1, cinema.exclusionZones.size());
        assertEquals(0.7, cinema.exclusionZones.get(0).x, 0.001);
    }

    @Test
    public void testSystemTelemetryParsersAndCompactBadge() {
        long[] cpu = SystemTelemetryMonitor.parseProcStatLine("cpu  1000 50 300 4000 100 0 50 0 0 0");
        assertNotNull(cpu);
        assertEquals(5500L, cpu[0]);
        assertEquals(4100L, cpu[1]);

        var snap = new SystemTelemetryMonitor.Snapshot(
                24.0, 512, 4096, true, "NVIDIA GeForce RTX 5060 Ti", 48.0, 2048.0, 16384.0, 56.0, 82.0);
        String badge = snap.toCompactBadge();
        assertTrue(badge.contains("CPU 24%"), badge);
        assertTrue(badge.contains("GPU 48%"), badge);
        assertTrue(badge.contains("56°C"), badge);
    }

    @Test
    public void testDatasetExtractorRotationAndVideoExtensions() {
        assertTrue(DatasetExtractor.isVideoFile("clip.mp4"));
        assertTrue(DatasetExtractor.isVideoFile("CLIP.MP4"));
        assertTrue(DatasetExtractor.isVideoFile("phone.mov"));
        assertFalse(DatasetExtractor.isVideoFile("data.json"));

        Mat landscape = Mat.zeros(720, 1280, CV_8UC3).asMat();
        Mat dst = new Mat();
        try {
            // -90 deg displayRotation -> rotated 90 CW to 720x1280 portrait
            Mat portrait = DatasetExtractor.applyDisplayRotation(landscape, -90.0, dst);
            assertEquals(720, portrait.cols());
            assertEquals(1280, portrait.rows());

            // 0 deg -> unchanged
            Mat same = DatasetExtractor.applyDisplayRotation(landscape, 0.0, dst);
            assertEquals(1280, same.cols());
            assertEquals(720, same.rows());
        } finally {
            landscape.release();
            dst.release();
        }
    }

    @Test
    public void testStationaryDarkFurnitureWildKeypointJitterSuppressedByVisualGate() {
        // Reproduces Ollie's Room dark stationary furniture: zero actual pixel movement
        // in the image, yet YOLO hallucinates 25px flickering keypoints on every frame.
        TrackingPipeline pipeline = new TrackingPipeline(true);
        pipeline.setUseCudaMotion(false);
        Mat staticDarkFrame = Mat.zeros(720, 1280, CV_8UC3).asMat();
        try {
            long ts = 100_000_000L;
            List<TrackedPerson> visible = List.of();
            for (int f = 0; f < 45; f++) {
                float wildJitter = (f % 2 == 0) ? 0.0f : 25.0f;
                float[][] kpts = new float[17][3];
                kpts[0]  = new float[]{220 + wildJitter, 420, 0.72f};
                kpts[5]  = new float[]{190, 480 + wildJitter, 0.75f};
                kpts[6]  = new float[]{260, 480 - wildJitter, 0.75f};
                kpts[9]  = new float[]{170 + wildJitter, 560, 0.70f};
                kpts[10] = new float[]{290 - wildJitter, 560, 0.70f};
                kpts[11] = new float[]{200, 620, 0.65f};
                var det = new YoloPoseDetector.PoseDetection(new Rectangle(10, 380, 450, 320), 0.72f, kpts);
                visible = pipeline.processFrame(staticDarkFrame, List.of(det), null, ts);
                for (TrackedPerson p : visible) {
                    p.updateTransformerProbability(0.98f);
                    assertFalse(p.isSeizureConfirmed(), "Stationary dark furniture must never trigger seizure alarm.");
                    assertFalse(p.isTransformerWarning(), "Visual pixel gate must suppress TX warning on static furniture.");
                }
                ts += 100_000_000L;
            }
            assertTrue(visible.isEmpty(),
                    "Stationary dark furniture with zero pixel change should be suppressed as static object.");
        } finally {
            pipeline.reset();
            staticDarkFrame.release();
        }
    }

    @Test
    public void testVideoPanelSanitizesRtspCredentialsAndClassifiesNetworkErrors() {
        String raw = "avformat_open_input() error -110: Could not open input \"rtsp://markvasey:s3cr3t-Pass@192.168.1.253:554/stream1\".";
        String safe = VideoPanel.sanitizeCredentials(raw);
        assertFalse(safe.contains("s3cr3t-Pass"), "Password must be redacted: " + safe);
        assertTrue(safe.contains("rtsp://markvasey:****@192.168.1.253:554/stream1"), safe);

        assertTrue(VideoPanel.isNetworkOpenError(safe), "Timeout (-110) must be classified as network error (keep NVDEC).");
        assertTrue(VideoPanel.isNetworkOpenError("Connection to tcp://192.168.1.253:554 failed: No route to host (-113)"));
        assertFalse(VideoPanel.isNetworkOpenError("Could not initialize h264_cuvid hardware decoder"),
                "Actual NVDEC codec failures should still trigger CPU decode fallback.");
    }

    @Test
    public void testOccupiedOnlyHysteresisTimingsAndUrgentOverride() {
        assertTrue(VideoGridPanel.DEFAULT_OCCUPIED_ONLY,
                "Occupied Only mode must default to enabled on startup.");
        var state = new VideoGridPanel.OccupancyState(3_000L, 1_000L, 60_000L);
        assertFalse(state.isVisible(), "Camera with no people starts hidden in Occupied Only mode.");

        // 1. Sparse cobweb flickers (1 frame every 1.0s over 3s) must NOT show the camera
        assertFalse(state.update(true, false, 1_000L));
        assertFalse(state.update(false, false, 1_500L));
        assertFalse(state.update(true, false, 2_000L));
        assertFalse(state.update(false, false, 2_500L));
        assertFalse(state.update(true, false, 3_000L));
        assertFalse(state.update(false, false, 3_500L));
        assertFalse(state.update(true, false, 4_000L)); // only 4 hits (< 5 minShowHits)
        assertFalse(state.isVisible(), "Sparse cobweb flickers must not trigger Occupied Only display.");
        // Gap > 1s dip tolerance -> resets streak completely
        assertFalse(state.update(false, false, 5_500L));
        assertFalse(state.isVisible());

        // 2. Sustained real presence (500ms polls, with a brief 500ms dip) DOES show at 3.0s
        assertFalse(state.update(true, false, 10_000L));
        assertFalse(state.update(true, false, 10_500L));
        assertFalse(state.update(false, false, 11_000L)); // 500ms dip tolerated
        assertFalse(state.update(true, false, 11_500L));
        assertFalse(state.update(true, false, 12_000L));
        assertFalse(state.update(true, false, 12_500L));
        assertFalse(state.isVisible());
        assertTrue(state.update(true, false, 13_000L), "Should transition to visible at 3.0s sustained presence.");
        assertTrue(state.isVisible());

        // 3. Single stray cobweb glitch while empty must NOT reset the 60s hide countdown
        assertFalse(state.update(false, false, 50_000L));
        assertFalse(state.update(true, false, 50_500L));  // single isolated flicker
        assertFalse(state.update(false, false, 51_000L));
        assertTrue(state.isVisible());
        assertTrue(state.update(false, false, 73_000L),
                "Camera must still hide 60s after real person left despite 1 stray glitch at 50.5s.");
        assertFalse(state.isVisible());

        // 4. Urgent override (seizure alarm or active clip recording) shows immediately at 0ms
        assertTrue(state.update(false, true, 100_000L), "Urgent override must show hidden camera immediately.");
        assertTrue(state.isVisible());

        // 5. Returning with >= 2 consecutive positive polls refreshes the 60s hide timer
        assertFalse(state.update(false, false, 150_000L));
        assertFalse(state.update(true, false, 150_500L));
        assertFalse(state.update(true, false, 151_000L)); // 2 consecutive hits refreshes hide timer!
        assertFalse(state.update(false, false, 210_500L));
        assertTrue(state.isVisible(), "Confirmed return must refresh the 60s hide timer.");
        assertTrue(state.update(false, false, 211_000L), "Should hide 60s after confirmed return ends.");
        assertFalse(state.isVisible());
    }

    @Test
    public void testVideoPanelParallelStopCompletesQuickly() {
        // Verify signalStopAsync() + awaitStop() across 8 panels stays well below 500ms
        java.util.List<VideoPanel> panels = new java.util.ArrayList<>();
        for (int i = 0; i < 8; i++) {
            panels.add(new VideoPanel(null, null));
        }
        long startNs = System.nanoTime();
        for (VideoPanel p : panels) {
            p.signalStopAsync();
        }
        long deadlineMs = System.currentTimeMillis() + 500L;
        for (VideoPanel p : panels) {
            long rem = Math.max(10L, deadlineMs - System.currentTimeMillis());
            p.awaitStop(rem, rem, 500L);
            p.release();
        }
        long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
        assertTrue(elapsedMs < 500L, "Parallel stop across 8 panels took too long: " + elapsedMs + "ms");
    }

    @Test
    public void testStreamFreezeDetectorDetectsStoppedClockAndArrivalStall() {
        var detector = new VideoPanel.StreamFreezeDetector(1_000L, 8_000L);
        Mat baseFrame = Mat.zeros(360, 640, CV_8UC3).asMat();
        try {
            // 1. Live dark room with ONLY a tiny ticking Tapo clock at top-left (30x12 white patch shifting)
            //    must NEVER be flagged as frozen.
            for (int sec = 0; sec <= 12; sec++) {
                Mat ticking = baseFrame.clone();
                try {
                    int x = 10 + (sec % 2) * 20;
                    org.bytedeco.opencv.global.opencv_imgproc.rectangle(
                            ticking,
                            new org.bytedeco.opencv.opencv_core.Rect(x, 8, 18, 12),
                            new org.bytedeco.opencv.opencv_core.Scalar(255, 255, 255, 0),
                            -1, 8, 0);
                    assertFalse(detector.checkFrame(ticking, sec * 1_000L),
                            "Ticking clock in top strip must keep stream marked alive at t=" + sec + "s");
                } finally {
                    ticking.release();
                }
            }

            // 2. Frozen identical frame (clock stops ticking!) must trigger after 8 seconds
            boolean detectedFreeze = false;
            for (int sec = 13; sec <= 22; sec++) {
                if (detector.checkFrame(baseFrame, sec * 1_000L)) {
                    detectedFreeze = true;
                    assertTrue(sec >= 21, "Should not trigger freeze before 8s unchanged (triggered at " + sec + "s)");
                    break;
                }
            }
            assertTrue(detectedFreeze, "Frozen identical frames with stopped clock must trigger reconnect.");

            // 3. Arrival-stall watchdog helper
            assertFalse(VideoPanel.StreamFreezeDetector.isStalled(0L, 20_000L, 8_000L));
            assertFalse(VideoPanel.StreamFreezeDetector.isStalled(10_000L, 17_999L, 8_000L));
            assertTrue(VideoPanel.StreamFreezeDetector.isStalled(10_000L, 18_000L, 8_000L));
        } finally {
            detector.release();
            baseFrame.release();
        }
    }

    @Test
    public void testSidebarChevronSymbolReflectsVisibility() {
        assertEquals(">>", MainFrame.chevronSymbol(true), "Visible sidebar chevron should point right (>> to hide).");
        assertEquals("<<", MainFrame.chevronSymbol(false), "Collapsed sidebar chevron should point left (<< to show).");
    }

    @Test
    public void testStaticCoatOnChairStaysSuppressedAcrossDropoutsAndWakesOnRealMotion() {
        // Reproduces Living Room beige coat draped over dining chair:
        // 1. Detected stationary for 40 frames -> suppressed & remembered
        // 2. Drops out for 20 frames (track expires) and re-appears at same box -> stays hidden immediately
        // 3. Real physical movement occurs inside the box -> wakes up and tracks immediately
        TrackingPipeline pipeline = new TrackingPipeline(true);
        pipeline.setUseCudaMotion(false);
        Mat staticFrame = Mat.zeros(720, 1280, CV_8UC3).asMat();
        Mat movingFrameA = Mat.zeros(720, 1280, CV_8UC3).asMat();
        Mat movingFrameB = Mat.zeros(720, 1280, CV_8UC3).asMat();
        org.bytedeco.opencv.global.opencv_imgproc.rectangle(
                movingFrameA,
                new org.bytedeco.opencv.opencv_core.Rect(745, 130, 190, 260),
                new org.bytedeco.opencv.opencv_core.Scalar(140, 140, 140, 0),
                -1, 8, 0);
        org.bytedeco.opencv.global.opencv_imgproc.rectangle(
                movingFrameB,
                new org.bytedeco.opencv.opencv_core.Rect(745, 130, 190, 260),
                new org.bytedeco.opencv.opencv_core.Scalar(220, 220, 220, 0),
                -1, 8, 0);
        try {
            float[][] coatKpts = buildSeatedKeypoints(840, 180, 0.0f);
            var coatDet = new YoloPoseDetector.PoseDetection(new Rectangle(748, 132, 185, 255), 0.62f, coatKpts);

            long ts = 100_000_000L;
            List<TrackedPerson> visible = List.of();
            // Phase 1: 42 stationary frames -> coat becomes suppressed static object
            for (int f = 0; f < 42; f++) {
                visible = pipeline.processFrame(staticFrame, List.of(coatDet), null, ts);
                ts += 135_000_000L;
            }
            assertTrue(visible.isEmpty(), "Stationary coat must be hidden after 35+ motionless frames.");
            assertEquals(1, pipeline.getSuppressedStaticRegionCount());

            // Phase 2: 20 missed frames (YOLO dips below 0.55 so track expires)
            for (int f = 0; f < 20; f++) {
                visible = pipeline.processFrame(staticFrame, List.of(), null, ts);
                ts += 135_000_000L;
            }
            assertTrue(visible.isEmpty());
            assertTrue(pipeline.getTrackedPeople().isEmpty(), "Expired track should be released.");

            // Phase 3: Coat flickers back on at same box while still motionless -> MUST stay hidden immediately!
            for (int f = 0; f < 10; f++) {
                visible = pipeline.processFrame(staticFrame, List.of(coatDet), null, ts);
                ts += 135_000_000L;
                assertTrue(visible.isEmpty(), "Re-detected motionless coat must stay suppressed immediately (frame " + f + ").");
            }

            // Phase 4: Real person moves into that region (2 frames of real pixel change) -> wakes up immediately!
            pipeline.processFrame(movingFrameA, List.of(coatDet), null, ts);
            ts += 135_000_000L;
            visible = pipeline.processFrame(movingFrameB, List.of(coatDet), null, ts);
            assertEquals(1, visible.size(), "Real physical motion in previously static region must immediately resume tracking.");
            assertEquals(0, pipeline.getSuppressedStaticRegionCount());

            // Phase 5: Dog/person walks past and leaves (bbox shifts >8px and cumulative motion spikes,
            // then room returns completely dead-still): coat MUST automatically re-suppress within ~40-50 frames
            // instead of staying visible forever due to lifetime cumulativeMotion / maxCenterExcursionPx!
            var shiftedCoatDet = new YoloPoseDetector.PoseDetection(new Rectangle(762, 134, 185, 255), 0.72f, coatKpts);
            for (int f = 0; f < 65; f++) {
                ts += 135_000_000L;
                visible = pipeline.processFrame(staticFrame, List.of(shiftedCoatDet), null, ts);
            }
            assertTrue(visible.isEmpty(),
                    "Static coat woken by a walk-by must automatically re-suppress once pixels stay dead-still again.");
        } finally {
            pipeline.reset();
            staticFrame.release();
            movingFrameA.release();
            movingFrameB.release();
        }
    }

    @Test
    public void testNestedUpperAndFullBodyBoxesMergeWhileDistinctPeopleStaySeparate() {
        // Reproduces Cinema Room sofa pose: upper-body box (IoU ~0.27 with full-body box)
        // shares the exact same head/shoulders and must merge into 1 track, while a second
        // person sitting nearby remains a distinct 2nd track.
        TrackingPipeline pipeline = new TrackingPipeline(true);
        pipeline.setUseCudaMotion(false);
        Mat frame = Mat.zeros(1080, 1920, CV_8UC3).asMat();
        try {
            Rectangle upperBox = new Rectangle(463, 492, 302, 352);
            Rectangle fullBox  = new Rectangle(62, 494, 702, 548);
            assertTrue(TrackingPipeline.calculateIoU(upperBox, fullBox) < 0.30, "Precondition: IoU below standard 0.30 threshold.");
            assertTrue(TrackingPipeline.calculateContainment(upperBox, fullBox) > 0.90, "Precondition: upper box nested inside full box.");

            float[][] person1UpperKpts = buildSeatedKeypoints(610, 620, 0.0f);
            float[][] person1FullKpts  = buildSeatedKeypoints(612, 622, 4.0f);
            float[][] person2Kpts      = buildSeatedKeypoints(1200, 620, 0.0f);

            var upperDet = new YoloPoseDetector.PoseDetection(upperBox, 0.80f, person1UpperKpts);
            var fullDet  = new YoloPoseDetector.PoseDetection(fullBox, 0.72f, person1FullKpts);
            var person2  = new YoloPoseDetector.PoseDetection(new Rectangle(1060, 490, 280, 360), 0.85f, person2Kpts);

            long ts = 100_000_000L;
            // Frame 1: upper-body box only -> 1 track
            List<TrackedPerson> visible = pipeline.processFrame(frame, List.of(upperDet), null, ts);
            assertEquals(1, visible.size());
            ts += 150_000_000L;

            // Frame 2: full-body box on same person -> MUST associate with existing track (still 1 track, not 2!)
            visible = pipeline.processFrame(frame, List.of(fullDet), null, ts);
            assertEquals(1, visible.size(), "Upper-body to full-body flip on same person must stay 1 track.");
            assertEquals(1, pipeline.getTrackedPeople().size());
            ts += 150_000_000L;

            // Frame 3: intra-frame duplicate (both upper & full emitted together) + 2nd distinct person -> exactly 2 tracks
            visible = pipeline.processFrame(frame, List.of(upperDet, fullDet, person2), null, ts);
            assertEquals(2, visible.size(), "Nested duplicate on person 1 must merge while distinct person 2 stays separate.");
        } finally {
            pipeline.reset();
            frame.release();
        }
    }

    private static float[][] buildSeatedKeypoints(float cx, float shY, float wristOffset) {
        float[][] k = new float[17][3];
        k[0]  = new float[]{cx, shY - 55, 0.9f};              // Nose clearly above shoulders
        k[5]  = new float[]{cx - 60, shY, 0.95f};             // Left shoulder
        k[6]  = new float[]{cx + 60, shY + 2, 0.95f};         // Right shoulder (level)
        k[7]  = new float[]{cx - 70, shY + 75, 0.85f};        // Left elbow
        k[8]  = new float[]{cx + 70, shY + 75, 0.85f};        // Right elbow
        k[9]  = new float[]{cx - 35 + wristOffset, shY + 95, 0.9f}; // Left wrist
        k[10] = new float[]{cx + 35 - wristOffset, shY + 95, 0.9f}; // Right wrist
        return k;
    }
}

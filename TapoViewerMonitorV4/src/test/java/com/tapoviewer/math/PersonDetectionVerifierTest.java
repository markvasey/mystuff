package com.tapoviewer.math;

import com.tapoviewer.math.PersonDetectionVerifier.CropStats;
import com.tapoviewer.math.YoloPoseDetector.PoseDetection;
import org.bytedeco.opencv.opencv_core.Mat;
import org.bytedeco.opencv.opencv_core.Point;
import org.bytedeco.opencv.opencv_core.Rect;
import org.bytedeco.opencv.opencv_core.Scalar;
import org.junit.jupiter.api.Test;

import java.awt.Rectangle;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.bytedeco.opencv.global.opencv_core.CV_8UC3;
import static org.bytedeco.opencv.global.opencv_imgproc.line;
import static org.bytedeco.opencv.global.opencv_imgproc.rectangle;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for {@link PersonDetectionVerifier} (GitHub Issue #10 — Layers 1 &amp; 2):
 * IR cobweb optical blowout rejection, fast-path bypass for high-confidence color detections,
 * Layer 2 zoomed-crop confirmation &amp; rejection, and geometry clamping.
 */
public class PersonDetectionVerifierTest {

    @Test
    public void testLayer1AndLayer2DecisionRules() {
        // Back Garden IR cobweb signature: B&W IR (chroma=2.5), clipped white 25%, low edge density 3.5%
        CropStats cobweb = new CropStats(2.5, 25.0, 3.5);
        assertTrue(cobweb.isIrNightMode());
        assertTrue(PersonDetectionVerifier.isRejectedByLayer1(cobweb));

        // Daytime bright window behind desk (Hallway): color chroma=15.7, clipped white 45%, edge 9.2%
        CropStats daytimeWindow = new CropStats(15.7, 45.0, 9.2);
        assertFalse(daytimeWindow.isIrNightMode());
        assertFalse(PersonDetectionVerifier.isRejectedByLayer1(daytimeWindow));
        assertFalse(PersonDetectionVerifier.needsLayer2CropVerification(0.85f, daytimeWindow),
                "High-confidence color person with rich edges should take fast path without extra GPU crop.");

        // Blurry real person in low light: color chroma=13.1, no blowout, edge 6.3%, conf 0.85 -> fast path
        CropStats blurryPerson = new CropStats(13.1, 0.0, 6.3);
        assertFalse(PersonDetectionVerifier.isRejectedByLayer1(blurryPerson));
        assertFalse(PersonDetectionVerifier.needsLayer2CropVerification(0.85f, blurryPerson));

        // Dark stationary furniture / low-confidence candidate: triggers Layer 2
        CropStats darkFurniture = new CropStats(12.3, 0.0, 4.2);
        assertFalse(PersonDetectionVerifier.isRejectedByLayer1(darkFurniture));
        assertTrue(PersonDetectionVerifier.needsLayer2CropVerification(0.66f, darkFurniture));

        // Front Garden B&W IR trellis without blowout: passes Layer 1, triggers Layer 2
        CropStats irTrellis = new CropStats(2.5, 0.1, 2.9);
        assertFalse(PersonDetectionVerifier.isRejectedByLayer1(irTrellis));
        assertTrue(PersonDetectionVerifier.needsLayer2CropVerification(0.82f, irTrellis));

        assertFalse(PersonDetectionVerifier.isRejectedByLayer1(null));
        assertTrue(PersonDetectionVerifier.needsLayer2CropVerification(0.50f, null));
    }

    @Test
    public void testLayer1RejectsSyntheticIrCobwebWithoutCallingLayer2() {
        // B&W dark frame with a bright smooth white blob on the right side (simulating IR cobweb)
        Mat frame = new Mat(360, 640, CV_8UC3, new Scalar(15, 15, 15, 0));
        try {
            rectangle(frame, new Point(510, 80), new Point(620, 310), new Scalar(250, 250, 250, 0), -1, 8, 0);
            PoseDetection cobwebDet = new PoseDetection(new Rectangle(490, 60, 145, 270), 0.72f, new float[17][3]);

            AtomicInteger layer2Calls = new AtomicInteger();
            List<PoseDetection> out = PersonDetectionVerifier.filterDetections(
                    frame, List.of(cobwebDet), crop -> {
                        layer2Calls.incrementAndGet();
                        return List.of(cobwebDet);
                    });

            assertTrue(out.isEmpty(), "Blown-out featureless IR cobweb must be rejected by Layer 1.");
            assertEquals(0, layer2Calls.get(), "Layer 1 rejection must not spend a Layer 2 GPU call.");
        } finally {
            frame.release();
        }
    }

    @Test
    public void testFastPathAcceptsHighConfidenceColorTexturedPersonWithoutLayer2() {
        // Colorful textured region simulating a crisp real person
        Mat frame = new Mat(360, 640, CV_8UC3, new Scalar(30, 80, 150, 0));
        try {
            for (int y = 60; y < 300; y += 10) {
                line(frame, new Point(200, y), new Point(360, y + 6), new Scalar(220, 40, 20, 0), 2, 8, 0);
            }
            for (int x = 200; x < 360; x += 12) {
                line(frame, new Point(x, 60), new Point(x + 4, 300), new Scalar(20, 230, 60, 0), 2, 8, 0);
            }

            PoseDetection personDet = new PoseDetection(new Rectangle(200, 60, 160, 240), 0.88f, new float[17][3]);
            AtomicInteger layer2Calls = new AtomicInteger();
            List<PoseDetection> out = PersonDetectionVerifier.filterDetections(
                    frame, List.of(personDet), crop -> {
                        layer2Calls.incrementAndGet();
                        return List.of();
                    });

            assertEquals(1, out.size(), "High-confidence color textured person must pass fast path.");
            assertEquals(0, layer2Calls.get(), "Fast path must not invoke Layer 2.");
        } finally {
            frame.release();
        }
    }

    @Test
    public void testLayer2ZoomCropRejectsHallucinationAndAcceptsConfirmedPerson() {
        // Low-contrast B&W IR frame (no blowout -> passes Layer 1, must go through Layer 2)
        Mat frame = new Mat(360, 640, CV_8UC3, new Scalar(60, 60, 60, 0));
        try {
            PoseDetection candidate = new PoseDetection(new Rectangle(200, 80, 120, 200), 0.65f, new float[17][3]);

            // Case A: Layer 2 crop detector returns empty / weak confidence -> rejected
            List<PoseDetection> rejected = PersonDetectionVerifier.filterDetections(
                    frame, List.of(candidate), crop -> List.of(
                            new PoseDetection(new Rectangle(10, 10, 50, 80), 0.30f, new float[17][3])));
            assertTrue(rejected.isEmpty(), "Hallucination collapsing under 1.6x zoom must be rejected.");

            // Case B: Layer 2 crop detector confirms strong person (>= 0.58 for low-texture IR) -> accepted
            List<PoseDetection> confirmed = PersonDetectionVerifier.filterDetections(
                    frame, List.of(candidate), crop -> List.of(
                            new PoseDetection(new Rectangle(10, 10, 80, 140), 0.82f, new float[17][3])));
            assertEquals(1, confirmed.size(), "Scale-invariant person confirmed by Layer 2 must be accepted.");

            // Case C: Null/empty inputs handled cleanly
            assertTrue(PersonDetectionVerifier.filterDetections(null, List.of(candidate), null).size() == 1);
            assertTrue(PersonDetectionVerifier.filterDetections(frame, List.of(), null).isEmpty());
            assertEquals(0.0, PersonDetectionVerifier.computeCropStats(null).chroma(), 1e-6);
        } finally {
            frame.release();
        }
    }

    @Test
    public void testZoomCropRectClampsWithinFrameBounds() {
        Rect rightEdge = PersonDetectionVerifier.computeZoomCropRect(1750, 200, 170, 400, 1920, 1080);
        assertTrue(rightEdge.x() >= 0 && rightEdge.y() >= 0);
        assertTrue(rightEdge.x() + rightEdge.width() <= 1920);
        assertTrue(rightEdge.y() + rightEdge.height() <= 1080);
        assertTrue(rightEdge.width() >= 32 && rightEdge.height() >= 32);

        Rect tiny = PersonDetectionVerifier.computeZoomCropRect(0, 0, 14, 14, 640, 360);
        assertEquals(0, tiny.x());
        assertEquals(0, tiny.y());
        assertTrue(tiny.width() >= 32);
    }

    @Test
    public void testYolo11sPoseModelLoadedAndSmokeDetect() throws Exception {
        assertEquals("yolo11s-pose", YoloPoseDetector.MODEL_NAME);
        assertEquals("/yolo11s-pose.onnx", YoloPoseDetector.MODEL_RESOURCE);
        try (java.io.InputStream is = YoloPoseDetector.class.getResourceAsStream(YoloPoseDetector.MODEL_RESOURCE)) {
            assertNotNull(is, "yolo11s-pose.onnx must be bundled on classpath");
            byte[] bytes = is.readAllBytes();
            assertTrue(bytes.length > 30_000_000, "Expected full yolo11s-pose.onnx (>30 MB), got " + bytes.length);
        }

        try (YoloPoseDetector detector = new YoloPoseDetector()) {
            assertEquals("yolo11s-pose", detector.getModelName());
            Mat blank = new Mat(360, 640, CV_8UC3, new Scalar(20, 20, 20, 0));
            try {
                List<PoseDetection> dets = detector.detect(blank, 0.45f, 0.45f);
                assertNotNull(dets);
                assertTrue(dets.isEmpty(), "Blank dark frame should produce 0 detections on yolo11s-pose");
            } finally {
                blank.release();
            }
        }
    }
}

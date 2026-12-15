package com.tapoviewer.math;

import com.tapoviewer.model.TrackedPerson;
import org.junit.jupiter.api.Test;

import java.awt.Rectangle;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for the Spatio-Temporal Transformer integration:
 * <ul>
 *   <li>{@link SeizureDetector} ONNX model load and inference</li>
 *   <li>{@link TrackedPerson} skeletal feature buffer accumulation and normalisation</li>
 * </ul>
 *
 * <p>These tests require {@code seizure_transformer.onnx} to be present on the classpath
 * (i.e., in {@code src/main/resources/}).</p>
 */
public class SeizureDetectorTest {

    // ── Skeletal buffer tests (no GPU / ONNX required) ───────────────────────

    @Test
    public void testSkeletalBufferNotReadyWhenEmpty() {
        TrackedPerson person = new TrackedPerson(new Rectangle(0, 0, 200, 400));
        assertFalse(person.isSkeletalBufferReady(),
                "Buffer should not be ready with 0 frames written.");
    }

    @Test
    public void testSkeletalBufferNotReadyPartiallyFilled() {
        TrackedPerson person = new TrackedPerson(new Rectangle(0, 0, 200, 400));
        float[][] keypoints = buildDummyKeypoints(1.0f);
        for (int i = 0; i < SeizureDetector.SEQ_LEN - 1; i++) {
            person.addSkeletalFrame(keypoints, 1280, 720);
        }
        assertFalse(person.isSkeletalBufferReady(),
                "Buffer should not be ready with only " + (SeizureDetector.SEQ_LEN - 1) + " frames.");
    }

    @Test
    public void testSkeletalBufferReadyAfterFullWindow() {
        TrackedPerson person = new TrackedPerson(new Rectangle(0, 0, 200, 400));
        float[][] keypoints = buildDummyKeypoints(0.9f);
        for (int i = 0; i < SeizureDetector.SEQ_LEN; i++) {
            person.addSkeletalFrame(keypoints, 1280, 720);
        }
        assertTrue(person.isSkeletalBufferReady(),
                "Buffer should be ready after exactly " + SeizureDetector.SEQ_LEN + " frames.");
    }

    @Test
    public void testSkeletalWindowDimensions() {
        TrackedPerson person = new TrackedPerson(new Rectangle(0, 0, 200, 400));
        float[][] keypoints = buildDummyKeypoints(0.9f);
        for (int i = 0; i < SeizureDetector.SEQ_LEN; i++) {
            person.addSkeletalFrame(keypoints, 1280, 720);
        }
        float[][] window = person.getSkeletalWindow();
        assertNotNull(window, "Window must not be null when buffer is ready.");
        assertEquals(SeizureDetector.SEQ_LEN, window.length, "Window must have SEQ_LEN rows.");
        assertEquals(SeizureDetector.FEATURE_DIM, window[0].length, "Each row must have FEATURE_DIM columns.");
    }

    @Test
    public void testSkeletalNormalisationWithinBounds() {
        TrackedPerson person = new TrackedPerson(new Rectangle(0, 0, 200, 400));
        // High-confidence keypoints at various pixel positions
        float[][] keypoints = buildDummyKeypoints(0.9f);
        for (int i = 0; i < SeizureDetector.SEQ_LEN; i++) {
            person.addSkeletalFrame(keypoints, 1280, 720);
        }
        float[][] window = person.getSkeletalWindow();
        for (float[] frame : window) {
            for (int j = 0; j < 17; j++) {
                float x    = frame[3 * j];
                float y    = frame[3 * j + 1];
                float conf = frame[3 * j + 2];
                assertTrue(x >= 0.0f && x <= 1.0f,
                        "Normalised x must be in [0,1], got: " + x);
                assertTrue(y >= 0.0f && y <= 1.0f,
                        "Normalised y must be in [0,1], got: " + y);
                // Confidence passthrough (raw from YOLO, not normalised)
                assertTrue(conf >= 0.0f && conf <= 1.0f,
                        "Confidence must be in [0,1], got: " + conf);
            }
        }
    }

    @Test
    public void testLowConfidenceJointsZeroedOut() {
        TrackedPerson person = new TrackedPerson(new Rectangle(0, 0, 200, 400));
        // Build keypoints where all joints have confidence < 0.3
        float[][] keypoints = buildDummyKeypoints(0.1f); // low confidence
        for (int i = 0; i < SeizureDetector.SEQ_LEN; i++) {
            person.addSkeletalFrame(keypoints, 1280, 720);
        }
        float[][] window = person.getSkeletalWindow();
        for (float[] frame : window) {
            for (int j = 0; j < 17; j++) {
                assertEquals(0.0f, frame[3 * j],
                        "X should be zero for low-confidence joint " + j);
                assertEquals(0.0f, frame[3 * j + 1],
                        "Y should be zero for low-confidence joint " + j);
            }
        }
    }

    @Test
    public void testCircularBufferWrapsCorrectly() {
        TrackedPerson person = new TrackedPerson(new Rectangle(0, 0, 200, 400));
        // Fill buffer beyond SEQ_LEN to confirm wrap-around doesn't crash
        float[][] keypoints = buildDummyKeypoints(0.9f);
        int extraFrames = SeizureDetector.SEQ_LEN * 3;
        for (int i = 0; i < extraFrames; i++) {
            person.addSkeletalFrame(keypoints, 1280, 720);
        }
        assertTrue(person.isSkeletalBufferReady(),
                "Buffer must remain ready after " + extraFrames + " frames.");
        float[][] window = person.getSkeletalWindow();
        assertNotNull(window, "Window must not be null after wrap-around.");
        assertEquals(SeizureDetector.SEQ_LEN, window.length, "Window length must equal SEQ_LEN after wrap.");
    }

    @Test
    public void testTransformerSeizureFlagDefaultFalse() {
        TrackedPerson person = new TrackedPerson(new Rectangle(0, 0, 200, 400));
        assertFalse(person.isTransformerSeizureDetected(),
                "Transformer flag must be false by default.");
        assertEquals(0.0f, person.getTransformerSeizureProb(),
                "Transformer probability must be 0.0 by default.");
    }

    @Test
    public void testTransformerSeizureFlagSetterGetter() {
        TrackedPerson person = new TrackedPerson(new Rectangle(0, 0, 200, 400));
        person.setTransformerSeizure(true);
        person.setTransformerSeizureProb(0.85f);
        assertTrue(person.isTransformerSeizureDetected());
        assertEquals(0.85f, person.getTransformerSeizureProb(), 0.001f);
    }

    @Test
    public void testIsSeizureConfirmedReflectsTransformerVerdictAlone() {
        TrackedPerson person = new TrackedPerson(new Rectangle(0, 0, 200, 400));
        // No FFT motion added — only transformer verdict set
        person.setTransformerSeizure(true);
        assertTrue(person.isSeizureConfirmed(),
                "isSeizureConfirmed() must be true when only transformer says seizure.");
        assertTrue(person.isSeizureWarning(),
                "isSeizureWarning() must be true when only transformer says seizure.");
    }

    // ── ONNX inference tests (requires model on classpath) ───────────────────

    @Test
    public void testSeizureDetectorLoadsWithoutException() {
        // This will throw if seizure_transformer.onnx is not on the classpath
        assertDoesNotThrow(SeizureDetector::new,
                "SeizureDetector should initialise without throwing.");
    }

    @Test
    public void testInferenceProbabilityInRange() {
        try (SeizureDetector detector = new SeizureDetector()) {
            float[][] window = buildZeroWindow(detector.getExpectedFeatureDim());
            float prob = detector.predictProbability(window);
            // Probability must be a valid softmax output in [0, 1] or -1 on error
            assertTrue(prob >= 0.0f && prob <= 1.0f,
                    "P(seizure) must be in [0, 1], got: " + prob);
        }
    }

    @Test
    public void testInferenceOnAllZeroWindowReturnsProbabilityInRange() {
        try (SeizureDetector detector = new SeizureDetector()) {
            // An all-zero window (all joints occluded) is an unusual input;
            // the model may classify it either way depending on training data.
            // The meaningful contract is that the output is a valid probability.
            float[][] window = buildZeroWindow(detector.getExpectedFeatureDim());
            float prob = detector.predictProbability(window);
            assertTrue(prob >= 0.0f && prob <= 1.0f,
                    "P(seizure) for all-zero window must be a valid probability in [0,1], got: " + prob);
        }
    }

    @Test
    public void testV2BodyVelocityModelDimensionAndInference() {
        try (SeizureDetector detector = new SeizureDetector()) {
            assertEquals(SeizureDetector.BODY_VELOCITY_FEATURE_DIM, detector.getExpectedFeatureDim(),
                    "Bundled v2 ONNX model should expect 85-D body-centric + velocity features.");
            // Legacy 51-D window should be safely rejected with -1.0f
            assertEquals(-1.0f, detector.predictProbability(buildZeroWindow(SeizureDetector.FEATURE_DIM)), 0.001f,
                    "Wrong feature dimension (51-D into 85-D model) should return -1.");

            TrackedPerson person = new TrackedPerson(new Rectangle(100, 100, 200, 100));
            float[][] keypoints = buildDummyKeypoints(0.9f);
            for (int i = 0; i < SeizureDetector.SEQ_LEN; i++) {
                person.addSkeletalFrame(keypoints, 1280, 720);
            }
            float prob = detector.predictProbability(person.getBodyVelocityWindow());
            assertTrue(prob >= 0.0f && prob <= 1.0f,
                    "P(seizure) on TrackedPerson 85-D body-velocity window must be in [0, 1], got: " + prob);
        }
    }

    @Test
    public void testInferenceOnNullWindowHandledGracefully() {
        try (SeizureDetector detector = new SeizureDetector()) {
            boolean result = detector.predict(null);
            assertFalse(result, "predict(null) should return false without throwing.");
        }
    }

    @Test
    public void testInferenceOnWrongLengthWindowHandledGracefully() {
        try (SeizureDetector detector = new SeizureDetector()) {
            float[][] badWindow = new float[10][SeizureDetector.FEATURE_DIM];
            boolean result = detector.predict(badWindow);
            assertFalse(result, "predict(wrong-length) should return false without throwing.");
        }
    }

    @Test
    public void testPredictProbabilityReturnsMinusOneOnBadInput() {
        try (SeizureDetector detector = new SeizureDetector()) {
            assertEquals(-1.0f, detector.predictProbability(null), 0.001f,
                    "predictProbability(null) should return -1.");
            assertEquals(-1.0f, detector.predictProbability(new float[5][SeizureDetector.FEATURE_DIM]), 0.001f,
                    "predictProbability(wrong length) should return -1.");
        }
    }

    @Test
    public void testConcurrentInferenceIsThreadSafe() throws InterruptedException {
        // Verifies that a single shared SeizureDetector can be called from multiple
        // threads simultaneously without crashing or returning nonsense probabilities.
        // This mirrors the 8-camera production setup where VideoPanel worker threads
        // all share one SeizureDetector instance.
        final int NUM_THREADS = 8;
        try (SeizureDetector detector = new SeizureDetector()) {
            Thread[] threads = new Thread[NUM_THREADS];
            float[] results = new float[NUM_THREADS];
            Throwable[] errors = new Throwable[NUM_THREADS];

            for (int t = 0; t < NUM_THREADS; t++) {
                final int idx = t;
                threads[t] = new Thread(() -> {
                    try {
                        float[][] window = buildZeroWindow(detector.getExpectedFeatureDim());
                        results[idx] = detector.predictProbability(window);
                    } catch (Throwable e) {
                        errors[idx] = e;
                    }
                });
            }
            for (Thread th : threads) th.start();
            for (Thread th : threads) th.join(5000);

            for (int t = 0; t < NUM_THREADS; t++) {
                assertNull(errors[t], "Thread " + t + " threw: " + errors[t]);
                assertTrue(results[t] >= 0.0f && results[t] <= 1.0f,
                        "Thread " + t + " returned invalid probability: " + results[t]);
            }
        }
    }

    @Test
    public void testIsSeizureDetectedMatchesIsSeizureConfirmed() {
        // isSeizureDetected() and isSeizureConfirmed() should behave identically —
        // both include FFT confirmed state OR transformer verdict.
        TrackedPerson person = new TrackedPerson(new Rectangle(0, 0, 200, 400));
        // No state set: both should be false
        assertFalse(person.isSeizureDetected());
        assertFalse(person.isSeizureConfirmed());
        // Transformer only: both should be true
        person.setTransformerSeizure(true);
        assertTrue(person.isSeizureDetected());
        assertTrue(person.isSeizureConfirmed());
    }

    @Test
    public void testAspectPreservingMaxDimNormalisationMatchesDatasetExtractor() {
        TrackedPerson person = new TrackedPerson(new Rectangle(0, 0, 200, 400));
        float[][] keypoints = buildDummyKeypoints(0.9f); // (640, 360) in 1280x720
        for (int i = 0; i < SeizureDetector.SEQ_LEN; i++) {
            person.addSkeletalFrame(keypoints, 1280, 720);
        }
        float[][] window = person.getSkeletalWindow();
        // maxDim = 1280 -> x = 640/1280 = 0.5, y = 360/1280 = 0.28125 (aspect preserved)
        assertEquals(0.5f, window[0][0], 0.001f, "X must be normalised by maxDim=1280.");
        assertEquals(360.0f / 1280.0f, window[0][1], 0.001f, "Y must be normalised by maxDim=1280 (no vertical stretch).");
    }

    @Test
    public void testBodyVelocityWindowDimensionsAndValues() {
        TrackedPerson person = new TrackedPerson(new Rectangle(100, 100, 200, 100));
        float[][] keypoints = buildDummyKeypoints(0.9f);
        for (int i = 0; i < SeizureDetector.SEQ_LEN; i++) {
            keypoints[9][0] = 640.0f + i * 2.0f; // moving left wrist
            person.addSkeletalFrame(keypoints, 1280, 720);
        }
        float[][] bv = person.getBodyVelocityWindow();
        assertNotNull(bv);
        assertEquals(SeizureDetector.SEQ_LEN, bv.length);
        assertEquals(SeizureDetector.BODY_VELOCITY_FEATURE_DIM, bv[0].length);
        // Wrist velocity vx (joint 9, offset 9*5+2) on later frames must be non-zero
        assertTrue(bv[SeizureDetector.SEQ_LEN - 1][9 * 5 + 2] > 0.0f,
                "Body-centric velocity feature should capture wrist motion.");
    }

    @Test
    public void testOccludedSkeletalCarryForwardDecaysConfidence() {
        TrackedPerson person = new TrackedPerson(new Rectangle(0, 0, 200, 100));
        float[][] keypoints = buildDummyKeypoints(0.8f);
        for (int i = 0; i < SeizureDetector.SEQ_LEN - 1; i++) {
            person.addSkeletalFrame(keypoints, 1280, 720);
        }
        person.addOccludedSkeletalFrame();
        assertTrue(person.isSkeletalBufferReady());
        float[][] window = person.getSkeletalWindow();
        // Last frame confidence must be decayed by 0.90x
        assertEquals(0.8f * 0.9f, window[SeizureDetector.SEQ_LEN - 1][2], 0.001f);
    }

    @Test
    public void testTransformerTemporalSmoothingSuppressesSingleSpike() {
        TrackedPerson person = new TrackedPerson(new Rectangle(0, 0, 200, 100));
        person.setTransformerMode(TrackedPerson.TransformerMode.INDEPENDENT);
        person.setEscalationDelays(0.0, 0.0); // Test EMA/hysteresis layer directly
        // Seed calm baseline
        person.updateTransformerProbability(0.10f);
        person.updateTransformerProbability(0.10f);
        // Single transient high spike should NOT immediately confirm
        person.updateTransformerProbability(0.82f);
        assertFalse(person.isSeizureConfirmed(),
                "Single transient Transformer spike should be suppressed by EMA/hysteresis.");

        // Sustained high probability over ~0.5s (5 windows) MUST confirm
        person.updateTransformerProbability(0.90f);
        person.updateTransformerProbability(0.92f);
        person.updateTransformerProbability(0.95f);
        person.updateTransformerProbability(0.95f);
        assertTrue(person.isTransformerSeizureDetected());
        assertTrue(person.isSeizureConfirmed());
        assertTrue(person.getTriggerReason().contains("Transformer"));
    }

    @Test
    public void testCorroboratedDualEngineFusionElevatesWarningsToConfirmed() {
        TrackedPerson person = new TrackedPerson(new Rectangle(0, 0, 200, 100), true);
        person.setEscalationDelays(0.0, 0.0); // Test dual-engine fusion layer directly
        // Prime Transformer into warning zone (~0.60, below standalone 0.72 confirm threshold)
        for (int i = 0; i < 5; i++) {
            person.updateTransformerProbability(0.60f);
        }
        assertTrue(person.isTransformerWarning());
        assertFalse(person.isTransformerSeizureDetected());

        // Trigger FFT warning (2 frames of 3.0 Hz clonic signal after filling buffer)
        double fs = 10.0;
        for (int t = 0; t < 35; t++) {
            double v = 25.0 * Math.sin(2.0 * Math.PI * 3.0 * (t / fs)) + 30.0;
            person.addMotion(v);
        }
        assertTrue(person.isFftWarning());
        assertTrue(person.isSeizureConfirmed(),
                "Corroborated FFT Warning + Transformer Warning should elevate to Confirmed Seizure.");
    }


    // ── Helpers ──────────────────────────────────────────────────────────────

    /**
     * Builds a {@code [17][3]} keypoints array with all joints at the centre of
     * a 1280×720 frame at the given confidence value.
     */
    private static float[][] buildDummyKeypoints(float confidence) {
        float[][] kpts = new float[17][3];
        for (int i = 0; i < 17; i++) {
            kpts[i][0] = 640.0f;  // x = frame centre
            kpts[i][1] = 360.0f;  // y = frame centre
            kpts[i][2] = confidence;
        }
        return kpts;
    }

    /** Returns an all-zero {@code [SEQ_LEN][featureDim]} window. */
    private static float[][] buildZeroWindow(int featureDim) {
        return new float[SeizureDetector.SEQ_LEN][featureDim];
    }
}


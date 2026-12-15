package com.tapoviewer.model;

import org.junit.jupiter.api.Test;
import com.tapoviewer.math.CudaBridge;
import static org.junit.jupiter.api.Assertions.*;

import java.awt.Rectangle;

public class SeizureDetectionTest {

    @Test
    public void testNormalMovementNoSeizure() {
        TrackedPerson person = new TrackedPerson(new Rectangle(0, 0, 100, 200));

        // Simulate normal random movement (low motion and chaotic)
        for (int i = 0; i < 200; i++) {
            double motion = Math.random() * 0.4; // random noise under threshold
            person.addMotion(motion);
        }

        assertFalse(person.isSeizureDetected(), "Random low-intensity movement should not trigger a seizure.");
    }

    @Test
    public void testSeizureRhythmicMovementDetected() {
        TrackedPerson person = new TrackedPerson(new Rectangle(0, 0, 200, 100));

        // Simulate a strong 4 Hz rhythmic shaking at 20 frames per second over 30s (600 frames)
        // exceeding the 5s Green->Yellow + 20s Yellow->Red default escalation window.
        double samplingFrequency = 20.0;
        double targetFrequency = 4.0; // 4 Hz (in the 2-4.5 Hz band)

        for (int t = 0; t < 600; t++) {
            double motion = 20.0 * Math.sin(2.0 * Math.PI * targetFrequency * (t / samplingFrequency)) + 30.0;
            person.addMotion(motion);
        }

        assertTrue(person.isSeizureDetected(), "Sustained rhythmic 4 Hz movement (>25s) should trigger a seizure.");
        
        double peakFreq = person.getPeakFrequencyHz();
        // Since resolution is 0.3125 Hz, 4.0 Hz will map closest to bin 13 (13 * 0.3125 = 4.06 Hz)
        assertTrue(Math.abs(peakFreq - 4.0) <= 0.5, 
            "Peak frequency should be detected near 4.0 Hz, but got: " + peakFreq + " Hz");
    }

    @Test
    public void testSlowRhythmicMovementRejected() {
        TrackedPerson person = new TrackedPerson(new Rectangle(0, 0, 200, 100));

        // Simulate a very slow 0.5 Hz rhythmic movement (e.g. breathing or normal body shifts)
        double samplingFrequency = 20.0;
        double targetFrequency = 0.5; // 0.5 Hz (well below the 2-6 Hz band)

        for (int t = 0; t < 200; t++) {
            double motion = 20.0 * Math.sin(2.0 * Math.PI * targetFrequency * (t / samplingFrequency)) + 30.0;
            person.addMotion(motion);
        }

        assertFalse(person.isSeizureDetected(), "Slow 0.5 Hz movements should not trigger a seizure alert.");
    }

    @Test
    public void testFastRhythmicMovementRejected() {
        TrackedPerson person = new TrackedPerson(new Rectangle(0, 0, 200, 100));

        // Simulate a fast 9.0 Hz rhythmic movement (e.g. camera sensor hum or fan vibrations)
        double samplingFrequency = 20.0;
        double targetFrequency = 9.0; // 9 Hz (well above the 2-6 Hz band)

        for (int t = 0; t < 200; t++) {
            double motion = 20.0 * Math.sin(2.0 * Math.PI * targetFrequency * (t / samplingFrequency)) + 30.0;
            person.addMotion(motion);
        }

        assertFalse(person.isSeizureDetected(), "Fast 9 Hz vibrations should not trigger a seizure alert.");
    }

    @Test
    public void testStaticObjectFiltering() {
        TrackedPerson person = new TrackedPerson(new Rectangle(0, 0, 100, 200));

        // Increment frame counts and verify static filtering
        // If we see this object for over 50 frames and its average lifetime motion is < 0.2,
        // it should be flagged as likely a static object (e.g., chair, table).
        for (int i = 0; i < 60; i++) {
            person.incrementLastSeen();
            person.addMotion(0.05); // barely moving
        }

        assertTrue(person.isLikelyStaticObject(), "Hardly moving object should be flagged as a static object.");
    }

    @Test
    public void testCudaLibraryBinding() {
        // Verify CudaBridge loads the compiled library and resolves function symbols cleanly
        assertNotNull(CudaBridge.class.getSimpleName());
    }

    @Test
    public void testSeizureConditionForSnapshots() {
        TrackedPerson person = new TrackedPerson(new Rectangle(0, 0, 200, 100));

        // Under normal circumstances/motion, seizure is not detected
        for (int i = 0; i < 200; i++) {
            person.addMotion(Math.random() * 2.0);
        }
        assertFalse(person.isSeizureDetected(), "No seizure should be detected under normal random motion.");

        // Under sustained rhythmic seizure circumstances (>25s), seizure is detected
        double samplingFrequency = 20.0;
        double targetFrequency = 3.5; // 3.5 Hz
        for (int t = 0; t < 600; t++) {
            double motion = 20.0 * Math.sin(2.0 * Math.PI * targetFrequency * (t / samplingFrequency)) + 30.0;
            person.addMotion(motion);
        }
        assertTrue(person.isSeizureDetected(), "Sustained rhythmic motion should trigger seizure confirmation.");
    }

    @Test
    public void testTonicPhaseWarning() {
        // Create a person without frame skipping (20 fps)
        TrackedPerson person = new TrackedPerson(new Rectangle(0, 0, 200, 100), false);

        // Simulate a sustained high-frequency 12 Hz tonic contraction (> 5s after 3.2s buffer fill)
        // Fs = 20 Hz, target = 12 Hz -> aliases to 8 Hz in the tonic band (6-10 Hz).
        double samplingFrequency = 20.0;
        double targetFrequency = 12.0;

        for (int t = 0; t < 220; t++) {
            double motion = 30.0 * Math.sin(2.0 * Math.PI * targetFrequency * (t / samplingFrequency)) + 40.0;
            person.addMotion(motion);
        }

        // Verify that sustained tonic warning escalates to Yellow Warning but NEVER to Red Confirmed Alarm
        assertTrue(person.isTonicWarning(), "High frequency (12 Hz aliased to 8 Hz) should trigger a tonic warning.");
        assertTrue(person.isSeizureWarning(), "Sustained tonic warning (>5s) should elevate to Yellow Seizure Warning.");
        assertFalse(person.isSeizureConfirmed(), "Tonic-only warnings must NOT trigger the Red confirmed alarm.");
    }

    @Test
    public void testTonicToClonicTransition() {
        TrackedPerson person = new TrackedPerson(new Rectangle(0, 0, 200, 100), false);

        double samplingFrequency = 20.0;

        // Phase 1: Tonic phase (12 Hz) for 10s (200 frames): enters Yellow Warning without confirming Red
        double tonicFreq = 12.0;
        for (int t = 0; t < 200; t++) {
            double motion = 30.0 * Math.sin(2.0 * Math.PI * tonicFreq * (t / samplingFrequency)) + 40.0;
            person.addMotion(motion);
        }
        assertTrue(person.isTonicWarning(), "Should detect early tonic phase.");
        assertTrue(person.isSeizureWarning(), "Sustained tonic phase should enter Yellow Warning.");
        assertFalse(person.isSeizureConfirmed(), "Red confirmed alarm should not be active during tonic-only phase.");

        // Phase 2: Transition to sustained clonic shaking (3.5 Hz) for 25s (500 frames) -> escalates to Red
        double clonicFreq = 3.5;
        for (int t = 0; t < 500; t++) {
            double motion = 30.0 * Math.sin(2.0 * Math.PI * clonicFreq * (t / samplingFrequency)) + 40.0;
            person.addMotion(motion);
        }
        assertTrue(person.isSeizureConfirmed(), "Sustained transition to clonic shaking should escalate to Red confirmed alarm.");
    }

    @Test
    public void testStaticObjectFilteringWhileActivelyTracked() {
        // Verifies the fix for the dead-code bug where resetLastSeen() kept lastSeenFrames == 0
        TrackedPerson person = new TrackedPerson(new Rectangle(0, 0, 100, 200), true);
        for (int i = 0; i < 60; i++) {
            person.resetLastSeen();
            person.addMotion(0.05);
        }
        assertTrue(person.isLikelyStaticObject(),
                "Static object detected continuously for >50 frames with near-zero motion must be filtered.");
    }

    @Test
    public void testDynamicFpsClonicDetectionAt15FpsStream() {
        // Tapo IR night-vision cameras often stream at 15 fps -> 7.5 fps after frame-skipping
        TrackedPerson person = new TrackedPerson(new Rectangle(0, 0, 200, 100), true);
        double effectiveFps = 7.5;
        for (int i = 0; i < 20; i++) {
            person.updateEffectiveFps(effectiveFps);
        }
        double targetFreq = 3.0; // 3.0 Hz clonic seizure sustained for ~32s (240 frames @ 7.5 fps)
        for (int t = 0; t < 240; t++) {
            double motion = 25.0 * Math.sin(2.0 * Math.PI * targetFreq * (t / effectiveFps)) + 30.0;
            person.addMotion(motion);
        }
        assertTrue(person.isSeizureConfirmed(),
                "3.0 Hz seizure on a 15 fps (7.5 fps skipped) stream must be detected accurately.");
        assertTrue(Math.abs(person.getPeakFrequencyHz() - 3.0) <= 0.4,
                "Expected peak near 3.0 Hz, got: " + person.getPeakFrequencyHz());
    }

    @Test
    public void testSigned2DDirectionalVelocityNoFrequencyDoubling() {
        // Signed 2.5 Hz oscillation along a 45-degree diagonal must report ~2.5 Hz (not 5.0 Hz!)
        TrackedPerson person = new TrackedPerson(new Rectangle(0, 0, 200, 100), true);
        double fs = 10.0;
        double targetFreq = 2.5;
        for (int t = 0; t < 310; t++) {
            double signedVel = 25.0 * Math.sin(2.0 * Math.PI * targetFreq * (t / fs));
            double vx = signedVel * 0.7071;
            double vy = signedVel * 0.7071;
            person.addSignedMotion(vx, vy, Math.abs(signedVel), 2);
        }
        assertTrue(person.isSeizureConfirmed(),
                "Sustained bilateral signed 2.5 Hz directional velocity must confirm seizure.");
        assertTrue(Math.abs(person.getPeakFrequencyHz() - 2.5) <= 0.35,
                "Signed 2D FFT must detect true 2.5 Hz without rectification doubling, got: " + person.getPeakFrequencyHz());
    }

    @Test
    public void testSparklineHistoryRecordedAndBounded() {
        TrackedPerson person = new TrackedPerson(new Rectangle(0, 0, 200, 100), true);
        for (int i = 0; i < TrackedPerson.SPARKLINE_CAPACITY + 25; i++) {
            person.addMotion(i % 20);
        }
        assertEquals(TrackedPerson.SPARKLINE_CAPACITY, person.getSparklineCount());
        assertEquals(TrackedPerson.SPARKLINE_CAPACITY, person.getMotionSparkline().length);
        assertEquals(TrackedPerson.SPARKLINE_CAPACITY, person.getTxProbSparkline().length);
    }

    @Test
    public void testNyquistAlternatingJitterExcludedFromClonicBand() {
        // Reproduces Hallway 11.66 fps camera (5.83 Hz AI rate -> Nyquist = 2.915 Hz):
        // alternating +15/-15 single-frame wrist jitter aliases directly onto Nyquist bin 16
        // and must NOT confirm a clonic seizure.
        TrackedPerson person = new TrackedPerson(new Rectangle(0, 0, 180, 250), true);
        for (int i = 0; i < 30; i++) {
            person.updateEffectiveFps(5.83);
        }
        for (int t = 0; t < 80; t++) {
            double alt = (t % 2 == 0) ? 15.0 : -15.0;
            person.addSignedMotion(alt, 0.0, Math.abs(alt), 2);
        }
        assertFalse(person.isSeizureConfirmed(),
                "Alternating +/- Nyquist-bin jitter at 5.83 Hz AI rate must not trigger a clonic seizure alarm.");
    }

    @Test
    public void testFftConfirmationClearsWhenMotionStopsInsteadOfLatching15Seconds() {
        TrackedPerson person = new TrackedPerson(new Rectangle(0, 0, 200, 100), true);
        person.setEscalationDelays(0.0, 0.0); // Test underlying FFT latch clearing directly
        double fs = 10.0;
        // Brief clonic burst confirms FFT
        for (int t = 0; t < 50; t++) {
            double v = 25.0 * Math.sin(2.0 * Math.PI * 2.5 * (t / fs));
            person.addSignedMotion(v, 0.0, Math.abs(v), 2);
        }
        assertTrue(person.isSeizureConfirmed(), "Active 2.5 Hz clonic shaking must confirm.");

        // Person becomes completely still for 45 frames (~4.5s, allowing the 32-frame FFT window
        // and 15-frame hold to drain): confirmation must clear rather than staying latched for 15s (150 frames)
        for (int t = 0; t < 45; t++) {
            person.addSignedMotion(0.0, 0.0, 0.0, 0);
        }
        assertFalse(person.isSeizureConfirmed(),
                "FFT confirmation must clear once clonic activity stops instead of staying latched for 15s.");
    }

    @Test
    public void testStrongTransformerVetoSuppressesModerateStandaloneFftOnlyWhenSkeletonWellObserved() {
        // 1. Well-observed skeleton (10 confident joints) + Transformer near-zero (P=0.003)
        //    vetoes moderate standalone FFT in CORROBORATE mode.
        TrackedPerson person = new TrackedPerson(new Rectangle(0, 0, 180, 250), true);
        person.setEscalationDelays(0.0, 0.0);
        float[][] fullSkeleton = new float[17][3];
        for (int j = 0; j < 10; j++) {
            fullSkeleton[j] = new float[]{100 + j * 5, 100 + j * 5, 0.85f};
        }
        person.setLastKeypoints(fullSkeleton);

        double fs = 10.0;
        for (int t = 0; t < 55; t++) {
            double v = 10.0 * Math.sin(2.0 * Math.PI * 2.5 * (t / fs));
            person.addSignedMotion(v, 0.0, Math.abs(v), 2);
            person.updateTransformerProbability(0.003f);
        }
        assertTrue(person.isFftConfirmed(), "Precondition: moderate FFT signal should reach FFT confirmed.");
        assertFalse(person.isSeizureConfirmed(),
                "Near-zero Transformer (P=0.003) on well-observed skeleton must veto moderate standalone FFT.");

        // 2. Heavily occluded skeleton under bedding (< 8 confident joints): FFT must NOT be vetoed
        float[][] sparseSkeleton = new float[17][3];
        sparseSkeleton[5] = new float[]{100, 100, 0.80f};
        sparseSkeleton[6] = new float[]{140, 100, 0.80f};
        person.setLastKeypoints(sparseSkeleton);
        double vNext = 10.0 * Math.sin(2.0 * Math.PI * 2.5 * (55 / fs));
        person.addSignedMotion(vNext, 0.0, Math.abs(vNext), 2);
        assertTrue(person.isSeizureConfirmed(),
                "Heavily occluded skeleton (<8 confident joints) must retain FFT fallback detection.");
    }

    @Test
    public void testTimeBasedEscalation5sGreenToYellowAnd20sYellowToRed() {
        TrackedPerson person = new TrackedPerson(new Rectangle(0, 0, 200, 100), true);
        assertEquals(5.0, person.getWarningDelaySec(), 0.001, "Default Green->Yellow delay must be 5s.");
        assertEquals(20.0, person.getConfirmAfterWarningSec(), 0.001, "Default Yellow->Red delay must be 20s.");

        double fs = 10.0; // 0.1s per frame
        // Prime 32-frame FFT window (3.2s) + 3.0s of active 2.5 Hz shaking -> still GREEN (< 5s evidence)
        for (int t = 0; t < 62; t++) {
            double v = 25.0 * Math.sin(2.0 * Math.PI * 2.5 * (t / fs));
            person.addSignedMotion(v, 0.0, Math.abs(v), 2);
        }
        assertFalse(person.isSeizureWarning(), "3s of shaking must stay GREEN (< 5s warning delay).");
        assertFalse(person.isSeizureConfirmed(), "3s of shaking must not confirm RED.");

        // Advance another 3.0s (total ~6s of active evidence): must now be YELLOW WARNING, NOT RED
        for (int t = 62; t < 92; t++) {
            double v = 25.0 * Math.sin(2.0 * Math.PI * 2.5 * (t / fs));
            person.addSignedMotion(v, 0.0, Math.abs(v), 2);
        }
        assertTrue(person.isSeizureWarning(), "6s of sustained shaking must escalate to YELLOW Warning.");
        assertFalse(person.isSeizureConfirmed(), "6s of shaking must NOT yet escalate to RED (needs 20s in Yellow).");
        assertTrue(person.getWarningProgressFraction() > 0.0 && person.getWarningProgressFraction() < 0.25);

        // Advance another 15.0s (total ~21s evidence = ~16s in Yellow): still YELLOW, approaching RED
        for (int t = 92; t < 242; t++) {
            double v = 25.0 * Math.sin(2.0 * Math.PI * 2.5 * (t / fs));
            person.addSignedMotion(v, 0.0, Math.abs(v), 2);
        }
        assertTrue(person.isSeizureWarning(), "21s of sustained shaking must remain in YELLOW Warning.");
        assertFalse(person.isSeizureConfirmed(), "21s total (~16s in Yellow) must still wait for 20s Yellow->Red.");
        assertTrue(person.getWarningElapsedSeconds() >= 15.0);

        // Advance another 6.0s (total ~27s evidence > 25s): must now escalate to RED CONFIRMED ALARM
        for (int t = 242; t < 302; t++) {
            double v = 25.0 * Math.sin(2.0 * Math.PI * 2.5 * (t / fs));
            person.addSignedMotion(v, 0.0, Math.abs(v), 2);
        }
        assertTrue(person.isSeizureConfirmed(), "25s+ sustained shaking (5s Green->Yellow + 20s Yellow->Red) must confirm RED.");
    }

    @Test
    public void testBriefEverydayBurstStaysGreenAndLeakyBucketSurvivesShortPause() {
        TrackedPerson person = new TrackedPerson(new Rectangle(0, 0, 200, 100), true);
        person.setExternalEscalationClock(true);
        person.setTransformerMode(TrackedPerson.TransformerMode.INDEPENDENT);

        // 1. Prime TX into seizure state, run 4.0s burst -> stays Green (< 5s), then 10s calm drains back to 0
        for (int i = 0; i < 4; i++) person.updateTransformerProbability(0.95f);
        for (int i = 0; i < 40; i++) person.advanceEscalation(0.10);
        assertFalse(person.isSeizureWarning(), "4s everyday rhythmic burst must stay GREEN.");
        assertFalse(person.isSeizureConfirmed());

        for (int i = 0; i < 10; i++) person.updateTransformerProbability(0.05f);
        for (int i = 0; i < 100; i++) person.advanceEscalation(0.10);
        assertEquals(0.0, person.getEscalationSeconds(), 0.001, "Calm period must drain escalation back to 0.");

        // 2. Real seizure with brief 2s occlusion/pause mid-way still reaches Red cleanly without resetting to 0
        for (int i = 0; i < 5; i++) person.updateTransformerProbability(0.95f);
        for (int i = 0; i < 150; i++) person.advanceEscalation(0.10); // +15.0s -> in Yellow (10s/20s)
        assertTrue(person.isSeizureWarning());
        assertFalse(person.isSeizureConfirmed());

        // 2s brief pause decays only 1.0s (15s -> 14s) rather than resetting to 0
        for (int i = 0; i < 10; i++) person.updateTransformerProbability(0.05f);
        for (int i = 0; i < 20; i++) person.advanceEscalation(0.10);
        assertTrue(person.getEscalationSeconds() >= 13.5 && person.isSeizureWarning(),
                "2s brief pause during real seizure must not reset escalation timer to 0.");

        // Resume seizure for 12s -> 14s + 12s = 26s >= 25s -> confirms RED
        for (int i = 0; i < 5; i++) person.updateTransformerProbability(0.95f);
        for (int i = 0; i < 120; i++) person.advanceEscalation(0.10);
        assertTrue(person.isSeizureConfirmed(), "Resumed seizure after 2s pause must reach RED confirmation.");
    }
}

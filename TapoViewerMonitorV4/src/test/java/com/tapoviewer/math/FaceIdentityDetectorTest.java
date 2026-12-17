package com.tapoviewer.math;

import com.tapoviewer.math.FaceIdentityDetector.IdentityMatch;
import com.tapoviewer.math.FaceIdentityDetector.IdentityProfile;
import com.tapoviewer.math.FaceIdentityDetector.IdentityRole;
import com.tapoviewer.model.TrackedPerson;
import com.tapoviewer.ui.VideoPanel;
import org.bytedeco.opencv.opencv_core.Mat;
import org.bytedeco.opencv.opencv_core.Rect;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.File;
import java.lang.reflect.Field;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.bytedeco.opencv.global.opencv_imgcodecs.imread;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit and local-model tests for {@link FaceIdentityDetector} and sticky fail-safe
 * identity voting in {@link TrackedPerson} (GitHub Issue #15).
 */
public class FaceIdentityDetectorTest {

    private static float[] basisVector(int dim, int primaryAxis, float secondaryWeight, int secondaryAxis) {
        float[] v = new float[dim];
        v[primaryAxis] = 1.0f;
        if (secondaryAxis >= 0 && secondaryAxis != primaryAxis) {
            v[secondaryAxis] = secondaryWeight;
        }
        return FaceIdentityDetector.l2Normalize(v);
    }

    @Test
    public void testClassifyEmbeddingPrimaryFamilyAndFailSafeUnknown() {
        float[] ollieRef = basisVector(16, 0, 0.0f, -1);
        float[] dadRef   = basisVector(16, 1, 0.0f, -1);
        float[] samRef   = basisVector(16, 2, 0.0f, -1);

        List<IdentityProfile> profiles = List.of(
                new IdentityProfile("Ollie", IdentityRole.PRIMARY, ollieRef, List.of(ollieRef)),
                new IdentityProfile("Dad",   IdentityRole.FAMILY,  dadRef,   List.of(dadRef)),
                new IdentityProfile("Sam",   IdentityRole.FAMILY,  samRef,   List.of(samRef))
        );

        // 1. Clear Ollie match -> PRIMARY
        float[] ollieProbe = basisVector(16, 0, 0.3f, 2);
        IdentityMatch mOllie = FaceIdentityDetector.classifyEmbedding(ollieProbe, profiles);
        assertEquals("Ollie", mOllie.name());
        assertEquals(IdentityRole.PRIMARY, mOllie.role());
        assertTrue(mOllie.similarity() > 0.8f);

        // 2. Clear Sam match (far from Ollie) -> FAMILY
        float[] samProbe = basisVector(16, 2, 0.1f, 3);
        IdentityMatch mSam = FaceIdentityDetector.classifyEmbedding(samProbe, profiles);
        assertEquals("Sam", mSam.name());
        assertEquals(IdentityRole.FAMILY, mSam.role());

        // 3. Side-profile Dad match (0.30 similarity, 0.0 similarity to Ollie) -> FAMILY
        float[] dadProfileProbe = new float[16];
        dadProfileProbe[1] = 0.30f;
        dadProfileProbe[5] = (float) Math.sqrt(1.0 - 0.09);
        IdentityMatch mDad = FaceIdentityDetector.classifyEmbedding(dadProfileProbe, profiles);
        assertEquals("Dad", mDad.name());
        assertEquals(IdentityRole.FAMILY, mDad.role());

        // 4. Ambiguous sibling-like probe (close to BOTH Ollie and Sam) -> UNKNOWN (fail-safe!)
        float[] ambigProbe = new float[16];
        ambigProbe[0] = 0.45f;
        ambigProbe[2] = 0.48f;
        ambigProbe[6] = 0.75f;
        IdentityMatch mAmbig = FaceIdentityDetector.classifyEmbedding(
                FaceIdentityDetector.l2Normalize(ambigProbe), profiles);
        assertEquals(IdentityRole.UNKNOWN, mAmbig.role());
        assertNull(mAmbig.name());

        // 5. Unrelated stranger -> UNKNOWN (fail-safe!)
        float[] stranger = basisVector(16, 9, 0.0f, -1);
        assertEquals(IdentityRole.UNKNOWN, FaceIdentityDetector.classifyEmbedding(stranger, profiles).role());
    }

    @Test
    public void testStickyTrackIdentityVotingAndFailSafeSuppression() {
        TrackedPerson person = new TrackedPerson(new Rectangle(100, 100, 200, 300), true);
        person.setTransformerMode(TrackedPerson.TransformerMode.INDEPENDENT);
        person.setEscalationDelays(0.0, 0.0);

        // Initially UNKNOWN and check is immediately due
        assertEquals(IdentityRole.UNKNOWN, person.getIdentityRole());
        assertTrue(person.isIdentityCheckDue(1_000L));

        // 1st FAMILY vote alone does NOT lock yet (conservative 2-vote requirement)
        person.recordIdentityObservation(new IdentityMatch("Sam", IdentityRole.FAMILY, 0.44f, 0.28f), 1_000L);
        assertEquals(IdentityRole.UNKNOWN, person.getIdentityRole());
        assertFalse(person.isIdentityCheckDue(1_500L)); // within 1.5s interval
        assertTrue(person.isIdentityCheckDue(2_600L));  // past 1.5s interval

        // 2nd consistent FAMILY vote locks "Sam"
        person.recordIdentityObservation(new IdentityMatch("Sam", IdentityRole.FAMILY, 0.46f, 0.30f), 2_600L);
        assertEquals("Sam", person.getIdentityName());
        assertEquals(IdentityRole.FAMILY, person.getIdentityRole());

        // Subsequent UNKNOWN (e.g., head turned down) preserves sticky lock!
        person.recordIdentityObservation(IdentityMatch.UNKNOWN, 11_000L);
        assertEquals("Sam", person.getIdentityName());
        assertEquals(IdentityRole.FAMILY, person.getIdentityRole());

        // Trigger high TX seizure evidence on Sam
        for (int i = 0; i < 6; i++) person.updateTransformerProbability(0.95f);
        person.advanceEscalation(0.2);

        // In shared room with suppression ON -> suppressed (0 false alerts)
        person.updateIdentitySuppression(true, false);
        assertTrue(person.isIdentityAlertSuppressed());
        assertFalse(person.isSeizureWarning());
        assertFalse(person.isSeizureConfirmed());

        // In Ollie's Room (protectedPrimaryRoom=true) -> NEVER suppressed!
        person.updateIdentitySuppression(true, true);
        assertFalse(person.isIdentityAlertSuppressed());
        person.advanceEscalation(0.2);
        assertTrue(person.isSeizureConfirmed());

        // If PRIMARY (Ollie) is seen strongly, overrides FAMILY lock immediately & cannot revert to FAMILY
        person.recordIdentityObservation(new IdentityMatch("Ollie", IdentityRole.PRIMARY, 0.62f, 0.40f), 20_000L);
        assertEquals("Ollie", person.getIdentityName());
        assertEquals(IdentityRole.PRIMARY, person.getIdentityRole());
        person.recordIdentityObservation(new IdentityMatch("Sam", IdentityRole.FAMILY, 0.50f, 0.30f), 29_000L);
        assertEquals("Ollie", person.getIdentityName());
        assertEquals(IdentityRole.PRIMARY, person.getIdentityRole());
    }

    @Test
    public void testHeadCropProtectedRoomAndMissingBankFallback(@TempDir Path tempDir) {
        // Keypoint-guided head crop
        float[][] kpts = new float[17][3];
        kpts[0] = new float[]{300, 120, 0.9f}; // nose
        kpts[1] = new float[]{290, 110, 0.9f}; // left eye
        kpts[2] = new float[]{310, 110, 0.9f}; // right eye
        Rect guided = FaceIdentityDetector.computeHeadCrop(new Rectangle(220, 80, 160, 320), kpts, 1920, 1080);
        assertNotNull(guided);
        assertTrue(guided.width() >= 64 && guided.height() >= 64);

        // Fallback crop when no head keypoints visible
        Rect fallback = FaceIdentityDetector.computeHeadCrop(new Rectangle(220, 80, 160, 320), null, 1920, 1080);
        assertNotNull(fallback);
        assertTrue(fallback.width() >= 160);

        // Protected primary room detection
        List<IdentityProfile> profs = List.of(
                new IdentityProfile("Ollie", IdentityRole.PRIMARY, new float[]{1f}, List.of()));
        assertTrue(FaceIdentityDetector.isProtectedPrimaryRoom("Ollie's Room", profs));
        assertFalse(FaceIdentityDetector.isProtectedPrimaryRoom("Cinema Room", profs));
        assertFalse(FaceIdentityDetector.isProtectedPrimaryRoom("Hallway", profs));

        // Missing embeddings file degrades cleanly to standby (isReady=false)
        try (FaceIdentityDetector standby = new FaceIdentityDetector(tempDir.resolve("missing.json").toFile())) {
            assertFalse(standby.isReady());
            assertEquals(0, standby.getProfileCount());
        }
    }

    @Test
    public void testLiveJavaFaceRecognitionAndNameTagRendering() throws Exception {
        // 1. Verify top-left person name tag renders cleanly in BOTH normal and compact strip modes
        VideoPanel panel = new VideoPanel(null, null);
        try {
            Field frameField = VideoPanel.class.getDeclaredField("currentFrame");
            Field frameWField = VideoPanel.class.getDeclaredField("frameWidth");
            Field frameHField = VideoPanel.class.getDeclaredField("frameHeight");
            Field renderListField = VideoPanel.class.getDeclaredField("renderList");
            for (Field f : new Field[]{frameField, frameWField, frameHField, renderListField}) {
                f.setAccessible(true);
            }
            frameField.set(panel, new BufferedImage(640, 360, BufferedImage.TYPE_3BYTE_BGR));
            frameWField.set(panel, 1920);
            frameHField.set(panel, 1080);

            TrackedPerson ollie = new TrackedPerson(new Rectangle(200, 150, 260, 520), true);
            ollie.recordIdentityObservation(new IdentityMatch("Ollie", IdentityRole.PRIMARY, 0.72f, 0.50f), 1_000L);
            @SuppressWarnings("unchecked")
            CopyOnWriteArrayList<TrackedPerson> people = (CopyOnWriteArrayList<TrackedPerson>) renderListField.get(panel);
            people.add(ollie);

            BufferedImage canvas = new BufferedImage(640, 360, BufferedImage.TYPE_INT_ARGB);
            Graphics2D g2 = canvas.createGraphics();
            try {
                panel.setSize(640, 360);
                panel.setCompactOverlayMode(false);
                panel.paint(g2);
                assertTrue(panel.getToolTipText(null).contains("Ollie"));

                panel.setSize(280, 158);
                panel.setCompactOverlayMode(true);
                panel.paint(g2);
            } finally {
                g2.dispose();
            }
        } finally {
            panel.release();
        }

        // 2. If local enrolled household bank & Ollie Cinema photo exist, verify real end-to-end Java ArcFace match!
        File bankFile = new File(FaceIdentityDetector.DEFAULT_EMBEDDINGS_PATH);
        File samplePhoto = new File("TestVideos/Ollie/PHOTO-2026-12-15-10-47-20.jpg");
        if (bankFile.isFile() && samplePhoto.isFile()) {
            try (FaceIdentityDetector det = new FaceIdentityDetector(bankFile)) {
                assertTrue(det.isReady(), "FaceIdentityDetector should initialize cleanly when embeddings.json exists");
                assertTrue(det.getProfileCount() >= 1);
                Mat bgr = imread(samplePhoto.getAbsolutePath());
                try {
                    assertNotNull(bgr);
                    assertFalse(bgr.empty());
                    IdentityMatch match = det.identifyPersonInFrame(
                            bgr, new Rectangle(120, 120, 160, 180), null);
                    assertEquals("Ollie", match.name(),
                            "Java YuNet+ArcFace should recognize Ollie in Cinema Room snapshot");
                    assertEquals(IdentityRole.PRIMARY, match.role());
                    assertTrue(match.similarity() >= FaceIdentityDetector.PRIMARY_MIN_SIM);
                } finally {
                    if (bgr != null) bgr.release();
                }
            }
        }
    }
}

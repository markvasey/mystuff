package com.tapoviewer.camera;

import com.tapoviewer.camera.ClipRecorder.FinalizedClip;
import com.tapoviewer.camera.ClipRecorder.RecordingResult;
import org.bytedeco.javacv.FFmpegFrameGrabber;
import org.bytedeco.javacv.Frame;
import org.bytedeco.opencv.opencv_core.Mat;
import org.bytedeco.opencv.opencv_core.Scalar;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.bytedeco.opencv.global.opencv_core.CV_8UC3;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for {@link ClipRecorder}: MP4 encoding &amp; readback, auto-stop duration,
 * filename sanitization, default fallback naming, sidecar comment generation, and discard.
 */
public class ClipRecorderTest {

    @Test
    public void testDefaultBaseNameAndSanitization() {
        LocalDateTime ts = LocalDateTime.of(2026, 12, 14, 17, 25, 30);
        assertEquals("Ollie_s_Room_20261214_172530",
                ClipRecorder.defaultBaseName("Ollie's Room", ts));
        assertEquals("Hallway_20261214_172530",
                ClipRecorder.defaultBaseName("Hallway", ts));

        String fallback = "Hallway_20261214_172530";
        assertEquals(fallback, ClipRecorder.sanitizeFileBaseName("", fallback));
        assertEquals(fallback, ClipRecorder.sanitizeFileBaseName("   ", fallback));
        assertEquals(fallback, ClipRecorder.sanitizeFileBaseName(null, fallback));
        assertEquals("Desk_Typing_Test",
                ClipRecorder.sanitizeFileBaseName("Desk Typing Test.mp4", fallback));
        assertEquals("bad_path_name",
                ClipRecorder.sanitizeFileBaseName("../../bad:path?name", fallback));
    }

    @Test
    public void testEndToEndMp4RecordingAndReadback(@TempDir Path tempDir) throws Exception {
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<RecordingResult> resultRef = new AtomicReference<>();

        ClipRecorder recorder = new ClipRecorder(
                "Hallway", tempDir.toFile(), 10_000L, 320, 180, 15.0, res -> {
                    resultRef.set(res);
                    latch.countDown();
                });

        recorder.start();
        assertTrue(recorder.isRecording());

        long baseNs = System.nanoTime();
        for (int i = 0; i < 12; i++) {
            Mat frame = new Mat(180, 320, CV_8UC3, new Scalar(i * 20, 100, 200 - i * 10, 0));
            try {
                recorder.offerFrame(frame, baseNs + i * 66_666_667L);
            } finally {
                frame.release();
            }
        }

        recorder.stopAsync();
        assertTrue(latch.await(10, TimeUnit.SECONDS), "Recorder should finalize cleanly within timeout.");

        RecordingResult result = resultRef.get();
        assertNotNull(result);
        assertTrue(result.isSuccess(), "Recording should succeed, error=" + result.errorMessage());
        assertFalse(result.stoppedByShutdown());
        assertEquals(12, result.framesRecorded());
        assertTrue(result.mp4File().exists() && result.mp4File().length() > 1000,
                "Recorded MP4 file should exist and be non-empty.");

        // Verify JavaCV FFmpegFrameGrabber can decode the saved MP4 cleanly
        int decodedFrames = 0;
        try (FFmpegFrameGrabber grabber = new FFmpegFrameGrabber(result.mp4File())) {
            grabber.start();
            assertEquals(320, grabber.getImageWidth());
            assertEquals(180, grabber.getImageHeight());
            Frame f;
            while ((f = grabber.grabImage()) != null) {
                decodedFrames++;
            }
            grabber.stop();
        }
        assertTrue(decodedFrames >= 10, "Expected at least 10 decodable frames, got: " + decodedFrames);
    }

    @Test
    public void testAutoStopAtMaxDuration(@TempDir Path tempDir) throws Exception {
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<RecordingResult> resultRef = new AtomicReference<>();

        ClipRecorder recorder = new ClipRecorder(
                "Cinema Room", tempDir.toFile(), 600L, 160, 120, 15.0, res -> {
                    resultRef.set(res);
                    latch.countDown();
                });

        recorder.start();
        long startMs = System.currentTimeMillis();
        long baseNs = System.nanoTime();
        int i = 0;
        while (System.currentTimeMillis() - startMs < 900L && recorder.isRecording()) {
            Mat frame = new Mat(120, 160, CV_8UC3, new Scalar(40, 80, 120, 0));
            try {
                recorder.offerFrame(frame, baseNs + i * 66_000_000L);
            } finally {
                frame.release();
            }
            i++;
            Thread.sleep(50);
        }

        assertTrue(latch.await(5, TimeUnit.SECONDS), "Recorder should auto-stop after maxDurationMs.");
        assertFalse(recorder.isRecording());
        RecordingResult result = resultRef.get();
        assertNotNull(result);
        assertTrue(result.isSuccess(), "Auto-stopped clip should be valid, error=" + result.errorMessage());
        assertTrue(result.framesRecorded() >= 3);
    }

    @Test
    public void testFinalizeRecordingRenameSidecarAndDiscard(@TempDir Path tempDir) throws Exception {
        File defaultMp4 = new File(tempDir.toFile(), "Hallway_20261214_172530.mp4");
        Files.writeString(defaultMp4.toPath(), "dummy-mp4-bytes", StandardCharsets.UTF_8);

        RecordingResult res = new RecordingResult(
                defaultMp4, "Hallway",
                LocalDateTime.of(2026, 12, 14, 17, 25, 30),
                30.0, 450, false, null);

        // Blank filename keeps default name; non-blank comment creates .txt sidecar
        FinalizedClip keptDefault = ClipRecorder.finalizeRecording(res, "   ", "Typing at desk - normal");
        assertEquals("Hallway_20261214_172530.mp4", keptDefault.mp4File().getName());
        assertNotNull(keptDefault.commentFile());
        assertEquals("Hallway_20261214_172530.txt", keptDefault.commentFile().getName());
        String noteText = Files.readString(keptDefault.commentFile().toPath(), StandardCharsets.UTF_8);
        assertTrue(noteText.contains("Camera: Hallway"));
        assertTrue(noteText.contains("Typing at desk - normal"));

        // Custom rename + blank comment -> moves mp4, no new .txt sidecar
        FinalizedClip renamed = ClipRecorder.finalizeRecording(res, "Desk_False_Positive.mp4", "");
        assertEquals("Desk_False_Positive.mp4", renamed.mp4File().getName());
        assertTrue(renamed.mp4File().exists());
        assertFalse(defaultMp4.exists());
        assertNull(renamed.commentFile());

        // Discard deletes the file cleanly
        assertTrue(ClipRecorder.discardRecording(renamed.mp4File()));
        assertFalse(renamed.mp4File().exists());
    }

    @Test
    public void testBurstyRtspFrameTimestampsNeverTriggerNonMonotonicDts(@TempDir Path tempDir) throws Exception {
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<RecordingResult> resultRef = new AtomicReference<>();

        // Mirror live RTSP conditions: fractional FPS (14.8) + frames bursting 1-5ms apart
        ClipRecorder recorder = new ClipRecorder(
                "Ollie's Room", tempDir.toFile(), 10_000L, 320, 180, 14.8, res -> {
                    resultRef.set(res);
                    latch.countDown();
                });

        recorder.start();
        long baseNs = System.nanoTime();
        long[] burstOffsetsMs = {0, 2, 4, 5, 180, 182, 183, 184, 300, 301, 301, 500, 505, 510, 700};
        for (int i = 0; i < burstOffsetsMs.length; i++) {
            Mat frame = new Mat(180, 320, CV_8UC3, new Scalar(i * 15, 60, 180, 0));
            try {
                recorder.offerFrame(frame, baseNs + burstOffsetsMs[i] * 1_000_000L);
            } finally {
                frame.release();
            }
        }

        recorder.stopAsync();
        assertTrue(latch.await(10, TimeUnit.SECONDS), "Bursty recording should finish cleanly.");
        RecordingResult result = resultRef.get();
        assertNotNull(result);
        assertTrue(result.isSuccess(), "Bursty RTSP timestamps must not fail DTS muxing, error=" + result.errorMessage());
        assertEquals(burstOffsetsMs.length, result.framesRecorded());
    }
}

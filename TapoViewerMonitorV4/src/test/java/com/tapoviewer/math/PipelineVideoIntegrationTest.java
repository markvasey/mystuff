package com.tapoviewer.math;

import com.tapoviewer.camera.ClipRecorder;
import com.tapoviewer.math.YoloPoseDetector.PoseDetection;
import com.tapoviewer.model.TrackedPerson;
import org.bytedeco.javacv.FFmpegFrameGrabber;
import org.bytedeco.javacv.Frame;
import org.bytedeco.javacv.OpenCVFrameConverter;
import org.bytedeco.opencv.opencv_core.Mat;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.awt.Rectangle;
import java.awt.geom.Rectangle2D;
import java.io.File;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * End-to-end sample-video integration tests + math/pipeline edge-case tests
 * covering {@link YoloPoseDetector}, {@link TrackingPipeline}, {@link SeizureDetector},
 * {@link TrackedPerson}, and {@link ClipRecorder} together.
 */
public class PipelineVideoIntegrationTest {

    @Test
    public void testEndToEndSampleVideoNonSeizureAndClipRecording(@TempDir Path tempDir) throws Exception {
        File sampleVideo = new File("TestVideos/Evaluation_NonSeizures/Cinema_Room_20261214_173444.mp4");
        if (!sampleVideo.isFile()) {
            return; // Skip gracefully if TestVideos not checked out
        }
        org.bytedeco.ffmpeg.global.avutil.av_log_set_level(org.bytedeco.ffmpeg.global.avutil.AV_LOG_ERROR);

        try (YoloPoseDetector yolo = new YoloPoseDetector();
             SeizureDetector seizureDetector = new SeizureDetector()) {

            TrackingPipeline pipeline = new TrackingPipeline(true);
            pipeline.setUseCudaMotion(false);
            pipeline.setTransformerMode(TrackedPerson.TransformerMode.CORROBORATE);

            java.util.concurrent.atomic.AtomicReference<ClipRecorder.RecordingResult> recRes =
                    new java.util.concurrent.atomic.AtomicReference<>();
            ClipRecorder recorder = new ClipRecorder("Cinema Room", tempDir.toFile(), 10_000L,
                    1920, 1080, 15.0, recRes::set);
            recorder.start();

            int framesProcessed = 0;
            int framesWithPeople = 0;
            int falseSeizureFrames = 0;

            OpenCVFrameConverter.ToMat toMat = new OpenCVFrameConverter.ToMat();
            try (FFmpegFrameGrabber grabber = new FFmpegFrameGrabber(sampleVideo)) {
                grabber.start();
                long tsNs = 1_000_000_000L;
                for (int i = 0; i < 45; i++) {
                    Frame frame = grabber.grabImage();
                    if (frame == null) break;
                    Mat mat = toMat.convert(frame);
                    if (mat == null || mat.empty()) continue;

                    recorder.offerFrame(mat, tsNs);
                    if (i % 2 == 0) {
                        List<PoseDetection> dets = yolo.detect(mat, 0.55f, 0.45f);
                        List<TrackedPerson> people = pipeline.processFrame(mat, dets, seizureDetector, tsNs);
                        framesProcessed++;
                        if (!people.isEmpty()) framesWithPeople++;
                        for (TrackedPerson p : people) {
                            if (p.isSeizureConfirmed()) falseSeizureFrames++;
                        }
                    }
                    tsNs += 66_666_667L;
                }
            } finally {
                recorder.stopAndAwait(false, 5_000L);
                ClipRecorder.RecordingResult res = recRes.get();
                assertNotNull(res);
                assertTrue(res.isSuccess(), "Expected clean recording, error=" + res.errorMessage());
                assertTrue(res.framesRecorded() > 0);
                assertTrue(res.mp4File().isFile() && res.mp4File().length() > 1000);
                pipeline.reset();
            }

            assertTrue(framesProcessed >= 15, "Should process at least 15 AI frames.");
            assertTrue(framesWithPeople > 0, "Cinema Room sample clip should detect people.");
            assertEquals(0, falseSeizureFrames, "Calm Cinema Room sample clip must not trigger false seizure alerts.");
        }
    }

    @Test
    public void testYoloAndSeizureDetectorDefensiveEdgeCases() {
        try (YoloPoseDetector yolo = new YoloPoseDetector();
             SeizureDetector sd = new SeizureDetector()) {

            // Empty Mat returns empty detection list safely
            Mat empty = new Mat();
            try {
                assertTrue(yolo.detect(empty, 0.5f, 0.45f).isEmpty());
            } finally {
                empty.release();
            }

            // Invalid Transformer window shapes return -1.0f cleanly
            assertEquals(-1.0f, sd.predictProbability(null));
            assertEquals(-1.0f, sd.predictProbability(new float[10][sd.getExpectedFeatureDim()]));
            assertEquals(-1.0f, sd.predictProbability(new float[SeizureDetector.SEQ_LEN][5]));
            assertFalse(sd.predict(null));
        }
    }

    @Test
    public void testTrackingPipelineRoiExclusionOcclusionAndReset() {
        TrackingPipeline tp = new TrackingPipeline(true);
        tp.setUseCudaMotion(false);
        tp.setMonitoringRoi(new Rectangle2D.Double(0.0, 0.0, 0.8, 1.0));
        tp.addExclusionZone(new Rectangle2D.Double(0.0, 0.0, 0.2, 0.2));
        assertEquals(1, tp.getExclusionZones().size());
        assertNotNull(tp.getMonitoringRoi());

        Mat frame = new Mat(360, 640, org.bytedeco.opencv.global.opencv_core.CV_8UC3,
                new org.bytedeco.opencv.opencv_core.Scalar(80, 90, 100, 0));
        try {
            // Person inside ROI and outside exclusion zone
            float[][] kpts = new float[17][3];
            for (int k = 0; k < 17; k++) {
                kpts[k] = new float[]{320f + (k % 3) * 15f, 120f + k * 8f, 0.9f};
            }
            PoseDetection validDet = new PoseDetection(new Rectangle(260, 100, 120, 200), 0.92f, kpts);
            // Person inside exclusion zone (filtered out)
            PoseDetection excludedDet = new PoseDetection(new Rectangle(10, 10, 40, 40), 0.90f, kpts);
            // Person outside Monitoring ROI (filtered out)
            PoseDetection outsideRoiDet = new PoseDetection(new Rectangle(560, 100, 60, 180), 0.90f, kpts);

            long ts = 1_000_000_000L;
            List<TrackedPerson> people = tp.processFrame(frame, List.of(validDet, excludedDet, outsideRoiDet), null, ts);
            assertEquals(1, people.size(), "Only the person inside ROI and outside dead-zone should be tracked.");

            // Simulate 3 occluded frames (empty detections) -> track retained via occlusion carry-forward
            for (int i = 1; i <= 3; i++) {
                ts += 100_000_000L;
                people = tp.processFrame(frame, List.of(), null, ts);
                assertEquals(1, people.size(), "Track should be retained during short occlusion.");
                assertFalse(people.get(0).isDetectedInCurrentFrame());
            }

            // Simulate >15 occluded frames -> track expires and is cleaned up
            for (int i = 0; i < 16; i++) {
                ts += 100_000_000L;
                people = tp.processFrame(frame, List.of(), null, ts);
            }
            assertTrue(people.isEmpty(), "Track should expire after 15 missed frames.");

            tp.clearExclusionZones();
            assertTrue(tp.getExclusionZones().isEmpty());
            tp.reset();
            assertTrue(tp.getTrackedPeople().isEmpty());
        } finally {
            frame.release();
        }
    }
}

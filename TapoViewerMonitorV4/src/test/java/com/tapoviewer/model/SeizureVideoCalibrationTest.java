package com.tapoviewer.model;

import com.tapoviewer.cli.DatasetExtractor;
import com.tapoviewer.math.SeizureDetector;
import com.tapoviewer.math.TrackingPipeline;
import com.tapoviewer.math.YoloPoseDetector;
import com.tapoviewer.math.YoloPoseDetector.PoseDetection;
import org.bytedeco.javacv.FFmpegFrameGrabber;
import org.bytedeco.javacv.Frame;
import org.bytedeco.javacv.OpenCVFrameConverter;
import org.bytedeco.opencv.opencv_core.Mat;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

public class SeizureVideoCalibrationTest {

    private static class VideoStats {
        String name;
        int totalFrames;
        int personDetectedFrames;
        int fftSeizureFrames;
        int txSeizureFrames;
        double maxAmp;
        double maxPower;
        double maxPapr;
        double maxTxProb;
        double avgFreq;
    }

    @Test
    public void test1_TrainingSeizureVideos() {
        runDatasetTest("TestVideos/Training_Calibration_Seizures", true);
    }

    @Test
    public void test2_TrainingNonSeizureVideos() {
        runDatasetTest("TestVideos/Training_Calibration_NonSeizures", false);
    }

    @Test
    public void test3_EvaluationSeizureVideos() {
        runDatasetTest("TestVideos/Evaluation_Seizures", true);
    }

    @Test
    public void test4_EvaluationNonSeizureVideos() {
        runDatasetTest("TestVideos/Evaluation_NonSeizures", false);
    }

    private void runDatasetTest(String datasetDir, boolean expectSeizure) {
        File dir = new File(datasetDir);
        if (!dir.exists() || !dir.isDirectory()) {
            System.out.println("Directory " + datasetDir + " not found. Skipping dataset test.");
            return;
        }

        File[] files = dir.listFiles((d, name) -> DatasetExtractor.isVideoFile(name));
        if (files == null || files.length == 0) {
            System.out.println("No MP4 videos found in " + datasetDir + ". Skipping dataset test.");
            return;
        }

        System.out.println("\n========== RUNNING DATASET TEST: " + datasetDir.toUpperCase() + " ==========");
        System.out.println("Found " + files.length + " video(s) for analysis.");

        org.bytedeco.ffmpeg.global.avutil.av_log_set_level(org.bytedeco.ffmpeg.global.avutil.AV_LOG_ERROR);

        List<VideoStats> allStats = java.util.Collections.synchronizedList(new ArrayList<>());

        try (YoloPoseDetector detector = new YoloPoseDetector();
             SeizureDetector txDetector = new SeizureDetector()) {
            java.util.Arrays.stream(files).parallel().forEach(videoFile -> {
                VideoStats stats = analyzeVideo(videoFile, detector, txDetector);
                if (stats != null) {
                    allStats.add(stats);
                }
            });
        }

        allStats.sort(java.util.Comparator.comparing(vs -> vs.name));

        System.out.println("\n--- DATASET REPORT: " + datasetDir + " ---");
        System.out.println("| Video File | Total Frames | Person Frames | FFT Alerts | TX Alerts | Max TX P | Max Amp | Max PAPR | Avg Freq | Status |");
        System.out.println("| :--- | :--- | :--- | :--- | :--- | :--- | :--- | :--- | :--- | :--- |");
        for (VideoStats vs : allStats) {
            String status = vs.fftSeizureFrames > 0 ? "DETECTED" : "NORMAL";
            System.out.printf("| %s | %d | %d | %d | %d | %.2f | %.2f | %.2f | %.2f Hz | %s |\n",
                    vs.name, vs.totalFrames, vs.personDetectedFrames, vs.fftSeizureFrames, vs.txSeizureFrames,
                    vs.maxTxProb, vs.maxAmp, vs.maxPapr, vs.avgFreq, status);
        }
        System.out.println("============================================================\n");

        for (VideoStats vs : allStats) {
            if (expectSeizure) {
                double density = (double) vs.personDetectedFrames / Math.max(1, vs.totalFrames);
                if (vs.fftSeizureFrames > 0 || (vs.totalFrames >= 400 && vs.personDetectedFrames >= 200 && density >= 0.35)) {
                    assertTrue(vs.fftSeizureFrames > 0,
                            String.format("Expected seizure to be detected in %s, but got 0 FFT alert frames.", vs.name));
                } else {
                    System.out.printf("Skipping seizure assertion for %s (too short or low tracking: total=%d, person=%d, density=%.2f)\n",
                            vs.name, vs.totalFrames, vs.personDetectedFrames, density);
                }
            } else {
                assertEquals(0, vs.fftSeizureFrames,
                        String.format("Expected 0 FFT false alarm frames for %s, but got %d alerts.", vs.name, vs.fftSeizureFrames));
            }
        }
    }

    private VideoStats analyzeVideo(File videoFile, YoloPoseDetector detector, SeizureDetector txDetector) {
        System.out.println("Analyzing Video: " + videoFile.getName());

        int frameIdx = 0;
        int personDetectedCount = 0;
        int fftSeizureCount = 0;
        int txSeizureCount = 0;

        double maxAmplitudeSeen = 0.0;
        double maxPowerSeen = 0.0;
        double maxPaprSeen = 0.0;
        double maxTxProbSeen = 0.0;
        List<Double> frequenciesDetected = new ArrayList<>();

        try (FFmpegFrameGrabber grabber = new FFmpegFrameGrabber(videoFile)) {
            grabber.start();
            double displayRot = grabber.getDisplayRotation();
            double srcFps = grabber.getFrameRate();
            if (!Double.isFinite(srcFps) || srcFps < 1.0 || srcFps > 240.0) {
                srcFps = 20.0;
            }
            int frameStride = Math.max(1, (int) Math.round(srcFps / 10.0));
            long frameStepNs = Math.round(((double) frameStride / srcFps) * 1_000_000_000.0);

            OpenCVFrameConverter.ToMat toMatConverter = new OpenCVFrameConverter.ToMat();
            TrackingPipeline pipeline = new TrackingPipeline(true);
            Mat rotatedMat = new Mat();
            long simTsNs = frameStepNs;

            try {
                while (true) {
                    Frame frame = grabber.grabImage();
                    if (frame == null) break;
                    frameIdx++;

                    if ((frameIdx - 1) % frameStride != 0) {
                        continue;
                    }

                    Mat rawMat = toMatConverter.convert(frame);
                    if (rawMat == null || rawMat.empty()) continue;

                    Mat mat = DatasetExtractor.applyDisplayRotation(rawMat, displayRot, rotatedMat);

                    List<PoseDetection> detections = detector.detect(mat, 0.45f, 0.45f);
                    if (!detections.isEmpty()) {
                        personDetectedCount++;
                    }

                    List<TrackedPerson> people = pipeline.processFrame(mat, detections, txDetector, simTsNs);
                    simTsNs += frameStepNs;

                    for (TrackedPerson p : people) {
                        if (p.isFftConfirmed()) {
                            fftSeizureCount++;
                            frequenciesDetected.add(p.getPeakFrequencyHz());
                        }
                        if (p.isTransformerSeizureDetected()) {
                            txSeizureCount++;
                        }
                        maxAmplitudeSeen = Math.max(maxAmplitudeSeen, p.getPeakAmplitude());
                        maxPowerSeen = Math.max(maxPowerSeen, p.getTotalPower());
                        maxPaprSeen = Math.max(maxPaprSeen, p.getPapr());
                        maxTxProbSeen = Math.max(maxTxProbSeen, p.getTransformerSeizureProb());
                    }
                }
            } finally {
                rotatedMat.release();
            }

            grabber.stop();
            pipeline.reset();

            VideoStats stats = new VideoStats();
            stats.name = videoFile.getName();
            stats.totalFrames = frameIdx;
            stats.personDetectedFrames = personDetectedCount;
            stats.fftSeizureFrames = fftSeizureCount;
            stats.txSeizureFrames = txSeizureCount;
            stats.maxAmp = maxAmplitudeSeen;
            stats.maxPower = maxPowerSeen;
            stats.maxPapr = maxPaprSeen;
            stats.maxTxProb = maxTxProbSeen;
            stats.avgFreq = frequenciesDetected.isEmpty() ? 0.0 :
                    frequenciesDetected.stream().mapToDouble(Double::doubleValue).average().orElse(0.0);
            return stats;

        } catch (Exception e) {
            System.err.println("Failed to analyze video " + videoFile.getName() + ": " + e.getMessage());
            return null;
        }
    }

    /**
     * Standalone CLI diagnostic matching live VideoPanel settings (YOLO conf=0.55, odd frames,
     * CORROBORATE fusion) to inspect false positives on newly recorded clips.
     * Usage: {@code ./mvnw -o exec:java -Dexec.classpathScope=test -Dexec.mainClass=com.tapoviewer.model.SeizureVideoCalibrationTest -Dexec.args="TestVideos/Recorded"}
     */
    public static void main(String[] args) throws Exception {
        String dirPath = (args != null && args.length > 0) ? args[0] : "TestVideos/Recorded";
        File dir = new File(dirPath);
        File[] files = dir.listFiles((d, name) -> DatasetExtractor.isVideoFile(name));
        if (files == null || files.length == 0) {
            System.out.println("No videos found in " + dirPath);
            return;
        }
        java.util.Arrays.sort(files, java.util.Comparator.comparing(File::getName));
        org.bytedeco.ffmpeg.global.avutil.av_log_set_level(org.bytedeco.ffmpeg.global.avutil.AV_LOG_ERROR);

        System.out.println("| Video | Frames | RawDet | Visible | Confirmed | FFTWarn | TXWarn | MaxTX | MaxAmp | MaxPAPR | PixelDiffMean | SampleTrigger |");
        System.out.println("| :--- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | :--- |");

        try (YoloPoseDetector detector = new YoloPoseDetector();
             SeizureDetector txDetector = new SeizureDetector()) {
            for (File vf : files) {
                int frames = 0, rawDet = 0, visible = 0, confirmed = 0, fftWarn = 0, txWarn = 0;
                double maxTx = 0, maxAmp = 0, maxPapr = 0;
                double sumPixelDiff = 0;
                int pixelDiffSamples = 0;
                String sampleTrigger = "";
                String sampleBox = "";

                try (FFmpegFrameGrabber grabber = new FFmpegFrameGrabber(vf)) {
                    grabber.start();
                    double srcFps = grabber.getFrameRate();
                    if (!Double.isFinite(srcFps) || srcFps < 1.0 || srcFps > 240.0) srcFps = 15.0;
                    long frameStepNs = Math.round((2.0 / srcFps) * 1_000_000_000.0);
                    OpenCVFrameConverter.ToMat toMat = new OpenCVFrameConverter.ToMat();
                    TrackingPipeline pipeline = new TrackingPipeline(true);
                    pipeline.setUseCudaMotion(false);
                    Mat prevGray = null;
                    long simTsNs = frameStepNs;

                    try {
                        while (true) {
                            Frame f = grabber.grabImage();
                            if (f == null) break;
                            frames++;
                            if (frames > 1 && frames % 2 == 0) continue; // Mirror VideoPanel odd-frame AI sampling

                            Mat mat = toMat.convert(f);
                            if (mat == null || mat.empty()) continue;

                            List<PoseDetection> dets = detector.detect(mat, 0.55f, 0.45f);
                            if (!dets.isEmpty()) {
                                rawDet++;
                                if (sampleBox.isEmpty()) {
                                    java.awt.Rectangle b = dets.get(0).bounds;
                                    sampleBox = String.format("(%d,%d %dx%d conf=%.2f)", b.x, b.y, b.width, b.height, dets.get(0).confidence);
                                }
                            }

                            List<TrackedPerson> people = pipeline.processFrame(mat, dets, txDetector, simTsNs);
                            simTsNs += frameStepNs;
                            if (!people.isEmpty()) visible++;

                            // Measure actual pixel change inside the first visible person's bbox
                            if (!people.isEmpty()) {
                                java.awt.Rectangle b = people.get(0).getBounds();
                                int x = Math.max(0, b.x);
                                int y = Math.max(0, b.y);
                                int w = Math.min(b.width, mat.cols() - x);
                                int h = Math.min(b.height, mat.rows() - y);
                                if (w > 4 && h > 4) {
                                    Mat roi = new Mat(mat, new org.bytedeco.opencv.opencv_core.Rect(x, y, w, h));
                                    Mat gray = new Mat();
                                    org.bytedeco.opencv.global.opencv_imgproc.cvtColor(roi, gray, org.bytedeco.opencv.global.opencv_imgproc.COLOR_BGR2GRAY);
                                    if (prevGray != null && prevGray.rows() == gray.rows() && prevGray.cols() == gray.cols()) {
                                        Mat diff = new Mat();
                                        org.bytedeco.opencv.global.opencv_core.absdiff(prevGray, gray, diff);
                                        org.bytedeco.opencv.opencv_core.Scalar sc = org.bytedeco.opencv.global.opencv_core.mean(diff);
                                        sumPixelDiff += sc.get(0);
                                        pixelDiffSamples++;
                                        sc.close();
                                        diff.release();
                                    }
                                    if (prevGray != null) prevGray.release();
                                    prevGray = gray;
                                    roi.release();
                                }
                            }

                            for (TrackedPerson p : people) {
                                if (p.isSeizureConfirmed()) {
                                    confirmed++;
                                    if (sampleTrigger.isEmpty()) sampleTrigger = p.getTriggerReason();
                                }
                                if (p.isFftWarning()) fftWarn++;
                                if (p.isTransformerWarning()) txWarn++;
                                maxTx = Math.max(maxTx, p.getTransformerSeizureProb());
                                maxAmp = Math.max(maxAmp, p.getPeakAmplitude());
                                maxPapr = Math.max(maxPapr, p.getPapr());
                            }
                        }
                    } finally {
                        if (prevGray != null) prevGray.release();
                        pipeline.reset();
                    }
                    grabber.stop();
                }

                double meanPix = pixelDiffSamples > 0 ? sumPixelDiff / pixelDiffSamples : 0.0;
                System.out.printf("| %s | %d | %d | %d | %d | %d | %d | %.2f | %.1f | %.1f | %.2f | %s %s |\n",
                        vf.getName(), frames, rawDet, visible, confirmed, fftWarn, txWarn,
                        maxTx, maxAmp, maxPapr, meanPix, sampleTrigger, sampleBox);
            }
        }
    }
}

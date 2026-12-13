package com.tapoviewer.cli;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.tapoviewer.math.TrackingPipeline;
import com.tapoviewer.math.YoloPoseDetector;
import com.tapoviewer.math.YoloPoseDetector.PoseDetection;
import org.bytedeco.javacv.FFmpegFrameGrabber;
import org.bytedeco.javacv.Frame;
import org.bytedeco.javacv.OpenCVFrameConverter;
import org.bytedeco.opencv.opencv_core.Mat;

import java.awt.Rectangle;
import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.bytedeco.opencv.global.opencv_core.ROTATE_180;
import static org.bytedeco.opencv.global.opencv_core.ROTATE_90_CLOCKWISE;
import static org.bytedeco.opencv.global.opencv_core.ROTATE_90_COUNTERCLOCKWISE;
import static org.bytedeco.opencv.global.opencv_core.rotate;

/**
 * CLI tool to extract normalised skeletal coordinate sequences from training
 * and evaluation video directories into structured JSON files for PyTorch training.
 *
 * <p>Features:</p>
 * <ul>
 *   <li>Supports {@code .mp4}, {@code .mov}, {@code .mkv}, and {@code .avi} containers.</li>
 *   <li>Automatically corrects portrait phone rotation metadata via {@code grabber.getDisplayRotation()}.</li>
 *   <li>Adaptively subsamples source video to ~10 fps (e.g., stride 2 for 20 fps, stride 3 for 30 fps)
 *       so extracted 32-frame windows match the live 3.2-second runtime window.</li>
 *   <li>Skips videos that already have an extracted {@code .json} unless {@code --force} is passed.</li>
 * </ul>
 */
public class DatasetExtractor {

    public static class FrameFeatures {
        public int frameIdx;
        public float[] features; // 17 joints * 3 (x, y, conf) = 51 values

        public FrameFeatures() {}
        public FrameFeatures(int frameIdx, float[] features) {
            this.frameIdx = frameIdx;
            this.features = features;
        }
    }

    public static class VideoDataset {
        public String filename;
        public int label; // 1 for Seizure, 0 for Non-Seizure
        public int width;
        public int height;
        public double fps;
        public double effectiveFps;
        public int totalFrames;
        public List<FrameFeatures> sequence = new ArrayList<>();
    }

    public static boolean isVideoFile(String name) {
        String lower = name.toLowerCase();
        return lower.endsWith(".mp4") || lower.endsWith(".mov")
                || lower.endsWith(".mkv") || lower.endsWith(".avi");
    }

    /**
     * Rotates {@code src} into {@code dst} according to FFmpeg's {@code displayRotation}
     * angle (degrees). Returns {@code dst} if rotated, or {@code src} if no rotation is needed.
     */
    public static Mat applyDisplayRotation(Mat src, double displayRotationDeg, Mat dst) {
        int deg = (int) Math.round(displayRotationDeg);
        // FFmpeg av_display_rotation_get returns the counter-clockwise angle needed to display upright:
        //   -90 (or 270) -> rotate 90° clockwise
        //    90 (or -270) -> rotate 90° counter-clockwise
        //   180 (or -180) -> rotate 180°
        int norm = ((deg % 360) + 360) % 360;
        if (norm == 270) {
            rotate(src, dst, ROTATE_90_CLOCKWISE);
            return dst;
        } else if (norm == 90) {
            rotate(src, dst, ROTATE_90_COUNTERCLOCKWISE);
            return dst;
        } else if (norm == 180) {
            rotate(src, dst, ROTATE_180);
            return dst;
        }
        return src;
    }

    public static void main(String[] args) {
        if (args.length < 2) {
            System.out.println("Usage: java com.tapoviewer.cli.DatasetExtractor <dataset_dir> <label (0 or 1)> [--force]");
            return;
        }

        String datasetDirPath = args[0];
        int label = Integer.parseInt(args[1]);
        boolean force = args.length >= 3 && "--force".equalsIgnoreCase(args[2]);

        File datasetDir = new File(datasetDirPath);
        if (!datasetDir.exists() || !datasetDir.isDirectory()) {
            System.err.println("Error: Directory not found: " + datasetDirPath);
            System.exit(1);
        }

        File[] videoFiles = datasetDir.listFiles((dir, name) -> isVideoFile(name));
        if (videoFiles == null || videoFiles.length == 0) {
            System.out.println("No video files found in " + datasetDirPath);
            return;
        }
        Arrays.sort(videoFiles);

        System.out.println("Starting skeletal extraction on directory: " + datasetDir.getAbsolutePath());
        System.out.println("Found " + videoFiles.length + " video(s). Target Label: " + label + " | force=" + force);

        org.bytedeco.ffmpeg.global.avutil.av_log_set_level(org.bytedeco.ffmpeg.global.avutil.AV_LOG_ERROR);

        try (YoloPoseDetector detector = new YoloPoseDetector()) {
            ObjectMapper mapper = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);

            for (File videoFile : videoFiles) {
                String baseName = videoFile.getName().substring(0, videoFile.getName().lastIndexOf('.'));
                File outputFile = new File(videoFile.getParent(), baseName + ".json");
                if (!force && outputFile.exists() && outputFile.length() > 100) {
                    System.out.println("Skipping (already extracted): " + videoFile.getName());
                    continue;
                }

                System.out.println("\nProcessing: " + videoFile.getName());
                long startTime = System.currentTimeMillis();

                VideoDataset dataset = extractVideoSkeletalSequence(videoFile, detector, label);

                if (dataset != null && !dataset.sequence.isEmpty()) {
                    mapper.writeValue(outputFile, dataset);
                    long duration = System.currentTimeMillis() - startTime;
                    System.out.printf("Saved %s (%d ms, %d frames @ %.1f eff-fps, %dx%d)%n",
                            outputFile.getName(), duration, dataset.sequence.size(),
                            dataset.effectiveFps, dataset.width, dataset.height);
                } else {
                    System.err.println("Warning: Extraction yielded empty sequence for: " + videoFile.getName());
                }
            }
            System.out.println("\nExtraction completed successfully!");

        } catch (Exception e) {
            System.err.println("Error running skeletal extraction: " + e.getMessage());
            e.printStackTrace();
        }
    }

    private static VideoDataset extractVideoSkeletalSequence(File videoFile, YoloPoseDetector detector, int label) {
        VideoDataset dataset = new VideoDataset();
        dataset.filename = videoFile.getName();
        dataset.label = label;

        try (FFmpegFrameGrabber grabber = new FFmpegFrameGrabber(videoFile)) {
            grabber.start();
            double displayRot = grabber.getDisplayRotation();
            double srcFps = grabber.getFrameRate();
            if (!Double.isFinite(srcFps) || srcFps < 1.0 || srcFps > 240.0) {
                srcFps = 20.0;
            }
            // Adaptive frame stride targeting ~10 fps (20 fps -> step 2, 30 fps -> step 3)
            int frameStride = Math.max(1, (int) Math.round(srcFps / 10.0));
            dataset.fps = srcFps;
            dataset.effectiveFps = srcFps / frameStride;
            dataset.totalFrames = grabber.getLengthInVideoFrames();

            System.out.printf("  Source: %dx%d @ %.2f fps, displayRot=%.0f°, stride=%d (%.1f eff-fps)%n",
                    grabber.getImageWidth(), grabber.getImageHeight(), srcFps, displayRot,
                    frameStride, dataset.effectiveFps);

            OpenCVFrameConverter.ToMat toMatConverter = new OpenCVFrameConverter.ToMat();
            Mat rotatedMat = new Mat();

            int frameIdx = 0;
            float[] lastKnownFeatures = new float[51];
            Rectangle lastBounds = null;
            boolean dimsRecorded = false;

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

                    Mat mat = applyDisplayRotation(rawMat, displayRot, rotatedMat);
                    if (!dimsRecorded) {
                        dataset.width = mat.cols();
                        dataset.height = mat.rows();
                        dimsRecorded = true;
                    }
                    float maxDim = Math.max(1.0f, Math.max(mat.cols(), mat.rows()));

                    List<PoseDetection> detections = detector.detect(mat, 0.40f, 0.40f);
                    PoseDetection bestMatch = selectPrimaryPerson(detections, lastBounds);

                    float[] currentFeatures = new float[51];
                    if (bestMatch != null) {
                        lastBounds = bestMatch.bounds;
                        float[][] keypoints = bestMatch.keypoints;
                        for (int i = 0; i < 17; i++) {
                            float conf = keypoints[i][2];
                            if (conf >= 0.3f) {
                                currentFeatures[3 * i]     = Math.min(1.0f, Math.max(0.0f, keypoints[i][0] / maxDim));
                                currentFeatures[3 * i + 1] = Math.min(1.0f, Math.max(0.0f, keypoints[i][1] / maxDim));
                            } else {
                                currentFeatures[3 * i]     = 0.0f;
                                currentFeatures[3 * i + 1] = 0.0f;
                            }
                            currentFeatures[3 * i + 2] = conf;
                        }
                        System.arraycopy(currentFeatures, 0, lastKnownFeatures, 0, 51);
                    } else {
                        System.arraycopy(lastKnownFeatures, 0, currentFeatures, 0, 51);
                        for (int i = 0; i < 17; i++) {
                            currentFeatures[3 * i + 2] *= 0.90f;
                            if (currentFeatures[3 * i + 2] < 0.3f) {
                                currentFeatures[3 * i] = 0.0f;
                                currentFeatures[3 * i + 1] = 0.0f;
                            }
                        }
                        System.arraycopy(currentFeatures, 0, lastKnownFeatures, 0, 51);
                    }

                    dataset.sequence.add(new FrameFeatures(frameIdx, currentFeatures));
                }
            } finally {
                rotatedMat.release();
            }

            grabber.stop();
            return dataset;

        } catch (Exception e) {
            System.err.println("Error extracting features from " + videoFile.getName() + ": " + e.getMessage());
            return null;
        }
    }

    private static PoseDetection selectPrimaryPerson(List<PoseDetection> detections, Rectangle lastBounds) {
        if (detections == null || detections.isEmpty()) return null;
        PoseDetection bestMatch = null;
        if (lastBounds != null) {
            double maxIoU = 0.0;
            for (PoseDetection det : detections) {
                double iou = TrackingPipeline.calculateIoU(det.bounds, lastBounds);
                if (iou > 0.15 && iou > maxIoU) {
                    maxIoU = iou;
                    bestMatch = det;
                }
            }
        }
        if (bestMatch == null) {
            double maxArea = 0.0;
            for (PoseDetection det : detections) {
                double area = (double) det.bounds.width * det.bounds.height;
                if (area > maxArea) {
                    maxArea = area;
                    bestMatch = det;
                }
            }
        }
        return bestMatch;
    }
}

package com.tapoviewer.cli;

import com.tapoviewer.math.SeizureDetector;
import com.tapoviewer.math.TrackingPipeline;
import com.tapoviewer.math.YoloPoseDetector;
import com.tapoviewer.math.YoloPoseDetector.PoseDetection;
import com.tapoviewer.model.TrackedPerson;
import org.bytedeco.javacv.FFmpegFrameGrabber;
import org.bytedeco.javacv.Frame;
import org.bytedeco.javacv.OpenCVFrameConverter;
import org.bytedeco.opencv.opencv_core.Mat;

import java.io.File;
import java.util.List;

public class VideoTester {
    public static void main(String[] args) {
        if (args.length < 1) {
            System.out.println("Usage: java com.tapoviewer.cli.VideoTester <video_file_path>");
            return;
        }

        File file = new File(args[0]);
        if (!file.exists()) {
            System.err.println("File not found: " + args[0]);
            return;
        }

        System.out.println("Processing video: " + file.getAbsolutePath());
        org.bytedeco.ffmpeg.global.avutil.av_log_set_level(org.bytedeco.ffmpeg.global.avutil.AV_LOG_ERROR);

        try (YoloPoseDetector detector = new YoloPoseDetector();
             SeizureDetector txDetector = new SeizureDetector();
             FFmpegFrameGrabber grabber = new FFmpegFrameGrabber(file)) {

            grabber.start();
            double srcFps = grabber.getFrameRate();
            long frameStepNs = (srcFps > 1.0 && srcFps < 120.0)
                    ? Math.round((2.0 / srcFps) * 1_000_000_000.0)
                    : 100_000_000L;

            System.out.printf("Video started. Resolution: %dx%d @ %.1f fps, Total frames: %d%n",
                    grabber.getImageWidth(), grabber.getImageHeight(), srcFps, grabber.getLengthInVideoFrames());

            OpenCVFrameConverter.ToMat toMatConverter = new OpenCVFrameConverter.ToMat();
            TrackingPipeline pipeline = new TrackingPipeline(true);

            int frameIdx = 0;
            int seizureCount = 0;
            int framesWithPerson = 0;
            long simTsNs = frameStepNs;

            while (true) {
                Frame frame = grabber.grabImage();
                if (frame == null) break;
                frameIdx++;

                if (frameIdx > 1 && frameIdx % 2 == 0) {
                    continue;
                }

                Mat mat = toMatConverter.convert(frame);
                if (mat == null || mat.empty()) continue;

                List<PoseDetection> detections = detector.detect(mat, 0.45f, 0.45f);
                if (!detections.isEmpty()) {
                    framesWithPerson++;
                }

                List<TrackedPerson> people = pipeline.processFrame(mat, detections, txDetector, simTsNs);
                simTsNs += frameStepNs;

                for (TrackedPerson p : people) {
                    if (p.isTonicWarning()) {
                        System.out.printf("[Frame %d] WARNING: %s (Peak %.2f Hz, TX P=%.2f)%n",
                                frameIdx, p.getTriggerReason(), p.getPeakFrequencyHz(), p.getTransformerSeizureProb());
                    }
                    if (p.isSeizureConfirmed()) {
                        seizureCount++;
                        System.out.printf("[Frame %d] SEIZURE ALARM: %s (Peak %.2f Hz, TX P=%.2f)%n",
                                frameIdx, p.getTriggerReason(), p.getPeakFrequencyHz(), p.getTransformerSeizureProb());
                    }
                }
            }

            System.out.println("Processing complete. Total frames read: " + frameIdx);
            System.out.printf("Processed frames with person detected: %d (%.1f%%)%n",
                    framesWithPerson, 100.0 * framesWithPerson / Math.max(1, frameIdx / 2));
            System.out.println("Total seizure event frames flagged: " + seizureCount);

            pipeline.reset();
        } catch (Exception e) {
            System.err.println("Error processing video: " + e.getMessage());
            e.printStackTrace();
        }
    }
}

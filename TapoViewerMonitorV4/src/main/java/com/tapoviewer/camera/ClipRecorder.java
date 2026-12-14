package com.tapoviewer.camera;

import org.bytedeco.ffmpeg.global.avcodec;
import org.bytedeco.ffmpeg.global.avutil;
import org.bytedeco.javacv.FFmpegFrameRecorder;
import org.bytedeco.javacv.Frame;
import org.bytedeco.javacv.OpenCVFrameConverter;
import org.bytedeco.opencv.opencv_core.Mat;
import org.bytedeco.opencv.opencv_core.Size;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.bytedeco.opencv.global.opencv_imgproc.INTER_LINEAR;
import static org.bytedeco.opencv.global.opencv_imgproc.resize;

/**
 * Asynchronous MP4 clip recorder for live RTSP camera feeds.
 *
 * <p>Accepts raw decoded OpenCV {@link Mat} frames (before UI overlays are drawn)
 * into a bounded queue and encodes them on a dedicated background thread so live
 * display and AI inference are never stalled. Automatically stops at
 * {@code maxDurationMs} (default 30 seconds) or on explicit manual stop.</p>
 */
public class ClipRecorder {
    private static final Logger logger = LoggerFactory.getLogger(ClipRecorder.class);

    public static final long DEFAULT_MAX_DURATION_MS = 30_000L;
    public static final String DEFAULT_OUTPUT_DIR = "TestVideos/Recorded";
    private static final int QUEUE_CAPACITY = 45;
    private static final DateTimeFormatter FILE_TS_FMT = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss");
    private static final DateTimeFormatter HUMAN_TS_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private record QueuedFrame(Mat mat, long timestampNs) {}

    public record RecordingResult(
            File mp4File,
            String cameraName,
            LocalDateTime startedAt,
            double durationSeconds,
            int framesRecorded,
            boolean stoppedByShutdown,
            String errorMessage
    ) {
        public boolean isSuccess() {
            return errorMessage == null && mp4File != null && mp4File.exists() && framesRecorded > 0;
        }
    }

    public record FinalizedClip(File mp4File, File commentFile) {}

    private final String cameraName;
    private final File outputDir;
    private final long maxDurationMs;
    private final int width;
    private final int height;
    private final double nominalFps;
    private final LocalDateTime startedAt;
    private final File initialFile;
    private final Consumer<RecordingResult> onFinished;

    private final ArrayBlockingQueue<QueuedFrame> queue = new ArrayBlockingQueue<>(QUEUE_CAPACITY);
    private volatile boolean active = false;
    private volatile boolean stopByShutdown = false;
    private volatile long startWallMs = 0L;
    private volatile int framesWritten = 0;
    private Thread writerThread;

    public ClipRecorder(String cameraName, int width, int height, double nominalFps,
                        Consumer<RecordingResult> onFinished) {
        this(cameraName, new File(DEFAULT_OUTPUT_DIR), DEFAULT_MAX_DURATION_MS,
                width, height, nominalFps, onFinished);
    }

    public ClipRecorder(String cameraName, File outputDir, long maxDurationMs,
                        int width, int height, double nominalFps,
                        Consumer<RecordingResult> onFinished) {
        this.cameraName = (cameraName != null && !cameraName.isBlank()) ? cameraName : "Camera";
        this.outputDir = (outputDir != null) ? outputDir : new File(DEFAULT_OUTPUT_DIR);
        this.maxDurationMs = Math.max(500L, maxDurationMs);
        // Ensure even dimensions for YUV420P H.264 / MPEG-4 compatibility
        this.width = Math.max(16, (width & ~1));
        this.height = Math.max(16, (height & ~1));
        // Use clean integer nominal FPS so MP4 timebase & frame-number mapping are exact
        this.nominalFps = (nominalFps >= 5.0 && nominalFps <= 60.0) ? Math.rint(nominalFps) : 15.0;
        this.startedAt = LocalDateTime.now();
        this.onFinished = onFinished;

        if (!this.outputDir.exists()) {
            this.outputDir.mkdirs();
        }
        String baseName = defaultBaseName(this.cameraName, this.startedAt);
        this.initialFile = resolveUniqueFile(this.outputDir, baseName, ".mp4");
    }

    public void start() {
        if (active) return;
        active = true;
        startWallMs = System.currentTimeMillis();
        writerThread = new Thread(this::runWriterLoop, "clip-recorder-" + cameraName);
        writerThread.setDaemon(true);
        writerThread.start();
        logger.info("[{}] Clip recording started -> {} ({}x{} @ ~{} fps, max {}s)",
                cameraName, initialFile.getPath(), width, height,
                String.format("%.1f", nominalFps), maxDurationMs / 1000L);
    }

    /**
     * Offers a raw BGR {@link Mat} frame for asynchronous encoding.
     * Clones the Mat so the caller may immediately reuse or release its buffer.
     * Drops the frame cleanly if the encoder queue is momentarily full.
     */
    public void offerFrame(Mat rawMat, long timestampNs) {
        if (!active || rawMat == null || rawMat.empty()) return;
        long elapsedMs = System.currentTimeMillis() - startWallMs;
        if (elapsedMs >= maxDurationMs) {
            active = false;
            return;
        }
        Mat cloned = rawMat.clone();
        if (!queue.offer(new QueuedFrame(cloned, timestampNs))) {
            cloned.release();
        }
    }

    /** Requests a normal user-initiated stop (non-blocking). */
    public void stopAsync() {
        active = false;
    }

    /** Requests a shutdown stop (non-blocking, suppresses post-recording Save dialog). */
    public void requestShutdownStop() {
        stopByShutdown = true;
        active = false;
    }

    /** Stops recording and waits up to {@code timeoutMs} for the MP4 container to finalize. */
    public void stopAndAwait(boolean shutdown, long timeoutMs) {
        if (shutdown) {
            stopByShutdown = true;
        }
        active = false;
        Thread wt = this.writerThread;
        if (wt != null && wt != Thread.currentThread()) {
            try {
                wt.join(Math.max(100L, timeoutMs));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    public boolean isRecording() {
        return active;
    }

    public long getElapsedMs() {
        if (startWallMs <= 0L) return 0L;
        return Math.max(0L, System.currentTimeMillis() - startWallMs);
    }

    public long getRemainingMs() {
        return Math.max(0L, maxDurationMs - getElapsedMs());
    }

    public int getRemainingSecondsCeil() {
        return (int) Math.ceil(getRemainingMs() / 1000.0);
    }

    public File getInitialFile() {
        return initialFile;
    }

    private void runWriterLoop() {
        FFmpegFrameRecorder recorder = null;
        OpenCVFrameConverter.ToMat converter = new OpenCVFrameConverter.ToMat();
        Mat resizedScratch = new Mat();
        String errorMsg = null;
        long firstFrameNs = -1L;
        long lastFrameIdx = -1L;
        long lastElapsedUs = 0L;

        try {
            recorder = openRecorderWithFallback(initialFile, width, height, nominalFps);

            while (active || !queue.isEmpty()) {
                if (active && (System.currentTimeMillis() - startWallMs) >= maxDurationMs) {
                    active = false;
                }

                QueuedFrame item = queue.poll(80, TimeUnit.MILLISECONDS);
                if (item == null) {
                    if (!active) break;
                    continue;
                }

                Mat mat = item.mat();
                try {
                    if (mat == null || mat.empty()) continue;

                    Mat toEncode = mat;
                    if (mat.cols() != width || mat.rows() != height) {
                        resize(mat, resizedScratch, new Size(width, height), 0, 0, INTER_LINEAR);
                        toEncode = resizedScratch;
                    }

                    long targetFrameIdx;
                    if (firstFrameNs < 0L) {
                        firstFrameNs = item.timestampNs();
                        lastElapsedUs = 0L;
                        targetFrameIdx = 0L;
                    } else {
                        lastElapsedUs = Math.max(lastElapsedUs, (item.timestampNs() - firstFrameNs) / 1000L);
                        long wallSlot = Math.round(lastElapsedUs * nominalFps / 1_000_000.0);
                        // Strictly monotonic frame index prevents FFmpeg non-monotonic DTS (-22)
                        // even when RTSP TCP packets burst multiple frames within a few milliseconds.
                        targetFrameIdx = Math.max(lastFrameIdx + 1L, wallSlot);
                    }
                    lastFrameIdx = targetFrameIdx;

                    Frame frame = converter.convert(toEncode);
                    if (frame != null) {
                        recorder.setFrameNumber((int) targetFrameIdx);
                        recorder.record(frame);
                        framesWritten++;
                    }
                } finally {
                    if (mat != null) {
                        mat.release();
                    }
                }
            }
        } catch (Exception e) {
            errorMsg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            logger.error("[{}] Clip recording failed: {}", cameraName, errorMsg, e);
        } finally {
            active = false;
            // Drain any remaining queued native Mats
            QueuedFrame leftover;
            while ((leftover = queue.poll()) != null) {
                if (leftover.mat() != null) {
                    leftover.mat().release();
                }
            }
            resizedScratch.release();

            if (recorder != null) {
                try {
                    recorder.stop();
                } catch (Exception e) {
                    logger.debug("[{}] Error stopping recorder: {}", cameraName, e.getMessage());
                }
                try {
                    recorder.release();
                } catch (Exception e) {
                    logger.debug("[{}] Error releasing recorder: {}", cameraName, e.getMessage());
                }
            }

            if (framesWritten == 0 && initialFile.exists()) {
                initialFile.delete();
            }

            double actualDurationSec = (lastElapsedUs > 0L)
                    ? (lastElapsedUs / 1_000_000.0)
                    : Math.min(maxDurationMs / 1000.0, getElapsedMs() / 1000.0);

            logger.info("[{}] Clip recording finished: {} ({} frames, {}s, error={})",
                    cameraName, initialFile.getName(), framesWritten,
                    String.format("%.1f", actualDurationSec), errorMsg);

            if (onFinished != null) {
                try {
                    onFinished.accept(new RecordingResult(
                            initialFile, cameraName, startedAt,
                            actualDurationSec, framesWritten, stopByShutdown, errorMsg));
                } catch (Exception cbEx) {
                    logger.warn("[{}] Clip onFinished callback threw: {}", cameraName, cbEx.getMessage());
                }
            }
        }
    }

    private static FFmpegFrameRecorder openRecorderWithFallback(File outFile, int width, int height,
                                                                double fps) throws Exception {
        // Scale bitrate cleanly by resolution (~2.7 Mbps at 720p, ~6 Mbps at 1080p)
        // so libopenh264 produces sharp video for YOLO pose extraction (its default is 400 kbps).
        int targetBitrate = (int) Math.max(1_500_000L, Math.min(6_000_000L, (long) width * height * 3L));

        // Attempt H.264 first (best compatibility & compression)
        FFmpegFrameRecorder h264 = new FFmpegFrameRecorder(outFile, width, height);
        h264.setFormat("mp4");
        h264.setVideoCodec(avcodec.AV_CODEC_ID_H264);
        h264.setPixelFormat(avutil.AV_PIX_FMT_YUV420P);
        h264.setFrameRate(fps);
        h264.setVideoBitrate(targetBitrate);
        h264.setOption("movflags", "+faststart");
        try {
            h264.start();
            return h264;
        } catch (Exception h264Ex) {
            logger.warn("H.264 encoder unavailable ({}), falling back to MPEG-4.", h264Ex.getMessage());
            try { h264.release(); } catch (Exception ignored) {}
        }

        // Universal LGPL fallback: MPEG-4 Part 2 in MP4 container
        FFmpegFrameRecorder mpeg4 = new FFmpegFrameRecorder(outFile, width, height);
        mpeg4.setFormat("mp4");
        mpeg4.setVideoCodec(avcodec.AV_CODEC_ID_MPEG4);
        mpeg4.setPixelFormat(avutil.AV_PIX_FMT_YUV420P);
        mpeg4.setFrameRate(fps);
        mpeg4.setVideoBitrate(targetBitrate);
        mpeg4.setOption("movflags", "+faststart");
        mpeg4.start();
        return mpeg4;
    }

    // ── Naming, Finalization & Sidecar Comment Helpers ────────────────────────

    public static String defaultBaseName(String cameraName, LocalDateTime timestamp) {
        String safeCam = sanitizeToken(cameraName);
        if (safeCam.isEmpty()) {
            safeCam = "Camera";
        }
        LocalDateTime ts = (timestamp != null) ? timestamp : LocalDateTime.now();
        return safeCam + "_" + ts.format(FILE_TS_FMT);
    }

    /**
     * Sanitizes a user-supplied filename (stripping any {@code .mp4} extension and
     * replacing unsafe characters with underscores). Falls back to {@code fallbackBaseName}
     * if the result is empty.
     */
    public static String sanitizeFileBaseName(String rawName, String fallbackBaseName) {
        String fallback = (fallbackBaseName != null && !fallbackBaseName.isBlank())
                ? fallbackBaseName
                : defaultBaseName("Camera", LocalDateTime.now());
        if (rawName == null) return fallback;

        String trimmed = rawName.trim();
        if (trimmed.toLowerCase().endsWith(".mp4")) {
            trimmed = trimmed.substring(0, trimmed.length() - 4).trim();
        }
        String sanitized = sanitizeToken(trimmed);
        return sanitized.isEmpty() ? fallback : sanitized;
    }

    private static String sanitizeToken(String s) {
        if (s == null) return "";
        // Allow letters, digits, hyphens, underscores; collapse everything else to single underscore
        String cleaned = s.trim().replaceAll("[^A-Za-z0-9_-]+", "_");
        cleaned = cleaned.replaceAll("^_+|_+$", "");
        if (cleaned.length() > 100) {
            cleaned = cleaned.substring(0, 100);
        }
        return cleaned;
    }

    public static File resolveUniqueFile(File dir, String baseName, String extension) {
        File candidate = new File(dir, baseName + extension);
        int suffix = 1;
        while (candidate.exists()) {
            candidate = new File(dir, baseName + "_" + suffix + extension);
            suffix++;
        }
        return candidate;
    }

    /**
     * Optionally renames the recorded MP4 to {@code requestedName} (falling back to the
     * existing default filename when blank) and writes a UTF-8 {@code .txt} sidecar file
     * if {@code comment} is non-blank. Using {@code .txt} ensures sidecar notes never
     * interfere with skeletal {@code .json} datasets scanned by {@code train_transformer.py}.
     */
    public static FinalizedClip finalizeRecording(RecordingResult result,
                                                  String requestedName,
                                                  String comment) throws IOException {
        if (result == null || result.mp4File() == null || !result.mp4File().exists()) {
            throw new IOException("Recorded MP4 file does not exist.");
        }

        File currentFile = result.mp4File();
        File parentDir = currentFile.getParentFile();
        String currentName = currentFile.getName();
        String currentBase = currentName.toLowerCase().endsWith(".mp4")
                ? currentName.substring(0, currentName.length() - 4)
                : currentName;

        String desiredBase = sanitizeFileBaseName(requestedName, currentBase);
        File finalMp4 = currentFile;
        if (!desiredBase.equals(currentBase)) {
            File target = resolveUniqueFile(parentDir, desiredBase, ".mp4");
            Files.move(currentFile.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
            finalMp4 = target;
            String movedName = finalMp4.getName();
            desiredBase = movedName.toLowerCase().endsWith(".mp4")
                    ? movedName.substring(0, movedName.length() - 4)
                    : movedName;
        }

        File commentFile = null;
        if (comment != null && !comment.isBlank()) {
            commentFile = new File(parentDir, desiredBase + ".txt");
            LocalDateTime ts = (result.startedAt() != null) ? result.startedAt() : LocalDateTime.now();
            String body = String.format(
                    "Camera: %s%nRecorded: %s%nDuration: %.1fs (%d frames)%nVideo: %s%n%nComment:%n%s%n",
                    result.cameraName(),
                    ts.format(HUMAN_TS_FMT),
                    result.durationSeconds(),
                    result.framesRecorded(),
                    finalMp4.getName(),
                    comment.trim()
            );
            Path commentPath = commentFile.toPath();
            Files.writeString(commentPath, body, StandardCharsets.UTF_8);
        }

        return new FinalizedClip(finalMp4, commentFile);
    }

    /** Deletes a recorded MP4 file (e.g. when the user clicks Discard). */
    public static boolean discardRecording(File mp4File) {
        if (mp4File == null || !mp4File.exists()) return false;
        return mp4File.delete();
    }
}

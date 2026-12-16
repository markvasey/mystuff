package com.tapoviewer.math;

import ai.onnxruntime.*;
import org.bytedeco.opencv.opencv_core.Mat;
import org.bytedeco.opencv.opencv_core.Size;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.awt.Rectangle;
import java.io.InputStream;
import java.lang.foreign.MemorySegment;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.*;

import static org.bytedeco.opencv.global.opencv_imgproc.INTER_LINEAR;
import static org.bytedeco.opencv.global.opencv_imgproc.resize;

/**
 * YOLO11s-pose detector running via ONNX Runtime (CUDA EP with automatic CPU fallback).
 *
 * <p>When an NVIDIA CUDA device is active, preprocessing runs on the GPU via
 * {@link CudaBridge#preprocessFrameForYolo} (single fused letterbox + BGR→RGB + /255 + CHW kernel).
 * When no CUDA device is attached (e.g., eGPU disconnected), both ONNX inference and
 * aspect-preserving letterbox preprocessing automatically fall back to CPU.</p>
 */
public class YoloPoseDetector implements AutoCloseable {
    private static final Logger logger = LoggerFactory.getLogger(YoloPoseDetector.class);
    public static final String MODEL_NAME = "yolo11s-pose";
    public static final String MODEL_RESOURCE = "/yolo11s-pose.onnx";
    private static final int INPUT_SIZE = 640;
    private static final float LETTERBOX_PAD_VAL = 114.0f / 255.0f;

    private final OrtEnvironment env;
    private final OrtSession session;
    private final String inputName;
    private final boolean cudaEnabled;
    private final boolean useCudaPreprocess;
    private volatile boolean artifactVerificationEnabled = true;

    private static class ThreadLocalBuffer {
        final ByteBuffer raw;
        final FloatBuffer floats;
        final MemorySegment segment;
        final float[] cpuChwScratch;
        final Mat cpuResizedMat;
        byte[] cpuBgrScratch;

        ThreadLocalBuffer() {
            this.raw = ByteBuffer.allocateDirect(3 * INPUT_SIZE * INPUT_SIZE * 4)
                    .order(ByteOrder.nativeOrder());
            this.floats = raw.asFloatBuffer();
            this.segment = MemorySegment.ofBuffer(raw);
            this.cpuChwScratch = new float[3 * INPUT_SIZE * INPUT_SIZE];
            this.cpuResizedMat = new Mat();
            this.cpuBgrScratch = new byte[INPUT_SIZE * INPUT_SIZE * 3];
        }
    }

    private final ThreadLocal<ThreadLocalBuffer> threadLocalBuffer =
            ThreadLocal.withInitial(ThreadLocalBuffer::new);

    public static class PoseDetection {
        public Rectangle bounds;
        public float confidence;
        public float[][] keypoints; // [17][3] -> [x, y, conf]

        public PoseDetection(Rectangle bounds, float confidence, float[][] keypoints) {
            this.bounds = bounds;
            this.confidence = confidence;
            this.keypoints = keypoints;
        }
    }

    public YoloPoseDetector() {
        this(Boolean.getBoolean("tapo.yolo.cudaPreprocess"));
    }

    /** Factory allowing explicit CUDA vs CPU preprocessing selection (e.g., for parity tests). */
    public static YoloPoseDetector createWithCudaPreprocess(boolean preferCudaPreprocess) {
        return new YoloPoseDetector(preferCudaPreprocess);
    }

    /**
     * Creates a YOLO11s-pose detector. Inference uses CUDA EP when available (with CPU fallback).
     *
     * @param preferCudaPreprocess if {@code true}, runs frame letterboxing via {@code CudaBridge}
     *                             (adds a D→H→H→D PCIe round-trip unless IO-bound); {@code false}
     *                             (default) uses reusable-buffer CPU OpenCV letterboxing, which is
     *                             ~2× faster on PCIe x4 eGPUs and cuts PCIe traffic in half.
     */
    private YoloPoseDetector(boolean preferCudaPreprocess) {
        try {
            this.env = OrtEnvironment.getEnvironment();
            byte[] modelBytes;
            try (InputStream is = YoloPoseDetector.class.getResourceAsStream(MODEL_RESOURCE)) {
                if (is == null) {
                    throw new RuntimeException("Could not find " + MODEL_RESOURCE + " in resources.");
                }
                modelBytes = is.readAllBytes();
            }

            OrtSession createdSession = null;
            boolean cudaOk = false;

            // Attempt 1: CUDA Execution Provider (try both addCUDA AND createSession inside catch!)
            try (OrtSession.SessionOptions cudaOpts = new OrtSession.SessionOptions()) {
                cudaOpts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT);
                cudaOpts.addCUDA(0);
                createdSession = env.createSession(modelBytes, cudaOpts);
                cudaOk = true;
                logger.info("YoloPoseDetector [{}]: CUDA Execution Provider initialized successfully (preprocess={}).",
                        MODEL_NAME, preferCudaPreprocess ? "CUDA" : "CPU");
            } catch (Exception cudaEx) {
                logger.warn("YoloPoseDetector [{}]: CUDA EP unavailable ({}), falling back to CPU.",
                        MODEL_NAME, compactError(cudaEx));
            }

            // Attempt 2: Clean CPU Execution Provider fallback (e.g., eGPU unplugged)
            if (createdSession == null) {
                try (OrtSession.SessionOptions cpuOpts = new OrtSession.SessionOptions()) {
                    cpuOpts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT);
                    createdSession = env.createSession(modelBytes, cpuOpts);
                    logger.info("YoloPoseDetector [{}]: CPU Execution Provider initialized successfully.", MODEL_NAME);
                }
            }

            this.session = createdSession;
            this.cudaEnabled = cudaOk;
            this.useCudaPreprocess = cudaOk && preferCudaPreprocess;
            this.inputName = session.getInputNames().iterator().next();
        } catch (Exception e) {
            throw new RuntimeException("Failed to initialize YoloPoseDetector", e);
        }
    }

    private static String compactError(Exception e) {
        String msg = e.getMessage();
        if (msg == null) return e.getClass().getSimpleName();
        int idx = msg.indexOf("CUDA failure");
        if (idx >= 0) {
            int end = msg.indexOf(';', idx);
            return (end > idx) ? msg.substring(idx, end).trim() : msg.substring(idx).trim();
        }
        return msg.length() > 140 ? msg.substring(0, 140) + "..." : msg;
    }

    public String getModelName() {
        return MODEL_NAME;
    }

    public boolean isCudaEnabled() {
        return cudaEnabled;
    }

    public boolean isCudaPreprocessEnabled() {
        return useCudaPreprocess;
    }

    public boolean isArtifactVerificationEnabled() {
        return artifactVerificationEnabled;
    }

    public void setArtifactVerificationEnabled(boolean enabled) {
        this.artifactVerificationEnabled = enabled;
    }

    /**
     * Detects people and 17-joint poses, applying {@link PersonDetectionVerifier} (Layers 1 &amp; 2)
     * to reject near-field IR cobwebs, lens glare, trellises, and dark furniture hallucinations.
     */
    public List<PoseDetection> detect(Mat mat, float confThreshold, float iouThreshold) {
        List<PoseDetection> raw = detectRaw(mat, confThreshold, iouThreshold);
        if (!artifactVerificationEnabled || raw.isEmpty()) {
            return raw;
        }
        return PersonDetectionVerifier.filterDetections(
                mat, raw, crop -> detectRaw(crop, PersonDetectionVerifier.CROP_VERIFY_MIN_CONF, iouThreshold));
    }

    /** Raw single-pass YOLO11s-pose inference + NMS without Layer 1/2 artifact verification. */
    public List<PoseDetection> detectRaw(Mat mat, float confThreshold, float iouThreshold) {
        int origW = mat.cols();
        int origH = mat.rows();
        if (origW <= 0 || origH <= 0) {
            return Collections.emptyList();
        }

        // Aspect-preserving letterbox geometry (identical for both CUDA and CPU paths)
        float scale = Math.min((float) INPUT_SIZE / origW, (float) INPUT_SIZE / origH);
        int newW = Math.min(INPUT_SIZE, Math.round(origW * scale));
        int newH = Math.min(INPUT_SIZE, Math.round(origH * scale));
        int padX = (INPUT_SIZE - newW) / 2;
        int padY = (INPUT_SIZE - newH) / 2;
        float invScale = 1.0f / scale;

        ThreadLocalBuffer buf = threadLocalBuffer.get();

        if (useCudaPreprocess) {
            long bgrAddr = mat.data().address();
            int step = (int) mat.step();
            MemorySegment bgrSeg = MemorySegment.ofAddress(bgrAddr)
                    .reinterpret((long) origH * step);
            CudaBridge.preprocessFrameForYolo(bgrSeg, origW, origH, step, buf.segment);
        } else {
            preprocessCpuLetterbox(mat, newW, newH, padX, padY, buf);
        }

        buf.floats.rewind();

        List<PoseDetection> detections = new ArrayList<>();
        try (OnnxTensor inputTensor = OnnxTensor.createTensor(
                env, buf.floats, new long[]{1, 3, INPUT_SIZE, INPUT_SIZE})) {

            OrtSession.Result results;
            synchronized (session) {
                results = session.run(Collections.singletonMap(inputName, inputTensor));
            }
            try (results) {
                OnnxValue outputVal = results.get(0);
                float[][][] output = (float[][][]) outputVal.getValue(); // [1][56][8400]
                float[][] data = output[0]; // [56][8400]

                int numBoxes = data[0].length;
                for (int col = 0; col < numBoxes; col++) {
                    float conf = data[4][col];
                    if (conf > confThreshold) {
                        float cx = data[0][col];
                        float cy = data[1][col];
                        float w  = data[2][col];
                        float h  = data[3][col];

                        int xMin = clamp((int) Math.round(((cx - w * 0.5f) - padX) * invScale), 0, origW - 1);
                        int yMin = clamp((int) Math.round(((cy - h * 0.5f) - padY) * invScale), 0, origH - 1);
                        int xMax = clamp((int) Math.round(((cx + w * 0.5f) - padX) * invScale), 0, origW);
                        int yMax = clamp((int) Math.round(((cy + h * 0.5f) - padY) * invScale), 0, origH);
                        int boxW = Math.max(1, xMax - xMin);
                        int boxH = Math.max(1, yMax - yMin);

                        Rectangle bounds = new Rectangle(xMin, yMin, boxW, boxH);

                        float[][] kpts = new float[17][3];
                        for (int k = 0; k < 17; k++) {
                            float kx = clampF((data[5 + k * 3][col] - padX) * invScale, 0.0f, origW);
                            float ky = clampF((data[6 + k * 3][col] - padY) * invScale, 0.0f, origH);
                            float kconf = data[7 + k * 3][col];
                            kpts[k] = new float[]{kx, ky, kconf};
                        }

                        detections.add(new PoseDetection(bounds, conf, kpts));
                    }
                }
            }
        } catch (Exception e) {
            logger.error("YoloPoseDetector: Error during inference: {}", e.getMessage());
        }

        return nms(detections, iouThreshold);
    }

    /**
     * CPU fallback preprocessing: aspect-preserving letterbox resize (114/255 padding),
     * BGR→RGB swap, /255 normalisation, and HWC→CHW transposition into {@code buf.floats}.
     */
    static void preprocessCpuLetterbox(Mat srcBgr, int newW, int newH, int padX, int padY, ThreadLocalBuffer buf) {
        resize(srcBgr, buf.cpuResizedMat, new Size(newW, newH), 0, 0, INTER_LINEAR);
        int channels = buf.cpuResizedMat.channels();
        int step = (int) buf.cpuResizedMat.step();
        int needed = newH * step;
        if (buf.cpuBgrScratch == null || buf.cpuBgrScratch.length < needed) {
            buf.cpuBgrScratch = new byte[needed];
        }
        byte[] bytes = buf.cpuBgrScratch;
        buf.cpuResizedMat.data().get(bytes, 0, needed);

        float[] chw = buf.cpuChwScratch;
        Arrays.fill(chw, LETTERBOX_PAD_VAL);

        final int spatial = INPUT_SIZE * INPUT_SIZE;
        final float inv255 = 1.0f / 255.0f;

        for (int y = 0; y < newH; y++) {
            int rowOff = y * step;
            int dstRow = (y + padY) * INPUT_SIZE + padX;
            for (int x = 0; x < newW; x++) {
                int p = rowOff + x * channels;
                int outIdx = dstRow + x;
                float b = (bytes[p] & 0xFF) * inv255;
                float g = (channels >= 3 ? (bytes[p + 1] & 0xFF) : (bytes[p] & 0xFF)) * inv255;
                float r = (channels >= 3 ? (bytes[p + 2] & 0xFF) : (bytes[p] & 0xFF)) * inv255;
                chw[outIdx]               = r;
                chw[spatial + outIdx]     = g;
                chw[2 * spatial + outIdx] = b;
            }
        }

        buf.floats.rewind();
        buf.floats.put(chw);
    }

    private static int clamp(int v, int lo, int hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    private static float clampF(float v, float lo, float hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    private List<PoseDetection> nms(List<PoseDetection> detections, float iouThreshold) {
        detections.sort((a, b) -> Float.compare(b.confidence, a.confidence));
        List<PoseDetection> result = new ArrayList<>();
        boolean[] active = new boolean[detections.size()];
        Arrays.fill(active, true);

        for (int i = 0; i < detections.size(); i++) {
            if (!active[i]) continue;
            PoseDetection a = detections.get(i);
            result.add(a);

            for (int j = i + 1; j < detections.size(); j++) {
                if (!active[j]) continue;
                PoseDetection b = detections.get(j);
                if (TrackingPipeline.calculateIoU(a.bounds, b.bounds) > iouThreshold) {
                    active[j] = false;
                }
            }
        }
        return result;
    }

    @Override
    public void close() {
        // Only close the session — OrtEnvironment is a process-wide singleton shared with SeizureDetector.
        try {
            if (session != null) session.close();
        } catch (Exception ignored) {
        } finally {
            threadLocalBuffer.remove();
        }
    }
}

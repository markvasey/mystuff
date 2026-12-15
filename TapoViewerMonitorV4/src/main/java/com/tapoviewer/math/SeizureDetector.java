package com.tapoviewer.math;

import ai.onnxruntime.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.InputStream;
import java.nio.FloatBuffer;
import java.util.Collections;

/**
 * Runs the trained {@code seizure_transformer.onnx} model via ONNX Runtime
 * (CUDA Execution Provider with automatic CPU fallback when no GPU is detected).
 *
 * <p>Automatically inspects the loaded model's input tensor shape to support both:
 * <ul>
 *   <li><b>v1 (51-D)</b>: 17 joints × 3 ({@code x/maxDim, y/maxDim, conf})</li>
 *   <li><b>v2 (85-D)</b>: 17 joints × 5 ({@code x_rel, y_rel, vx, vy, conf})</li>
 * </ul>
 */
public class SeizureDetector implements AutoCloseable {

    private static final Logger logger = LoggerFactory.getLogger(SeizureDetector.class);

    public static final int SEQ_LEN = 32;
    public static final int FEATURE_DIM = 51;
    public static final int BODY_VELOCITY_FEATURE_DIM = 85;
    public static final float SEIZURE_THRESHOLD = 0.65f;

    private final OrtEnvironment env;
    private final OrtSession session;
    private final String inputName;
    private final int expectedFeatureDim;
    private final boolean cudaEnabled;

    private final ThreadLocal<FloatBuffer> threadLocalBuffer;

    public SeizureDetector() {
        this(Boolean.getBoolean("tapo.transformer.cuda"));
    }

    /** Factory allowing explicit CUDA vs CPU EP selection (e.g., for parity tests). */
    public static SeizureDetector createWithCudaPreference(boolean preferCuda) {
        return new SeizureDetector(preferCuda);
    }

    /**
     * Creates a Seizure Transformer detector. Defaults to single-threaded CPU EP, which runs
     * faster than CUDA over an eGPU link for the tiny {@code [1, 32, 85]} (~10.8 KB) tensor,
     * avoids GPU/PCIe contention with YOLO, and saves ~150 MiB VRAM.
     *
     * @param preferCuda if {@code true}, attempts CUDA EP first (falling back to CPU EP).
     */
    private SeizureDetector(boolean preferCuda) {
        try {
            this.env = OrtEnvironment.getEnvironment();
            byte[] modelBytes;
            try (InputStream is = SeizureDetector.class.getResourceAsStream("/seizure_transformer.onnx")) {
                if (is == null) {
                    throw new RuntimeException(
                            "Could not find seizure_transformer.onnx in resources. " +
                            "Copy the trained model to src/main/resources/ and rebuild.");
                }
                modelBytes = is.readAllBytes();
            }

            OrtSession createdSession = null;
            boolean cudaOk = false;

            // Optional CUDA EP (only when explicitly requested; CPU EP is faster for [1,32,85] on eGPUs)
            if (preferCuda) {
                try (OrtSession.SessionOptions cudaOpts = new OrtSession.SessionOptions()) {
                    cudaOpts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT);
                    cudaOpts.addCUDA(0);
                    createdSession = env.createSession(modelBytes, cudaOpts);
                    cudaOk = true;
                    logger.info("SeizureDetector: CUDA Execution Provider initialized successfully.");
                } catch (Exception cudaEx) {
                    logger.warn("SeizureDetector: CUDA EP unavailable ({}), falling back to CPU.",
                            compactError(cudaEx));
                }
            }

            // Default: low-overhead single-threaded CPU Execution Provider
            if (createdSession == null) {
                try (OrtSession.SessionOptions cpuOpts = new OrtSession.SessionOptions()) {
                    cpuOpts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT);
                    cpuOpts.setIntraOpNumThreads(1);
                    createdSession = env.createSession(modelBytes, cpuOpts);
                    logger.info("SeizureDetector: CPU Execution Provider initialized successfully.");
                }
            }

            this.session = createdSession;
            this.cudaEnabled = cudaOk;
            this.inputName = session.getInputNames().iterator().next();
            this.expectedFeatureDim = detectFeatureDim(session, inputName);
            this.threadLocalBuffer = ThreadLocal.withInitial(
                    () -> FloatBuffer.allocate(SEQ_LEN * expectedFeatureDim));

            logger.info("SeizureDetector: model loaded (featureDim={}, cuda={}). Input '{}', outputs: {}",
                    expectedFeatureDim, cudaEnabled, inputName, session.getOutputNames());

        } catch (Exception e) {
            throw new RuntimeException("Failed to initialise SeizureDetector", e);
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

    private static int detectFeatureDim(OrtSession session, String inputName) {
        try {
            NodeInfo info = session.getInputInfo().get(inputName);
            if (info != null && info.getInfo() instanceof TensorInfo ti) {
                long[] shape = ti.getShape();
                if (shape != null && shape.length >= 3 && shape[2] > 0) {
                    return (int) shape[2];
                }
            }
        } catch (Exception ignored) {
        }
        return FEATURE_DIM;
    }

    public int getExpectedFeatureDim() {
        return expectedFeatureDim;
    }

    public boolean isCudaEnabled() {
        return cudaEnabled;
    }

    public boolean predict(float[][] window) {
        float prob = predictProbability(window);
        return prob >= SEIZURE_THRESHOLD;
    }

    public float predictProbability(float[][] window) {
        if (window == null || window.length != SEQ_LEN
                || window[0] == null || window[0].length < expectedFeatureDim) {
            logger.warn("SeizureDetector.predict: unexpected window shape {}",
                    window == null ? "null" : (window.length + "x" + (window.length > 0 && window[0] != null ? window[0].length : 0)));
            return -1.0f;
        }

        FloatBuffer buf = threadLocalBuffer.get();
        buf.clear();
        for (float[] frame : window) {
            buf.put(frame, 0, expectedFeatureDim);
        }
        buf.rewind();

        try (OnnxTensor inputTensor = OnnxTensor.createTensor(
                env, buf, new long[]{1, SEQ_LEN, expectedFeatureDim})) {

            OrtSession.Result result;
            synchronized (session) {
                result = session.run(Collections.singletonMap(inputName, inputTensor));
            }

            try (result) {
                float[][] probs = (float[][]) result.get(0).getValue();
                float seizureProb = probs[0][1];
                logger.debug("SeizureDetector: P(seizure)={}", seizureProb);
                return seizureProb;
            }
        } catch (Exception e) {
            logger.error("SeizureDetector: inference error: {}", e.getMessage());
            return -1.0f;
        }
    }

    @Override
    public void close() {
        // Only close the session — OrtEnvironment is a process-wide singleton.
        try {
            if (session != null) session.close();
        } catch (Exception ignored) {
        } finally {
            threadLocalBuffer.remove();
        }
    }
}

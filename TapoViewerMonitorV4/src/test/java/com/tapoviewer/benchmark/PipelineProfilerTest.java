package com.tapoviewer.benchmark;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OnnxValue;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtSession;
import com.tapoviewer.math.CudaBridge;
import com.tapoviewer.math.SeizureDetector;
import com.tapoviewer.math.TrackingPipeline;
import com.tapoviewer.math.YoloPoseDetector;
import com.tapoviewer.math.YoloPoseDetector.PoseDetection;
import com.tapoviewer.model.TrackedPerson;
import com.tapoviewer.ui.ControlPanel;
import com.tapoviewer.ui.VideoPanel;
import org.bytedeco.javacv.FFmpegFrameGrabber;
import org.bytedeco.javacv.Frame;
import org.bytedeco.javacv.OpenCVFrameConverter;
import org.bytedeco.opencv.opencv_core.Mat;
import org.bytedeco.opencv.opencv_core.Size;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.awt.*;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferByte;
import java.io.BufferedReader;
import java.io.File;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.lang.foreign.MemorySegment;
import java.lang.management.*;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.bytedeco.opencv.global.opencv_imgproc.INTER_LINEAR;
import static org.bytedeco.opencv.global.opencv_imgproc.resize;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Repeatable performance and memory profiling suite for Issue #1:
 * "Profile TapoViewerMonitorV4 before considering a Rust or C++ rewrite".
 *
 * <p>Run the full benchmark suite on GPU with:
 * <pre>
 *   ./mvnw -o test -Dtest=PipelineProfilerTest -DrunProfile=true
 * </pre>
 * Normal {@code mvn test} runs only the lightweight statistics unit test.</p>
 */
public class PipelineProfilerTest {

    private static final String[] SAMPLE_1080P_VIDEOS = {
            "TestVideos/Evaluation_NonSeizures/Cinema_Room_20261214_173444.mp4",
            "TestVideos/Evaluation_NonSeizures/Hallway_20261214_172644.mp4",
            "TestVideos/Evaluation_NonSeizures/Ollie_s_Room_20261214_173841.mp4",
            "TestVideos/Evaluation_NonSeizures/Cinema_Room_20261214_183854.mp4",
            "TestVideos/Evaluation_NonSeizures/Ollie_s_Room_20261214_184550.mp4",
            "TestVideos/Evaluation_NonSeizures/Back_Garden_20261214_222919.mp4",
            "TestVideos/Evaluation_NonSeizures/Ollie_s_Room_20261214_191723.mp4",
            "TestVideos/Evaluation_NonSeizures/Front_Garden_20261214_223128.mp4",
            "TestVideos/Evaluation_NonSeizures/Living_Room_20261214_173745.mp4",
            "TestVideos/Training_Calibration_NonSeizures/Hallway_20261214_181250.mp4"
    };

    // ── Lightweight unit test (always runs during normal mvn test) ──────────

    @Test
    public void testPercentileStatsCalculation() {
        LatencyStats stats = new LatencyStats("sample");
        for (int i = 1; i <= 100; i++) {
            stats.recordNanos(i * 1_000_000L); // 1ms .. 100ms
        }
        assertEquals(100, stats.count());
        assertEquals(50.5, stats.meanMs(), 0.01);
        assertEquals(50.0, stats.percentileMs(50), 1.0);
        assertEquals(95.0, stats.percentileMs(95), 1.0);
        assertEquals(99.0, stats.percentileMs(99), 1.0);
        assertEquals(100.0, stats.maxMs(), 0.01);
    }

    @Test
    public void testPhase1OptimizedDefaults() {
        assertFalse(ControlPanel.DEFAULT_GPU_DECODE,
                "NVDEC should default to off (CPU H.264 decode is faster and lighter on PCIe x4 eGPUs).");
        try (SeizureDetector sd = new SeizureDetector()) {
            assertFalse(sd.isCudaEnabled(),
                    "SeizureDetector should default to low-latency CPU EP.");
        }
        try (YoloPoseDetector yolo = new YoloPoseDetector()) {
            assertFalse(yolo.isCudaPreprocessEnabled(),
                    "YoloPoseDetector should default to CPU OpenCV letterbox to avoid eGPU PCIe round-trip.");
        }
    }

    // ── Benchmark 1: Stage-by-stage latency & per-stage JVM allocation ──────

    @Test
    @EnabledIfSystemProperty(named = "runProfile", matches = "true")
    public void profileStageByStageLatencies() throws Exception {
        org.bytedeco.ffmpeg.global.avutil.av_log_set_level(org.bytedeco.ffmpeg.global.avutil.AV_LOG_ERROR);
        File videoFile = findFirstExistingVideo();
        assertNotNull(videoFile, "Need at least one 1080p MP4 clip under TestVideos/");

        System.out.println("\n========================================================================");
        System.out.println("BENCHMARK 1: STAGE-BY-STAGE LATENCY & JVM ALLOCATION PROFILE");
        System.out.println("Video: " + videoFile.getPath());
        System.out.println("========================================================================");

        try (YoloPoseDetector yolo = new YoloPoseDetector();
             SeizureDetector seizureDetector = new SeizureDetector()) {

            System.out.printf("Execution Providers: YOLO CUDA=%s | SeizureTransformer CUDA=%s | ExpectedDim=%d%n",
                    yolo.isCudaEnabled(), seizureDetector.isCudaEnabled(), seizureDetector.getExpectedFeatureDim());

            // 1A. CPU H.264 Decode + ToMat + Clone + YOLO + Tracking + Transformer + Display + Render
            profileSingleStream(videoFile, false, yolo, seizureDetector);

            // 1B. NVDEC (h264_cuvid) Decode comparison
            if (yolo.isCudaEnabled()) {
                profileDecodeOnly(videoFile, true);
            }

            // 1C. YOLO internal breakdown: Preprocess (CUDA vs CPU) vs ONNX session.run vs getValue() vs FloatBuffer
            profileYoloInternals(videoFile, yolo.isCudaEnabled());

            // 1D. SeizureTransformer CPU vs CUDA comparison
            profileTransformerCpuVsCuda(seizureDetector);
        }
    }

    private void profileSingleStream(File videoFile, boolean useNvdec,
                                     YoloPoseDetector yolo, SeizureDetector seizureDetector) throws Exception {
        LatencyStats decodeGrab = new LatencyStats("1a. FFmpeg grabImage (CPU H.264)");
        LatencyStats toMat = new LatencyStats("1b. ToMat.convert");
        LatencyStats matClone = new LatencyStats("1c. rawMat.clone (6.2MB native)");
        LatencyStats freezeCheck = new LatencyStats("1d. StreamFreezeDetector (1Hz)");
        LatencyStats cudaPreproc = new LatencyStats("2a. CudaBridge.preprocessFrameForYolo");
        LatencyStats yoloFull = new LatencyStats("3.  YoloPoseDetector.detect (full)");
        LatencyStats trackingTotal = new LatencyStats("4a. TrackingPipeline.processFrame (incl. FFT+TX)");
        LatencyStats txStandalone = new LatencyStats("4b. SeizureDetector.predictProbability (standalone)");
        LatencyStats displayScale = new LatencyStats("5a. Display resize (1080p->640x360) + copy");
        LatencyStats swingRender = new LatencyStats("5b. Swing Graphics2D tile render (640x360)");

        AllocTracker allocDecode = new AllocTracker();
        AllocTracker allocYolo = new AllocTracker();
        AllocTracker allocTracking = new AllocTracker();
        AllocTracker allocDisplay = new AllocTracker();
        AllocTracker allocRender = new AllocTracker();

        TrackingPipeline pipeline = new TrackingPipeline(true);
        pipeline.setUseCudaMotion(yolo.isCudaEnabled());
        VideoPanel.StreamFreezeDetector freezeDetector = new VideoPanel.StreamFreezeDetector();

        ByteBuffer preprocOut = ByteBuffer.allocateDirect(3 * 640 * 640 * 4).order(ByteOrder.nativeOrder());
        MemorySegment preprocOutSeg = MemorySegment.ofBuffer(preprocOut);

        Mat displayMat = new Mat();
        BufferedImage tileImg = new BufferedImage(640, 360, BufferedImage.TYPE_3BYTE_BGR);
        BufferedImage canvas = new BufferedImage(640, 360, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g2 = canvas.createGraphics();
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);

        float[][] dummyWindow = new float[SeizureDetector.SEQ_LEN][seizureDetector.getExpectedFeatureDim()];
        for (int t = 0; t < dummyWindow.length; t++) {
            for (int f = 0; f < dummyWindow[t].length; f++) {
                dummyWindow[t][f] = 0.05f * ((t + f) % 7);
            }
        }

        OpenCVFrameConverter.ToMat toMatConverter = new OpenCVFrameConverter.ToMat();
        FFmpegFrameGrabber grabber = new FFmpegFrameGrabber(videoFile);
        if (useNvdec) {
            grabber.setVideoCodecName("h264_cuvid");
        }
        grabber.start();

        int warmupFrames = 30;
        int measuredFrames = 180;
        int totalTarget = warmupFrames + measuredFrames;
        long syntheticWallMs = 1_000_000L;
        long syntheticNs = 1_000_000_000L;

        try {
            int i = 0;
            while (i < totalTarget) {
                long a0 = currentThreadAllocatedBytes();
                long t0 = System.nanoTime();
                Frame frame = grabber.grabImage();
                long t1 = System.nanoTime();
                if (frame == null) {
                    grabber.setFrameNumber(0);
                    continue;
                }
                Mat rawMat = toMatConverter.convert(frame);
                long t2 = System.nanoTime();
                long a1 = currentThreadAllocatedBytes();
                if (rawMat == null || rawMat.empty()) continue;

                boolean measure = (i >= warmupFrames);
                if (measure) {
                    decodeGrab.recordNanos(t1 - t0);
                    toMat.recordNanos(t2 - t1);
                    allocDecode.record(a1 - a0);
                }

                // 1c. Mat clone (handoff to AI worker)
                long c0 = System.nanoTime();
                Mat cloned = rawMat.clone();
                long c1 = System.nanoTime();
                if (measure) matClone.recordNanos(c1 - c0);

                // 1d. Freeze check (1 Hz)
                syntheticWallMs += 67;
                if (freezeDetector.needsSample(syntheticWallMs)) {
                    long f0 = System.nanoTime();
                    freezeDetector.checkFrame(rawMat, syntheticWallMs);
                    long f1 = System.nanoTime();
                    if (measure) freezeCheck.recordNanos(f1 - f0);
                }

                // 2a. Standalone CUDA preprocess timing
                if (yolo.isCudaEnabled()) {
                    long p0 = System.nanoTime();
                    long bgrAddr = cloned.data().address();
                    int step = (int) cloned.step();
                    MemorySegment bgrSeg = MemorySegment.ofAddress(bgrAddr).reinterpret((long) cloned.rows() * step);
                    CudaBridge.preprocessFrameForYolo(bgrSeg, cloned.cols(), cloned.rows(), step, preprocOutSeg);
                    long p1 = System.nanoTime();
                    if (measure) cudaPreproc.recordNanos(p1 - p0);
                }

                // 3. Production YoloPoseDetector.detect()
                long ay0 = currentThreadAllocatedBytes();
                long y0 = System.nanoTime();
                List<PoseDetection> dets = yolo.detect(cloned, 0.55f, 0.45f);
                long y1 = System.nanoTime();
                long ay1 = currentThreadAllocatedBytes();
                if (measure) {
                    yoloFull.recordNanos(y1 - y0);
                    allocYolo.record(ay1 - ay0);
                }

                // 4a. Tracking + Visual Gate + FFT + Transformer
                syntheticNs += 133_333_333L; // ~7.5 Hz AI cadence
                long at0 = currentThreadAllocatedBytes();
                long tr0 = System.nanoTime();
                List<TrackedPerson> people = pipeline.processFrame(cloned, dets, seizureDetector, syntheticNs);
                long tr1 = System.nanoTime();
                long at1 = currentThreadAllocatedBytes();
                if (measure) {
                    trackingTotal.recordNanos(tr1 - tr0);
                    allocTracking.record(at1 - at0);
                }

                // 4b. Standalone Transformer call
                long tx0 = System.nanoTime();
                seizureDetector.predictProbability(dummyWindow);
                long tx1 = System.nanoTime();
                if (measure) txStandalone.recordNanos(tx1 - tx0);

                cloned.release();

                // 5a. Off-EDT display downscale + BGR->BufferedImage copy
                long ad0 = currentThreadAllocatedBytes();
                long d0 = System.nanoTime();
                resize(rawMat, displayMat, new Size(640, 360), 0, 0, INTER_LINEAR);
                copyMatBgrToBufferedImage(displayMat, tileImg);
                long d1 = System.nanoTime();
                long ad1 = currentThreadAllocatedBytes();
                if (measure) {
                    displayScale.recordNanos(d1 - d0);
                    allocDisplay.record(ad1 - ad0);
                }

                // 5b. Simulated Swing paintComponent (1:1 drawImage + overlays)
                long ar0 = currentThreadAllocatedBytes();
                long r0 = System.nanoTime();
                g2.drawImage(tileImg, 0, 0, null);
                drawSimulatedOverlays(g2, people, rawMat.cols(), rawMat.rows(), 640, 360);
                long r1 = System.nanoTime();
                long ar1 = currentThreadAllocatedBytes();
                if (measure) {
                    swingRender.recordNanos(r1 - r0);
                    allocRender.record(ar1 - ar0);
                }

                i++;
            }
        } finally {
            g2.dispose();
            displayMat.release();
            freezeDetector.release();
            pipeline.reset();
            grabber.stop();
            grabber.release();
        }

        System.out.println("\nStage                                              |    Mean |     p50 |     p95 |     p99 |     Max | Alloc/call");
        System.out.println("---------------------------------------------------+---------+---------+---------+---------+---------+-----------");
        printStageRow(decodeGrab, allocDecode.meanKb());
        printStageRow(toMat, Double.NaN);
        printStageRow(matClone, Double.NaN);
        printStageRow(freezeCheck, Double.NaN);
        if (yolo.isCudaEnabled()) {
            printStageRow(cudaPreproc, Double.NaN);
        }
        printStageRow(yoloFull, allocYolo.meanKb());
        printStageRow(trackingTotal, allocTracking.meanKb());
        printStageRow(txStandalone, Double.NaN);
        printStageRow(displayScale, allocDisplay.meanKb());
        printStageRow(swingRender, allocRender.meanKb());
    }

    private void profileDecodeOnly(File videoFile, boolean useNvdec) throws Exception {
        LatencyStats nvdecGrab = new LatencyStats("1a-NVDEC. FFmpeg grabImage (h264_cuvid)");
        LatencyStats nvdecToMat = new LatencyStats("1b-NVDEC. ToMat.convert");
        OpenCVFrameConverter.ToMat toMat = new OpenCVFrameConverter.ToMat();
        FFmpegFrameGrabber grabber = new FFmpegFrameGrabber(videoFile);
        if (useNvdec) {
            grabber.setVideoCodecName("h264_cuvid");
        }
        try {
            grabber.start();
        } catch (Exception e) {
            System.out.println("NVDEC h264_cuvid unavailable in this environment: " + e.getMessage());
            return;
        }
        try {
            for (int i = 0; i < 210; i++) {
                long t0 = System.nanoTime();
                Frame f = grabber.grabImage();
                long t1 = System.nanoTime();
                if (f == null) {
                    grabber.setFrameNumber(0);
                    continue;
                }
                Mat m = toMat.convert(f);
                long t2 = System.nanoTime();
                if (m != null && !m.empty() && i >= 30) {
                    nvdecGrab.recordNanos(t1 - t0);
                    nvdecToMat.recordNanos(t2 - t1);
                }
            }
        } finally {
            grabber.stop();
            grabber.release();
        }
        printStageRow(nvdecGrab, Double.NaN);
        printStageRow(nvdecToMat, Double.NaN);
    }

    /**
     * Breaks down YOLO inference internally without changing production code:
     * measures ONNX session.run() vs outputVal.getValue() (jagged float[][][]) vs zero-copy FloatBuffer.
     */
    private void profileYoloInternals(File videoFile, boolean useCuda) throws Exception {
        System.out.println("\n--- YOLO Internal Sub-Stage Breakdown (150 frames, CUDA=" + useCuda + ") ---");
        OrtEnvironment env = OrtEnvironment.getEnvironment();
        byte[] modelBytes;
        try (InputStream is = YoloPoseDetector.class.getResourceAsStream(YoloPoseDetector.MODEL_RESOURCE)) {
            assertNotNull(is);
            modelBytes = is.readAllBytes();
        }

        OrtSession session;
        try (OrtSession.SessionOptions opts = new OrtSession.SessionOptions()) {
            opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT);
            if (useCuda) opts.addCUDA(0);
            session = env.createSession(modelBytes, opts);
        }

        String inputName = session.getInputNames().iterator().next();
        ByteBuffer directRaw = ByteBuffer.allocateDirect(3 * 640 * 640 * 4).order(ByteOrder.nativeOrder());
        FloatBuffer directFloats = directRaw.asFloatBuffer();
        MemorySegment directSeg = MemorySegment.ofBuffer(directRaw);

        // Grab 1 real 1080p frame to test repeatedly
        Mat sampleMat = grabOneMat(videoFile);
        assertNotNull(sampleMat);

        LatencyStats stPreprocCuda = new LatencyStats("YOLO-sub1a: CudaBridge.preprocessFrameForYolo");
        LatencyStats stPreprocCpu = new LatencyStats("YOLO-sub1b: CPU letterbox (OpenCV resize+CHW)");
        LatencyStats stTensorWrap = new LatencyStats("YOLO-sub2: OnnxTensor.createTensor");
        LatencyStats stSessionRun = new LatencyStats("YOLO-sub3: session.run (H2D+GPU+D2H)");
        LatencyStats stGetValue = new LatencyStats("YOLO-sub4a: outputVal.getValue() [float[][][]]");
        LatencyStats stFloatBuf = new LatencyStats("YOLO-sub4b: OnnxTensor.getFloatBuffer()");

        AllocTracker allocPreprocCpu = new AllocTracker();
        AllocTracker allocGetValue = new AllocTracker();
        AllocTracker allocFloatBuf = new AllocTracker();

        // Check YOLO input shape (static batch=1 vs dynamic batch)
        System.out.println("YOLO input info: " + session.getInputInfo().get(inputName).getInfo());
        System.out.printf("Sample frame dimensions: %dx%d (%.2f MB BGR)%n",
                sampleMat.cols(), sampleMat.rows(), (sampleMat.rows() * sampleMat.step()) / (1024.0 * 1024.0));

        Mat cpuResized = new Mat();
        float[] cpuChwScratch = new float[3 * 640 * 640];
        byte[] cpuBytesScratch = null;

        try {
            long bgrAddr = sampleMat.data().address();
            int step = (int) sampleMat.step();
            MemorySegment bgrSeg = MemorySegment.ofAddress(bgrAddr).reinterpret((long) sampleMat.rows() * step);

            float scale = Math.min(640.0f / sampleMat.cols(), 640.0f / sampleMat.rows());
            int newW = Math.min(640, Math.round(sampleMat.cols() * scale));
            int newH = Math.min(640, Math.round(sampleMat.rows() * scale));
            int padX = (640 - newW) / 2;
            int padY = (640 - newH) / 2;

            for (int i = 0; i < 180; i++) {
                boolean measure = (i >= 30);

                // CPU letterbox comparison (reusing scratch byte[] vs allocating)
                long apc0 = currentThreadAllocatedBytes();
                long pc0 = System.nanoTime();
                resize(sampleMat, cpuResized, new Size(newW, newH), 0, 0, INTER_LINEAR);
                int rStep = (int) cpuResized.step();
                if (cpuBytesScratch == null || cpuBytesScratch.length < newH * rStep) {
                    cpuBytesScratch = new byte[newH * rStep];
                }
                cpuResized.data().get(cpuBytesScratch, 0, newH * rStep);
                Arrays.fill(cpuChwScratch, 114.0f / 255.0f);
                final int spatial = 640 * 640;
                final float inv255 = 1.0f / 255.0f;
                for (int y = 0; y < newH; y++) {
                    int rowOff = y * rStep;
                    int dstRow = (y + padY) * 640 + padX;
                    for (int x = 0; x < newW; x++) {
                        int p = rowOff + x * 3;
                        int outIdx = dstRow + x;
                        cpuChwScratch[outIdx] = (cpuBytesScratch[p + 2] & 0xFF) * inv255;
                        cpuChwScratch[spatial + outIdx] = (cpuBytesScratch[p + 1] & 0xFF) * inv255;
                        cpuChwScratch[2 * spatial + outIdx] = (cpuBytesScratch[p] & 0xFF) * inv255;
                    }
                }
                directFloats.rewind();
                directFloats.put(cpuChwScratch);
                long pc1 = System.nanoTime();
                long apc1 = currentThreadAllocatedBytes();
                if (measure) {
                    stPreprocCpu.recordNanos(pc1 - pc0);
                    allocPreprocCpu.record(apc1 - apc0);
                }

                if (useCuda) {
                    long p0 = System.nanoTime();
                    CudaBridge.preprocessFrameForYolo(bgrSeg, sampleMat.cols(), sampleMat.rows(), step, directSeg);
                    long p1 = System.nanoTime();
                    if (measure) stPreprocCuda.recordNanos(p1 - p0);
                }

                directFloats.rewind();
                long tw0 = System.nanoTime();
                try (OnnxTensor tensor = OnnxTensor.createTensor(env, directFloats, new long[]{1, 3, 640, 640})) {
                    long tw1 = System.nanoTime();
                    try (OrtSession.Result res = session.run(Collections.singletonMap(inputName, tensor))) {
                        long sr1 = System.nanoTime();

                        OnnxValue outVal = res.get(0);

                        // A. Current production pattern: getValue() allocates float[1][56][8400]
                        long ag0 = currentThreadAllocatedBytes();
                        long gv0 = System.nanoTime();
                        float[][][] jagged = (float[][][]) outVal.getValue();
                        int hitsA = 0;
                        for (int col = 0; col < 8400; col++) {
                            if (jagged[0][4][col] > 0.55f) hitsA++;
                        }
                        long gv1 = System.nanoTime();
                        long ag1 = currentThreadAllocatedBytes();

                        // B. Zero-copy pattern: direct FloatBuffer scan
                        long af0 = currentThreadAllocatedBytes();
                        long fb0 = System.nanoTime();
                        FloatBuffer fb = ((OnnxTensor) outVal).getFloatBuffer();
                        int hitsB = 0;
                        int confOffset = 4 * 8400;
                        for (int col = 0; col < 8400; col++) {
                            if (fb.get(confOffset + col) > 0.55f) hitsB++;
                        }
                        long fb1 = System.nanoTime();
                        long af1 = currentThreadAllocatedBytes();

                        assertEquals(hitsA, hitsB, "FloatBuffer scan must produce identical hit count to getValue()");

                        if (measure) {
                            stTensorWrap.recordNanos(tw1 - tw0);
                            stSessionRun.recordNanos(sr1 - tw1);
                            stGetValue.recordNanos(gv1 - gv0);
                            stFloatBuf.recordNanos(fb1 - fb0);
                            allocGetValue.record(ag1 - ag0);
                            allocFloatBuf.record(af1 - af0);
                        }
                    }
                }
            }
        } finally {
            cpuResized.release();
            sampleMat.release();
            session.close();
        }

        System.out.println("Stage                                              |    Mean |     p50 |     p95 |     p99 |     Max | Alloc/call");
        System.out.println("---------------------------------------------------+---------+---------+---------+---------+---------+-----------");
        if (useCuda) printStageRow(stPreprocCuda, Double.NaN);
        printStageRow(stPreprocCpu, allocPreprocCpu.meanKb());
        printStageRow(stTensorWrap, Double.NaN);
        printStageRow(stSessionRun, Double.NaN);
        printStageRow(stGetValue, allocGetValue.meanKb());
        printStageRow(stFloatBuf, allocFloatBuf.meanKb());
    }

    private void profileTransformerCpuVsCuda(SeizureDetector cudaDetector) throws Exception {
        System.out.println("\n--- SeizureTransformer CPU EP vs CUDA EP (200 inferences, [1, 32, 85]) ---");
        OrtEnvironment env = OrtEnvironment.getEnvironment();
        byte[] modelBytes;
        try (InputStream is = SeizureDetector.class.getResourceAsStream("/seizure_transformer.onnx")) {
            assertNotNull(is);
            modelBytes = is.readAllBytes();
        }
        int dim = cudaDetector.getExpectedFeatureDim();
        float[][] win = new float[SeizureDetector.SEQ_LEN][dim];
        FloatBuffer buf = FloatBuffer.allocate(SeizureDetector.SEQ_LEN * dim);
        for (int t = 0; t < SeizureDetector.SEQ_LEN; t++) {
            for (int f = 0; f < dim; f++) {
                float v = 0.05f * ((t + f) % 7);
                win[t][f] = v;
                buf.put(v);
            }
        }

        LatencyStats stCuda = new LatencyStats("Transformer [1,32,85] CUDA EP");
        LatencyStats stCpu = new LatencyStats("Transformer [1,32,85] CPU EP");

        for (int i = 0; i < 230; i++) {
            long t0 = System.nanoTime();
            cudaDetector.predictProbability(win);
            long t1 = System.nanoTime();
            if (i >= 30) stCuda.recordNanos(t1 - t0);
        }

        try (OrtSession.SessionOptions cpuOpts = new OrtSession.SessionOptions()) {
            cpuOpts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT);
            cpuOpts.setIntraOpNumThreads(1);
            try (OrtSession cpuSession = env.createSession(modelBytes, cpuOpts)) {
                String inName = cpuSession.getInputNames().iterator().next();
                for (int i = 0; i < 230; i++) {
                    buf.rewind();
                    long t0 = System.nanoTime();
                    try (OnnxTensor tensor = OnnxTensor.createTensor(env, buf, new long[]{1, SeizureDetector.SEQ_LEN, dim});
                         OrtSession.Result res = cpuSession.run(Collections.singletonMap(inName, tensor))) {
                        float[][] probs = (float[][]) res.get(0).getValue();
                        assertTrue(probs[0][1] >= 0.0f);
                    }
                    long t1 = System.nanoTime();
                    if (i >= 30) stCpu.recordNanos(t1 - t0);
                }
            }
        }
        printStageRow(stCuda, Double.NaN);
        printStageRow(stCpu, Double.NaN);
    }

    // ── Benchmark 2: Multi-camera scaling (1, 4, 7, 10 cams) + Memory/GC ────

    @Test
    @EnabledIfSystemProperty(named = "runProfile", matches = "true")
    public void profileMultiCameraScalingAndMemory() throws Exception {
        org.bytedeco.ffmpeg.global.avutil.av_log_set_level(org.bytedeco.ffmpeg.global.avutil.AV_LOG_ERROR);
        List<File> videos = findExistingVideos();
        assertFalse(videos.isEmpty(), "Need test videos under TestVideos/");

        System.out.println("\n========================================================================");
        System.out.println("BENCHMARK 2: MULTI-CAMERA SCALING (15 fps decode, 7.5 fps AI target/cam)");
        System.out.println("========================================================================");

        try (YoloPoseDetector yolo = new YoloPoseDetector();
             SeizureDetector seizureDetector = new SeizureDetector()) {

            // Warmup JIT & CUDA once
            Mat warm = grabOneMat(videos.get(0));
            if (warm != null) {
                for (int i = 0; i < 15; i++) yolo.detect(warm, 0.55f, 0.45f);
                warm.release();
            }

            int[] cameraCounts = {1, 4, 7, 10, 12};
            for (int n : cameraCounts) {
                runMultiCameraScenario(n, false, 15, videos, yolo, seizureDetector);
            }

            // Compare NVDEC decode vs CPU decode at 7 cameras (typical home setup)
            if (yolo.isCudaEnabled()) {
                System.out.println("\n--- 7-Camera Comparison with NVDEC (h264_cuvid) ---");
                runMultiCameraScenario(7, true, 15, videos, yolo, seizureDetector);
            }
        }
    }

    private void runMultiCameraScenario(int numCameras, boolean useNvdec, int durationSec,
                                        List<File> videos, YoloPoseDetector yolo,
                                        SeizureDetector seizureDetector) throws Exception {
        System.gc();
        Thread.sleep(300);

        GcSnapshot gcStart = GcSnapshot.capture();
        long startWallNs = System.nanoTime();
        AtomicBoolean running = new AtomicBoolean(true);

        AtomicLong totalGrabbedFrames = new AtomicLong();
        AtomicLong totalGrabberBehind = new AtomicLong();
        AtomicLong totalAiOffered = new AtomicLong();
        AtomicLong totalAiDropped = new AtomicLong();
        AtomicLong totalAiProcessed = new AtomicLong();
        AtomicLong totalAiDetectNs = new AtomicLong();
        AtomicLong totalAiTrackingNs = new AtomicLong();
        AtomicLong totalAllocBytes = new AtomicLong();

        List<Thread> threads = new ArrayList<>();
        CountDownLatch startedLatch = new CountDownLatch(numCameras);

        // Background telemetry sampler (CPU % + nvidia-smi GPU/VRAM/Decoder %)
        List<Double> cpuSamples = Collections.synchronizedList(new ArrayList<>());
        List<GpuSample> gpuSamples = Collections.synchronizedList(new ArrayList<>());
        com.sun.management.OperatingSystemMXBean osBean =
                (com.sun.management.OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean();
        long myPid = ProcessHandle.current().pid();

        ScheduledExecutorService telemetry = Executors.newSingleThreadScheduledExecutor();
        telemetry.scheduleAtFixedRate(() -> {
            double cpu = osBean.getProcessCpuLoad();
            if (cpu >= 0) cpuSamples.add(cpu * 100.0);
            GpuSample gs = sampleNvidiaSmi(myPid);
            if (gs != null) gpuSamples.add(gs);
        }, 1000, 1000, TimeUnit.MILLISECONDS);

        for (int cam = 0; cam < numCameras; cam++) {
            final int camIdx = cam;
            final File clip = videos.get(cam % videos.size());
            final boolean visible = (cam < 4); // 2x2 visible grid; remaining cams run background AI
            final AtomicReference<Mat> latestSlot = new AtomicReference<>();
            final Object signal = new Object();

            Thread aiThread = new Thread(() -> {
                long tid = Thread.currentThread().threadId();
                long allocStart = getThreadAllocatedBytes(tid);
                TrackingPipeline tp = new TrackingPipeline(true);
                tp.setUseCudaMotion(yolo.isCudaEnabled());
                try {
                    while (running.get()) {
                        Mat m = latestSlot.getAndSet(null);
                        if (m == null) {
                            synchronized (signal) {
                                if (!running.get()) break;
                                try { signal.wait(50); } catch (InterruptedException ignored) { break; }
                            }
                            continue;
                        }
                        try {
                            long t0 = System.nanoTime();
                            List<PoseDetection> dets = yolo.detect(m, 0.55f, 0.45f);
                            long t1 = System.nanoTime();
                            tp.processFrame(m, dets, seizureDetector, t1);
                            long t2 = System.nanoTime();
                            totalAiDetectNs.addAndGet(t1 - t0);
                            totalAiTrackingNs.addAndGet(t2 - t1);
                            totalAiProcessed.incrementAndGet();
                        } finally {
                            m.release();
                        }
                    }
                } finally {
                    Mat leftover = latestSlot.getAndSet(null);
                    if (leftover != null) leftover.release();
                    tp.reset();
                    totalAllocBytes.addAndGet(Math.max(0L, getThreadAllocatedBytes(tid) - allocStart));
                }
            }, "bench-ai-" + camIdx);
            aiThread.setDaemon(true);
            aiThread.start();
            threads.add(aiThread);

            Thread grabThread = new Thread(() -> {
                long tid = Thread.currentThread().threadId();
                long allocStart = getThreadAllocatedBytes(tid);
                OpenCVFrameConverter.ToMat toMat = new OpenCVFrameConverter.ToMat();
                Mat dispMat = new Mat();
                BufferedImage dispBuf = new BufferedImage(640, 360, BufferedImage.TYPE_3BYTE_BGR);
                FFmpegFrameGrabber grabber = new FFmpegFrameGrabber(clip);
                if (useNvdec) {
                    grabber.setVideoCodecName("h264_cuvid");
                }
                try {
                    grabber.start();
                } catch (Exception e) {
                    if (useNvdec) {
                        try {
                            grabber.release();
                            grabber = new FFmpegFrameGrabber(clip);
                            grabber.start();
                        } catch (Exception ex) {
                            startedLatch.countDown();
                            return;
                        }
                    } else {
                        startedLatch.countDown();
                        return;
                    }
                }
                startedLatch.countDown();
                try {
                    long frameIntervalNs = 66_666_667L; // 15 fps camera cadence
                    long nextDeadlineNs = System.nanoTime();
                    int frameIdx = 0;
                    while (running.get()) {
                        Frame f = grabber.grabImage();
                        if (f == null) {
                            grabber.setFrameNumber(0);
                            continue;
                        }
                        Mat raw = toMat.convert(f);
                        if (raw == null || raw.empty()) continue;

                        frameIdx++;
                        totalGrabbedFrames.incrementAndGet();

                        if (frameIdx == 1 || frameIdx % 2 != 0) {
                            totalAiOffered.incrementAndGet();
                            Mat cloned = raw.clone();
                            Mat dropped = latestSlot.getAndSet(cloned);
                            if (dropped != null) {
                                dropped.release();
                                totalAiDropped.incrementAndGet();
                            }
                            synchronized (signal) {
                                signal.notify();
                            }
                        }

                        if (visible) {
                            resize(raw, dispMat, new Size(640, 360), 0, 0, INTER_LINEAR);
                            copyMatBgrToBufferedImage(dispMat, dispBuf);
                        }

                        nextDeadlineNs += frameIntervalNs;
                        long remNs = nextDeadlineNs - System.nanoTime();
                        if (remNs > 1_000_000L) {
                            LockSupportSleep(remNs);
                        } else if (remNs < -frameIntervalNs) {
                            totalGrabberBehind.incrementAndGet();
                            nextDeadlineNs = System.nanoTime();
                        }
                    }
                } catch (Exception ignored) {
                } finally {
                    dispMat.release();
                    try { grabber.stop(); grabber.release(); } catch (Exception ignored) {}
                    totalAllocBytes.addAndGet(Math.max(0L, getThreadAllocatedBytes(tid) - allocStart));
                }
            }, "bench-grab-" + camIdx);
            grabThread.setDaemon(true);
            grabThread.start();
            threads.add(grabThread);
        }

        startedLatch.await(15, TimeUnit.SECONDS);
        Thread.sleep(durationSec * 1000L);

        // Capture steady-state memory snapshot BEFORE stopping threads
        MemBreakdown mem = MemBreakdown.capture(myPid);
        running.set(false);

        for (Thread t : threads) {
            t.join(5000);
        }
        telemetry.shutdownNow();

        double elapsedSec = (System.nanoTime() - startWallNs) / 1e9;
        GcSnapshot gcEnd = GcSnapshot.capture();
        long gcCount = gcEnd.count - gcStart.count;
        long gcTimeMs = gcEnd.timeMs - gcStart.timeMs;

        double grabFpsPerCam = totalGrabbedFrames.get() / (elapsedSec * numCameras);
        double aiFpsPerCam = totalAiProcessed.get() / (elapsedSec * numCameras);
        double aiTotalFps = totalAiProcessed.get() / elapsedSec;
        double dropPct = totalAiOffered.get() > 0 ? (100.0 * totalAiDropped.get() / totalAiOffered.get()) : 0.0;
        double meanDetectMs = totalAiProcessed.get() > 0 ? (totalAiDetectNs.get() / 1e6 / totalAiProcessed.get()) : 0.0;
        double meanTrackMs = totalAiProcessed.get() > 0 ? (totalAiTrackingNs.get() / 1e6 / totalAiProcessed.get()) : 0.0;
        double allocMbPerSec = (totalAllocBytes.get() / (1024.0 * 1024.0)) / elapsedSec;
        double avgCpuPct = cpuSamples.stream().mapToDouble(d -> d).average().orElse(0.0);
        double avgGpuPct = gpuSamples.stream().mapToDouble(g -> g.gpuUtil).average().orElse(-1.0);
        double avgMemUtilPct = gpuSamples.stream().mapToDouble(g -> g.memUtil).average().orElse(-1.0);
        double avgDecPct = gpuSamples.stream().mapToDouble(g -> g.decUtil).average().orElse(-1.0);
        double peakVramMb = gpuSamples.stream().mapToDouble(g -> g.procVramMb).max().orElse(mem.gpuVramMb);

        System.out.printf("%n[Scenario: %d cam(s), decode=%s, %.1fs]%n",
                numCameras, useNvdec ? "NVDEC" : "CPU", elapsedSec);
        System.out.printf("  Throughput : Grab=%.2f fps/cam (target 15.0, behind=%d) | AI=%.2f fps/cam (target 7.5, total=%.1f inf/s, dropped=%.1f%%)%n",
                grabFpsPerCam, totalGrabberBehind.get(), aiFpsPerCam, aiTotalFps, dropPct);
        System.out.printf("  AI Latency : YOLO detect() mean=%.2f ms (incl. lock wait) | Tracking+FFT+TX mean=%.2f ms%n",
                meanDetectMs, meanTrackMs);
        System.out.printf("  Compute    : Process CPU=%.1f%% (of 16 logical CPUs) | GPU=%.1f%% | GPU MemBus=%.1f%% | NVDEC=%.1f%%%n",
                avgCpuPct, avgGpuPct, avgMemUtilPct, avgDecPct);
        System.out.printf("  GC & Alloc : GC pauses=%d (%d ms total, %.2f%% wall time, detail=%s) | Heap alloc rate=%.1f MB/s%n",
                gcCount, gcTimeMs, (100.0 * gcTimeMs) / (elapsedSec * 1000.0),
                GcSnapshot.diffSummary(gcStart, gcEnd), allocMbPerSec);
        System.out.printf("  Memory     : Process RSS=%.0f MiB (HWM=%.0f MiB) | JVM Heap=%.0f/%.0f MiB | NonHeap=%.0f MiB | DirectBuf=%.0f MiB | NativeOffHeap~=%.0f MiB | GPU VRAM=%.0f MiB%n",
                mem.rssMb, mem.hwmMb, mem.heapUsedMb, mem.heapCommittedMb,
                mem.nonHeapCommittedMb, mem.directBufMb, mem.nativeOffHeapMb, peakVramMb);
    }

    // ── Benchmark 3: Verify thread_local CUDA buffer retention on thread exit ──

    @Test
    @EnabledIfSystemProperty(named = "runProfile", matches = "true")
    public void profileNativeCudaThreadLocalRetention() throws Exception {
        File videoFile = findFirstExistingVideo();
        assertNotNull(videoFile);
        Mat sample = grabOneMat(videoFile);
        assertNotNull(sample);

        long myPid = ProcessHandle.current().pid();
        System.out.println("\n========================================================================");
        System.out.println("BENCHMARK 3: NATIVE CUDA thread_local BUFFER RETENTION ON THREAD EXIT");
        System.out.println("========================================================================");

        // Test A: Explicit CUDA preprocess path (verifies RAII destructor in optical_flow.cu)
        try (YoloPoseDetector yoloCudaPre = YoloPoseDetector.createWithCudaPreprocess(true)) {
            if (!yoloCudaPre.isCudaEnabled()) {
                System.out.println("CUDA unavailable — skipping native thread_local VRAM test.");
                return;
            }
            yoloCudaPre.detect(sample, 0.55f, 0.45f);
            Thread.sleep(300);
            MemBreakdown before = MemBreakdown.capture(myPid);

            int reconnectThreads = 10;
            for (int i = 0; i < reconnectThreads; i++) {
                Thread t = new Thread(() -> yoloCudaPre.detect(sample, 0.55f, 0.45f), "sim-reconnect-cuda-" + i);
                t.start();
                t.join();
            }
            System.gc();
            Thread.sleep(500);
            MemBreakdown after = MemBreakdown.capture(myPid);

            System.out.printf("  [CUDA preprocess + RAII] Before %d ephemeral threads: RSS=%.0f MiB | GPU VRAM=%.0f MiB%n",
                    reconnectThreads, before.rssMb, before.gpuVramMb);
            System.out.printf("  [CUDA preprocess + RAII] After  %d ephemeral threads: RSS=%.0f MiB (%+.0f MiB) | GPU VRAM=%.0f MiB (%+.0f MiB)%n",
                    reconnectThreads, after.rssMb, (after.rssMb - before.rssMb),
                    after.gpuVramMb, (after.gpuVramMb - before.gpuVramMb));
            assertTrue((after.gpuVramMb - before.gpuVramMb) < 32.0,
                    "RAII CUDA cleanup should prevent VRAM growth across ephemeral threads.");
        }

        // Test B: Default CPU-letterbox path (verifies zero CUDA thread_local allocation at all)
        try (YoloPoseDetector yoloDefault = new YoloPoseDetector()) {
            yoloDefault.detect(sample, 0.55f, 0.45f);
            Thread.sleep(300);
            MemBreakdown before = MemBreakdown.capture(myPid);

            int reconnectThreads = 10;
            for (int i = 0; i < reconnectThreads; i++) {
                Thread t = new Thread(() -> yoloDefault.detect(sample, 0.55f, 0.45f), "sim-reconnect-def-" + i);
                t.start();
                t.join();
            }
            System.gc();
            Thread.sleep(500);
            MemBreakdown after = MemBreakdown.capture(myPid);

            System.out.printf("  [Default CPU letterbox]  Before %d ephemeral threads: RSS=%.0f MiB | GPU VRAM=%.0f MiB%n",
                    reconnectThreads, before.rssMb, before.gpuVramMb);
            System.out.printf("  [Default CPU letterbox]  After  %d ephemeral threads: RSS=%.0f MiB (%+.0f MiB) | GPU VRAM=%.0f MiB (%+.0f MiB)%n",
                    reconnectThreads, after.rssMb, (after.rssMb - before.rssMb),
                    after.gpuVramMb, (after.gpuVramMb - before.gpuVramMb));
        } finally {
            sample.release();
        }
    }

    // ── Benchmark 4: Detection Parity Verification (CPU vs CUDA optimizations) ──

    @Test
    @EnabledIfSystemProperty(named = "runProfile", matches = "true")
    public void verifyDetectionParityAfterOptimizations() throws Exception {
        org.bytedeco.ffmpeg.global.avutil.av_log_set_level(org.bytedeco.ffmpeg.global.avutil.AV_LOG_ERROR);
        File videoFile = findFirstExistingVideo();
        assertNotNull(videoFile);

        System.out.println("\n========================================================================");
        System.out.println("BENCHMARK 4: DETECTION PARITY VERIFICATION (PHASE 1 OPTIMIZATIONS)");
        System.out.println("========================================================================");

        // 4A. YOLO CPU letterbox vs CUDA letterbox parity on 25 real 1080p frames
        try (YoloPoseDetector yoloCpuPre = YoloPoseDetector.createWithCudaPreprocess(false);
             YoloPoseDetector yoloCudaPre = YoloPoseDetector.createWithCudaPreprocess(true)) {
            if (yoloCudaPre.isCudaPreprocessEnabled()) {
                OpenCVFrameConverter.ToMat toMat = new OpenCVFrameConverter.ToMat();
                int comparedFrames = 0;
                int matchedPeople = 0;
                double minIoU = 1.0;
                double sumKptErrPx = 0.0;
                int kptCount = 0;
                int countMismatchFrames = 0;

                try (FFmpegFrameGrabber g = new FFmpegFrameGrabber(videoFile)) {
                    g.start();
                    for (int fIdx = 0; fIdx < 250 && comparedFrames < 25; fIdx++) {
                        Frame f = g.grabImage();
                        if (f == null) break;
                        if (fIdx % 8 != 0) continue;
                        Mat m = toMat.convert(f);
                        if (m == null || m.empty()) continue;

                        List<PoseDetection> dCpu = yoloCpuPre.detect(m, 0.55f, 0.45f);
                        List<PoseDetection> dCuda = yoloCudaPre.detect(m, 0.55f, 0.45f);
                        comparedFrames++;
                        if (dCpu.size() != dCuda.size()) {
                            countMismatchFrames++;
                        }
                        for (PoseDetection a : dCpu) {
                            PoseDetection best = null;
                            double bestIoU = 0.0;
                            for (PoseDetection b : dCuda) {
                                double iou = TrackingPipeline.calculateIoU(a.bounds, b.bounds);
                                if (iou > bestIoU) {
                                    bestIoU = iou;
                                    best = b;
                                }
                            }
                            if (best != null && bestIoU > 0.5) {
                                matchedPeople++;
                                minIoU = Math.min(minIoU, bestIoU);
                                for (int k = 0; k < 17; k++) {
                                    if (a.keypoints[k][2] > 0.45f && best.keypoints[k][2] > 0.45f) {
                                        double dx = a.keypoints[k][0] - best.keypoints[k][0];
                                        double dy = a.keypoints[k][1] - best.keypoints[k][1];
                                        sumKptErrPx += Math.hypot(dx, dy);
                                        kptCount++;
                                    }
                                }
                            }
                        }
                    }
                }
                double meanKptErrPx = (kptCount > 0) ? (sumKptErrPx / kptCount) : 0.0;
                System.out.printf("  YOLO CPU vs CUDA letterbox (%d frames, %d matched people): countMismatch=%d, minBoxIoU=%.4f, meanKptDelta=%.2f px (on 1920x1080)%n",
                        comparedFrames, matchedPeople, countMismatchFrames, minIoU, meanKptErrPx);
                assertTrue(matchedPeople > 0, "Expected at least one matched person in sample video.");
                assertTrue(minIoU >= 0.90, "Expected high bounding-box IoU parity, got " + minIoU);
                assertTrue(meanKptErrPx < 4.0, "Expected sub-4px mean keypoint parity on 1080p, got " + meanKptErrPx);
            }
        }

        // 4B. SeizureDetector CPU EP vs CUDA EP exact probability parity across 100 windows
        try (SeizureDetector txCpu = SeizureDetector.createWithCudaPreference(false);
             SeizureDetector txCuda = SeizureDetector.createWithCudaPreference(true)) {
            int dim = txCpu.getExpectedFeatureDim();
            Random rng = new Random(42L);
            float maxAbsDiff = 0.0f;
            int labelFlips = 0;
            int numWindows = 100;
            for (int w = 0; w < numWindows; w++) {
                float[][] window = new float[SeizureDetector.SEQ_LEN][dim];
                for (int t = 0; t < SeizureDetector.SEQ_LEN; t++) {
                    for (int d = 0; d < dim; d++) {
                        window[t][d] = (rng.nextFloat() - 0.5f) * 1.5f;
                    }
                }
                float pCpu = txCpu.predictProbability(window);
                float pCuda = txCuda.predictProbability(window);
                float diff = Math.abs(pCpu - pCuda);
                if (diff > maxAbsDiff) maxAbsDiff = diff;
                if ((pCpu >= SeizureDetector.SEIZURE_THRESHOLD) != (pCuda >= SeizureDetector.SEIZURE_THRESHOLD)) {
                    labelFlips++;
                }
            }
            System.out.printf("  SeizureTransformer CPU vs CUDA (%d windows, dim=%d, cudaReady=%s): max|dP|=%.7f, thresholdFlips=%d%n",
                    numWindows, dim, txCuda.isCudaEnabled(), maxAbsDiff, labelFlips);
            assertTrue(maxAbsDiff < 1e-4f, "Expected CPU/CUDA Transformer parity < 1e-4, got " + maxAbsDiff);
            assertEquals(0, labelFlips, "CPU and CUDA Transformer must agree on every threshold decision.");
        }
    }

    // ── Helpers ─────────────────────────────────────────────────────────────

    private static void LockSupportSleep(long nanos) {
        java.util.concurrent.locks.LockSupport.parkNanos(nanos);
    }

    private static File findFirstExistingVideo() {
        for (String p : SAMPLE_1080P_VIDEOS) {
            File f = new File(p);
            if (f.isFile()) return f;
        }
        return null;
    }

    private static List<File> findExistingVideos() {
        List<File> out = new ArrayList<>();
        for (String p : SAMPLE_1080P_VIDEOS) {
            File f = new File(p);
            if (f.isFile()) out.add(f);
        }
        return out;
    }

    private static Mat grabOneMat(File videoFile) throws Exception {
        OpenCVFrameConverter.ToMat toMat = new OpenCVFrameConverter.ToMat();
        try (FFmpegFrameGrabber g = new FFmpegFrameGrabber(videoFile)) {
            g.start();
            for (int i = 0; i < 30; i++) {
                Frame f = g.grabImage();
                if (f == null) break;
                Mat m = toMat.convert(f);
                if (m != null && !m.empty()) {
                    return m.clone();
                }
            }
        }
        return null;
    }

    private static void copyMatBgrToBufferedImage(Mat bgrMat, BufferedImage dest) {
        byte[] destBytes = ((DataBufferByte) dest.getRaster().getDataBuffer()).getData();
        int rows = bgrMat.rows();
        int rowBytes = bgrMat.cols() * 3;
        int step = (int) bgrMat.step();
        if (step == rowBytes) {
            bgrMat.data().get(destBytes, 0, rows * rowBytes);
        } else {
            for (int r = 0; r < rows; r++) {
                bgrMat.data().position((long) r * step).get(destBytes, r * rowBytes, rowBytes);
            }
            bgrMat.data().position(0);
        }
    }

    private static void drawSimulatedOverlays(Graphics2D g2, List<TrackedPerson> people,
                                              int srcW, int srcH, int dstW, int dstH) {
        double ratio = Math.min((double) dstW / srcW, (double) dstH / srcH);
        g2.setColor(new Color(10, 15, 26, 185));
        g2.fillRoundRect(8, 8, 210, 24, 10, 10);
        g2.setColor(Color.WHITE);
        g2.drawString("Camera | 15.0 fps | CPU", 24, 24);
        int[][] edges = {{5, 6}, {5, 7}, {7, 9}, {6, 8}, {8, 10}, {11, 12}, {5, 11}, {6, 12}};
        for (TrackedPerson p : people) {
            Rectangle b = p.getBounds();
            if (b != null) {
                g2.setColor(Color.GREEN);
                g2.drawRect((int) (b.x * ratio), (int) (b.y * ratio),
                        (int) (b.width * ratio), (int) (b.height * ratio));
            }
            float[][] kpts = p.getLastKeypoints();
            if (kpts != null && kpts.length >= 17) {
                g2.setColor(new Color(52, 211, 153, 200));
                for (int[] e : edges) {
                    if (kpts[e[0]][2] > 0.3f && kpts[e[1]][2] > 0.3f) {
                        g2.drawLine((int) (kpts[e[0]][0] * ratio), (int) (kpts[e[0]][1] * ratio),
                                (int) (kpts[e[1]][0] * ratio), (int) (kpts[e[1]][1] * ratio));
                    }
                }
            }
        }
    }

    private static void printStageRow(LatencyStats s, double allocKb) {
        String allocStr = Double.isNaN(allocKb) ? "      n/a" : String.format("%7.1f KB", allocKb);
        System.out.printf("%-50s | %6.2fms | %6.2fms | %6.2fms | %6.2fms | %6.2fms | %s%n",
                s.name, s.meanMs(), s.percentileMs(50), s.percentileMs(95),
                s.percentileMs(99), s.maxMs(), allocStr);
    }

    private static long currentThreadAllocatedBytes() {
        return getThreadAllocatedBytes(Thread.currentThread().threadId());
    }

    private static long getThreadAllocatedBytes(long tid) {
        ThreadMXBean bean = ManagementFactory.getThreadMXBean();
        if (bean instanceof com.sun.management.ThreadMXBean sunBean
                && sunBean.isThreadAllocatedMemorySupported()) {
            return sunBean.getThreadAllocatedBytes(tid);
        }
        return 0L;
    }

    private static GpuSample sampleNvidiaSmi(long myPid) {
        try {
            Process p = new ProcessBuilder("nvidia-smi",
                    "--query-gpu=utilization.gpu,utilization.memory,utilization.decoder",
                    "--format=csv,noheader,nounits").start();
            String line;
            try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                line = br.readLine();
            }
            p.waitFor(2, TimeUnit.SECONDS);
            if (line == null || line.isBlank()) return null;
            String[] parts = line.split(",");
            double gpu = parseDoubleSafe(parts, 0);
            double mem = parseDoubleSafe(parts, 1);
            double dec = parseDoubleSafe(parts, 2);
            double vram = queryProcessVramMb(myPid);
            return new GpuSample(gpu, mem, dec, vram);
        } catch (Exception e) {
            return null;
        }
    }

    private static double queryProcessVramMb(long myPid) {
        try {
            Process p = new ProcessBuilder("nvidia-smi",
                    "--query-compute-apps=pid,used_memory",
                    "--format=csv,noheader,nounits").start();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                String line;
                while ((line = br.readLine()) != null) {
                    String[] parts = line.split(",");
                    if (parts.length >= 2 && parts[0].trim().equals(String.valueOf(myPid))) {
                        return parseDoubleSafe(parts, 1);
                    }
                }
            }
            p.waitFor(2, TimeUnit.SECONDS);
        } catch (Exception ignored) {
        }
        return 0.0;
    }

    private static double parseDoubleSafe(String[] parts, int idx) {
        if (idx >= parts.length) return 0.0;
        try {
            return Double.parseDouble(parts[idx].trim());
        } catch (NumberFormatException e) {
            return 0.0;
        }
    }

    private record GpuSample(double gpuUtil, double memUtil, double decUtil, double procVramMb) {}

    private record GcSnapshot(long count, long timeMs, Map<String, long[]> byCollector) {
        static GcSnapshot capture() {
            long c = 0, t = 0;
            Map<String, long[]> map = new LinkedHashMap<>();
            for (GarbageCollectorMXBean gc : ManagementFactory.getGarbageCollectorMXBeans()) {
                long gcC = Math.max(0L, gc.getCollectionCount());
                long gcT = Math.max(0L, gc.getCollectionTime());
                c += gcC;
                t += gcT;
                map.put(gc.getName(), new long[]{gcC, gcT});
            }
            return new GcSnapshot(c, t, map);
        }

        static String diffSummary(GcSnapshot a, GcSnapshot b) {
            StringBuilder sb = new StringBuilder();
            for (Map.Entry<String, long[]> e : b.byCollector.entrySet()) {
                long[] prev = a.byCollector.getOrDefault(e.getKey(), new long[]{0L, 0L});
                long dc = e.getValue()[0] - prev[0];
                long dt = e.getValue()[1] - prev[1];
                if (dc > 0) {
                    if (!sb.isEmpty()) sb.append(", ");
                    sb.append(e.getKey()).append("=").append(dc).append("x/").append(dt).append("ms");
                }
            }
            return sb.isEmpty() ? "none" : sb.toString();
        }
    }

    private record MemBreakdown(double rssMb, double hwmMb, double heapUsedMb, double heapCommittedMb,
                                double nonHeapCommittedMb, double directBufMb, double nativeOffHeapMb,
                                double gpuVramMb) {
        static MemBreakdown capture(long pid) {
            MemoryMXBean mem = ManagementFactory.getMemoryMXBean();
            double heapUsed = mem.getHeapMemoryUsage().getUsed() / (1024.0 * 1024.0);
            double heapComm = mem.getHeapMemoryUsage().getCommitted() / (1024.0 * 1024.0);
            double nonHeapComm = mem.getNonHeapMemoryUsage().getCommitted() / (1024.0 * 1024.0);
            double directMb = 0.0;
            for (BufferPoolMXBean bp : ManagementFactory.getPlatformMXBeans(BufferPoolMXBean.class)) {
                if ("direct".equals(bp.getName())) {
                    directMb = bp.getMemoryUsed() / (1024.0 * 1024.0);
                }
            }
            double rssMb = 0.0, hwmMb = 0.0;
            try {
                for (String line : Files.readAllLines(Path.of("/proc/self/status"))) {
                    if (line.startsWith("VmRSS:")) {
                        rssMb = parseProcKb(line) / 1024.0;
                    } else if (line.startsWith("VmHWM:")) {
                        hwmMb = parseProcKb(line) / 1024.0;
                    }
                }
            } catch (Exception ignored) {
            }
            double nativeOffHeap = Math.max(0.0, rssMb - heapComm - nonHeapComm);
            double vramMb = queryProcessVramMb(pid);
            return new MemBreakdown(rssMb, hwmMb, heapUsed, heapComm, nonHeapComm, directMb, nativeOffHeap, vramMb);
        }

        private static double parseProcKb(String line) {
            String[] toks = line.trim().split("\\s+");
            return (toks.length >= 2) ? Double.parseDouble(toks[1]) : 0.0;
        }
    }

    static class LatencyStats {
        final String name;
        private final List<Long> nanos = new ArrayList<>();

        LatencyStats(String name) {
            this.name = name;
        }

        void recordNanos(long ns) {
            nanos.add(ns);
        }

        int count() {
            return nanos.size();
        }

        double meanMs() {
            if (nanos.isEmpty()) return 0.0;
            long sum = 0;
            for (long n : nanos) sum += n;
            return (sum / 1e6) / nanos.size();
        }

        double maxMs() {
            if (nanos.isEmpty()) return 0.0;
            long max = 0;
            for (long n : nanos) if (n > max) max = n;
            return max / 1e6;
        }

        double percentileMs(double pct) {
            if (nanos.isEmpty()) return 0.0;
            long[] sorted = new long[nanos.size()];
            for (int i = 0; i < nanos.size(); i++) sorted[i] = nanos.get(i);
            Arrays.sort(sorted);
            int idx = (int) Math.ceil((pct / 100.0) * sorted.length) - 1;
            idx = Math.max(0, Math.min(sorted.length - 1, idx));
            return sorted[idx] / 1e6;
        }
    }

    private static class AllocTracker {
        private long totalBytes = 0L;
        private int count = 0;

        void record(long bytes) {
            if (bytes >= 0) {
                totalBytes += bytes;
                count++;
            }
        }

        double meanKb() {
            return count == 0 ? 0.0 : (totalBytes / 1024.0) / count;
        }
    }
}

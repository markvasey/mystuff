package com.tapoviewer.math;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtSession;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.bytedeco.javacpp.indexer.FloatIndexer;
import org.bytedeco.opencv.opencv_core.Mat;
import org.bytedeco.opencv.opencv_core.Rect;
import org.bytedeco.opencv.opencv_core.Scalar;
import org.bytedeco.opencv.opencv_core.Size;
import org.bytedeco.opencv.opencv_objdetect.FaceDetectorYN;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.awt.Rectangle;
import java.io.File;
import java.io.InputStream;
import java.nio.FloatBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.bytedeco.opencv.global.opencv_calib3d.estimateAffinePartial2D;
import static org.bytedeco.opencv.global.opencv_core.CV_32FC2;
import static org.bytedeco.opencv.global.opencv_imgproc.INTER_LINEAR;
import static org.bytedeco.opencv.global.opencv_imgproc.resize;
import static org.bytedeco.opencv.global.opencv_imgproc.warpAffine;

/**
 * Local 100%-offline household face recognition engine (GitHub Issue #15):
 * <ul>
 *   <li><b>Face detection &amp; 5-point landmarks:</b> OpenCV {@code YuNet} ({@code /yunet.onnx}, 228 KB)</li>
 *   <li><b>Face embedding:</b> InsightFace {@code ArcFace w600k_mbf} ({@code /w600k_mbf.onnx}, 13 MB, 512-D)</li>
 *   <li><b>Local enrollment store:</b> gitignored {@code identities/embeddings.json} (generated via
 *       {@code Scripts/enroll_identities.py})</li>
 * </ul>
 *
 * <p>Implements an asymmetric 3-state fail-safe classifier ({@link IdentityRole#PRIMARY},
 * {@link IdentityRole#FAMILY}, {@link IdentityRole#UNKNOWN}): unidentified faces always remain
 * alert-safe, while enrolled non-epileptic household members can be safely suppressed on shared cameras.</p>
 */
public class FaceIdentityDetector implements AutoCloseable {
    private static final Logger logger = LoggerFactory.getLogger(FaceIdentityDetector.class);

    public static final String YUNET_RESOURCE = "/yunet.onnx";
    public static final String ARCFACE_RESOURCE = "/w600k_mbf.onnx";
    public static final String DEFAULT_EMBEDDINGS_PATH = "identities/embeddings.json";
    public static final int EMBEDDING_DIM = 512;
    public static final int ALIGNED_SIZE = 112;

    // Conservative similarity thresholds calibrated on 4-person household benchmark (Issue #15)
    public static final float PRIMARY_MIN_SIM = 0.35f;
    public static final float PRIMARY_MIN_MARGIN = 0.06f;
    public static final float FAMILY_MIN_SIM = 0.34f;
    public static final float FAMILY_PROFILE_MIN_SIM = 0.27f;
    public static final float FAMILY_PROFILE_MAX_PRIMARY = 0.14f;
    public static final float FAMILY_PROFILE_MIN_MARGIN = 0.14f;
    public static final float FAMILY_MAX_PRIMARY_SIM = 0.28f;
    public static final float MIN_FACE_DET_SCORE = 0.58f;

    // Standard InsightFace 5-point alignment template for 112x112 crops
    private static final float[][] ARCFACE_DST_5PT = {
            {38.2946f, 51.6963f},
            {73.5318f, 51.5014f},
            {56.0252f, 71.7366f},
            {41.5493f, 92.3655f},
            {70.7299f, 92.2041f},
    };

    public enum IdentityRole {
        PRIMARY,
        FAMILY,
        UNKNOWN
    }

    public record IdentityMatch(String name, IdentityRole role, float similarity, float marginOverRunnerUp) {
        public static final IdentityMatch UNKNOWN = new IdentityMatch(null, IdentityRole.UNKNOWN, 0.0f, 0.0f);

        public boolean isKnown() {
            return role != IdentityRole.UNKNOWN && name != null && !name.isBlank();
        }
    }

    public record IdentityProfile(String name, IdentityRole role, float[] centroid, List<float[]> embeddings) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    static class StoredBank {
        public String model;
        public int embeddingDim = EMBEDDING_DIM;
        public List<StoredProfile> profiles = new ArrayList<>();
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    static class StoredProfile {
        public String name;
        public String role;
        public float[] centroid;
        public List<float[]> embeddings = new ArrayList<>();
    }

    private final OrtEnvironment env;
    private final OrtSession arcSession;
    private final String arcInputName;
    private final boolean cudaEnabled;
    private final FaceDetectorYN faceDetector;
    private final List<IdentityProfile> profiles;
    private final Object detectorLock = new Object();
    private final ThreadLocal<float[]> chwScratch = ThreadLocal.withInitial(
            () -> new float[3 * ALIGNED_SIZE * ALIGNED_SIZE]);

    public FaceIdentityDetector() {
        this(new File(DEFAULT_EMBEDDINGS_PATH));
    }

    public FaceIdentityDetector(File embeddingsFile) {
        List<IdentityProfile> loadedProfiles = loadProfiles(embeddingsFile);
        this.profiles = Collections.unmodifiableList(loadedProfiles);

        if (loadedProfiles.isEmpty()) {
            this.env = null;
            this.arcSession = null;
            this.arcInputName = null;
            this.cudaEnabled = false;
            this.faceDetector = null;
            logger.info("FaceIdentityDetector: no household profiles found at {} (identity recognition standby).",
                    embeddingsFile.getPath());
            return;
        }

        OrtSession createdSession = null;
        boolean cudaOk = false;
        FaceDetectorYN createdDetector = null;
        OrtEnvironment createdEnv = null;
        String inputName = null;

        try {
            byte[] yunetBytes;
            try (InputStream is = FaceIdentityDetector.class.getResourceAsStream(YUNET_RESOURCE)) {
                if (is == null) throw new RuntimeException("Missing resource " + YUNET_RESOURCE);
                yunetBytes = is.readAllBytes();
            }
            createdDetector = FaceDetectorYN.create(
                    "onnx", yunetBytes, new byte[0],
                    new Size(320, 320), MIN_FACE_DET_SCORE, 0.30f, 100, 0, 0);

            byte[] arcBytes;
            try (InputStream is = FaceIdentityDetector.class.getResourceAsStream(ARCFACE_RESOURCE)) {
                if (is == null) throw new RuntimeException("Missing resource " + ARCFACE_RESOURCE);
                arcBytes = is.readAllBytes();
            }
            createdEnv = OrtEnvironment.getEnvironment();

            // Prefer single/dual-thread CPU EP for tiny [1,3,112,112] crops invoked once per 1.5s
            // (zero VRAM footprint & avoids PCIe contention with YOLO), with optional CUDA via property.
            boolean preferCuda = Boolean.getBoolean("tapo.faceid.cuda");
            if (preferCuda) {
                try (OrtSession.SessionOptions cudaOpts = new OrtSession.SessionOptions()) {
                    cudaOpts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT);
                    cudaOpts.addCUDA(0);
                    createdSession = createdEnv.createSession(arcBytes, cudaOpts);
                    cudaOk = true;
                } catch (Exception ignored) {
                }
            }
            if (createdSession == null) {
                try (OrtSession.SessionOptions cpuOpts = new OrtSession.SessionOptions()) {
                    cpuOpts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT);
                    cpuOpts.setIntraOpNumThreads(2);
                    createdSession = createdEnv.createSession(arcBytes, cpuOpts);
                }
            }
            inputName = createdSession.getInputNames().iterator().next();
            logger.info("FaceIdentityDetector: initialized ({} household profiles, ep={}).",
                    loadedProfiles.size(), cudaOk ? "CUDA" : "CPU");
        } catch (Exception e) {
            logger.warn("FaceIdentityDetector: initialization failed ({}); continuing without face recognition.",
                    e.getMessage());
            if (createdSession != null) {
                try { createdSession.close(); } catch (Exception ignored) {}
            }
            createdSession = null;
            createdDetector = null;
            createdEnv = null;
        }

        this.env = createdEnv;
        this.arcSession = createdSession;
        this.arcInputName = inputName;
        this.cudaEnabled = cudaOk;
        this.faceDetector = createdDetector;
    }

    public boolean isReady() {
        return faceDetector != null && arcSession != null && !profiles.isEmpty();
    }

    public int getProfileCount() {
        return profiles.size();
    }

    public boolean isCudaEnabled() {
        return cudaEnabled;
    }

    public List<IdentityProfile> getProfiles() {
        return profiles;
    }

    /** Returns {@code true} if the camera name represents the primary monitored person's own bedroom. */
    public static boolean isProtectedPrimaryRoom(String cameraName, List<IdentityProfile> profiles) {
        if (cameraName == null || cameraName.isBlank()) return false;
        String lowerCam = cameraName.toLowerCase();
        if (lowerCam.contains("ollie")) return true;
        if (profiles != null) {
            for (IdentityProfile p : profiles) {
                if (p.role() == IdentityRole.PRIMARY && p.name() != null && !p.name().isBlank()
                        && lowerCam.contains(p.name().toLowerCase())) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Crops the person's head region (guided by YOLO head keypoints when visible), runs YuNet
     * 5-point alignment + ArcFace 512-D embedding, and classifies against enrolled household profiles.
     */
    public IdentityMatch identifyPersonInFrame(Mat bgrFrame, Rectangle personBounds, float[][] keypoints) {
        if (!isReady() || bgrFrame == null || bgrFrame.empty() || personBounds == null) {
            return IdentityMatch.UNKNOWN;
        }
        int frameW = bgrFrame.cols();
        int frameH = bgrFrame.rows();
        Rect headRect = computeHeadCrop(personBounds, keypoints, frameW, frameH);
        if (headRect == null || headRect.width() < 24 || headRect.height() < 24) {
            return IdentityMatch.UNKNOWN;
        }

        Mat sub = new Mat(bgrFrame, headRect);
        Mat resized = null;
        Mat facesMat = new Mat();
        Mat aligned = null;
        try {
            int sw = sub.cols();
            int sh = sub.rows();
            double scale = 1.0;
            Mat inp;
            if (Math.max(sw, sh) > 480) {
                scale = 480.0 / Math.max(sw, sh);
                resized = new Mat();
                resize(sub, resized, new Size(Math.max(24, (int) Math.round(sw * scale)),
                        Math.max(24, (int) Math.round(sh * scale))), 0, 0, INTER_LINEAR);
                inp = resized;
            } else {
                inp = sub;
            }

            int numFaces;
            synchronized (detectorLock) {
                faceDetector.setInputSize(new Size(inp.cols(), inp.rows()));
                faceDetector.detect(inp, facesMat);
                numFaces = facesMat.empty() ? 0 : facesMat.rows();
            }
            if (numFaces <= 0) {
                return IdentityMatch.UNKNOWN;
            }

            // Select highest-scoring valid face in head crop
            FloatIndexer idx = facesMat.createIndexer();
            int bestRow = -1;
            float bestScore = -1.0f;
            float[][] bestKps = new float[5][2];
            try {
                for (int r = 0; r < numFaces; r++) {
                    float score = idx.get(r, 14);
                    float fw = (float) (idx.get(r, 2) / scale);
                    float fh = (float) (idx.get(r, 3) / scale);
                    if (score >= MIN_FACE_DET_SCORE && Math.min(fw, fh) >= 18.0f && score > bestScore) {
                        bestScore = score;
                        bestRow = r;
                        bestKps[0][0] = (float) (idx.get(r, 4) / scale);
                        bestKps[0][1] = (float) (idx.get(r, 5) / scale);
                        bestKps[1][0] = (float) (idx.get(r, 6) / scale);
                        bestKps[1][1] = (float) (idx.get(r, 7) / scale);
                        bestKps[2][0] = (float) (idx.get(r, 8) / scale);
                        bestKps[2][1] = (float) (idx.get(r, 9) / scale);
                        bestKps[3][0] = (float) (idx.get(r, 10) / scale);
                        bestKps[3][1] = (float) (idx.get(r, 11) / scale);
                        bestKps[4][0] = (float) (idx.get(r, 12) / scale);
                        bestKps[4][1] = (float) (idx.get(r, 13) / scale);
                    }
                }
            } finally {
                idx.release();
            }

            if (bestRow < 0) {
                return IdentityMatch.UNKNOWN;
            }

            aligned = alignFace112(sub, bestKps);
            if (aligned == null || aligned.empty()) {
                return IdentityMatch.UNKNOWN;
            }

            float[] emb = computeArcFaceEmbedding(aligned);
            if (emb == null) {
                return IdentityMatch.UNKNOWN;
            }
            return classifyEmbedding(emb, profiles);
        } catch (Exception e) {
            logger.debug("FaceIdentityDetector: inference skipped ({})", e.getMessage());
            return IdentityMatch.UNKNOWN;
        } finally {
            if (aligned != null) aligned.release();
            if (resized != null) resized.release();
            facesMat.release();
            sub.release();
        }
    }

    /** Computes a generous head crop box from YOLO head keypoints (0..4) or upper body fallback. */
    public static Rect computeHeadCrop(Rectangle personBounds, float[][] keypoints, int frameW, int frameH) {
        if (personBounds == null || frameW <= 0 || frameH <= 0) return null;
        int visCount = 0;
        float minX = Float.MAX_VALUE, maxX = -Float.MAX_VALUE;
        float minY = Float.MAX_VALUE, maxY = -Float.MAX_VALUE;
        if (keypoints != null && keypoints.length >= 5) {
            for (int k = 0; k < 5; k++) {
                if (keypoints[k] != null && keypoints[k].length >= 3 && keypoints[k][2] >= 0.35f) {
                    visCount++;
                    minX = Math.min(minX, keypoints[k][0]);
                    maxX = Math.max(maxX, keypoints[k][0]);
                    minY = Math.min(minY, keypoints[k][1]);
                    maxY = Math.max(maxY, keypoints[k][1]);
                }
            }
        }
        int x1, y1, x2, y2;
        if (visCount >= 2) {
            float cx = 0.5f * (minX + maxX);
            float cy = 0.5f * (minY + maxY);
            float span = Math.max(Math.max(maxX - minX, maxY - minY),
                    Math.max(personBounds.width * 0.28f, 48.0f));
            float pad = span * 1.4f;
            x1 = Math.max(0, Math.round(cx - pad));
            y1 = Math.max(0, Math.round(cy - pad));
            x2 = Math.min(frameW, Math.round(cx + pad));
            y2 = Math.min(frameH, Math.round(cy + pad));
        } else {
            x1 = Math.max(0, (int) Math.floor(personBounds.x - personBounds.width * 0.10));
            y1 = Math.max(0, (int) Math.floor(personBounds.y - personBounds.height * 0.05));
            x2 = Math.min(frameW, (int) Math.ceil(personBounds.x + personBounds.width * 1.10));
            y2 = Math.min(frameH, (int) Math.ceil(personBounds.y + personBounds.height * 0.55));
        }
        int cw = x2 - x1;
        int ch = y2 - y1;
        return (cw >= 16 && ch >= 16) ? new Rect(x1, y1, cw, ch) : null;
    }

    /**
     * Classifies a normalized 512-D ArcFace embedding against enrolled household profiles using
     * blended max+centroid cosine similarity and conservative fail-safe margins.
     */
    public static IdentityMatch classifyEmbedding(float[] emb, List<IdentityProfile> profiles) {
        if (emb == null || emb.length == 0 || profiles == null || profiles.isEmpty()) {
            return IdentityMatch.UNKNOWN;
        }
        float bestPrimary = -1.0f;
        String bestPrimaryName = null;
        float bestFamily = -1.0f;
        String bestFamilyName = null;

        for (IdentityProfile p : profiles) {
            float score = blendedSimilarity(emb, p);
            if (p.role() == IdentityRole.PRIMARY) {
                if (score > bestPrimary) {
                    bestPrimary = score;
                    bestPrimaryName = p.name();
                }
            } else if (p.role() == IdentityRole.FAMILY) {
                if (score > bestFamily) {
                    bestFamily = score;
                    bestFamilyName = p.name();
                }
            }
        }

        // 1. Positive PRIMARY match (Ollie)
        if (bestPrimaryName != null && bestPrimary >= PRIMARY_MIN_SIM
                && (bestFamilyName == null || bestPrimary > bestFamily + PRIMARY_MIN_MARGIN)) {
            float margin = (bestFamilyName != null) ? (bestPrimary - bestFamily) : bestPrimary;
            return new IdentityMatch(bestPrimaryName, IdentityRole.PRIMARY, bestPrimary, margin);
        }

        // 2. Conservative FAMILY match (Dad/Mum/Sam) — requires clear separation from PRIMARY
        if (bestFamilyName != null) {
            float marginOverPrimary = (bestPrimaryName != null) ? (bestFamily - bestPrimary) : bestFamily;
            boolean strongFamily = bestFamily >= FAMILY_MIN_SIM
                    && bestPrimary < FAMILY_MAX_PRIMARY_SIM
                    && marginOverPrimary >= PRIMARY_MIN_MARGIN;
            boolean clearSideProfileFamily = bestFamily >= FAMILY_PROFILE_MIN_SIM
                    && bestPrimary < FAMILY_PROFILE_MAX_PRIMARY
                    && marginOverPrimary >= FAMILY_PROFILE_MIN_MARGIN;
            if (strongFamily || clearSideProfileFamily) {
                return new IdentityMatch(bestFamilyName, IdentityRole.FAMILY, bestFamily, marginOverPrimary);
            }
        }

        return IdentityMatch.UNKNOWN;
    }

    private static float blendedSimilarity(float[] emb, IdentityProfile profile) {
        float centroidSim = dot(emb, profile.centroid());
        float maxSim = centroidSim;
        if (profile.embeddings() != null && !profile.embeddings().isEmpty()) {
            maxSim = -1.0f;
            for (float[] ref : profile.embeddings()) {
                float s = dot(emb, ref);
                if (s > maxSim) maxSim = s;
            }
        }
        return 0.5f * maxSim + 0.5f * centroidSim;
    }

    private static Mat alignFace112(Mat srcBgr, float[][] srcPts5) {
        Mat srcMat = new Mat(5, 1, CV_32FC2);
        Mat dstMat = new Mat(5, 1, CV_32FC2);
        Mat affine = null;
        try {
            FloatIndexer sIdx = srcMat.createIndexer();
            FloatIndexer dIdx = dstMat.createIndexer();
            try {
                for (int i = 0; i < 5; i++) {
                    sIdx.put(i, 0, 0, srcPts5[i][0]);
                    sIdx.put(i, 0, 1, srcPts5[i][1]);
                    dIdx.put(i, 0, 0, ARCFACE_DST_5PT[i][0]);
                    dIdx.put(i, 0, 1, ARCFACE_DST_5PT[i][1]);
                }
            } finally {
                sIdx.release();
                dIdx.release();
            }

            affine = estimateAffinePartial2D(srcMat, dstMat);
            if (affine == null || affine.empty()) {
                return null;
            }
            Mat warped = new Mat();
            warpAffine(srcBgr, warped, affine, new Size(ALIGNED_SIZE, ALIGNED_SIZE),
                    INTER_LINEAR, 0, new Scalar(0, 0, 0, 0));
            return warped;
        } finally {
            if (affine != null) affine.release();
            srcMat.release();
            dstMat.release();
        }
    }

    private float[] computeArcFaceEmbedding(Mat aligned112Bgr) throws Exception {
        int spatial = ALIGNED_SIZE * ALIGNED_SIZE;
        int channels = aligned112Bgr.channels();
        int step = (int) aligned112Bgr.step();
        byte[] bytes = new byte[ALIGNED_SIZE * step];
        aligned112Bgr.data().get(bytes, 0, bytes.length);

        float[] chw = chwScratch.get();
        final float inv = 1.0f / 127.5f;
        for (int y = 0; y < ALIGNED_SIZE; y++) {
            int rowOff = y * step;
            int dstRow = y * ALIGNED_SIZE;
            for (int x = 0; x < ALIGNED_SIZE; x++) {
                int p = rowOff + x * channels;
                int outIdx = dstRow + x;
                float b = ((bytes[p] & 0xFF) - 127.5f) * inv;
                float g = (((channels >= 3 ? bytes[p + 1] : bytes[p]) & 0xFF) - 127.5f) * inv;
                float r = (((channels >= 3 ? bytes[p + 2] : bytes[p]) & 0xFF) - 127.5f) * inv;
                chw[outIdx]               = r;
                chw[spatial + outIdx]     = g;
                chw[2 * spatial + outIdx] = b;
            }
        }

        try (OnnxTensor tensor = OnnxTensor.createTensor(
                env, FloatBuffer.wrap(chw), new long[]{1, 3, ALIGNED_SIZE, ALIGNED_SIZE})) {
            OrtSession.Result res;
            synchronized (arcSession) {
                res = arcSession.run(Collections.singletonMap(arcInputName, tensor));
            }
            try (res) {
                float[][] out = (float[][]) res.get(0).getValue();
                if (out == null || out.length == 0) return null;
                return l2Normalize(out[0]);
            }
        }
    }

    public static float[] l2Normalize(float[] v) {
        if (v == null || v.length == 0) return v;
        double sumSq = 0.0;
        for (float x : v) sumSq += (double) x * x;
        double norm = Math.sqrt(sumSq);
        float[] out = new float[v.length];
        if (norm > 1e-8) {
            float inv = (float) (1.0 / norm);
            for (int i = 0; i < v.length; i++) out[i] = v[i] * inv;
        }
        return out;
    }

    public static float dot(float[] a, float[] b) {
        if (a == null || b == null) return -1.0f;
        int n = Math.min(a.length, b.length);
        double s = 0.0;
        for (int i = 0; i < n; i++) s += (double) a[i] * b[i];
        return (float) s;
    }

    static List<IdentityProfile> loadProfiles(File file) {
        List<IdentityProfile> out = new ArrayList<>();
        if (file == null || !file.isFile()) return out;
        try {
            ObjectMapper mapper = new ObjectMapper();
            StoredBank bank = mapper.readValue(file, StoredBank.class);
            if (bank == null || bank.profiles == null) return out;
            for (StoredProfile sp : bank.profiles) {
                if (sp == null || sp.name == null || sp.name.isBlank() || sp.centroid == null) continue;
                IdentityRole role = "PRIMARY".equalsIgnoreCase(sp.role)
                        ? IdentityRole.PRIMARY : IdentityRole.FAMILY;
                float[] centroid = l2Normalize(sp.centroid);
                List<float[]> embs = new ArrayList<>();
                if (sp.embeddings != null) {
                    for (float[] e : sp.embeddings) {
                        if (e != null && e.length == centroid.length) {
                            embs.add(l2Normalize(e));
                        }
                    }
                }
                out.add(new IdentityProfile(sp.name.trim(), role, centroid, Collections.unmodifiableList(embs)));
            }
        } catch (Exception e) {
            logger.warn("FaceIdentityDetector: failed to load {}: {}", file.getPath(), e.getMessage());
        }
        return out;
    }

    @Override
    public void close() {
        try {
            if (arcSession != null) arcSession.close();
        } catch (Exception ignored) {
        } finally {
            chwScratch.remove();
        }
        try {
            if (faceDetector != null) faceDetector.close();
        } catch (Exception ignored) {
        }
    }
}

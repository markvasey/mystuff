package com.tapoviewer.model;

import com.tapoviewer.math.FaceIdentityDetector.IdentityMatch;
import com.tapoviewer.math.FaceIdentityDetector.IdentityRole;
import com.tapoviewer.math.SeizureDetector;
import org.bytedeco.opencv.opencv_core.Mat;
import org.jtransforms.fft.DoubleFFT_1D;

import java.awt.Rectangle;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedList;
import java.util.Map;

/**
 * Per-person state machine combining:
 * <ol>
 *   <li>Hann-windowed, true-PSD FFT clonic/tonic rhythm analysis (supporting both signed 2D
 *       directional velocity and scalar pixel-motion fallback), with dynamic FPS adaptation.</li>
 *   <li>Upright seated/desk posture guard (suppresses calm typing/writing/talking while still
 *       allowing violent whole-body convulsions).</li>
 *   <li>32-frame circular skeletal buffers in both v1 (51-D, {@code 1/maxDim}) and v2
 *       body-centric+velocity (85-D) formats for the Spatio-Temporal Transformer.</li>
 *   <li>Motion-gated Transformer EMA hysteresis and configurable fusion modes
 *       ({@link TransformerMode}).</li>
 *   <li>Static-object suppression (filters stationary wall/furniture false detections).</li>
 * </ol>
 */
public class TrackedPerson {

    /** Controls how the Spatio-Temporal Transformer fuses with the FFT engine. */
    public enum TransformerMode {
        CORROBORATE("FFT + TX Assist"),
        INDEPENDENT("FFT + TX Full"),
        OFF("FFT Only");

        private final String label;
        TransformerMode(String label) { this.label = label; }
        @Override public String toString() { return label; }
    }

    private Rectangle bounds;
    private Mat lastGrayRegion;

    // Static-object spatial anchor tracking (lifetime + rolling post-walkby motionless streak)
    private final double anchorCenterX;
    private final double anchorCenterY;
    private double maxCenterExcursionPx = 0.0;
    private double recentAnchorX;
    private double recentAnchorY;
    private int consecutiveStationaryFrames = 0;
    private static final double ROLLING_STATIC_MAX_VIS_DIFF = 0.55;
    private static final double ROLLING_STATIC_MAX_EXCURSION_PX = 10.0;
    private static final int ROLLING_STATIC_CONFIRM_FRAMES = 40;

    // Joint coordinate history
    private float[][] prevKeypoints;
    private float[][] lastKeypoints; // [17][3] (x, y, conf)

    // ── Skeletal Feature Buffers (for Transformer inference) ──────────────────
    private final float[][] skeletalBuffer =
            new float[SeizureDetector.SEQ_LEN][SeizureDetector.FEATURE_DIM];
    private final float[][] bodyVelocityBuffer =
            new float[SeizureDetector.SEQ_LEN][SeizureDetector.BODY_VELOCITY_FEATURE_DIM];
    private final float[] prevBodyCoords = new float[17 * 2];
    private boolean hasPrevBodyCoords = false;

    private int skeletalHead = 0;
    private int skeletalCount = 0;

    // ── Transformer Smoothing, Motion Gate & Hysteresis ───────────────────────
    private static final float TX_EMA_ALPHA = 0.45f;
    private static final float TX_WARNING_THRESHOLD = 0.52f;
    private static final float TX_CONFIRM_THRESHOLD = 0.72f;
    private static final float TX_FAST_CONFIRM_THRESHOLD = 0.85f;
    private static final float TX_VETO_THRESHOLD = 0.08f;
    private static final int MIN_KEYPOINTS_FOR_TX_VETO = 8;
    private static final int TX_CONFIRM_CONSECUTIVE = 3;
    private static final int TX_FAST_CONFIRM_CONSECUTIVE = 2;
    private static final int VIGOROUS_TORSO_CLEAR_CONSECUTIVE = 2;

    // ── Time-Based Leaky-Bucket Escalation (Green → Yellow → Red) ─────────────
    /** Default sustained duration (seconds) before escalating Green → Yellow Warning. */
    public static final int DEFAULT_WARNING_DELAY_SEC = 5;
    /** Default sustained duration (seconds) in Yellow Warning before escalating Yellow → Red Alarm. */
    public static final int DEFAULT_CONFIRM_AFTER_WARNING_SEC = 20;
    private static final double ESCALATION_DECAY_PER_SEC = 0.50;
    private static final double ESCALATION_CALM_DECAY_PER_SEC = 1.50;
    private static final double ESCALATION_OVERSHOOT_SEC = 3.0;
    private static final double WARNING_HYSTERESIS_SEC = 1.5;
    private static final double CONFIRM_HYSTERESIS_SEC = 3.0;

    private double warningDelaySec = DEFAULT_WARNING_DELAY_SEC;
    private double confirmAfterWarningSec = DEFAULT_CONFIRM_AFTER_WARNING_SEC;
    private double escalationSeconds = 0.0;
    private boolean escalatedWarning = false;
    private boolean escalatedConfirmed = false;
    private boolean externalEscalationClock = false;

    private TransformerMode transformerMode = TransformerMode.CORROBORATE;
    private boolean transformerSeizure = false;
    private boolean transformerWarning = false;
    private boolean directTransformerOverride = false;
    private float transformerSeizureProb = 0.0f;
    private boolean hasTransformerSample = false;
    private int consecutiveTxConfirmFrames = 0;
    private int consecutiveTxFastConfirmFrames = 0;

    // ── Posture Guard State (sitting at desk / dining table vs lying/thrashing)
    private boolean uprightSeatedCalm = false;
    private int seatedHoldFrames = 0;
    private int consecutiveVigorousTorsoFrames = 0;
    private int lastConfidentKeypointsCount = 0;

    // ── Motion & Directional Velocity History for FFT ─────────────────────────
    private final LinkedList<Double> motionHistory = new LinkedList<>();
    private final LinkedList<Double> vxHistory = new LinkedList<>();
    private final LinkedList<Double> vyHistory = new LinkedList<>();
    private final int historySize;
    private final boolean frameSkipping;
    private final double[] hannWindow;
    private final double[] fftBuf1;
    private final double[] fftBuf2;

    private double effectiveFps;
    private double resolutionHz;
    private int minBin;
    private int maxBin;
    private int activeLimbsCount = 0;
    private double recentMeanMotion = 0.0;

    private final DoubleFFT_1D fft;

    private static final double MIN_SEIZURE_MOTION = 50.0;
    private static final double MIN_TX_RECENT_MEAN_MOTION = 2.5;
    private static final double SEATED_OVERRIDE_MIN_AMP = 750.0;
    /** Raw mean grayscale pixel absdiff floor (0..255): below this is dark-sensor noise on stationary furniture. */
    public static final double MIN_VISUAL_PIXEL_DIFF_FRAME = 0.70;
    public static final double MIN_VISUAL_PIXEL_DIFF_ROLLING = 0.75;

    private double recentMeanVisualDiff = Double.NaN;

    // ── Household Face Identity & Sticky Voting (Issue #15) ──────────────────
    public static final long IDENTITY_RECHECK_UNKNOWN_MS = 1_500L;
    public static final long IDENTITY_RECHECK_LOCKED_MS  = 8_000L;
    private static final float PRIMARY_SINGLE_LOCK_SIM   = 0.45f;
    private static final int PRIMARY_MULTI_LOCK_VOTES    = 2;
    private static final int FAMILY_LOCK_VOTES           = 2;

    private volatile String identityName = null;
    private volatile IdentityRole identityRole = IdentityRole.UNKNOWN;
    private volatile float identityConfidence = 0.0f;
    private volatile boolean identityAlertSuppressed = false;
    private double suppressedShadowEscalationSec = 0.0;
    private boolean suppressedWouldHaveConfirmed = false;
    private long lastIdentityCheckMs = 0L;
    private int primaryIdentityVotes = 0;
    private final Map<String, Integer> familyIdentityVotes = new HashMap<>();

    // Two-stage FFT seizure validation fields
    private final java.util.Queue<Boolean> warningHistory = new LinkedList<>();
    private final int densityWindowSize;
    private final int confirmationThresholdFrames;
    private final int clonicConfirmHoldFrames;
    private int warningFrameCount = 0;
    private int framesSinceLastClonicWarning = Integer.MAX_VALUE;

    private boolean seizureWarning = false;
    private boolean seizureConfirmed = false;
    private boolean seizureDetected = false;
    private boolean tonicWarning = false;

    private int consecutiveSeizureFrames = 0;
    private int consecutiveTonicFrames = 0;
    private int lastSeenFrames = 0;
    private int totalTrackedFrames = 0;
    private double cumulativeMotion = 0;
    private boolean confirmedStaticObject = false;
    private int staticWakeFrames = 0;

    // Real-time tracking frequency telemetry
    private double peakFrequencyHz = 0.0;
    private double peakAmplitude = 0.0;
    private double totalPower = 0.0;
    private double papr = 0.0;

    // ── Sparkline Telemetry Ring Buffer (UI visualization) ────────────────────
    public static final int SPARKLINE_CAPACITY = 80;
    private final float[] motionSparkline = new float[SPARKLINE_CAPACITY];
    private final float[] txProbSparkline = new float[SPARKLINE_CAPACITY];
    private int sparklineHead = 0;
    private int sparklineCount = 0;

    public TrackedPerson(Rectangle bounds) {
        this(bounds, false);
    }

    public TrackedPerson(Rectangle bounds, boolean frameSkipping) {
        this.bounds = bounds;
        this.anchorCenterX = (bounds != null) ? bounds.getCenterX() : 0.0;
        this.anchorCenterY = (bounds != null) ? bounds.getCenterY() : 0.0;
        this.recentAnchorX = this.anchorCenterX;
        this.recentAnchorY = this.anchorCenterY;
        this.frameSkipping = frameSkipping;
        if (frameSkipping) {
            this.historySize = 32;
            this.effectiveFps = 10.0;
            this.densityWindowSize = 150; // 15 seconds @ 10 fps
            this.confirmationThresholdFrames = 5; // 0.5 seconds
            this.clonicConfirmHoldFrames = 15; // ~1.5-2s hold after last active clonic warning
        } else {
            this.historySize = 64;
            this.effectiveFps = 20.0;
            this.densityWindowSize = 300; // 15 seconds @ 20 fps
            this.confirmationThresholdFrames = 10; // 0.5 seconds
            this.clonicConfirmHoldFrames = 30; // ~1.5s hold after last active clonic warning
        }
        recomputeFrequencyBins();
        this.fft = new DoubleFFT_1D(historySize);
        this.fftBuf1 = new double[historySize];
        this.fftBuf2 = new double[historySize];
        this.hannWindow = new double[historySize];
        for (int i = 0; i < historySize; i++) {
            this.hannWindow[i] = 1.0 - Math.cos((2.0 * Math.PI * i) / (historySize - 1));
        }
    }

    public void setTransformerMode(TransformerMode mode) {
        if (mode != null) {
            this.transformerMode = mode;
        }
    }

    public TransformerMode getTransformerMode() {
        return transformerMode;
    }

    /** Configures Green→Yellow warning delay and Yellow→Red confirmation delay in seconds. */
    public void setEscalationDelays(double warningDelaySec, double confirmAfterWarningSec) {
        this.warningDelaySec = Math.max(0.0, Double.isFinite(warningDelaySec) ? warningDelaySec : DEFAULT_WARNING_DELAY_SEC);
        this.confirmAfterWarningSec = Math.max(0.0, Double.isFinite(confirmAfterWarningSec) ? confirmAfterWarningSec : DEFAULT_CONFIRM_AFTER_WARNING_SEC);
    }

    public double getWarningDelaySec() { return warningDelaySec; }
    public double getConfirmAfterWarningSec() { return confirmAfterWarningSec; }
    public double getTotalConfirmDelaySec() { return warningDelaySec + confirmAfterWarningSec; }
    public double getEscalationSeconds() { return escalationSeconds; }

    /** Seconds spent in the Yellow Warning stage (0..confirmAfterWarningSec). */
    public double getWarningElapsedSeconds() {
        return Math.max(0.0, escalationSeconds - warningDelaySec);
    }

    /** Progress fraction (0.0..1.0) from Yellow Warning to Red Confirmed Alarm. */
    public double getWarningProgressFraction() {
        if (confirmAfterWarningSec <= 0.0) {
            return escalatedConfirmed ? 1.0 : 0.0;
        }
        return Math.max(0.0, Math.min(1.0, getWarningElapsedSeconds() / confirmAfterWarningSec));
    }

    /**
     * When {@code true}, {@link com.tapoviewer.math.TrackingPipeline} advances the escalation
     * clock once per frame using real frame timestamps after both FFT and Transformer run.
     */
    public void setExternalEscalationClock(boolean external) {
        this.externalEscalationClock = external;
    }

    public void setUprightSeatedCalm(boolean uprightSeatedCalm) {
        if (uprightSeatedCalm) {
            this.uprightSeatedCalm = true;
            this.seatedHoldFrames = 15; // Sticky ~1.5s hold prevents brief head-nod/keyboard-look dropouts
            this.consecutiveVigorousTorsoFrames = 0;
        } else if (seatedHoldFrames > 0) {
            seatedHoldFrames--;
            this.uprightSeatedCalm = true;
        } else {
            this.uprightSeatedCalm = false;
        }
    }

    /**
     * Records a frame of coherent vigorous torso/head motion. Requires 2 consecutive
     * frames before clearing the sticky seated hold so isolated single-frame side-profile
     * YOLO keypoint jumps cannot disable the seated-desk guard.
     */
    public void recordVigorousTorsoMotion() {
        consecutiveVigorousTorsoFrames++;
        if (consecutiveVigorousTorsoFrames >= VIGOROUS_TORSO_CLEAR_CONSECUTIVE) {
            clearUprightSeatedHold();
        } else {
            setUprightSeatedCalm(false);
        }
    }

    /** Immediately clears sticky seated hold when violent upper-body/torso motion occurs. */
    public void clearUprightSeatedHold() {
        this.seatedHoldFrames = 0;
        this.uprightSeatedCalm = false;
        this.consecutiveVigorousTorsoFrames = 0;
    }

    public boolean isUprightSeatedCalm() {
        return uprightSeatedCalm;
    }

    private void recomputeFrequencyBins() {
        this.resolutionHz = effectiveFps / historySize;
        int nyquistBin = historySize / 2;
        this.minBin = Math.max(1, (int) Math.round(2.0 / resolutionHz));
        // Exclude nyquistBin itself: alternating frame-to-frame YOLO jitter aliases onto Nyquist
        this.maxBin = Math.min(Math.max(1, nyquistBin - 1), (int) Math.round(4.5 / resolutionHz));
        if (this.maxBin < this.minBin) {
            this.maxBin = this.minBin;
        }
    }

    public void updateEffectiveFps(double measuredFps) {
        if (Double.isFinite(measuredFps) && measuredFps >= 4.0 && measuredFps <= 60.0) {
            this.effectiveFps = 0.2 * measuredFps + 0.8 * this.effectiveFps;
            recomputeFrequencyBins();
        }
    }

    public double getEffectiveFps() { return effectiveFps; }

    public Rectangle getBounds() { return bounds; }

    public void setBounds(Rectangle bounds) {
        this.bounds = bounds;
        if (bounds != null) {
            double dist = Math.hypot(bounds.getCenterX() - anchorCenterX, bounds.getCenterY() - anchorCenterY);
            if (dist > maxCenterExcursionPx) {
                maxCenterExcursionPx = dist;
            }
        }
    }

    public Mat getLastGrayRegion() { return lastGrayRegion; }
    public void setLastGrayRegion(Mat lastGrayRegion) {
        if (this.lastGrayRegion != null) {
            this.lastGrayRegion.release();
        }
        this.lastGrayRegion = lastGrayRegion;
    }

    public float[][] getPrevKeypoints() { return prevKeypoints; }
    public float[][] getLastKeypoints() { return lastKeypoints; }
    public void setLastKeypoints(float[][] keypoints) {
        this.prevKeypoints = this.lastKeypoints;
        this.lastKeypoints = keypoints;
        int confident = 0;
        if (keypoints != null) {
            for (int j = 0; j < Math.min(17, keypoints.length); j++) {
                if (keypoints[j] != null && keypoints[j].length >= 3 && keypoints[j][2] >= 0.45f) {
                    confident++;
                }
            }
        }
        this.lastConfidentKeypointsCount = confident;
    }

    // ── Skeletal Feature Buffer API ───────────────────────────────────────────

    public void addSkeletalFrame(float[][] keypoints, int frameW, int frameH) {
        float[] feature = new float[SeizureDetector.FEATURE_DIM];
        float maxDim = Math.max(1.0f, Math.max(frameW, frameH));
        float invMax = 1.0f / maxDim;

        for (int j = 0; j < 17; j++) {
            float conf = keypoints[j][2];
            if (conf >= 0.3f) {
                feature[3 * j]     = Math.min(1.0f, Math.max(0.0f, keypoints[j][0] * invMax));
                feature[3 * j + 1] = Math.min(1.0f, Math.max(0.0f, keypoints[j][1] * invMax));
            } else {
                feature[3 * j]     = 0.0f;
                feature[3 * j + 1] = 0.0f;
            }
            feature[3 * j + 2] = conf;
        }

        float[] bodyVel = buildBodyVelocityFeature(keypoints);

        skeletalBuffer[skeletalHead] = feature;
        bodyVelocityBuffer[skeletalHead] = bodyVel;
        skeletalHead = (skeletalHead + 1) % SeizureDetector.SEQ_LEN;
        if (skeletalCount < SeizureDetector.SEQ_LEN) skeletalCount++;
    }

    public void addOccludedSkeletalFrame() {
        if (skeletalCount == 0) return;
        int prevIdx = (skeletalHead - 1 + SeizureDetector.SEQ_LEN) % SeizureDetector.SEQ_LEN;
        float[] prevV1 = skeletalBuffer[prevIdx];
        float[] nextV1 = Arrays.copyOf(prevV1, prevV1.length);
        for (int j = 0; j < 17; j++) {
            nextV1[3 * j + 2] *= 0.90f;
            if (nextV1[3 * j + 2] < 0.3f) {
                nextV1[3 * j] = 0.0f;
                nextV1[3 * j + 1] = 0.0f;
            }
        }

        float[] prevV2 = bodyVelocityBuffer[prevIdx];
        float[] nextV2 = Arrays.copyOf(prevV2, prevV2.length);
        for (int j = 0; j < 17; j++) {
            nextV2[5 * j + 2] = 0.0f;
            nextV2[5 * j + 3] = 0.0f;
            nextV2[5 * j + 4] *= 0.90f;
            if (nextV2[5 * j + 4] < 0.3f) {
                nextV2[5 * j] = 0.0f;
                nextV2[5 * j + 1] = 0.0f;
            }
        }

        skeletalBuffer[skeletalHead] = nextV1;
        bodyVelocityBuffer[skeletalHead] = nextV2;
        skeletalHead = (skeletalHead + 1) % SeizureDetector.SEQ_LEN;
        if (skeletalCount < SeizureDetector.SEQ_LEN) skeletalCount++;
    }

    private float[] buildBodyVelocityFeature(float[][] keypoints) {
        float[] feat = new float[SeizureDetector.BODY_VELOCITY_FEATURE_DIM];

        float cx = 0f, cy = 0f;
        int centerCount = 0;
        int[] torsoJoints = {5, 6, 11, 12};
        for (int j : torsoJoints) {
            if (keypoints[j][2] >= 0.3f) {
                cx += keypoints[j][0];
                cy += keypoints[j][1];
                centerCount++;
            }
        }
        if (centerCount > 0) {
            cx /= centerCount;
            cy /= centerCount;
        } else if (bounds != null) {
            cx = bounds.x + bounds.width * 0.5f;
            cy = bounds.y + bounds.height * 0.5f;
        }

        float scale = 100.0f;
        if (bounds != null && bounds.width > 0 && bounds.height > 0) {
            scale = (float) Math.hypot(bounds.width, bounds.height);
        }
        scale = Math.max(scale, 20.0f);
        float invScale = 1.0f / scale;

        for (int j = 0; j < 17; j++) {
            float conf = keypoints[j][2];
            if (conf >= 0.3f) {
                float rx = Math.max(-2.0f, Math.min(2.0f, (keypoints[j][0] - cx) * invScale));
                float ry = Math.max(-2.0f, Math.min(2.0f, (keypoints[j][1] - cy) * invScale));
                float vx = hasPrevBodyCoords ? Math.max(-1.0f, Math.min(1.0f, rx - prevBodyCoords[2 * j])) : 0.0f;
                float vy = hasPrevBodyCoords ? Math.max(-1.0f, Math.min(1.0f, ry - prevBodyCoords[2 * j + 1])) : 0.0f;

                feat[5 * j]     = rx;
                feat[5 * j + 1] = ry;
                feat[5 * j + 2] = vx;
                feat[5 * j + 3] = vy;
                feat[5 * j + 4] = conf;

                prevBodyCoords[2 * j]     = rx;
                prevBodyCoords[2 * j + 1] = ry;
            } else {
                feat[5 * j]     = 0.0f;
                feat[5 * j + 1] = 0.0f;
                feat[5 * j + 2] = 0.0f;
                feat[5 * j + 3] = 0.0f;
                feat[5 * j + 4] = conf;
            }
        }
        hasPrevBodyCoords = true;
        return feat;
    }

    public boolean isSkeletalBufferReady() {
        return skeletalCount >= SeizureDetector.SEQ_LEN;
    }

    public float[][] getSkeletalWindow() {
        if (!isSkeletalBufferReady()) return null;

        float[][] window = new float[SeizureDetector.SEQ_LEN][SeizureDetector.FEATURE_DIM];
        for (int i = 0; i < SeizureDetector.SEQ_LEN; i++) {
            int src = (skeletalHead + i) % SeizureDetector.SEQ_LEN;
            System.arraycopy(skeletalBuffer[src], 0, window[i], 0, SeizureDetector.FEATURE_DIM);
        }
        return window;
    }

    public float[][] getBodyVelocityWindow() {
        if (!isSkeletalBufferReady()) return null;

        float[][] window = new float[SeizureDetector.SEQ_LEN][SeizureDetector.BODY_VELOCITY_FEATURE_DIM];
        for (int i = 0; i < SeizureDetector.SEQ_LEN; i++) {
            int src = (skeletalHead + i) % SeizureDetector.SEQ_LEN;
            System.arraycopy(bodyVelocityBuffer[src], 0, window[i], 0, SeizureDetector.BODY_VELOCITY_FEATURE_DIM);
        }
        return window;
    }

    /**
     * Updates the Transformer probability with EMA smoothing, hysteresis, AND a physical
     * motion + posture gate so stationary objects (LED stars) and calmly seated people
     * (typing/writing) cannot trigger false Transformer alarms.
     */
    public void updateTransformerProbability(float rawProb) {
        if (rawProb < 0.0f || Float.isNaN(rawProb)) return;
        if (transformerMode == TransformerMode.OFF) {
            this.transformerSeizureProb = 0.0f;
            this.transformerWarning = false;
            this.transformerSeizure = false;
            return;
        }

        float clamped = Math.max(0.0f, Math.min(1.0f, rawProb));

        if (!hasTransformerSample) {
            this.transformerSeizureProb = clamped;
            hasTransformerSample = true;
        } else {
            this.transformerSeizureProb = TX_EMA_ALPHA * clamped + (1.0f - TX_EMA_ALPHA) * this.transformerSeizureProb;
        }

        // Physical motion gate: when motion history has been populated, require genuine physical
        // motion (and actual pixel movement, not stationary dark-furniture YOLO jitter) before
        // allowing the Transformer to warn or confirm a convulsive seizure.
        boolean motionGatedOut = isVisuallyStationary()
                || (!motionHistory.isEmpty()
                    && (recentMeanMotion < MIN_TX_RECENT_MEAN_MOTION
                        || (motionHistory.size() >= historySize && totalPower < MIN_SEIZURE_MOTION)));

        if (motionGatedOut || uprightSeatedCalm) {
            this.transformerWarning = false;
            this.transformerSeizure = false;
            this.consecutiveTxConfirmFrames = 0;
            this.consecutiveTxFastConfirmFrames = 0;
        } else {
            this.transformerWarning = (this.transformerSeizureProb >= TX_WARNING_THRESHOLD);

            if (this.transformerSeizureProb >= TX_CONFIRM_THRESHOLD) {
                consecutiveTxConfirmFrames++;
            } else {
                consecutiveTxConfirmFrames = 0;
            }

            if (this.transformerSeizureProb >= TX_FAST_CONFIRM_THRESHOLD) {
                consecutiveTxFastConfirmFrames++;
            } else {
                consecutiveTxFastConfirmFrames = 0;
            }

            this.transformerSeizure = (consecutiveTxConfirmFrames >= TX_CONFIRM_CONSECUTIVE)
                    || (consecutiveTxFastConfirmFrames >= TX_FAST_CONFIRM_CONSECUTIVE);
        }

        if (sparklineCount > 0) {
            int lastIdx = (sparklineHead - 1 + SPARKLINE_CAPACITY) % SPARKLINE_CAPACITY;
            txProbSparkline[lastIdx] = this.transformerSeizureProb;
        }
        if (!externalEscalationClock && motionHistory.isEmpty()) {
            advanceEscalation(1.0 / Math.max(1.0, effectiveFps));
        }
    }

    /** Direct setter retained for unit-test compatibility. */
    public void setTransformerSeizure(boolean detected) {
        this.transformerSeizure = detected;
        this.directTransformerOverride = detected;
    }

    /** Direct setter retained for unit-test compatibility. */
    public void setTransformerSeizureProb(float prob) {
        this.transformerSeizureProb = prob;
    }

    public boolean isTransformerSeizureDetected() { return transformerSeizure; }
    public boolean isTransformerWarning() { return transformerWarning; }
    public float getTransformerSeizureProb() { return transformerSeizureProb; }

    // ── Motion Ingestion & FFT Analysis ───────────────────────────────────────

    public void addMotion(double magnitude) {
        addSignedMotion(Double.NaN, Double.NaN, magnitude, 0);
    }

    public void addSignedMotion(double vx, double vy, double magnitude, int activeLimbs) {
        totalTrackedFrames++;
        this.activeLimbsCount = activeLimbs;

        motionHistory.add(magnitude);
        cumulativeMotion += magnitude;
        if (motionHistory.size() > historySize) {
            motionHistory.removeFirst();
        }

        // Update rolling mean motion for physical-motion gate
        double sum = 0.0;
        for (Double v : motionHistory) sum += v;
        this.recentMeanMotion = sum / motionHistory.size();

        if (Double.isFinite(vx) && Double.isFinite(vy)) {
            vxHistory.add(vx);
            vyHistory.add(vy);
            if (vxHistory.size() > historySize) {
                vxHistory.removeFirst();
                vyHistory.removeFirst();
            }
        } else {
            vxHistory.clear();
            vyHistory.clear();
        }

        motionSparkline[sparklineHead] = (float) Math.min(100.0, magnitude);
        txProbSparkline[sparklineHead] = this.transformerSeizureProb;
        sparklineHead = (sparklineHead + 1) % SPARKLINE_CAPACITY;
        if (sparklineCount < SPARKLINE_CAPACITY) sparklineCount++;

        analyzeSeizure();
        if (!externalEscalationClock) {
            advanceEscalation(1.0 / Math.max(1.0, effectiveFps));
        }
    }

    public double getLastMotionValue() {
        return motionHistory.isEmpty() ? 0.0 : motionHistory.getLast();
    }

    public double getRecentMeanMotion() {
        return recentMeanMotion;
    }

    private void prepareWindowedSignal(LinkedList<Double> src, double[] dst) {
        double mean = 0.0;
        for (Double val : src) {
            mean += val;
        }
        mean /= historySize;

        int idx = 0;
        for (Double val : src) {
            dst[idx] = (val - mean) * hannWindow[idx];
            idx++;
        }
    }

    private void analyzeSeizure() {
        if (motionHistory.size() < historySize) {
            seizureWarning = false;
            seizureConfirmed = false;
            seizureDetected = false;
            return;
        }

        boolean useDirectional2D = (vxHistory.size() == historySize && vyHistory.size() == historySize);

        try {
            if (useDirectional2D) {
                prepareWindowedSignal(vxHistory, fftBuf1);
                prepareWindowedSignal(vyHistory, fftBuf2);
                fft.realForward(fftBuf1);
                fft.realForward(fftBuf2);
            } else {
                prepareWindowedSignal(motionHistory, fftBuf1);
                fft.realForward(fftBuf1);
            }

            int nyquistBin = historySize / 2;
            double totalAmp = 0.0;
            double totalPsd = 0.0;
            double targetBandPsd = 0.0;
            double maxAmp = 0.0;
            int peakBin = 0;

            double tonicBandPsd = 0.0;
            double maxTonicAmp = 0.0;
            int minTonicBin = Math.max(1, (int) Math.round((frameSkipping ? 3.5 : 6.0) / resolutionHz));
            int maxTonicBin = nyquistBin;

            for (int i = 1; i <= nyquistBin; i++) {
                double psd;
                if (i < nyquistBin) {
                    double re1 = fftBuf1[2 * i];
                    double im1 = fftBuf1[2 * i + 1];
                    psd = re1 * re1 + im1 * im1;
                    if (useDirectional2D) {
                        double re2 = fftBuf2[2 * i];
                        double im2 = fftBuf2[2 * i + 1];
                        psd += re2 * re2 + im2 * im2;
                    }
                } else {
                    double re1 = fftBuf1[1];
                    psd = re1 * re1;
                    if (useDirectional2D) {
                        double re2 = fftBuf2[1];
                        psd += re2 * re2;
                    }
                }

                double amp = Math.sqrt(psd);
                totalAmp += amp;
                totalPsd += psd;

                if (i >= minBin && i <= maxBin) {
                    targetBandPsd += psd;
                    if (amp > maxAmp) {
                        maxAmp = amp;
                        peakBin = i;
                    }
                }

                if (i >= minTonicBin && i <= maxTonicBin) {
                    tonicBandPsd += psd;
                    if (amp > maxTonicAmp) {
                        maxTonicAmp = amp;
                    }
                }
            }

            this.peakFrequencyHz = peakBin * resolutionHz;

            if (frameSkipping) {
                maxAmp *= 2.0;
                maxTonicAmp *= 2.0;
                totalAmp *= 2.0;
            }

            this.peakAmplitude = maxAmp;
            this.totalPower = totalAmp;

            int numAcBins = nyquistBin;
            double averageAC = totalAmp / numAcBins;
            this.papr = (averageAC > 0.001) ? (maxAmp / averageAC) : 0.0;
            double tonicPapr = (averageAC > 0.001) ? (maxTonicAmp / averageAC) : 0.0;

            double dominanceThreshold = frameSkipping ? 0.30 : 0.40;
            double paprThreshold = frameSkipping ? 2.2 : 2.5;

            if (activeLimbsCount == 1) {
                dominanceThreshold += 0.08;
                paprThreshold += 0.35;
            }

            if (totalAmp > MIN_SEIZURE_MOTION && totalPsd > 1e-6) {
                double dominance = targetBandPsd / totalPsd;
                double tonicDominance = tonicBandPsd / totalPsd;

                double aspectRatio = 0.0;
                if (bounds != null && bounds.width > 0) {
                    aspectRatio = (double) bounds.height / bounds.width;
                }

                // Seated-at-desk/table guard: suppress mild hand-only motion (typing/writing/talking)
                // when head & shoulders are upright and steady; still allow violent bilateral convulsions.
                boolean postureAllowed = (aspectRatio <= 1.8)
                        && (!uprightSeatedCalm || (maxAmp >= SEATED_OVERRIDE_MIN_AMP && activeLimbsCount >= 2));

                boolean currentFrameSeizure = (dominance >= dominanceThreshold
                        && maxAmp > 25.0
                        && this.papr > paprThreshold
                        && postureAllowed);
                if (currentFrameSeizure) {
                    consecutiveSeizureFrames++;
                } else {
                    consecutiveSeizureFrames = 0;
                }

                boolean currentFrameTonic = (tonicDominance >= (frameSkipping ? 0.25 : 0.30)
                        && maxTonicAmp > (frameSkipping ? 8.0 : 10.0)
                        && tonicPapr > (frameSkipping ? 2.0 : 2.2)
                        && postureAllowed);
                if (currentFrameTonic) {
                    consecutiveTonicFrames++;
                } else {
                    consecutiveTonicFrames = 0;
                }

                boolean clonicActive = (consecutiveSeizureFrames >= 2);
                boolean tonicActive = (consecutiveTonicFrames >= 2);

                this.seizureWarning = clonicActive || tonicActive;
                this.tonicWarning = tonicActive;

                pushWarningHistory(clonicActive);
                this.seizureConfirmed = computeFftConfirmed();
                this.seizureDetected = this.seizureConfirmed;
            } else {
                consecutiveSeizureFrames = 0;
                consecutiveTonicFrames = 0;
                seizureWarning = false;
                tonicWarning = false;

                pushWarningHistory(false);
                this.seizureConfirmed = computeFftConfirmed();
                this.seizureDetected = this.seizureConfirmed;
            }
        } catch (Exception e) {
            System.err.println("TrackedPerson: FFT analysis failed: " + e.getMessage());
            seizureWarning = false;
            tonicWarning = false;
            seizureConfirmed = false;
            seizureDetected = false;
        }
    }

    private boolean computeFftConfirmed() {
        if (warningFrameCount < confirmationThresholdFrames) return false;
        if (framesSinceLastClonicWarning > clonicConfirmHoldFrames) return false;
        if (uprightSeatedCalm && !(peakAmplitude >= SEATED_OVERRIDE_MIN_AMP && activeLimbsCount >= 2)) {
            return false;
        }
        return true;
    }

    private void pushWarningHistory(boolean clonicActive) {
        warningHistory.add(clonicActive);
        if (clonicActive) {
            warningFrameCount++;
            framesSinceLastClonicWarning = 0;
        } else if (framesSinceLastClonicWarning < Integer.MAX_VALUE) {
            framesSinceLastClonicWarning++;
        }
        if (warningHistory.size() > densityWindowSize) {
            boolean removed = warningHistory.poll();
            if (removed) {
                warningFrameCount--;
            }
        }
    }

    private boolean isFftVetoedByTransformer() {
        return transformerMode != TransformerMode.OFF
                && hasTransformerSample
                && lastConfidentKeypointsCount >= MIN_KEYPOINTS_FOR_TX_VETO
                && transformerSeizureProb < TX_VETO_THRESHOLD
                && peakAmplitude < SEATED_OVERRIDE_MIN_AMP;
    }

    /**
     * Advances the FPS-independent leaky-bucket escalation timer by {@code dtSec}.
     * <ul>
     *   <li>Climbs at {@code +1.0 s/s} while seizure evidence is active.</li>
     *   <li>Decays slowly at {@code -0.5 s/s} during brief pauses/occlusions (so real tonic-clonic
     *       pauses do not reset progress), or {@code -1.5 s/s} when calm/seated/stationary.</li>
     *   <li>Escalates Green → Yellow at {@code warningDelaySec} (default 5 s) and
     *       Yellow → Red at {@code warningDelaySec + confirmAfterWarningSec} (default 25 s total).</li>
     * </ul>
     */
    public void advanceEscalation(double dtSec) {
        if (!Double.isFinite(dtSec) || dtSec <= 0.0) return;
        double dt = Math.max(0.005, Math.min(0.50, dtSec));

        boolean baseCalmSuppressed = isVisuallyStationary()
                || (uprightSeatedCalm && !(peakAmplitude >= SEATED_OVERRIDE_MIN_AMP && activeLimbsCount >= 2));
        boolean calmSeatedSuppressed = identityAlertSuppressed || baseCalmSuppressed;

        boolean rawConfirmCapable = !baseCalmSuppressed && (
                ((consecutiveSeizureFrames >= 2 || seizureConfirmed) && !isFftVetoedByTransformer())
                || (transformerMode != TransformerMode.OFF && transformerSeizure)
                || (transformerMode != TransformerMode.OFF && seizureWarning && transformerWarning)
                || (transformerMode == TransformerMode.INDEPENDENT && transformerWarning));

        boolean fftClonicEvidence = !calmSeatedSuppressed
                && (consecutiveSeizureFrames >= 2 || seizureConfirmed)
                && !isFftVetoedByTransformer();
        boolean fftTonicOnlyEvidence = !calmSeatedSuppressed && tonicWarning && !fftClonicEvidence;
        boolean txStrongEvidence = !calmSeatedSuppressed
                && transformerMode != TransformerMode.OFF
                && transformerSeizure;
        boolean txCorroboratedEvidence = !calmSeatedSuppressed
                && transformerMode != TransformerMode.OFF
                && seizureWarning && transformerWarning;
        boolean txModerateEvidence = !calmSeatedSuppressed
                && transformerMode == TransformerMode.INDEPENDENT
                && transformerWarning;

        boolean confirmCapableEvidence = fftClonicEvidence || txStrongEvidence
                || txCorroboratedEvidence || txModerateEvidence;
        boolean anyWarningEvidence = confirmCapableEvidence || fftTonicOnlyEvidence;

        double totalConfirmSec = warningDelaySec + confirmAfterWarningSec;
        double maxCap = totalConfirmSec + ESCALATION_OVERSHOOT_SEC;

        if (confirmCapableEvidence) {
            escalationSeconds = Math.min(maxCap, escalationSeconds + dt);
        } else if (fftTonicOnlyEvidence) {
            // Tonic-only FFT can enter Yellow Warning after warningDelaySec, but does not escalate to Red alone
            double tonicCap = (confirmAfterWarningSec > 0.0)
                    ? Math.max(warningDelaySec + 0.5, totalConfirmSec - 1.0)
                    : warningDelaySec;
            if (escalationSeconds < tonicCap) {
                escalationSeconds = Math.min(tonicCap, escalationSeconds + dt);
            } else {
                escalationSeconds = Math.max(tonicCap, escalationSeconds - ESCALATION_DECAY_PER_SEC * dt);
            }
        } else {
            double decayRate = calmSeatedSuppressed ? ESCALATION_CALM_DECAY_PER_SEC : ESCALATION_DECAY_PER_SEC;
            escalationSeconds = Math.max(0.0, escalationSeconds - decayRate * dt);
        }

        // Update Yellow Warning state with hysteresis
        if (warningDelaySec <= 0.0) {
            escalatedWarning = anyWarningEvidence;
        } else if (!escalatedWarning) {
            escalatedWarning = anyWarningEvidence && (escalationSeconds >= warningDelaySec);
        } else {
            double clearWarnAt = Math.max(0.0, warningDelaySec - WARNING_HYSTERESIS_SEC);
            escalatedWarning = (escalationSeconds >= clearWarnAt) && !calmSeatedSuppressed;
        }

        // Update Red Confirmed Alarm state with hysteresis
        if (totalConfirmSec <= 0.0) {
            escalatedConfirmed = confirmCapableEvidence;
        } else if (!escalatedConfirmed) {
            escalatedConfirmed = confirmCapableEvidence && (escalationSeconds >= totalConfirmSec);
        } else {
            double clearConfAt = Math.max(warningDelaySec, totalConfirmSec - CONFIRM_HYSTERESIS_SEC);
            escalatedConfirmed = (escalationSeconds >= clearConfAt) && !calmSeatedSuppressed;
        }

        // Shadow clinical timer: tracks whether an identity-suppressed family track genuinely sustained
        // long enough (warningDelay + confirmAfterWarning, e.g. 25s) to have fired a Red alarm if unsuppressed.
        if (identityAlertSuppressed) {
            if (rawConfirmCapable) {
                suppressedShadowEscalationSec = Math.min(maxCap, suppressedShadowEscalationSec + dt);
            } else {
                double shadowDecay = baseCalmSuppressed ? ESCALATION_CALM_DECAY_PER_SEC : ESCALATION_DECAY_PER_SEC;
                suppressedShadowEscalationSec = Math.max(0.0, suppressedShadowEscalationSec - shadowDecay * dt);
            }
            if (totalConfirmSec <= 0.0) {
                suppressedWouldHaveConfirmed = rawConfirmCapable;
            } else if (!suppressedWouldHaveConfirmed) {
                suppressedWouldHaveConfirmed = rawConfirmCapable && (suppressedShadowEscalationSec >= totalConfirmSec);
            } else {
                double clearConfAt = Math.max(warningDelaySec, totalConfirmSec - CONFIRM_HYSTERESIS_SEC);
                suppressedWouldHaveConfirmed = (suppressedShadowEscalationSec >= clearConfAt) && !baseCalmSuppressed;
            }
        } else {
            suppressedShadowEscalationSec = 0.0;
            suppressedWouldHaveConfirmed = false;
        }
    }

    // ── Dual-Engine Fusion Predicates ─────────────────────────────────────────

    public boolean isSeizureConfirmed() {
        if (identityAlertSuppressed) return false;
        if (directTransformerOverride) return true;
        return escalatedConfirmed;
    }

    public boolean isSeizureDetected() { return isSeizureConfirmed(); }

    public boolean isSeizureWarning() {
        if (identityAlertSuppressed) return false;
        if (directTransformerOverride) return true;
        return escalatedWarning || escalatedConfirmed;
    }

    // ── Household Face Identity State Machine (Issue #15) ────────────────────

    public String getIdentityName() {
        return identityName;
    }

    public IdentityRole getIdentityRole() {
        return identityRole;
    }

    public float getIdentityConfidence() {
        return identityConfidence;
    }

    public boolean isIdentityAlertSuppressed() {
        return identityAlertSuppressed;
    }

    /**
     * Returns {@code true} only when an enrolled non-epileptic family member sustained seizure-like
     * motion across the full clinical escalation delay ({@code warningDelay + confirmDelay}) and
     * would have triggered a confirmed Red alarm had {@code Ignore Family} not suppressed it.
     */
    public boolean isSuppressedConfirmedEpisode() {
        return identityAlertSuppressed && (suppressedWouldHaveConfirmed || directTransformerOverride);
    }

    /** Updates whether alerts on this person are suppressed based on identity policy and camera safety. */
    public void updateIdentitySuppression(boolean familySuppressionEnabled, boolean protectedPrimaryRoom) {
        boolean shouldSuppress = familySuppressionEnabled
                && !protectedPrimaryRoom
                && identityRole == IdentityRole.FAMILY;
        this.identityAlertSuppressed = shouldSuppress;
        if (shouldSuppress) {
            this.escalatedWarning = false;
            this.escalatedConfirmed = false;
            this.escalationSeconds = 0.0;
        }
    }

    /** Returns {@code true} when it is time to run another lightweight face identity check on this track. */
    public boolean isIdentityCheckDue(long nowMs) {
        long interval = (identityRole == IdentityRole.UNKNOWN)
                ? IDENTITY_RECHECK_UNKNOWN_MS
                : IDENTITY_RECHECK_LOCKED_MS;
        return lastIdentityCheckMs == 0L || (nowMs - lastIdentityCheckMs) >= interval;
    }

    /**
     * Records a face recognition observation using asymmetric fail-safe sticky voting:
     * <ul>
     *   <li>{@link IdentityRole#PRIMARY} (Ollie) locks on 1 strong match (&ge; 0.45) or 2 matches,
     *       immediately overriding any prior family lock.</li>
     *   <li>{@link IdentityRole#FAMILY} (Dad/Mum/Sam) requires 2 consistent votes for the same person
     *       and zero primary votes before locking (preventing single-frame false suppression).</li>
     *   <li>{@link IdentityRole#UNKNOWN} preserves an existing sticky lock so looking down or turning
     *       side-profile does not erase an already-confirmed identity.</li>
     * </ul>
     */
    public void recordIdentityObservation(IdentityMatch match, long nowMs) {
        this.lastIdentityCheckMs = nowMs;
        if (match == null || !match.isKnown()) {
            return;
        }
        if (match.role() == IdentityRole.PRIMARY) {
            primaryIdentityVotes++;
            familyIdentityVotes.clear();
            if (match.similarity() >= PRIMARY_SINGLE_LOCK_SIM || primaryIdentityVotes >= PRIMARY_MULTI_LOCK_VOTES) {
                this.identityName = match.name();
                this.identityRole = IdentityRole.PRIMARY;
                this.identityConfidence = Math.max(this.identityConfidence, match.similarity());
                this.identityAlertSuppressed = false;
            }
        } else if (match.role() == IdentityRole.FAMILY) {
            // Never downgrade a locked PRIMARY (Ollie) track to FAMILY on the same continuous track
            if (this.identityRole == IdentityRole.PRIMARY) {
                return;
            }
            int votes = familyIdentityVotes.merge(match.name(), 1, Integer::sum);
            if (votes >= FAMILY_LOCK_VOTES && primaryIdentityVotes == 0) {
                this.identityName = match.name();
                this.identityRole = IdentityRole.FAMILY;
                this.identityConfidence = Math.max(this.identityConfidence, match.similarity());
            }
        }
    }

    public boolean isFftConfirmed() { return seizureConfirmed; }
    public boolean isFftWarning() { return seizureWarning; }
    public boolean isTonicWarning() { return tonicWarning; }

    public String getTriggerReason() {
        boolean fftConf = seizureConfirmed && !isFftVetoedByTransformer();
        boolean txConf = (transformerSeizure || directTransformerOverride) && transformerMode != TransformerMode.OFF;
        if (fftConf && txConf) {
            return String.format("FFT %.1fHz + TX %.2f", peakFrequencyHz, transformerSeizureProb);
        } else if (seizureWarning && transformerWarning && transformerMode != TransformerMode.OFF) {
            return String.format("Corroborated FFT %.1fHz + TX %.2f", peakFrequencyHz, transformerSeizureProb);
        } else if (fftConf) {
            return String.format("FFT Clonic %.1fHz", peakFrequencyHz);
        } else if (txConf) {
            return String.format("Transformer P=%.2f", transformerSeizureProb);
        } else if (tonicWarning) {
            return String.format("Tonic Warning %.1fHz", peakFrequencyHz);
        } else if (seizureWarning) {
            return String.format("FFT Warning %.1fHz", peakFrequencyHz);
        } else if (transformerWarning && transformerMode != TransformerMode.OFF) {
            return String.format("TX Warning P=%.2f", transformerSeizureProb);
        } else if (escalatedConfirmed) {
            return String.format("Sustained Seizure (TX %.2f)", transformerSeizureProb);
        } else if (escalatedWarning) {
            return String.format("Sustained Warning (TX %.2f)", transformerSeizureProb);
        }
        return "Normal";
    }

    public double getPeakFrequencyHz() { return peakFrequencyHz; }
    public double getPeakAmplitude() { return peakAmplitude; }
    public double getTotalPower() { return totalPower; }
    public double getPapr() { return papr; }

    public int getSparklineCount() { return sparklineCount; }

    public float[] getMotionSparkline() {
        float[] out = new float[sparklineCount];
        int start = (sparklineCount < SPARKLINE_CAPACITY) ? 0 : sparklineHead;
        for (int i = 0; i < sparklineCount; i++) {
            out[i] = motionSparkline[(start + i) % SPARKLINE_CAPACITY];
        }
        return out;
    }

    public float[] getTxProbSparkline() {
        float[] out = new float[sparklineCount];
        int start = (sparklineCount < SPARKLINE_CAPACITY) ? 0 : sparklineHead;
        for (int i = 0; i < sparklineCount; i++) {
            out[i] = txProbSparkline[(start + i) % SPARKLINE_CAPACITY];
        }
        return out;
    }

    /**
     * Filters out stationary non-person false detections (wall LED stars, draped coats, chairs, posters):
     * triggers after 35 frames if bbox center stayed within 8 px with near-zero avg motion,
     * OR after 50 frames with avg lifetime motion &lt; 0.2. Once latched static, stays hidden
     * across single-frame light flickers or occlusion drift until sustained physical pixel motion
     * occurs (via {@link #updateStaticWakeState(double)}).
     */
    public boolean isLikelyStaticObject() {
        if (confirmedStaticObject) {
            return true;
        }
        int frames = Math.max(totalTrackedFrames, lastSeenFrames);
        double avgMotion = cumulativeMotion / (frames + 1);
        boolean nowStatic = (frames > 50 && avgMotion < 0.2)
                || (frames >= 35 && maxCenterExcursionPx < 8.0 && avgMotion < 0.5)
                || (consecutiveStationaryFrames >= ROLLING_STATIC_CONFIRM_FRAMES);
        if (nowStatic) {
            confirmedStaticObject = true;
        }
        return nowStatic;
    }

    /**
     * Updates both the static-object wake state and the rolling motionless re-suppression streak
     * from the current frame's aligned raw pixel diff.
     * <ul>
     *   <li>Once confirmed static, requires 2 consecutive frames of real physical pixel motion
     *       (&ge; 1.5 mean grayscale absdiff) to wake up.</li>
     *   <li>If a dog/person walks past a static coat and temporarily wakes it up (poisoning lifetime
     *       {@code cumulativeMotion}/{@code maxCenterExcursionPx}), once the box returns to
     *       dead-still pixels ({@code visDiff < 0.55}) and motionless skeleton ({@code rMot < 0.5})
     *       for 40 consecutive frames (~5–6 s), it automatically re-suppresses.</li>
     * </ul>
     */
    public void updateStaticWakeState(double frameVisualDiff) {
        if (confirmedStaticObject) {
            if (Double.isFinite(frameVisualDiff) && frameVisualDiff >= 1.50) {
                staticWakeFrames++;
                if (staticWakeFrames >= 2) {
                    confirmedStaticObject = false;
                    staticWakeFrames = 0;
                    consecutiveStationaryFrames = 0;
                    resetRecentAnchor();
                }
            } else {
                staticWakeFrames = 0;
            }
            return;
        }

        // Rolling re-suppression for static objects temporarily woken by a walk-by or lighting change
        double recentDist = (bounds != null)
                ? Math.hypot(bounds.getCenterX() - recentAnchorX, bounds.getCenterY() - recentAnchorY)
                : 0.0;
        boolean deadStill = Double.isFinite(recentMeanVisualDiff)
                && recentMeanVisualDiff < ROLLING_STATIC_MAX_VIS_DIFF
                && recentMeanMotion < 0.5
                && recentDist <= ROLLING_STATIC_MAX_EXCURSION_PX;
        if (deadStill) {
            consecutiveStationaryFrames++;
            if (consecutiveStationaryFrames >= ROLLING_STATIC_CONFIRM_FRAMES) {
                confirmedStaticObject = true;
            }
        } else {
            consecutiveStationaryFrames = 0;
            if (recentDist > ROLLING_STATIC_MAX_EXCURSION_PX
                    || (Double.isFinite(frameVisualDiff) && frameVisualDiff >= 1.50)) {
                resetRecentAnchor();
            }
        }
    }

    private void resetRecentAnchor() {
        if (bounds != null) {
            this.recentAnchorX = bounds.getCenterX();
            this.recentAnchorY = bounds.getCenterY();
        }
    }

    public int getTotalTrackedFrames() { return totalTrackedFrames; }
    public int incrementLastSeen() { return ++lastSeenFrames; }
    public void resetLastSeen() { lastSeenFrames = 0; }
    public boolean isDetectedInCurrentFrame() { return lastSeenFrames == 0; }

    public void recordVisualPixelDiff(double meanAbsDiff) {
        if (!Double.isFinite(meanAbsDiff) || meanAbsDiff < 0.0) return;
        if (!Double.isFinite(this.recentMeanVisualDiff)) {
            this.recentMeanVisualDiff = meanAbsDiff;
        } else {
            this.recentMeanVisualDiff = 0.25 * meanAbsDiff + 0.75 * this.recentMeanVisualDiff;
        }
    }

    public double getRecentMeanVisualDiff() { return recentMeanVisualDiff; }

    public boolean isVisuallyStationary() {
        return Double.isFinite(recentMeanVisualDiff)
                && recentMeanVisualDiff < MIN_VISUAL_PIXEL_DIFF_ROLLING;
    }

    public void release() {
        if (lastGrayRegion != null) {
            lastGrayRegion.release();
            lastGrayRegion = null;
        }
    }
}

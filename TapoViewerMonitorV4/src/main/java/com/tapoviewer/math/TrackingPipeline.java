package com.tapoviewer.math;

import com.tapoviewer.math.YoloPoseDetector.PoseDetection;
import com.tapoviewer.model.TrackedPerson;
import org.bytedeco.opencv.opencv_core.Mat;
import org.bytedeco.opencv.opencv_core.Rect;
import org.bytedeco.opencv.opencv_core.Scalar;
import org.bytedeco.opencv.opencv_core.Size;

import java.awt.Rectangle;
import java.awt.geom.Rectangle2D;
import java.lang.foreign.MemorySegment;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.bytedeco.opencv.global.opencv_core.absdiff;
import static org.bytedeco.opencv.global.opencv_core.mean;
import static org.bytedeco.opencv.global.opencv_imgproc.COLOR_BGR2GRAY;
import static org.bytedeco.opencv.global.opencv_imgproc.INTER_LINEAR;
import static org.bytedeco.opencv.global.opencv_imgproc.cvtColor;
import static org.bytedeco.opencv.global.opencv_imgproc.resize;

/**
 * Unified person-tracking, raw-pixel-gated directional velocity extraction,
 * upright seated/desk posture analysis, CUDA/CPU occlusion fallback, and
 * Transformer fusion pipeline.
 */
public class TrackingPipeline {
    private static final int[] PRIMARY_EXTREMITIES = {9, 10, 15, 16}; // Wrists & ankles
    private static final int[] SECONDARY_LIMBS     = {7, 8, 13, 14};  // Elbows & knees
    private static final int[] TORSO_HEAD_JOINTS   = {0, 5, 6};       // Nose & shoulders
    private static final double REFERENCE_BODY_DIAG_PX = 400.0;
    private static final double RAW_PIXEL_JITTER_FLOOR = 3.0;
    private static final double NORM_JITTER_FLOOR      = 3.5;
    private static final int MIN_CONFIDENT_KEYPOINTS   = 5;

    private final boolean frameSkipping;
    private volatile boolean useCudaMotion = true;
    private volatile TrackedPerson.TransformerMode transformerMode = TrackedPerson.TransformerMode.CORROBORATE;
    private volatile double warningDelaySec = TrackedPerson.DEFAULT_WARNING_DELAY_SEC;
    private volatile double confirmAfterWarningSec = TrackedPerson.DEFAULT_CONFIRM_AFTER_WARNING_SEC;
    private volatile FaceIdentityDetector faceIdentityDetector = null;
    private volatile boolean suppressFamilyAlerts = true;
    private volatile String cameraName = null;
    private final List<TrackedPerson> trackedPeople = new ArrayList<>();
    private final List<Rectangle2D.Double> exclusionZones = new CopyOnWriteArrayList<>();
    private volatile Rectangle2D.Double monitoringRoi = null;
    private long lastFrameTimestampNs = -1L;
    private Mat prevSmallGray = null;
    private static final int DIFF_GRID_W = 320;
    private static final int DIFF_GRID_H = 180;

    // Static-object spatial suppression memory (prevents coats/furniture hovering near YOLO
    // confidence threshold from expiring and respawning repeatedly as visible green boxes).
    private static final double STATIC_SUPPRESS_MATCH_IOU = 0.60;
    private static final double STATIC_WAKE_VISUAL_DIFF = 1.50;
    private static final int STATIC_WAKE_CONSECUTIVE_FRAMES = 2;
    private static final int MAX_SUPPRESSED_STATIC_REGIONS = 16;
    private static final int STATIC_REGION_EXPIRE_UNSEEN_FRAMES = 3000;

    private static final double NESTED_CONTAINMENT_THRESHOLD = 0.70;
    private static final double SAME_PERSON_JOINT_DIST_RATIO = 0.16;

    private static final class SuppressedStaticRegion {
        final Rectangle bounds;
        int wakeMotionFrames = 0;
        int unseenFrames = 0;

        SuppressedStaticRegion(Rectangle bounds) {
            this.bounds = new Rectangle(bounds);
        }
    }

    private final List<SuppressedStaticRegion> suppressedStaticRegions = new ArrayList<>();

    public TrackingPipeline(boolean frameSkipping) {
        this.frameSkipping = frameSkipping;
    }

    public void setUseCudaMotion(boolean useCudaMotion) {
        this.useCudaMotion = useCudaMotion;
    }

    public void setTransformerMode(TrackedPerson.TransformerMode mode) {
        if (mode == null) return;
        this.transformerMode = mode;
        for (TrackedPerson p : trackedPeople) {
            p.setTransformerMode(mode);
        }
    }

    public TrackedPerson.TransformerMode getTransformerMode() {
        return transformerMode;
    }

    public void setEscalationDelays(double warningDelaySec, double confirmAfterWarningSec) {
        this.warningDelaySec = Math.max(0.0, warningDelaySec);
        this.confirmAfterWarningSec = Math.max(0.0, confirmAfterWarningSec);
        for (TrackedPerson p : trackedPeople) {
            p.setEscalationDelays(this.warningDelaySec, this.confirmAfterWarningSec);
        }
    }

    public double getWarningDelaySec() { return warningDelaySec; }
    public double getConfirmAfterWarningSec() { return confirmAfterWarningSec; }

    public void setFaceIdentityDetector(FaceIdentityDetector detector) {
        this.faceIdentityDetector = detector;
    }

    public void setCameraName(String cameraName) {
        this.cameraName = cameraName;
        refreshIdentitySuppression();
    }

    public void setSuppressFamilyAlerts(boolean suppress) {
        this.suppressFamilyAlerts = suppress;
        refreshIdentitySuppression();
    }

    public boolean isSuppressFamilyAlerts() {
        return suppressFamilyAlerts;
    }

    private void refreshIdentitySuppression() {
        FaceIdentityDetector idDet = this.faceIdentityDetector;
        boolean protectedRoom = FaceIdentityDetector.isProtectedPrimaryRoom(
                cameraName, idDet != null ? idDet.getProfiles() : null);
        for (TrackedPerson p : trackedPeople) {
            p.updateIdentitySuppression(suppressFamilyAlerts, protectedRoom);
        }
    }

    public void setMonitoringRoi(Rectangle2D.Double roi) {
        this.monitoringRoi = roi;
    }

    public Rectangle2D.Double getMonitoringRoi() {
        return monitoringRoi;
    }

    public void addExclusionZone(Rectangle2D.Double zone) {
        if (zone != null) exclusionZones.add(zone);
    }

    public void clearExclusionZones() {
        exclusionZones.clear();
    }

    public List<Rectangle2D.Double> getExclusionZones() {
        return exclusionZones;
    }

    public List<TrackedPerson> getTrackedPeople() {
        return trackedPeople;
    }

    public List<TrackedPerson> processFrame(Mat fullMat,
                                            List<PoseDetection> rawDetections,
                                            SeizureDetector seizureDetector,
                                            long timestampNs) {
        int frameW = fullMat.cols();
        int frameH = fullMat.rows();

        double measuredFps = Double.NaN;
        double frameDtSec = 1.0 / (frameSkipping ? 10.0 : 20.0);
        if (timestampNs > 0 && lastFrameTimestampNs > 0 && timestampNs > lastFrameTimestampNs) {
            double dtSec = (timestampNs - lastFrameTimestampNs) / 1_000_000_000.0;
            if (dtSec > 0.01 && dtSec < 1.0) {
                measuredFps = 1.0 / dtSec;
            }
            if (dtSec > 0.005 && dtSec < 2.0) {
                frameDtSec = Math.min(0.50, dtSec);
            }
        }
        if (timestampNs > 0) {
            lastFrameTimestampNs = timestampNs;
        }

        // Compute a single full-frame 320x180 grayscale absdiff up front so BOTH static-region
        // wake checks and per-person pixel-change gating compare exact aligned coordinates.
        Mat currSmallGray = buildSmallGrayFrame(fullMat);
        Mat frameAbsDiff = null;
        if (currSmallGray != null && prevSmallGray != null
                && prevSmallGray.rows() == currSmallGray.rows()
                && prevSmallGray.cols() == currSmallGray.cols()) {
            frameAbsDiff = new Mat();
            absdiff(prevSmallGray, currSmallGray, frameAbsDiff);
        }

        List<TrackedPerson> visiblePeople = new ArrayList<>();
        try {
            // 0. Evict remembered static-object boxes immediately if real pixel motion starts there
            //    (e.g., someone sits in the chair, grabs the draped coat, or moves in bed).
            updateSuppressedStaticRegions(frameAbsDiff, frameW, frameH);

            List<PoseDetection> detections = deduplicateNestedDetections(
                    filterDetections(rawDetections, frameW, frameH));

            // 1. IoU + nested-body-containment multi-person association
            List<TrackedPerson> matchedPeople = new ArrayList<>();
            for (PoseDetection det : detections) {
                TrackedPerson bestMatch = null;
                double bestScore = 0.0;

                for (TrackedPerson p : trackedPeople) {
                    double minIoU = p.isDetectedInCurrentFrame() ? 0.30 : 0.15;
                    double iou = calculateIoU(det.bounds, p.getBounds());
                    double score = (iou > minIoU) ? iou : 0.0;

                    if (score == 0.0) {
                        double containment = calculateContainment(det.bounds, p.getBounds());
                        if (containment >= NESTED_CONTAINMENT_THRESHOLD
                                && areSamePersonKeypoints(det.keypoints, p.getLastKeypoints(), det.bounds, p.getBounds())) {
                            // Prefer genuine IoU matches over containment matches, but cleanly merge
                            // upper-body vs full-body box flips on the exact same person.
                            score = 0.10 + 0.15 * containment;
                        }
                    }

                    if (score > bestScore) {
                        bestScore = score;
                        bestMatch = p;
                    }
                }

                if (bestMatch != null) {
                    bestMatch.setBounds(det.bounds);
                    bestMatch.resetLastSeen();
                    trackedPeople.remove(bestMatch);
                    matchedPeople.add(bestMatch);
                    bestMatch.setLastKeypoints(det.keypoints);
                    bestMatch.addSkeletalFrame(det.keypoints, frameW, frameH);
                } else if (matchesSuppressedStaticRegion(det.bounds)) {
                    // Already proven to be a motionless coat/furniture object at this exact location:
                    // keep suppressed without respawning a visible track until real motion occurs.
                    continue;
                } else {
                    bestMatch = new TrackedPerson(det.bounds, frameSkipping);
                    bestMatch.setTransformerMode(transformerMode);
                    bestMatch.setExternalEscalationClock(true);
                    bestMatch.setEscalationDelays(warningDelaySec, confirmAfterWarningSec);
                    matchedPeople.add(bestMatch);
                    bestMatch.setLastKeypoints(det.keypoints);
                    bestMatch.addSkeletalFrame(det.keypoints, frameW, frameH);
                }
            }

            // 2. Retain temporarily occluded tracks with decayed skeletal carry-forward
            for (TrackedPerson p : trackedPeople) {
                if (p.incrementLastSeen() < 15) {
                    p.addOccludedSkeletalFrame();
                    matchedPeople.add(p);
                } else {
                    if (p.isLikelyStaticObject() && p.getBounds() != null) {
                        rememberSuppressedStaticRegion(p.getBounds());
                    }
                    p.release();
                }
            }

            trackedPeople.clear();
            trackedPeople.addAll(matchedPeople);

            // 3. Motion quantification, posture analysis, FFT, Transformer, and escalation
            for (TrackedPerson p : trackedPeople) {
                p.setTransformerMode(transformerMode);
                p.setExternalEscalationClock(true);
                p.setEscalationDelays(warningDelaySec, confirmAfterWarningSec);
                if (Double.isFinite(measuredFps)) {
                    p.updateEffectiveFps(measuredFps);
                }

                double motion = 0.0;
                double dominantVx = Double.NaN;
                double dominantVy = Double.NaN;
                int activeLimbs = 0;
                boolean poseValid = false;

                // Measure exact raw pixel change inside bbox on the aligned frame-diff map
                double visualDiff = sampleBoxVisualDiff(frameAbsDiff, p.getBounds(), frameW, frameH);
                if (Double.isFinite(visualDiff)) {
                    p.recordVisualPixelDiff(visualDiff);
                    p.updateStaticWakeState(visualDiff);
                }

            // Evaluate upright seated/desk posture (supports frontal, 3/4, and side-profile views).
            // Preserve the last known seated state across brief occluded carry-forward frames so
            // doorway/lighting detection dropouts cannot disable the desk guard.
            if (p.isDetectedInCurrentFrame() && p.getLastKeypoints() != null) {
                if (hasVigorousTorsoMotion(p.getLastKeypoints(), p.getPrevKeypoints())) {
                    p.recordVigorousTorsoMotion();
                } else {
                    boolean seatedCalm = isUprightSeatedCalm(p.getLastKeypoints(), p.getPrevKeypoints(), p.getBounds());
                    p.setUprightSeatedCalm(seatedCalm);
                }
            }

            // 3A. Raw-pixel-gated, bounded-scale-normalized signed joint velocity
            if (p.isDetectedInCurrentFrame() && p.getLastKeypoints() != null && p.getPrevKeypoints() != null) {
                Rectangle b = p.getBounds();
                double bodyDiag = (b != null && b.width > 0 && b.height > 0)
                        ? Math.hypot(b.width, b.height) : REFERENCE_BODY_DIAG_PX;
                // Cap amplification at 2.0x so tiny background objects (e.g. 20" wall star) cannot blow up jitter
                double scaleNorm = Math.min(2.0, REFERENCE_BODY_DIAG_PX / Math.max(120.0, Math.min(2000.0, bodyDiag)));

                float[][] currKpts = p.getLastKeypoints();
                float[][] prevKpts = p.getPrevKeypoints();

                double maxDisp = 0.0;
                double bestVx = 0.0;
                double bestVy = 0.0;
                int validJoints = 0;

                for (int idx : PRIMARY_EXTREMITIES) {
                    float[] currPt = currKpts[idx];
                    float[] prevPt = prevKpts[idx];
                    if (currPt[2] > 0.45f && prevPt[2] > 0.45f) {
                        double rawDx = currPt[0] - prevPt[0];
                        double rawDy = currPt[1] - prevPt[1];
                        double rawDist = Math.hypot(rawDx, rawDy);
                        validJoints++;
                        // Gate raw pixel quantization jitter BEFORE scaling
                        if (rawDist < RAW_PIXEL_JITTER_FLOOR) {
                            continue;
                        }
                        double dx = rawDx * scaleNorm;
                        double dy = rawDy * scaleNorm;
                        double dist = rawDist * scaleNorm;
                        if (dist >= NORM_JITTER_FLOOR) {
                            activeLimbs++;
                        }
                        if (dist > maxDisp) {
                            maxDisp = dist;
                            bestVx = dx;
                            bestVy = dy;
                        }
                    }
                }

                // Fallback to elbows & knees if wrists & ankles are occluded under bedding
                if (validJoints == 0) {
                    for (int idx : SECONDARY_LIMBS) {
                        float[] currPt = currKpts[idx];
                        float[] prevPt = prevKpts[idx];
                        if (currPt[2] > 0.45f && prevPt[2] > 0.45f) {
                            double rawDx = currPt[0] - prevPt[0];
                            double rawDy = currPt[1] - prevPt[1];
                            double rawDist = Math.hypot(rawDx, rawDy);
                            validJoints++;
                            if (rawDist < RAW_PIXEL_JITTER_FLOOR) {
                                continue;
                            }
                            double dx = rawDx * scaleNorm;
                            double dy = rawDy * scaleNorm;
                            double dist = rawDist * scaleNorm;
                            if (dist >= NORM_JITTER_FLOOR) {
                                activeLimbs++;
                            }
                            if (dist > maxDisp) {
                                maxDisp = dist;
                                bestVx = dx;
                                bestVy = dy;
                            }
                        }
                    }
                }

                if (validJoints > 0) {
                    if (maxDisp < NORM_JITTER_FLOOR) {
                        motion = 0.0;
                        dominantVx = 0.0;
                        dominantVy = 0.0;
                    } else {
                        motion = maxDisp;
                        dominantVx = bestVx;
                        dominantVy = bestVy;
                    }
                    poseValid = true;
                }
            }

            // 3B. CUDA / CPU L1 norm-diff pixel-motion fallback under heavy occlusion
            //     (skip if track is already confirmed static and visually motionless to avoid drift)
            if (!poseValid && !(p.isLikelyStaticObject() && p.isVisuallyStationary())) {
                Rectangle r = p.getBounds();
                int expansionX = p.isDetectedInCurrentFrame() ? 0 : (int) (r.width * 0.125);
                int expansionY = p.isDetectedInCurrentFrame() ? 0 : (int) (r.height * 0.125);
                int x = Math.max(0, r.x - expansionX);
                int y = Math.max(0, r.y - expansionY);
                int w = Math.min(r.width + 2 * expansionX, frameW - x);
                int h = Math.min(r.height + 2 * expansionY, frameH - y);

                if (w > 0 && h > 0) {
                    Mat region = new Mat(fullMat, new Rect(x, y, w, h));
                    Mat grayRegion = new Mat();
                    cvtColor(region, grayRegion, COLOR_BGR2GRAY);

                    Mat lastGray = p.getLastGrayRegion();
                    if (lastGray != null && lastGray.rows() == grayRegion.rows() && lastGray.cols() == grayRegion.cols()) {
                        float pixelMotion;
                        if (useCudaMotion) {
                            ByteBuffer currBuf = grayRegion.data().asByteBuffer();
                            ByteBuffer prevBuf = lastGray.data().asByteBuffer();
                            MemorySegment currSeg = MemorySegment.ofBuffer(currBuf);
                            MemorySegment prevSeg = MemorySegment.ofBuffer(prevBuf);
                            pixelMotion = CudaBridge.calculateMotionMagnitude(prevSeg, currSeg, w, h);
                        } else {
                            Mat diff = new Mat();
                            absdiff(lastGray, grayRegion, diff);
                            Scalar m = mean(diff);
                            pixelMotion = (float) m.get(0);
                            diff.release();
                            m.close();
                        }
                        double scaled = pixelMotion * 15.0;
                        motion = (scaled < NORM_JITTER_FLOOR) ? 0.0 : scaled;
                    }

                    p.setLastGrayRegion(grayRegion);
                    region.release();
                }
            }

            // Gate phantom YOLO keypoint jitter when raw pixels inside bbox did not physically move
            if (Double.isFinite(visualDiff) && visualDiff < TrackedPerson.MIN_VISUAL_PIXEL_DIFF_FRAME) {
                motion = 0.0;
                if (poseValid) {
                    dominantVx = 0.0;
                    dominantVy = 0.0;
                    activeLimbs = 0;
                }
            }

            if (poseValid) {
                p.addSignedMotion(dominantVx, dominantVy, motion, activeLimbs);
            } else {
                p.addMotion(motion);
            }

            // 3C. Spatio-Temporal Transformer inference (only on real detected frames, not decayed
            //     occluded carry-forward frames whose zeroed joints can trigger false probability spikes)
            if (seizureDetector != null && transformerMode != TrackedPerson.TransformerMode.OFF
                    && p.isDetectedInCurrentFrame()
                    && p.isSkeletalBufferReady()) {
                float[][] window = (seizureDetector.getExpectedFeatureDim() == SeizureDetector.BODY_VELOCITY_FEATURE_DIM)
                        ? p.getBodyVelocityWindow()
                        : p.getSkeletalWindow();
                float rawProb = seizureDetector.predictProbability(window);
                p.updateTransformerProbability(rawProb);
            }

            // 3C-2. Periodic household face recognition (once per 1.5s while UNKNOWN, 8s when locked)
            FaceIdentityDetector idDet = this.faceIdentityDetector;
            boolean protectedRoom = FaceIdentityDetector.isProtectedPrimaryRoom(
                    cameraName, idDet != null ? idDet.getProfiles() : null);
            if (idDet != null && idDet.isReady()
                    && p.isDetectedInCurrentFrame()
                    && !p.isLikelyStaticObject()) {
                long nowMs = (timestampNs > 0L) ? (timestampNs / 1_000_000L) : System.currentTimeMillis();
                if (p.isIdentityCheckDue(nowMs)) {
                    FaceIdentityDetector.IdentityMatch match = idDet.identifyPersonInFrame(
                            fullMat, p.getBounds(), p.getLastKeypoints());
                    p.recordIdentityObservation(match, nowMs);
                }
            }
            p.updateIdentitySuppression(suppressFamilyAlerts, protectedRoom);

            // 3D. Advance FPS-independent leaky-bucket escalation timer (Green -> Yellow -> Red)
            p.advanceEscalation(frameDtSec);

                if (!p.isLikelyStaticObject()) {
                    visiblePeople.add(p);
                } else if (p.getBounds() != null) {
                    rememberSuppressedStaticRegion(p.getBounds());
                }
            }
        } finally {
            if (frameAbsDiff != null) {
                frameAbsDiff.release();
            }
            if (prevSmallGray != null) {
                prevSmallGray.release();
            }
            prevSmallGray = currSmallGray;
        }

        return visiblePeople;
    }

    public static boolean hasVigorousTorsoMotion(float[][] currKpts, float[][] prevKpts) {
        if (currKpts == null || prevKpts == null || currKpts.length < 17 || prevKpts.length < 17) return false;
        int trackedCount = 0;
        int vigorousCount = 0;
        double maxDisp = 0.0;
        for (int j : TORSO_HEAD_JOINTS) {
            if (currKpts[j][2] >= 0.45f && prevKpts[j][2] >= 0.45f) {
                trackedCount++;
                double d = Math.hypot(currKpts[j][0] - prevKpts[j][0], currKpts[j][1] - prevKpts[j][1]);
                if (d >= 7.0) {
                    vigorousCount++;
                }
                if (d > maxDisp) {
                    maxDisp = d;
                }
            }
        }
        // Require coherent movement across >= 2 head/shoulder joints (immune to single-joint
        // side-profile nose/far-shoulder YOLO jitter), or a large shift when only 1 joint is visible.
        return vigorousCount >= 2 || (trackedCount == 1 && maxDisp >= 12.0);
    }

    /** Backwards-compatible overload delegating with null bounds. */
    public static boolean isUprightSeatedCalm(float[][] currKpts, float[][] prevKpts) {
        return isUprightSeatedCalm(currKpts, prevKpts, null);
    }

    /**
     * Detects an upright seated posture with steady head &amp; shoulders across frontal,
     * 3/4, and side-profile camera angles (e.g., sitting at a desk typing or dining
     * table writing/talking).
     *
     * <p>Returns {@code false} if head or shoulders thrash (&ge; 7 px/frame) or if the
     * torso is horizontal/lying down.</p>
     */
    public static boolean isUprightSeatedCalm(float[][] currKpts, float[][] prevKpts, Rectangle bounds) {
        if (currKpts == null || currKpts.length < 17) return false;
        if (hasVigorousTorsoMotion(currKpts, prevKpts)) return false;

        float[] lShoulder = currKpts[5];
        float[] rShoulder = currKpts[6];
        boolean hasL = lShoulder[2] >= 0.45f;
        boolean hasR = rShoulder[2] >= 0.45f;
        if (!hasL && !hasR) return false;

        double shMidX, shMidY, refScale;
        if (hasL && hasR) {
            double shoulderW = Math.hypot(lShoulder[0] - rShoulder[0], lShoulder[1] - rShoulder[1]);
            // If shoulders are wide (frontal view), require them reasonably level (not lying sideways)
            if (shoulderW >= 25.0 && Math.abs(lShoulder[1] - rShoulder[1]) > 0.55 * shoulderW) {
                return false;
            }
            shMidX = 0.5 * (lShoulder[0] + rShoulder[0]);
            shMidY = 0.5 * (lShoulder[1] + rShoulder[1]);
            refScale = Math.max(shoulderW, (bounds != null ? bounds.height * 0.30 : 40.0));
        } else {
            // Side-profile desk view where only one shoulder faces the camera
            float[] sh = hasL ? lShoulder : rShoulder;
            shMidX = sh[0];
            shMidY = sh[1];
            refScale = (bounds != null && bounds.height > 20) ? bounds.height * 0.30 : 50.0;
        }

        // Highest (smallest-Y) confident head landmark (nose/eyes/ears) — stays above shoulder even when looking down at keyboard
        double topHeadY = Double.POSITIVE_INFINITY;
        for (int j = 0; j <= 4; j++) {
            if (currKpts[j][2] >= 0.40f && currKpts[j][1] < topHeadY) {
                topHeadY = currKpts[j][1];
            }
        }
        if (!Double.isFinite(topHeadY)) return false;

        // Head must be above shoulder (works for both frontal and side-view typing!)
        if ((shMidY - topHeadY) < 0.12 * refScale) return false;

        // If hips are visible, confirm torso is upright rather than lying flat
        float[] lHip = currKpts[11];
        float[] rHip = currKpts[12];
        boolean hasLH = lHip[2] >= 0.45f;
        boolean hasRH = rHip[2] >= 0.45f;
        if (hasLH || hasRH) {
            double hipMidX = (hasLH && hasRH) ? 0.5 * (lHip[0] + rHip[0]) : (hasLH ? lHip[0] : rHip[0]);
            double hipMidY = (hasLH && hasRH) ? 0.5 * (lHip[1] + rHip[1]) : (hasLH ? lHip[1] : rHip[1]);
            double dyTorso = hipMidY - shMidY;
            double dxTorso = Math.abs(hipMidX - shMidX);
            if (dyTorso <= 0 || dyTorso < 0.9 * dxTorso) {
                return false;
            }
        }

        return true;
    }

    private List<PoseDetection> filterDetections(List<PoseDetection> raw, int frameW, int frameH) {
        if (raw == null || raw.isEmpty()) return List.of();

        double invW = (frameW > 0) ? 1.0 / frameW : 1.0;
        double invH = (frameH > 0) ? 1.0 / frameH : 1.0;
        List<PoseDetection> filtered = new ArrayList<>(raw.size());

        for (PoseDetection det : raw) {
            // Reject phantom wall-decor/star false detections lacking at least 5 confident joints
            // AND at least one confident human torso anchor (shoulder or hip >= 0.50).
            int confidentJoints = 0;
            boolean hasTorsoAnchor = false;
            if (det.keypoints != null) {
                for (int k = 0; k < Math.min(17, det.keypoints.length); k++) {
                    if (det.keypoints[k][2] >= 0.45f) confidentJoints++;
                }
                int[] torsoAnchors = {5, 6, 11, 12};
                for (int t : torsoAnchors) {
                    if (det.keypoints.length > t && det.keypoints[t][2] >= 0.50f) {
                        hasTorsoAnchor = true;
                        break;
                    }
                }
            }
            if (confidentJoints < MIN_CONFIDENT_KEYPOINTS || !hasTorsoAnchor) {
                continue;
            }

            double cx = (det.bounds.x + det.bounds.width * 0.5) * invW;
            double cy = (det.bounds.y + det.bounds.height * 0.5) * invH;

            Rectangle2D.Double roi = this.monitoringRoi;
            if (roi != null && !roi.contains(cx, cy)) {
                continue;
            }

            boolean excluded = false;
            for (Rectangle2D.Double zone : exclusionZones) {
                if (zone.contains(cx, cy)) {
                    excluded = true;
                    break;
                }
            }
            if (!excluded) {
                filtered.add(det);
            }
        }
        return filtered;
    }

    private Mat buildSmallGrayFrame(Mat fullMat) {
        if (fullMat == null || fullMat.empty()) return null;
        Mat resized = new Mat();
        Mat gray = new Mat();
        try {
            resize(fullMat, resized, new Size(DIFF_GRID_W, DIFF_GRID_H), 0, 0, INTER_LINEAR);
            if (resized.channels() > 1) {
                cvtColor(resized, gray, COLOR_BGR2GRAY);
            } else {
                resized.copyTo(gray);
            }
            return gray;
        } catch (Exception e) {
            gray.release();
            return null;
        } finally {
            resized.release();
        }
    }

    /**
     * Samples mean absolute grayscale pixel change (0..255) inside {@code bounds} from the
     * frame-aligned {@code 320x180} diff map. Immune to YOLO bounding-box jitter.
     */
    private double sampleBoxVisualDiff(Mat frameAbsDiff, Rectangle bounds, int frameW, int frameH) {
        if (frameAbsDiff == null || frameAbsDiff.empty() || bounds == null || frameW <= 0 || frameH <= 0) {
            return Double.NaN;
        }
        int gw = frameAbsDiff.cols();
        int gh = frameAbsDiff.rows();
        int sx = Math.max(0, Math.min(gw - 1, (int) Math.floor((double) bounds.x * gw / frameW)));
        int sy = Math.max(0, Math.min(gh - 1, (int) Math.floor((double) bounds.y * gh / frameH)));
        int sw = Math.max(1, Math.min(gw - sx, (int) Math.ceil((double) bounds.width * gw / frameW)));
        int sh = Math.max(1, Math.min(gh - sy, (int) Math.ceil((double) bounds.height * gh / frameH)));

        Mat roi = new Mat(frameAbsDiff, new Rect(sx, sy, sw, sh));
        Scalar sc = null;
        try {
            sc = mean(roi);
            return sc.get(0);
        } finally {
            if (sc != null) sc.close();
            roi.release();
        }
    }

    public static double calculateIoU(Rectangle r1, Rectangle r2) {
        int ix = Math.max(r1.x, r2.x);
        int iy = Math.max(r1.y, r2.y);
        int iw = Math.min(r1.x + r1.width, r2.x + r2.width) - ix;
        int ih = Math.min(r1.y + r1.height, r2.y + r2.height) - iy;
        if (iw <= 0 || ih <= 0) return 0.0;
        double inter = (double) iw * ih;
        double union = (double) r1.width * r1.height + (double) r2.width * r2.height - inter;
        return union > 0.0 ? (inter / union) : 0.0;
    }

    /**
     * Returns {@code intersectionArea / min(area(r1), area(r2))} in {@code [0, 1]}.
     * High when an upper-body box is nested inside a full-body box of the same person.
     */
    public static double calculateContainment(Rectangle r1, Rectangle r2) {
        if (r1 == null || r2 == null) return 0.0;
        int ix = Math.max(r1.x, r2.x);
        int iy = Math.max(r1.y, r2.y);
        int iw = Math.min(r1.x + r1.width, r2.x + r2.width) - ix;
        int ih = Math.min(r1.y + r1.height, r2.y + r2.height) - iy;
        if (iw <= 0 || ih <= 0) return 0.0;
        double inter = (double) iw * ih;
        double minArea = Math.min((double) r1.width * r1.height, (double) r2.width * r2.height);
        return minArea > 0.0 ? (inter / minArea) : 0.0;
    }

    /**
     * Returns {@code true} when two pose detections share at least 2 closely aligned
     * head/shoulder anchors ({@code nose, L-shoulder, R-shoulder}), confirming they belong
     * to the same physical person rather than two adjacent people.
     */
    public static boolean areSamePersonKeypoints(float[][] k1, float[][] k2, Rectangle r1, Rectangle r2) {
        if (k1 == null || k2 == null || k1.length < 17 || k2.length < 17 || r1 == null || r2 == null) {
            return false;
        }
        double diag1 = Math.hypot(r1.width, r1.height);
        double diag2 = Math.hypot(r2.width, r2.height);
        double maxDist = Math.max(25.0, Math.min(diag1, diag2) * SAME_PERSON_JOINT_DIST_RATIO);

        int shared = 0;
        double distSum = 0.0;
        for (int j : TORSO_HEAD_JOINTS) {
            if (k1[j][2] >= 0.45f && k2[j][2] >= 0.45f) {
                shared++;
                distSum += Math.hypot(k1[j][0] - k2[j][0], k1[j][1] - k2[j][1]);
            }
        }
        return shared >= 2 && (distSum / shared) <= maxDist;
    }

    /**
     * Suppresses intra-frame nested duplicate detections (e.g., upper-body box nested inside
     * full-body box on the same seated/reclining person whose IoU falls below standard NMS).
     */
    private static List<PoseDetection> deduplicateNestedDetections(List<PoseDetection> dets) {
        if (dets.size() <= 1) return dets;
        List<PoseDetection> sorted = new ArrayList<>(dets);
        sorted.sort((a, b) -> Float.compare(b.confidence, a.confidence));
        List<PoseDetection> kept = new ArrayList<>(sorted.size());
        for (PoseDetection cand : sorted) {
            boolean duplicate = false;
            for (PoseDetection existing : kept) {
                if (calculateContainment(cand.bounds, existing.bounds) >= NESTED_CONTAINMENT_THRESHOLD
                        && areSamePersonKeypoints(cand.keypoints, existing.keypoints, cand.bounds, existing.bounds)) {
                    duplicate = true;
                    break;
                }
            }
            if (!duplicate) {
                kept.add(cand);
            }
        }
        return kept;
    }

    private void updateSuppressedStaticRegions(Mat frameAbsDiff, int frameW, int frameH) {
        if (suppressedStaticRegions.isEmpty()) return;
        suppressedStaticRegions.removeIf(region -> {
            region.unseenFrames++;
            if (region.unseenFrames > STATIC_REGION_EXPIRE_UNSEEN_FRAMES) {
                return true;
            }
            double vDiff = sampleBoxVisualDiff(frameAbsDiff, region.bounds, frameW, frameH);
            if (Double.isFinite(vDiff) && vDiff >= STATIC_WAKE_VISUAL_DIFF) {
                region.wakeMotionFrames++;
                return region.wakeMotionFrames >= STATIC_WAKE_CONSECUTIVE_FRAMES;
            }
            region.wakeMotionFrames = 0;
            return false;
        });
    }

    private boolean matchesSuppressedStaticRegion(Rectangle bounds) {
        if (bounds == null || suppressedStaticRegions.isEmpty()) return false;
        for (SuppressedStaticRegion region : suppressedStaticRegions) {
            if (calculateIoU(bounds, region.bounds) >= STATIC_SUPPRESS_MATCH_IOU) {
                region.unseenFrames = 0;
                return true;
            }
        }
        return false;
    }

    private void rememberSuppressedStaticRegion(Rectangle bounds) {
        if (bounds == null) return;
        for (SuppressedStaticRegion region : suppressedStaticRegions) {
            if (calculateIoU(bounds, region.bounds) >= STATIC_SUPPRESS_MATCH_IOU) {
                region.unseenFrames = 0;
                return;
            }
        }
        if (suppressedStaticRegions.size() >= MAX_SUPPRESSED_STATIC_REGIONS) {
            suppressedStaticRegions.remove(0);
        }
        suppressedStaticRegions.add(new SuppressedStaticRegion(bounds));
    }

    public int getSuppressedStaticRegionCount() {
        return suppressedStaticRegions.size();
    }

    public void reset() {
        for (TrackedPerson p : trackedPeople) {
            p.release();
        }
        trackedPeople.clear();
        suppressedStaticRegions.clear();
        if (prevSmallGray != null) {
            prevSmallGray.release();
            prevSmallGray = null;
        }
        lastFrameTimestampNs = -1L;
    }
}

package com.tapoviewer.math;

import com.tapoviewer.math.YoloPoseDetector.PoseDetection;
import org.bytedeco.opencv.opencv_core.Mat;
import org.bytedeco.opencv.opencv_core.MatVector;
import org.bytedeco.opencv.opencv_core.Rect;
import org.bytedeco.opencv.opencv_core.Scalar;
import org.bytedeco.opencv.opencv_core.Size;

import java.awt.Rectangle;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.Function;

import static org.bytedeco.opencv.global.opencv_core.absdiff;
import static org.bytedeco.opencv.global.opencv_core.countNonZero;
import static org.bytedeco.opencv.global.opencv_core.mean;
import static org.bytedeco.opencv.global.opencv_core.split;
import static org.bytedeco.opencv.global.opencv_imgproc.COLOR_BGR2GRAY;
import static org.bytedeco.opencv.global.opencv_imgproc.Canny;
import static org.bytedeco.opencv.global.opencv_imgproc.INTER_AREA;
import static org.bytedeco.opencv.global.opencv_imgproc.INTER_LINEAR;
import static org.bytedeco.opencv.global.opencv_imgproc.THRESH_BINARY;
import static org.bytedeco.opencv.global.opencv_imgproc.cvtColor;
import static org.bytedeco.opencv.global.opencv_imgproc.resize;
import static org.bytedeco.opencv.global.opencv_imgproc.threshold;

/**
 * Two-layer computer-vision false-positive filter that disambiguates real people from
 * near-field IR cobwebs, lens glare, trellises/fences, and dark stationary furniture
 * (GitHub Issue #10).
 *
 * <ol>
 *   <li><b>Layer 1 (~0.08 ms CPU):</b> Measures B&amp;W IR mode ({@code chroma < 5.0}),
 *       clipped-white IR blowout ({@code pixels >= 240}), and Canny internal edge/feature
 *       density on a standardized {@code 128x256} crop. Immediately rejects featureless,
 *       blown-out near-field IR cobweb blobs without spending a GPU call.</li>
 *   <li><b>Layer 2 (on-demand 1.6x zoomed-crop verification):</b> For uncertain, low-texture,
 *       or B&amp;W IR night-vision candidates ({@code isIrNightMode || conf < 0.78 || edge% < 5.5}),
 *       re-runs pose detection on a {@code 1.6x} padded crop around the candidate box. Real people
 *       are scale-invariant (confidence remains {@code 0.62–0.91}), whereas cobweb, trellis, and
 *       dark-furniture hallucinations collapse ({@code 0.00–0.30}).</li>
 * </ol>
 */
public final class PersonDetectionVerifier {

    /** Color saturation threshold below which a crop is treated as B&amp;W IR night vision. */
    public static final double IR_CHROMA_THRESHOLD = 5.0;
    /** Clipped-white pixel fraction (>= 240 luma) indicating blown-out near-field IR reflection. */
    public static final double IR_CLIPPED_WHITE_PCT_THRESHOLD = 12.0;
    /** Canny internal edge density (%) below which a blown-out IR blob is rejected immediately. */
    public static final double IR_COBWEB_MAX_EDGE_PCT = 5.0;
    /** Canny internal edge density (%) below which any candidate triggers Layer 2 crop verification. */
    public static final double LOW_TEXTURE_EDGE_PCT = 5.5;
    /** Confidence threshold below which moderately low-texture color candidates trigger Layer 2. */
    public static final float UNCERTAIN_CONF_THRESHOLD = 0.65f;
    /** Moderate edge density threshold used together with {@link #UNCERTAIN_CONF_THRESHOLD}. */
    public static final double MODERATE_TEXTURE_EDGE_PCT = 7.0;
    /** Minimum zoomed-crop confidence required by Layer 2 to confirm a candidate as a real person. */
    public static final float CROP_VERIFY_MIN_CONF = 0.48f;
    /** Stricter zoomed-crop confidence required when an IR night candidate also has very low texture. */
    public static final float CROP_VERIFY_IR_LOW_TEXTURE_MIN_CONF = 0.58f;
    /** Very low internal edge density threshold used with {@link #CROP_VERIFY_IR_LOW_TEXTURE_MIN_CONF}. */
    public static final double IR_VERY_LOW_EDGE_PCT = 4.5;
    /** Padded crop scale factor relative to max(bbox.width, bbox.height). */
    public static final double ZOOM_CROP_SCALE = 1.6;

    private static final int STD_W = 128;
    private static final int STD_H = 256;

    public record CropStats(double chroma, double clippedWhitePct, double edgeDensityPct) {
        public boolean isIrNightMode() {
            return chroma < IR_CHROMA_THRESHOLD;
        }
    }

    private PersonDetectionVerifier() {}

    /**
     * Filters raw YOLO pose detections through Layer 1 (fast IR cobweb / blowout gate) and
     * Layer 2 (on-demand 1.6× zoomed-crop re-verification).
     *
     * @param fullFrame    source BGR frame
     * @param rawDets      candidate detections from full-frame YOLO inference
     * @param cropDetector callback executing raw YOLO inference on a cropped sub-Mat
     *                     (may be {@code null} to run Layer 1 only)
     */
    public static List<PoseDetection> filterDetections(
            Mat fullFrame,
            List<PoseDetection> rawDets,
            Function<Mat, List<PoseDetection>> cropDetector) {
        if (fullFrame == null || fullFrame.empty() || rawDets == null || rawDets.isEmpty()) {
            return rawDets == null ? Collections.emptyList() : rawDets;
        }

        List<PoseDetection> accepted = new ArrayList<>(rawDets.size());
        int frameW = fullFrame.cols();
        int frameH = fullFrame.rows();

        for (PoseDetection det : rawDets) {
            if (det == null || det.bounds == null) continue;
            Rectangle b = det.bounds;
            int x = Math.max(0, b.x);
            int y = Math.max(0, b.y);
            int w = Math.min(b.width, frameW - x);
            int h = Math.min(b.height, frameH - y);
            if (w < 12 || h < 12) continue;

            CropStats stats;
            Mat roi = new Mat(fullFrame, new Rect(x, y, w, h));
            try {
                stats = computeCropStats(roi);
            } finally {
                roi.release();
            }

            // Layer 1: Reject obvious near-field blown-out IR cobwebs immediately (~0.08 ms CPU)
            if (isRejectedByLayer1(stats)) {
                continue;
            }

            // Fast path: crisp, high-confidence color detections bypass Layer 2 (zero extra GPU cost)
            if (!needsLayer2CropVerification(det.confidence, stats)) {
                accepted.add(det);
                continue;
            }

            // Layer 2: Scale-invariance check via 1.6x zoomed crop around the candidate bbox
            if (cropDetector == null) {
                accepted.add(det);
                continue;
            }

            Rect cropRect = computeZoomCropRect(x, y, w, h, frameW, frameH);
            Mat zoomed = new Mat(fullFrame, cropRect);
            try {
                List<PoseDetection> cropDets = cropDetector.apply(zoomed);
                float bestCropConf = 0.0f;
                if (cropDets != null) {
                    for (PoseDetection cd : cropDets) {
                        if (cd != null && cd.confidence > bestCropConf) {
                            bestCropConf = cd.confidence;
                        }
                    }
                }
                float requiredConf = (stats.isIrNightMode() && stats.edgeDensityPct() < IR_VERY_LOW_EDGE_PCT)
                        ? CROP_VERIFY_IR_LOW_TEXTURE_MIN_CONF
                        : CROP_VERIFY_MIN_CONF;
                if (bestCropConf >= requiredConf) {
                    accepted.add(det);
                }
            } finally {
                zoomed.release();
            }
        }
        return accepted;
    }

    /**
     * Layer 1 instant rejection rule: B&amp;W IR night vision + blown-out clipped-white pixels
     * + low internal edge/contour density (signature of out-of-focus foreground IR cobwebs).
     */
    public static boolean isRejectedByLayer1(CropStats stats) {
        if (stats == null) return false;
        return stats.isIrNightMode()
                && stats.clippedWhitePct() >= IR_CLIPPED_WHITE_PCT_THRESHOLD
                && stats.edgeDensityPct() < IR_COBWEB_MAX_EDGE_PCT;
    }

    /**
     * Returns {@code true} when a candidate should undergo Layer 2 zoomed-crop verification:
     * any B&amp;W IR night-mode detection, any low-texture crop (&lt; 5.5% edges, e.g. dark furniture),
     * or any low-confidence (&lt; 0.65) moderately smooth crop (&lt; 7.0% edges). Crisp, feature-rich
     * daytime color detections bypass Layer 2 with zero extra GPU overhead.
     */
    public static boolean needsLayer2CropVerification(float confidence, CropStats stats) {
        if (stats == null) return confidence < UNCERTAIN_CONF_THRESHOLD;
        return stats.isIrNightMode()
                || stats.edgeDensityPct() < LOW_TEXTURE_EDGE_PCT
                || (confidence < UNCERTAIN_CONF_THRESHOLD && stats.edgeDensityPct() < MODERATE_TEXTURE_EDGE_PCT);
    }

    /** Computes chroma (color vs B&amp;W IR), clipped-white %, and Canny edge density % on a BGR crop. */
    public static CropStats computeCropStats(Mat bgrRoi) {
        if (bgrRoi == null || bgrRoi.empty()) {
            return new CropStats(0.0, 0.0, 0.0);
        }

        double chroma = measureChroma(bgrRoi);

        Mat gray = new Mat();
        Mat stdGray = new Mat();
        Mat whiteMask = new Mat();
        Mat edges = new Mat();
        try {
            if (bgrRoi.channels() >= 3) {
                cvtColor(bgrRoi, gray, COLOR_BGR2GRAY);
            } else {
                bgrRoi.copyTo(gray);
            }
            resize(gray, stdGray, new Size(STD_W, STD_H), 0, 0, INTER_LINEAR);

            threshold(stdGray, whiteMask, 239, 255, THRESH_BINARY);
            double clippedWhitePct = 100.0 * countNonZero(whiteMask) / (double) (STD_W * STD_H);

            Canny(stdGray, edges, 50, 150);
            double edgeDensityPct = 100.0 * countNonZero(edges) / (double) (STD_W * STD_H);

            return new CropStats(chroma, clippedWhitePct, edgeDensityPct);
        } finally {
            edges.release();
            whiteMask.release();
            stdGray.release();
            gray.release();
        }
    }

    /** Computes a square {@code 1.6x} padded crop centered on the candidate box, clamped to frame bounds. */
    public static Rect computeZoomCropRect(int x, int y, int w, int h, int frameW, int frameH) {
        int cx = x + w / 2;
        int cy = y + h / 2;
        int side = (int) Math.round(Math.max(w, h) * ZOOM_CROP_SCALE);
        int cw = Math.max(32, Math.min(frameW, side));
        int ch = Math.max(32, Math.min(frameH, side));
        int x0 = Math.max(0, Math.min(frameW - cw, cx - cw / 2));
        int y0 = Math.max(0, Math.min(frameH - ch, cy - ch / 2));
        return new Rect(x0, y0, cw, ch);
    }

    private static double measureChroma(Mat bgr) {
        if (bgr.channels() < 3) return 0.0;
        Mat small = new Mat();
        MatVector ch = new MatVector();
        Mat d1 = new Mat();
        Mat d2 = new Mat();
        Scalar m1 = null;
        Scalar m2 = null;
        try {
            resize(bgr, small, new Size(32, 32), 0, 0, INTER_AREA);
            split(small, ch);
            absdiff(ch.get(0), ch.get(1), d1);
            absdiff(ch.get(1), ch.get(2), d2);
            m1 = mean(d1);
            m2 = mean(d2);
            return 0.5 * (m1.get(0) + m2.get(0));
        } finally {
            if (m1 != null) m1.close();
            if (m2 != null) m2.close();
            d1.release();
            d2.release();
            for (long i = 0; i < ch.size(); i++) {
                ch.get(i).release();
            }
            ch.close();
            small.release();
        }
    }
}

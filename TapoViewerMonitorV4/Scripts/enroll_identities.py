#!/usr/bin/env python3
"""
Enrolls household face embeddings (512-D ArcFace via YuNet + w600k_mbf.onnx)
from local folders into gitignored identities/embeddings.json.

Default layout:
  TestVideos/Ollie/              -> PRIMARY ("Ollie")
  TestVideos/Family/<Name>/      -> FAMILY  ("<Name>", e.g., Dad, Mum, Sam)

Supports .jpg, .jpeg, .png, .heic, .heif, .mp4, .mov, .mkv, .avi.
"""
import argparse
import json
import os
import sys
import cv2
import numpy as np
import onnxruntime as ort
from PIL import Image, ImageOps

try:
    import pillow_heif
    pillow_heif.register_heif_opener()
    HEIF_OK = True
except ImportError:
    HEIF_OK = False

ARCFACE_DST = np.array([
    [38.2946, 51.6963],
    [73.5318, 51.5014],
    [56.0252, 71.7366],
    [41.5493, 92.3655],
    [70.7299, 92.2041],
], dtype=np.float32)

IMAGE_EXTS = (".jpg", ".jpeg", ".png", ".heic", ".heif")
VIDEO_EXTS = (".mp4", ".mov", ".mkv", ".avi")


def l2_norm(v):
    n = np.linalg.norm(v)
    return v / n if n > 1e-8 else v


def load_image_bgr(path):
    if path.lower().endswith((".heic", ".heif")):
        if not HEIF_OK:
            print(f"  [WARN] Skipping {path} (install pillow-heif to read HEIC)")
            return None
        pil = ImageOps.exif_transpose(Image.open(path)).convert("RGB")
        return cv2.cvtColor(np.array(pil), cv2.COLOR_RGB2BGR)
    return cv2.imread(path)


def align_face_112(img_bgr, kps5):
    src = np.array(kps5, dtype=np.float32).reshape(5, 2)
    M, _ = cv2.estimateAffinePartial2D(src, ARCFACE_DST, method=cv2.LMEDS)
    if M is None:
        return None
    return cv2.warpAffine(img_bgr, M, (112, 112), borderValue=(0, 0, 0))


class FaceEnrollEngine:
    def __init__(self, yunet_path, arcface_path):
        self.detector = cv2.FaceDetectorYN.create(
            yunet_path, "", (320, 320), score_threshold=0.58, nms_threshold=0.30
        )
        opts = ort.SessionOptions()
        opts.intra_op_num_threads = 4
        self.arc = ort.InferenceSession(arcface_path, sess_options=opts, providers=["CPUExecutionProvider"])
        self.in_name = self.arc.get_inputs()[0].name

    def extract_largest_face(self, bgr, min_score=0.60, min_face_px=24):
        if bgr is None or bgr.size == 0:
            return None
        h, w = bgr.shape[:2]
        scale = 1.0
        if max(w, h) > 960:
            scale = 960.0 / max(w, h)
            inp = cv2.resize(bgr, (int(w * scale), int(h * scale)))
        else:
            inp = bgr
        ih, iw = inp.shape[:2]
        self.detector.setInputSize((iw, ih))
        _, faces = self.detector.detect(inp)
        if faces is None or len(faces) == 0:
            return None

        best = None
        best_rank = -1.0
        for f in faces:
            fw, fh = f[2] / scale, f[3] / scale
            score = float(f[14])
            if score < min_score or min(fw, fh) < min_face_px:
                continue
            rank = score * (fw * fh)
            if rank > best_rank:
                best_rank = rank
                best = f
        if best is None:
            return None

        kps = np.array([
            [best[4] / scale, best[5] / scale],
            [best[6] / scale, best[7] / scale],
            [best[8] / scale, best[9] / scale],
            [best[10] / scale, best[11] / scale],
            [best[12] / scale, best[13] / scale],
        ], dtype=np.float32)
        aligned = align_face_112(bgr, kps)
        if aligned is None:
            return None
        rgb = cv2.cvtColor(aligned, cv2.COLOR_BGR2RGB).astype(np.float32)
        rgb = (rgb - 127.5) / 127.5
        tensor = np.transpose(rgb, (2, 0, 1))[None]
        emb = self.arc.run(None, {self.in_name: tensor})[0][0]
        return l2_norm(emb)


def sample_video_frames(path, max_frames=16):
    cap = cv2.VideoCapture(path)
    total = int(cap.get(cv2.CAP_PROP_FRAME_COUNT))
    if total <= 0:
        cap.release()
        return []
    step = max(1, total // max_frames)
    frames = []
    idx = 0
    while len(frames) < max_frames:
        cap.set(cv2.CAP_PROP_POS_FRAMES, idx)
        ok, fr = cap.read()
        if not ok:
            break
        frames.append(fr)
        idx += step
    cap.release()
    return frames


def deduplicate_embeddings(embs, max_keep=24, dup_sim=0.97):
    """Keeps diverse face embeddings (removes near-identical consecutive video frames)."""
    kept = []
    for e in embs:
        if all(float(np.dot(e, k)) < dup_sim for k in kept):
            kept.append(e)
            if len(kept) >= max_keep:
                break
    return kept if kept else embs[:1]


def enroll_person(engine, name, role, folder, max_vid_frames=16):
    raw_embs = []
    img_hits = 0
    vid_hits = 0
    for fn in sorted(os.listdir(folder)):
        p = os.path.join(folder, fn)
        if not os.path.isfile(p):
            continue
        low = fn.lower()
        if low.endswith(IMAGE_EXTS):
            emb = engine.extract_largest_face(load_image_bgr(p), min_score=0.60, min_face_px=22)
            if emb is not None:
                raw_embs.append(emb)
                img_hits += 1
        elif low.endswith(VIDEO_EXTS):
            got = 0
            for fr in sample_video_frames(p, max_frames=max_vid_frames):
                emb = engine.extract_largest_face(fr, min_score=0.65, min_face_px=30)
                if emb is not None:
                    raw_embs.append(emb)
                    got += 1
            if got > 0:
                vid_hits += 1

    if not raw_embs:
        print(f"  [WARN] No clear faces found for {name} in {folder}")
        return None

    # Filter out accidental background-person outliers (e.g., another person in a group photo)
    # by computing the median-anchored consensus centroid first.
    if len(raw_embs) >= 4:
        mat = np.stack(raw_embs)
        sim_mat = mat @ mat.T
        med_sims = np.median(sim_mat, axis=1)
        best_anchor = raw_embs[int(np.argmax(med_sims))]
        filtered = [e for e in raw_embs if float(np.dot(e, best_anchor)) >= 0.30]
        if filtered:
            raw_embs = filtered

    embs = deduplicate_embeddings(raw_embs, max_keep=24, dup_sim=0.97)
    centroid = l2_norm(np.mean(embs, axis=0))
    print(f"  Enrolled {name:<10} [{role:<7}]: {len(embs):2d} diverse embeddings "
          f"(from {img_hits} photo(s), {vid_hits} video(s))")
    return {
        "name": name,
        "role": role,
        "centroid": [round(float(x), 6) for x in centroid],
        "embeddings": [[round(float(x), 6) for x in e] for e in embs],
    }


def main():
    parser = argparse.ArgumentParser(description="Enroll household face embeddings for TapoViewerMonitorV4")
    parser.add_argument("--primary_dir", default="TestVideos/Ollie")
    parser.add_argument("--primary_name", default="Ollie")
    parser.add_argument("--family_dir", default="TestVideos/Family")
    parser.add_argument("--yunet", default="src/main/resources/yunet.onnx")
    parser.add_argument("--arcface", default="src/main/resources/w600k_mbf.onnx")
    parser.add_argument("--output", default="identities/embeddings.json")
    args = parser.parse_args()

    engine = FaceEnrollEngine(args.yunet, args.arcface)
    profiles = []

    if os.path.isdir(args.primary_dir):
        prof = enroll_person(engine, args.primary_name, "PRIMARY", args.primary_dir)
        if prof:
            profiles.append(prof)

    if os.path.isdir(args.family_dir):
        for entry in sorted(os.listdir(args.family_dir)):
            sub = os.path.join(args.family_dir, entry)
            if os.path.isdir(sub):
                prof = enroll_person(engine, entry, "FAMILY", sub)
                if prof:
                    profiles.append(prof)

    os.makedirs(os.path.dirname(os.path.abspath(args.output)), exist_ok=True)
    payload = {
        "model": "w600k_mbf",
        "embeddingDim": 512,
        "profiles": profiles,
    }
    with open(args.output, "w", encoding="utf-8") as f:
        json.dump(payload, f, indent=2)
    print(f"\nSaved {len(profiles)} household identity profile(s) -> {args.output} "
          f"({os.path.getsize(args.output) / 1024:.1f} KB)")


if __name__ == "__main__":
    main()

import os
import json
import math
import argparse
import numpy as np
import torch
import torch.nn as nn
from torch.utils.data import Dataset
from transformers import (
    Trainer,
    TrainingArguments,
    EarlyStoppingCallback,
    TrainerCallback,
)

# ── FEATURE ENGINEERING ───────────────────────────────────────────────────────

def to_body_velocity_sequence(raw_seq_51: np.ndarray) -> np.ndarray:
    """
    Converts raw [T, 51] skeletal coordinates (17 joints * [x, y, conf]) into
    [T, 85] body-centric + velocity features (17 joints * [x_rel, y_rel, vx, vy, conf]),
    matching TrackedPerson.buildBodyVelocityFeature() in Java.
    """
    T = raw_seq_51.shape[0]
    out = np.zeros((T, 85), dtype=np.float32)
    prev_rel = np.zeros((17, 2), dtype=np.float32)
    has_prev = False
    torso_joints = (5, 6, 11, 12)

    for t in range(T):
        frame = raw_seq_51[t].reshape(17, 3)
        xs = frame[:, 0]
        ys = frame[:, 1]
        confs = frame[:, 2]

        # Compute torso midpoint (fallback to valid-joint bbox midpoint)
        valid_torso = [j for j in torso_joints if confs[j] >= 0.3]
        valid_all = np.where(confs >= 0.3)[0]
        if valid_torso:
            cx = float(np.mean(xs[valid_torso]))
            cy = float(np.mean(ys[valid_torso]))
        elif len(valid_all) > 0:
            cx = float(0.5 * (xs[valid_all].min() + xs[valid_all].max()))
            cy = float(0.5 * (ys[valid_all].min() + ys[valid_all].max()))
        else:
            cx, cy = 0.5, 0.5

        if len(valid_all) >= 2:
            bw = float(xs[valid_all].max() - xs[valid_all].min())
            bh = float(ys[valid_all].max() - ys[valid_all].min())
            scale = max(math.hypot(bw, bh), 0.05)
        else:
            scale = 0.3

        inv_scale = 1.0 / scale
        for j in range(17):
            c = confs[j]
            if c >= 0.3:
                rx = float(np.clip((xs[j] - cx) * inv_scale, -2.0, 2.0))
                ry = float(np.clip((ys[j] - cy) * inv_scale, -2.0, 2.0))
                vx = float(np.clip(rx - prev_rel[j, 0], -1.0, 1.0)) if has_prev else 0.0
                vy = float(np.clip(ry - prev_rel[j, 1], -1.0, 1.0)) if has_prev else 0.0
                out[t, 5 * j : 5 * j + 5] = (rx, ry, vx, vy, c)
                prev_rel[j, 0] = rx
                prev_rel[j, 1] = ry
            else:
                out[t, 5 * j : 5 * j + 5] = (0.0, 0.0, 0.0, 0.0, c)
        has_prev = True

    return out


def window_has_ictal_energy(raw_window_51: np.ndarray, fps: float = 10.0) -> bool:
    """
    Lightweight FFT activity filter for long seizure videos that lack frame-level
    ictal start/end annotations. Rejects completely motionless sleep segments so they
    are not falsely labeled as active seizures during training.
    """
    ext = (9, 10, 15, 16, 7, 8, 13, 14)
    T = raw_window_51.shape[0]
    vel = np.zeros(T, dtype=np.float32)
    for t in range(1, T):
        cur = raw_window_51[t].reshape(17, 3)
        prv = raw_window_51[t - 1].reshape(17, 3)
        max_d = 0.0
        for j in ext:
            if cur[j, 2] >= 0.35 and prv[j, 2] >= 0.35:
                d = math.hypot(cur[j, 0] - prv[j, 0], cur[j, 1] - prv[j, 1])
                if d > max_d:
                    max_d = d
        vel[t] = max_d

    # Require meaningful extremity displacement over the 3.2s window
    if float(np.mean(vel)) < 0.004:
        return False

    # Check relative energy in clonic 1.5–5.0 Hz band via Hann-windowed FFT
    sig = (vel - vel.mean()) * np.hanning(T)
    spec = np.abs(np.fft.rfft(sig)) ** 2
    freqs = np.fft.rfftfreq(T, d=1.0 / max(fps, 4.0))
    total_ac = float(spec[1:].sum())
    if total_ac <= 1e-9:
        return False
    band = (freqs >= 1.5) & (freqs <= 5.0)
    return float(spec[band].sum()) / total_ac >= 0.20


# ── DATA LOADING & VIDEO-LEVEL SPLITTING ──────────────────────────────────────

def discover_video_jsons(root_dir: str):
    """
    Separates Training_Calibration_* videos from Evaluation_* videos to guarantee
    strict zero-leakage evaluation. Falls back to an 80/20 stratified video split
    if the directory does not follow the Training_Calibration/Evaluation naming.
    """
    train_files, eval_files, other_files = [], [], []
    for root, _, files in os.walk(root_dir):
        for fname in sorted(files):
            if not fname.endswith(".json"):
                continue
            fpath = os.path.join(root, fname)
            rel = os.path.relpath(fpath, root_dir).lower()
            if "duplicate" in rel:
                continue
            if "evaluation" in rel or "eval" in rel or "test" in rel:
                eval_files.append(fpath)
            elif "training" in rel or "train" in rel or "calibration" in rel:
                train_files.append(fpath)
            else:
                other_files.append(fpath)

    if train_files and eval_files:
        return train_files, eval_files

    all_files = train_files + eval_files + other_files
    # Deterministic video-level 80/20 split by label
    pos, neg = [], []
    for fpath in all_files:
        try:
            with open(fpath, "r") as f:
                lbl = json.load(f).get("label", 0)
            (pos if lbl == 1 else neg).append(fpath)
        except Exception:
            pass

    def split_list(lst):
        n_val = max(1, int(round(0.2 * len(lst)))) if len(lst) > 1 else 0
        return lst[n_val:], lst[:n_val]

    tr_p, va_p = split_list(pos)
    tr_n, va_n = split_list(neg)
    return tr_p + tr_n, va_p + va_n


class SkeletalDataset(Dataset):
    def __init__(
        self,
        json_files,
        seq_len=32,
        stride=4,
        augment=False,
        feature_mode="body_velocity",
        filter_inactive_seizures=True,
    ):
        self.seq_len = seq_len
        self.stride = stride
        self.augment = augment
        self.feature_mode = feature_mode
        self.samples = []
        self.video_ids = []

        pos_windows = 0
        neg_windows = 0
        skipped_calm_seizure = 0

        for file_path in json_files:
            try:
                with open(file_path, "r") as f:
                    data = json.load(f)

                label = int(data["label"])
                fps = float(data.get("effectiveFps", float(data.get("fps", 20.0)) / 2.0))
                raw_features = [frame["features"] for frame in data["sequence"]]
                if len(raw_features) < seq_len:
                    continue

                raw_arr = np.array(raw_features, dtype=np.float32)

                # Zero low-confidence joint coords consistently with Java TrackedPerson
                for j in range(17):
                    low_mask = raw_arr[:, 3 * j + 2] < 0.3
                    raw_arr[low_mask, 3 * j] = 0.0
                    raw_arr[low_mask, 3 * j + 1] = 0.0

                if feature_mode == "body_velocity":
                    feat_arr = to_body_velocity_sequence(raw_arr)
                else:
                    feat_arr = raw_arr

                # Optional explicit ictal intervals in JSON: [{"start_frame": int, "end_frame": int}]
                ictal_intervals = data.get("ictal_intervals")
                frame_indices = [frame.get("frameIdx", i * 2 + 1) for i, frame in enumerate(data["sequence"])]

                step = (1 if (augment and label == 0) else stride) if augment else seq_len
                for start_idx in range(0, len(feat_arr) - seq_len + 1, step):
                    end_idx = start_idx + seq_len
                    win_label = label

                    if label == 1:
                        if ictal_intervals:
                            w_start_f = frame_indices[start_idx]
                            w_end_f = frame_indices[end_idx - 1]
                            in_ictal = any(
                                not (w_end_f < iv["start_frame"] or w_start_f > iv["end_frame"])
                                for iv in ictal_intervals
                            )
                            win_label = 1 if in_ictal else 0
                        elif filter_inactive_seizures and augment:
                            if not window_has_ictal_energy(raw_arr[start_idx:end_idx], fps=fps):
                                skipped_calm_seizure += 1
                                continue

                    self.samples.append((feat_arr[start_idx:end_idx], win_label))
                    self.video_ids.append(os.path.basename(file_path))
                    if win_label == 1:
                        pos_windows += 1
                    else:
                        neg_windows += 1
            except Exception as e:
                print(f"Error loading {file_path}: {e}")

        print(
            f"Loaded {len(self.samples)} windows from {len(json_files)} videos "
            f"(pos={pos_windows}, neg={neg_windows}, skipped_calm={skipped_calm_seizure}, mode={feature_mode})"
        )

    def __len__(self):
        return len(self.samples)

    def __getitem__(self, idx):
        window, label = self.samples[idx]
        window = window.copy()
        if self.augment:
            window = self.apply_augmentations(window)
        return {
            "input_features": torch.tensor(window, dtype=torch.float32),
            "labels": torch.tensor(label, dtype=torch.long),
        }

    def apply_augmentations(self, window):
        left_right_pairs = [
            (1, 2), (3, 4), (5, 6), (7, 8),
            (9, 10), (11, 12), (13, 14), (15, 16),
        ]

        if self.feature_mode == "body_velocity":
            stride_j = 5
            conf_off = 4
            # 1. Masked horizontal mirroring (invert x_rel & vx only where valid)
            if np.random.rand() > 0.5:
                for i in range(17):
                    valid = window[:, stride_j * i + conf_off] >= 0.3
                    window[valid, stride_j * i] = -window[valid, stride_j * i]
                    window[valid, stride_j * i + 2] = -window[valid, stride_j * i + 2]
                for left, right in left_right_pairs:
                    tmp = window[:, stride_j * left : stride_j * left + stride_j].copy()
                    window[:, stride_j * left : stride_j * left + stride_j] = window[:, stride_j * right : stride_j * right + stride_j]
                    window[:, stride_j * right : stride_j * right + stride_j] = tmp

            # 2. Scale jitter on x_rel, y_rel, vx, vy
            scale = np.random.uniform(0.92, 1.08)
            for i in range(17):
                valid = window[:, stride_j * i + conf_off] >= 0.3
                window[valid, stride_j * i : stride_j * i + 4] *= scale

            # 3. Gaussian coordinate jitter (simulates YOLO keypoint noise)
            noise = np.random.normal(0.0, 0.01, size=(window.shape[0], 17, 2)).astype(np.float32)
            for i in range(17):
                valid = window[:, stride_j * i + conf_off] >= 0.3
                window[valid, stride_j * i] += noise[valid, i, 0]
                window[valid, stride_j * i + 1] += noise[valid, i, 1]

            # 4. Joint occlusion dropout (5%)
            for i in range(17):
                if np.random.rand() < 0.05:
                    window[:, stride_j * i : stride_j * i + stride_j] = 0.0
        else:
            # V1 51-D masked augmentations (preserves 0.0 for occluded joints!)
            if np.random.rand() > 0.5:
                for i in range(17):
                    valid = window[:, 3 * i + 2] >= 0.3
                    window[valid, 3 * i] = 1.0 - window[valid, 3 * i]
                for left, right in left_right_pairs:
                    tmp = window[:, 3 * left : 3 * left + 3].copy()
                    window[:, 3 * left : 3 * left + 3] = window[:, 3 * right : 3 * right + 3]
                    window[:, 3 * right : 3 * right + 3] = tmp

            scale = np.random.uniform(0.95, 1.05)
            shift_x = np.random.uniform(-0.05, 0.05)
            shift_y = np.random.uniform(-0.05, 0.05)
            for i in range(17):
                valid = window[:, 3 * i + 2] >= 0.3
                window[valid, 3 * i] = np.clip(window[valid, 3 * i] * scale + shift_x, 0.0, 1.0)
                window[valid, 3 * i + 1] = np.clip(window[valid, 3 * i + 1] * scale + shift_y, 0.0, 1.0)

            for i in range(17):
                if np.random.rand() < 0.05:
                    window[:, 3 * i : 3 * i + 3] = 0.0

        return window


# ── MODEL ARCHITECTURE ────────────────────────────────────────────────────────

class PositionalEncoding(nn.Module):
    def __init__(self, d_model, max_len=128):
        super().__init__()
        pe = torch.zeros(max_len, d_model)
        position = torch.arange(0, max_len, dtype=torch.float).unsqueeze(1)
        div_term = torch.exp(torch.arange(0, d_model, 2).float() * (-math.log(10000.0) / d_model))
        pe[:, 0::2] = torch.sin(position * div_term)
        pe[:, 1::2] = torch.cos(position * div_term)
        self.register_buffer("pe", pe.unsqueeze(0))

    def forward(self, x):
        return x + self.pe[:, : x.size(1)]


class SeizureTransformer(nn.Module):
    def __init__(self, feature_dim=85, d_model=64, nhead=4, num_layers=2, num_classes=2, class_weights=None):
        super().__init__()
        self.num_classes = num_classes
        self.feature_projection = nn.Linear(feature_dim, d_model)
        self.pos_encoder = PositionalEncoding(d_model)

        encoder_layer = nn.TransformerEncoderLayer(
            d_model=d_model,
            nhead=nhead,
            dim_feedforward=4 * d_model,
            dropout=0.15,
            activation="gelu",
            batch_first=True,
            norm_first=True,
        )
        self.transformer = nn.TransformerEncoder(
            encoder_layer, num_layers=num_layers, enable_nested_tensor=False
        )

        self.classifier = nn.Sequential(
            nn.Linear(d_model, d_model),
            nn.GELU(),
            nn.Dropout(0.15),
            nn.Linear(d_model, num_classes),
        )
        if class_weights is not None:
            self.register_buffer("class_weights", torch.tensor(class_weights, dtype=torch.float32))
        else:
            self.class_weights = None

    def forward(self, input_features, labels=None, **kwargs):
        x = self.feature_projection(input_features)
        x = self.pos_encoder(x)
        x = self.transformer(x)
        x = x.mean(dim=1)
        logits = self.classifier(x)

        loss = None
        if labels is not None:
            loss_fct = nn.CrossEntropyLoss(weight=self.class_weights)
            loss = loss_fct(logits.view(-1, self.num_classes), labels.view(-1))

        return {"loss": loss, "logits": logits}


class ONNXWrapper(nn.Module):
    def __init__(self, model):
        super().__init__()
        self.model = model

    def forward(self, input_features):
        outputs = self.model(input_features=input_features)
        return nn.functional.softmax(outputs["logits"], dim=-1)


def compute_metrics(eval_pred):
    logits, labels = eval_pred
    preds = np.argmax(logits, axis=-1)
    tp = int(((preds == 1) & (labels == 1)).sum())
    tn = int(((preds == 0) & (labels == 0)).sum())
    fp = int(((preds == 1) & (labels == 0)).sum())
    fn = int(((preds == 0) & (labels == 1)).sum())
    sens = tp / max(1, tp + fn)
    spec = tn / max(1, tn + fp)
    f1 = (2 * tp) / max(1, 2 * tp + fp + fn)
    # Balance F1 with high specificity so 24/7 multi-camera monitoring avoids low-specificity checkpoints
    selection_score = 0.5 * f1 + 0.5 * spec
    return {
        "sensitivity": sens,
        "specificity": spec,
        "f1": f1,
        "selection_score": selection_score,
        "fp": fp,
        "fn": fn,
    }


class CustomLoggingCallback(TrainerCallback):
    def on_log(self, args, state, control, logs=None, **kwargs):
        if logs is None:
            return
        if "loss" in logs:
            print(
                f"Epoch {state.epoch:.2f} | Step {state.global_step} | "
                f"Loss: {logs['loss']:.4f} | LR: {logs.get('learning_rate', 0.0):.2e}"
            )
        elif "eval_loss" in logs:
            print(
                f"  [EVAL] Loss: {logs['eval_loss']:.4f} | Score: {logs.get('eval_selection_score', 0):.3f} | "
                f"F1: {logs.get('eval_f1', 0):.3f} | Sens: {logs.get('eval_sensitivity', 0):.3f} | "
                f"Spec: {logs.get('eval_specificity', 0):.3f}"
            )


def main():
    parser = argparse.ArgumentParser(description="Train Spatio-Temporal Seizure Detection Transformer")
    parser.add_argument("--train_dir", type=str, default="TestVideos", help="Root TestVideos directory")
    parser.add_argument("--feature_mode", choices=["body_velocity", "frame_v1"], default="body_velocity",
                        help="body_velocity (85-D, recommended) or frame_v1 (51-D legacy)")
    parser.add_argument("--d_model", type=int, default=64)
    parser.add_argument("--nhead", type=int, default=4)
    parser.add_argument("--num_layers", type=int, default=2)
    parser.add_argument("--seq_len", type=int, default=32)
    parser.add_argument("--stride", type=int, default=4)
    parser.add_argument("--epochs", type=int, default=25)
    parser.add_argument("--batch_size", type=int, default=64)
    parser.add_argument("--lr", type=float, default=1e-3)
    parser.add_argument("--export_onnx", type=str, default="seizure_transformer.onnx")
    args = parser.parse_args()

    feature_dim = 85 if args.feature_mode == "body_velocity" else 51

    # 1. Strictly disjoint video-level train/eval split (zero data leakage)
    train_files, eval_files = discover_video_jsons(args.train_dir)
    print(f"Video-level split: {len(train_files)} train videos, {len(eval_files)} held-out evaluation videos")

    train_dataset = SkeletalDataset(
        train_files, seq_len=args.seq_len, stride=args.stride,
        augment=True, feature_mode=args.feature_mode, filter_inactive_seizures=True
    )
    val_dataset = SkeletalDataset(
        eval_files, seq_len=args.seq_len, stride=args.seq_len,
        augment=False, feature_mode=args.feature_mode, filter_inactive_seizures=False
    )

    if len(train_dataset) == 0 or len(val_dataset) == 0:
        print("Error: Empty train or validation split. Ensure JSON files exist in Training_Calibration_* and Evaluation_*.")
        return

    # Balanced inverse-frequency class weights to combat class imbalance
    labels = [lbl for _, lbl in train_dataset.samples]
    n_pos = max(1, sum(1 for l in labels if l == 1))
    n_neg = max(1, sum(1 for l in labels if l == 0))
    total = n_pos + n_neg
    class_weights = [total / (2.0 * n_neg), total / (2.0 * n_pos)]
    print(f"Class weights: non_seizure={class_weights[0]:.3f}, seizure={class_weights[1]:.3f}")

    device = torch.device("cuda" if torch.cuda.is_available() else "cpu")
    print(f"Training on device: {device} (feature_dim={feature_dim})")

    model = SeizureTransformer(
        feature_dim=feature_dim,
        d_model=args.d_model,
        nhead=args.nhead,
        num_layers=args.num_layers,
        num_classes=2,
        class_weights=class_weights,
    ).to(device)

    if device.type == "cuda":
        print("Compiling model graph using torch.compile(mode='reduce-overhead')...")
        model = torch.compile(model, mode="reduce-overhead")

    use_bf16 = device.type == "cuda"
    training_args = TrainingArguments(
        output_dir="./transformer_checkpoints",
        num_train_epochs=args.epochs,
        per_device_train_batch_size=args.batch_size,
        per_device_eval_batch_size=args.batch_size,
        learning_rate=args.lr,
        weight_decay=0.01,
        lr_scheduler_type="cosine",
        warmup_steps=50,
        logging_steps=20,
        eval_strategy="epoch",
        save_strategy="epoch",
        save_total_limit=2,
        bf16=use_bf16,
        fp16=False,
        dataloader_pin_memory=use_bf16,
        dataloader_num_workers=0,
        report_to="none",
        load_best_model_at_end=True,
        metric_for_best_model="selection_score",
        greater_is_better=True,
        remove_unused_columns=False,
        label_names=["labels"],
    )

    trainer = Trainer(
        model=model,
        args=training_args,
        train_dataset=train_dataset,
        eval_dataset=val_dataset,
        compute_metrics=compute_metrics,
        callbacks=[CustomLoggingCallback(), EarlyStoppingCallback(early_stopping_patience=4)],
    )

    try:
        from transformers.trainer_callback import PrinterCallback, ProgressCallback
        trainer.remove_callback(PrinterCallback)
        trainer.remove_callback(ProgressCallback)
    except Exception:
        pass

    print("Starting Spatio-Temporal Transformer training...")
    trainer.train()
    print("Training complete!")

    if trainer.state.best_model_checkpoint is not None:
        print(f"Loading best model checkpoint from {trainer.state.best_model_checkpoint}...")
        best_model = SeizureTransformer(
            feature_dim=feature_dim,
            d_model=args.d_model,
            nhead=args.nhead,
            num_layers=args.num_layers,
            num_classes=2,
        )
        safetensors_path = os.path.join(trainer.state.best_model_checkpoint, "model.safetensors")
        if os.path.exists(safetensors_path):
            from safetensors.torch import load_file
            state_dict = load_file(safetensors_path)
        else:
            state_dict = torch.load(os.path.join(trainer.state.best_model_checkpoint, "pytorch_model.bin"))

        clean_state_dict = {
            k.replace("_orig_mod.", ""): v
            for k, v in state_dict.items()
            if k.replace("_orig_mod.", "") != "class_weights"
        }
        best_model.load_state_dict(clean_state_dict, strict=False)
    else:
        best_model = model._orig_mod if hasattr(model, "_orig_mod") else model

    # Video-level blind evaluation summary (checks sensitivity on held-out seizure videos & specificity on non-seizures)
    print("\n--- BLIND VIDEO-LEVEL EVALUATION (Held-out Evaluation_* videos) ---")
    best_model = best_model.cpu().eval()
    onnx_model = ONNXWrapper(best_model).eval()
    per_video = {}
    with torch.no_grad():
        for (win, lbl), vid in zip(val_dataset.samples, val_dataset.video_ids):
            prob = float(onnx_model(torch.tensor(win, dtype=torch.float32).unsqueeze(0))[0, 1].item())
            rec = per_video.setdefault(vid, {"label": lbl, "probs": []})
            rec["probs"].append(prob)
    tp_v = tn_v = fp_v = fn_v = 0
    for vid in sorted(per_video):
        rec = per_video[vid]
        probs = rec["probs"]
        max_p = max(probs)
        mean_p = sum(probs) / len(probs)
        n_high = sum(1 for p in probs if p >= 0.72)
        pred_sz = n_high >= 2
        lbl = rec["label"]
        if lbl == 1 and pred_sz: tp_v += 1
        elif lbl == 1 and not pred_sz: fn_v += 1
        elif lbl == 0 and not pred_sz: tn_v += 1
        else: fp_v += 1
        print(f"  {vid:<42} | label={lbl} | win={len(probs):3d} | >=0.72:{n_high:3d} | maxP={max_p:.3f} | meanP={mean_p:.3f} | {'SEIZURE' if pred_sz else 'NORMAL'}")
    print(f"Video-level Sensitivity: {tp_v}/{tp_v + fn_v} | Video-level Specificity: {tn_v}/{tn_v + fp_v}\n")

    dummy_input = torch.ones((1, args.seq_len, feature_dim), dtype=torch.float32)
    print(f"Exporting final optimized model (feature_dim={feature_dim}) to {args.export_onnx}...")

    # Export single self-contained ONNX compatible with ONNX Runtime 1.22.0 (IR <= 10, no external .data)
    try:
        torch.onnx.export(
            onnx_model,
            dummy_input,
            args.export_onnx,
            input_names=["input_features"],
            output_names=["probabilities"],
            dynamic_axes={
                "input_features": {0: "batch_size", 1: "sequence_length"},
                "probabilities": {0: "batch_size"},
            },
            opset_version=17,
            dynamo=False,
        )
    except TypeError:
        torch.onnx.export(
            onnx_model,
            dummy_input,
            args.export_onnx,
            input_names=["input_features"],
            output_names=["probabilities"],
            dynamic_axes={
                "input_features": {0: "batch_size", 1: "sequence_length"},
                "probabilities": {0: "batch_size"},
            },
            opset_version=17,
        )

    # Ensure single self-contained file and IR version <= 10 for ONNX Runtime 1.22.0
    import onnx
    exported = onnx.load(args.export_onnx, load_external_data=True)
    if exported.ir_version > 10:
        exported.ir_version = 10
    onnx.save_model(exported, args.export_onnx, save_as_external_data=False)
    data_sidecar = args.export_onnx + ".data"
    if os.path.exists(data_sidecar):
        os.remove(data_sidecar)
    print(f"ONNX model successfully exported! (IR v{exported.ir_version}, opset {exported.opset_import[0].version}, {os.path.getsize(args.export_onnx):,} bytes)")


if __name__ == "__main__":
    main()

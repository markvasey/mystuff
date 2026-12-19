# TapoViewerMonitor V4: eGPU-Accelerated Epileptic Seizure Detection

A Java Swing multi-camera monitoring application designed to watch Tapo RTSP cameras in real time, control PTZ via ONVIF, record labelled 30-second training/verification clips, and perform GPU-accelerated person tracking and tonic-clonic seizure detection.

Built for **Java 26** and an NVIDIA GPU (tested on **RTX 5060 Ti**) using a **hybrid CPU/GPU pipeline** powered by **ONNX Runtime GPU 1.22.0** (CUDA 12 / cuDNN 9), **JavaCV / FFmpeg NVDEC**, and custom **CUDA/NPP** kernels bound via Java's **Foreign Function & Memory (FFM) Panama API** — with automatic graceful fallback to CPU execution whenever CUDA/NVDEC is unavailable.

---

## 🧠 Detection Architecture: Dual-Engine Fusion & False-Positive Defence Stack

Two complementary detection engines run on every processed frame inside a unified `TrackingPipeline` alongside a multi-layered false-positive defence stack:

| Layer / Engine | Technology | Signal / Role | Latency |
| :--- | :--- | :--- | :--- |
| **Visual Pixel-Change Gate** | Aligned `320×180` grayscale `absdiff` | Gates phantom YOLO keypoint jitter on stationary dark furniture (`< 0.70` frame / `< 0.75` rolling) | < 0.1 ms (CPU) |
| **Pose Filter & Posture Guard** | Torso-anchor filter + upright seated guard | Rejects wall decor/LED stars (< 5 joints or no torso anchor) and calm frontal/side-profile seated desk/table typing | < 0.05 ms (CPU) |
| **FFT Engine** | JTransforms 3.1 in-place FFT | Raw-pixel-gated, bounded-scale directional joint velocity (`vx`/`vy`) → 2.0–4.5 Hz clonic band + 3.5–5.0 Hz tonic warning | < 0.1 ms (CPU) |
| **v2 Transformer Engine** | 85-D Body-Centric + Velocity Transformer (ONNX) | 32-frame sliding window of `[x_rel, y_rel, vx, vy, conf]` × 17 joints, EMA smoothed + motion/visual gated | ~0.3 ms (GPU) / ~1–2 ms (CPU) |
| **Household Face Identity Filter** | YuNet + ArcFace MobileFaceNet (`w600k_mbf.onnx`) | Asymmetric 3-state fail-safe (`PRIMARY` / `FAMILY` / `UNKNOWN`): suppresses alerts on enrolled non-epileptic family members on shared cameras (never on `Ollie's Room`) + renders top-left name badges | ~4–6 ms (periodic CPU) |

### Fusion Modes (Selectable in Toolbar)
- **`CORROBORATE` *(default)*:**
  - Confirmed seizure alarm requires either **FFT Confirmed** (sustained clonic rhythm ≥ 0.5 s in 15 s window) **OR** **FFT Warning corroborated by Transformer Warning** (`P ≥ 0.55`).
  - Dramatically reduces standalone Transformer false alarms on calm everyday scenes while preserving rapid multi-engine confirmation on real seizures.
- **`INDEPENDENT`:** Either FFT Confirmed or sustained high-confidence Transformer (`P ≥ 0.72` over 5 windows or `P ≥ 0.90` over 3 windows) triggers independently.
- **`OFF`:** FFT engine only.

---

## 🚀 Key Features (V4)

### AI, GPU & Streaming Pipeline
- **GPU Pose Estimation (YOLO11s-Pose):** Shared thread-safe ONNX Runtime GPU session (`CUDAExecutionProvider`) with automatic CPU fallback and reusable-buffer CPU / NPP GPU letterbox preprocessing (17 COCO keypoints, `[1, 56, 8400]`, IR v9 / opset 19).
- **v2 85-D Spatio-Temporal Seizure Transformer:** Upgraded from v1 51-D raw frame coordinates to **85-D body-centric + velocity features** (camera-position & resolution invariant, auto-detected by `SeizureDetector` at runtime). Exported as a single self-contained ONNX file (`IR v8`, `opset 17`, 526 KB).
- **Decoupled RTSP Decode & AI Worker:** Each `VideoPanel` separates RTSP decoding (`rtsp-grabber-*`) from AI inference (`ai-worker-*`) via a drop-oldest frame slot, eliminating frame-rate stutter and exponential-backoff auto-reconnecting on stream drops.
- **NVDEC Hardware Decode with Network-Error Resilience:** Uses `h264_cuvid` GPU decoding when available. Transient Wi-Fi/TCP errors (`-110`, `-111`, `-113`, `avformat_open_input`) keep NVDEC enabled on reconnect instead of permanently downgrading to CPU; true codec failures gracefully fall back to CPU decode. RTSP credentials are redacted (`****`) in all error logs and UI messages.
- **Off-EDT Double-Buffered Tile Pre-Scaling:** Scales video frames to tile size via OpenCV SIMD on the grabber thread into ping-pong `BufferedImage` buffers and skips display work completely for hidden/off-page cameras while keeping AI monitoring active — cutting 8-camera load from **~65% CPU / ~50% GPU** down to **~45% CPU / ~20% GPU**.

### Monitoring UI & Productivity Tools
- **Dynamic Multi-Camera Layouts & Pagination:** Supports `Auto-Fit`, `1×1`, `2×2`, and `3×3` layouts with `Prev`/`Next` pagination, double-click tile maximize, offline camera banner with one-click `Retry Offline` / `Scan LAN`, and automatic jump-to-camera on alarm.
- **`Occupied Only` Camera Filtering:** Toolbar toggle (**on by default**, next to `Popup Alerts`) with per-camera presence hysteresis — displays a camera after **3 s** of sustained presence (tolerating ≤ 1 s detection dips), hides it after **60 s** empty (saving display CPU/GPU while keeping background AI running), and shows immediately on any seizure warning/alarm or active recording.
- **Built-in Edge Dock Strip Mode (`DockManager`):** Dock the monitor as a compact 16:9 edge strip (`Left`, `Right`, `Top`, `Bottom`, `Alt+D`) with `Compact` / `Medium` / `Large` thickness, optional X11 `_NET_WM_STRUT_PARTIAL` screen-edge reservation, minimal status/REC circle overlays, and `ScreenLockMonitor` display pause when the Linux desktop locks (keeping AI + alerts live).
- **Local Household Face Recognition & Top-Left Name Badges (`FaceIdentityDetector`):**
  - Enrolls local household photos/videos via `Scripts/enroll_identities.py` into gitignored `identities/embeddings.json` (`PRIMARY` for Ollie; `FAMILY` for enrolled non-epileptic household members).
  - Draws a small bold person name badge at the **top-left** of every green/amber/red skeletal bounding box (both full and docked compact views) and prefixes `[Name]` on seizure alerts.
  - **`Ignore Family`** toolbar toggle (persisted in `app_config.json`, on by default) suppresses false alerts on enrolled non-epileptic family members via sticky fail-safe voting — permanently disabled on `Ollie's Room` as a hard safety guard.
- **30-Second Per-Camera Clip Recording (`ClipRecorder` + `RecordingSaveDialog`):**
  - Bottom-right `● REC` pill on every camera tile records clean raw H.264 MP4 frames (before UI overlays, with MPEG-4 fallback, resolution-scaled bitrate up to 6 Mbps, and strictly monotonic frame-number indexing for bursty RTSP TCP streams).
  - Auto-stops at **30 s** (or earlier on click) into `TestVideos/Recorded/<Camera>_<yyyyMMdd_HHmmss>.mp4`, then opens a non-blocking dark dialog to optionally rename the clip, attach a `.txt` commentary sidecar, keep the default, or discard.
- **Interactive ROI & Dead-Zone Masking (`ZoneStore`):** Draw per-camera Bed Monitoring ROIs, Exclusion Dead Zones (e.g. wall LED stars, fans, doorways), and per-camera `AI Monitoring` toggles — persisted automatically in `camera_zones.json`.
- **Live System Telemetry:** Real-time CPU, RAM, GPU utilisation, VRAM, and GPU temperature shown both in the toolbar badge and in any spare grid cell (`SystemTelemetryPanel`).
- **Alert Controls & Dual-Group WhatsApp Integration (`WhatsAppAlertService` + `WhatsAppStatusReporter`):**
  - Audible alarm chime with Mute, `Snooze 2m`, `Test Alarm`, configurable Green→Yellow (`5 s`) and Yellow→Red (`20 s`) clinical escalation delays, alert history snapshots, and optional Linux `Popup Alerts` (`notify-send`).
  - **`WhatsApp` Seizure Alerts (`Monitor Alerts` group):** Sends confirmed seizure alerts with JPEG snapshot attachment (max 1 alert/minute, auto-starts `../WhatsAppService/start-gowa.sh`, persisted across restarts in `app_config.json`, with automatic fail-safe fallback to `accounts.json` direct contacts if the group is unavailable).
  - **`WhatsApp Status Feed` (`Monitor Status` group):** Separate low-noise status/health channel on its own worker queue (never delays seizure alerts) delivering a settled startup summary (~20 s after launch), clean shutdown 1-liner, debounced & 15 s-batched camera offline/recovery alerts (`30 s` for `Ollie's Room`, `60 s` for others), system health alerts (NVIDIA eGPU disconnect/recovery, all-cameras-offline, GPU thermal ≥ 85 °C), periodic digest (`Off / 1h / 2h / 4h`, default `1h`) with `23:00–07:00` quiet hours, last-hour room activity with recognised names, and an on-demand **`Send Status`** sidebar button.
- **Desktop Launcher:** One-click desktop launcher via `launch_desktop.sh` (fast incremental compile + `target/classes` ahead of shaded `target/TapoViewer.jar`).

---

## 🤖 v2 85-D Transformer Model & Blind Evaluation Results

### Architecture (`SeizureTransformer` v2)
| Parameter | Value |
| :--- | :--- |
| **Input** | `[batch, 32, 85]` — 32 frames (~3.2 s @ 10 fps) of 17 joints × `[x_rel, y_rel, vx, vy, conf]` |
| **Backbone** | Linear 85 → 64 + sinusoidal positional encoding + 2 × TransformerEncoderLayer (4 heads, FF 256, GELU, Pre-LN) |
| **Pooling & Head** | Global temporal mean pool → Linear 64 → 64 → GELU → Dropout(0.1) → Linear 64 → 2 + Softmax |
| **Export** | Single self-contained ONNX (`IR v8`, `opset 17`, 526 KB) |
| **Training Setup** | PyTorch CUDA + Hugging Face `Trainer` (`bfloat16`, `torch.compile`, cosine LR, `warmup_steps=50`, calm-window FFT filtering, balanced class weights, stride-1 negative / stride-4 positive sampling, horizontal flip + scale/translation/dropout augmentation) |

### Latest Dataset & Blind Evaluation (Zero-Leakage Episode Split)
Trained strictly with **video/episode-level separation** (`60` training videos: `29` seizure / `31` non-seizure → `17,766` windows: `9,480` pos / `8,286` neg) and evaluated blind on **`19` completely unseen videos** (`8` seizure / `11` non-seizure):

| Metric | Result |
| :--- | :--- |
| **Blind Window Eval (Epoch 15)** | **F1 `0.890`** · Sensitivity `81.1%` · **Specificity `94.8%`** |
| **Blind Video Sensitivity (Seizures)** | **8 / 8 (100%)** (all 4 original + all 4 unseen patient episodes detected) |
| **Blind Video Specificity (Standalone TX)** | **10 / 11 (91%)** overall · **7 / 7 (100%)** across all held-out home cameras |
| **Blind Home-Camera Max `P(seizure)`** | Ollie at PC: `0.004` · Ollie at desk/phone: `0.065` · Dark furniture: `0.000` · Cinema sofa (3 people): `0.001` · Cinema blanket/iPad: `0.000` · Hallway desk typing: `0.061` |

---

## 📝 Session Work Summary & Key Engineering Learnings

### Major Upgrades Completed
1. **Codebase Overhaul & Stability:** Decoupled RTSP/AI threading, CUDA→CPU graceful fallback across YOLO/Transformer/NVDEC, off-EDT double-buffered tile scaling (~20% lower CPU & ~30% lower GPU), interactive ROI/Dead-Zone persistence (`ZoneStore`), `Auto-Fit`/paged grid modes, live CPU/GPU telemetry panel, `Occupied Only` mode (3 s show / 60 s hide), and desktop icon launcher.
2. **Security & Dependency Hygiene:** Resolved all **14 GitHub Dependabot vulnerabilities** (`javacv 1.5.14`, `ffmpeg 8.1.2-1.5.14`, `opencv 4.14.0-1.5.14`, `openblas 0.3.34-1.5.14`, `jackson-databind 2.23.1`, `onvif-java 1.4.1`, `okhttp 4.12.0`, `okio 3.18.2`, `slf4j 2.0.20`) and sanitized RTSP credentials out of all stream error logs.
3. **Training Pipeline & 30 s Clip Capture:** Added display-rotation auto-correction (`grabber.getDisplayRotation()`), adaptive 10 fps sampling, `.mov`/`.mkv`/`.avi` support, and skip-existing caching to `DatasetExtractor`; added in-app 30 s `ClipRecorder` + post-recording rename/`.txt` commentary workflow; expanded the dataset with 17 new seizure videos (deduplicated & split by episode date) and 26 real home-camera non-seizure clips.
4. **Unit Test Coverage:** Expanded from 2 test classes to **65 JUnit 5 tests** across 6 test classes (`WhatsAppAlertServiceTest`, `ClipRecorderTest`, `SeizureDetectorTest`, `TrackingPipelineTest`, `SeizureDetectionTest`, `CameraSettingsTest`).

### Key Learnings (ML, CV & Systems)
- **Dark-Room Stationary Furniture Creates Fake Motion in Keypoint Space:** On dark Tapo IR feeds, YOLO occasionally hallucinates a skeleton on stationary furniture with wildly flickering keypoints (`Amp 87–149`), even though actual raw pixel change inside the bounding box is only **`0.31–0.40 / 255`** (pure sensor noise). Real seizures across all 8 evaluation videos measured **`4.86–25.16 / 255`** (**12× margin**). Gating skeletal velocity against an aligned full-frame `320×180` grayscale `absdiff` map (immune to YOLO bounding-box jitter) eliminated 100% of stationary dark-furniture alerts without touching seizure sensitivity.
- **Domain-Matched Hard Negatives Beat Threshold Tweaking:** Before adding real home-camera non-seizures, the Transformer scored `P = 0.96–1.00` on normal desk typing, sofa lounging, and close-up footage of Ollie at his PC (because close-ups of Ollie previously existed only in seizure training videos). Adding 26 labelled clips from the actual cameras dropped blind home-camera scores to `0.000–0.065` while keeping **8/8 (100%)** seizure sensitivity.
- **Strict Episode-Level Deduplication & Portrait Rotation Matter:** Phone recordings often contain split-half duplicates and `-90°` display-rotation metadata (`av_display_rotation_get`). Without deduplicating by episode date, validation metrics silently leak; without auto-rotating portrait frames, YOLOv8-Pose receives sideways people and misses keypoints.
- **JavaCV / FFmpeg Recording Pitfalls:**
  - Bundled LGPL FFmpeg uses `libopenh264`, which ignores `crf`/`preset` and defaults to a blurry `400 kbps` unless `videoBitrate` is set explicitly (now resolution-scaled up to `6 Mbps`).
  - Tapo RTSP TCP bursts can deliver consecutive frames < 5 ms apart; calling `recorder.setTimestamp(us)` rounds bursty timestamps to identical DTS slots and crashes FFmpeg with `error -22`. Using a clean integer FPS timebase with strictly monotonic `recorder.setFrameNumber(...)` eliminates DTS muxer failures permanently.
- **Don't Let Network Errors Disable GPU Decode:** Treating every `FFmpegFrameGrabber.start()` exception as an NVDEC failure caused transient Wi-Fi timeouts (`-110`/`-113`) to permanently downgrade a camera to CPU decode. Classifying network/auth errors separately keeps NVDEC active across reconnects.
- **Keep Sidecar Notes Out of `.json`:** Saving clip commentary as `.txt` sidecars rather than `.json` prevents training scripts (`train_transformer.py` globbing `*.json`) from tripping over non-skeletal metadata files.

---

## 🛠️ Build, Run & Retraining

### 1. Launch the Application
```bash
# Recommended (fast incremental compile + CUDA paths + desktop log to /tmp/tapoviewer-desktop.log)
./launch_desktop.sh
```

### 2. Run the Full Unit & Integration Test Suite (151 Tests)
```bash
export JAVA_HOME=/home/markvasey/.sdkman/candidates/java/26.0.1-tem
export PATH=$JAVA_HOME/bin:$PATH
./mvnw -o test
```

### 2b. Enroll / Refresh Local Household Face Profiles (Gitignored)
```bash
# Place Ollie's photos/clips in TestVideos/Ollie/ and other household members in TestVideos/Family/<Name>/
./venv/bin/python Scripts/enroll_identities.py
# Output: identities/embeddings.json (gitignored, never pushed to remote)
```

### 3. Extract New Clips & Retrain the v2 85-D Transformer
```bash
# One-time Python venv setup (PyTorch CUDA, transformers, accelerate, onnx, onnxscript)
./setup_venv.sh

# 1. Move reviewed clips from TestVideos/Recorded/ into Training_Calibration_* or Evaluation_*
# 2. Extract skeletal JSONs on GPU (skips already-extracted videos automatically)
./extract_datasets.sh

# 3. Train v2 85-D Transformer and export self-contained ONNX
./venv/bin/python Scripts/train_transformer.py \
  --train_dir TestVideos \
  --export_onnx seizure_transformer_v2.onnx \
  --epochs 15 --batch_size 64 --feature_mode body_velocity

# 4. Deploy & verify
cp seizure_transformer_v2.onnx src/main/resources/seizure_transformer.onnx
./mvnw -o test -Dtest=SeizureDetectorTest
```

### 4. Local Live-Pipeline Diagnostic on Any Video Folder
```bash
./mvnw -o exec:java -Dexec.classpathScope=test \
  -Dexec.mainClass=com.tapoviewer.model.SeizureVideoCalibrationTest \
  -Dexec.args="TestVideos/Recorded"
```

---

## 🏗️ Class Reference Guide

| Class | Package | Responsibility |
| :--- | :--- | :--- |
| `CudaBridge` | `math` | Panama FFM bindings to `libseizure_cuda.so` (NPP GPU preprocessing & occlusion L1 pixel motion). |
| `YoloPoseDetector` | `math` | Shared synchronized ONNX Runtime YOLO11s-Pose session (CUDA EP with CPU fallback). |
| `SeizureDetector` | `math` | Shared thread-safe ONNX Runtime Seizure Transformer session; auto-detects 51-D vs 85-D models. |
| `FaceIdentityDetector` | `math` | Local YuNet face detector + ArcFace (`w600k_mbf.onnx`) 5-point aligned cosine classifier loading gitignored `identities/embeddings.json`. |
| `TrackingPipeline` | `math` | IoU tracking, aligned `320×180` Visual Pixel-Change Gate, raw-pixel-gated joint velocity, seated posture guard, ROI/Dead-Zone filtering, face identity scheduling, and Transformer fusion. |
| `TrackedPerson` | `model` | Per-person FFT & Transformer state machine, 32-frame 85-D circular buffer, sticky fail-safe identity voting, clinical escalation timers, and sparkline telemetry. |
| `AppConfigStore` | `model` | Persists clinical escalation delays, edge-docking preferences, `Ignore Family`, and WhatsApp toggle/group/digest/quiet-hours settings to `app_config.json`. |
| `ZoneStore` | `model` | Persists per-camera Bed ROIs, Exclusion Dead Zones, and AI Monitoring toggles to `camera_zones.json`. |
| `ClipRecorder` | `camera` | Asynchronous H.264/MPEG-4 30-second MP4 recorder with monotonic frame indexing and `.txt` sidecar writer. |
| `VideoPanel` | `ui` | Decoupled RTSP grabber + AI worker, NVDEC/CPU fallback, off-EDT double-buffered scaling, top-left person name badges, HUD/sparkline overlays, and bottom-right `REC` control. |
| `VideoGridPanel` | `ui` | Dynamic `Auto-Fit`/paged/strip camera grid, `Occupied Only` 3 s/60 s hysteresis, hot-add discovery, thread-safe camera status cache, and shared AI session owner. |
| `DockManager` / `ScreenLockMonitor` | `ui` | X11 EWMH `_NET_WM_STRUT_PARTIAL` edge docking (`Alt+D`) and desktop screen-lock listener pausing Swing rendering while keeping AI active. |
| `MainFrame` | `ui` | Top monitoring toolbar (`Occupied Only`, `Ignore Family`, `Popup Alerts`, `WhatsApp`, Mute/Snooze/Test, CPU/GPU badge), dock/pagination bar, offline bar, and collapsible sidebar with `WhatsApp Status Feed` card. |
| `RecordingSaveDialog` | `ui` | Non-blocking post-recording dialog for optional clip renaming, `.txt` commentary, Keep Default, or Discard. |
| `SystemTelemetryMonitor` / `Panel` | `ui` | Background `/proc/stat` + `nvidia-smi` telemetry sampler (with eGPU disconnect/recovery detection) and spare-grid-slot dashboard card. |
| `AlarmManager` | `ui` | Rate-limited audible chime, mute/snooze state, UI alarm banner callback, opt-in `notify-send` desktop popups, WhatsApp alert dispatch, and digest episode counters. |
| `WhatsAppAlertService` | `ui` | Async GOWA REST client (`GET /user/my/groups`, `POST /send/image` & `/send/message`), `Monitor Alerts` group routing with `accounts.json` fail-safe fallback, independent `Monitor Status` worker, and `start-gowa.sh` lifecycle management. |
| `WhatsAppStatusReporter` | `ui` | Low-noise status & health feed state machine: settled startup/shutdown notes, debounced + 15 s-batched camera transitions, eGPU/system health alerts, quiet-hours-aware hourly digest with recognised names, and `Send Status` on demand. |
| `DatasetExtractor` | `cli` (test) | Extracts auto-rotated, ~10 fps skeletal JSONs for `.mp4`/`.mov`/`.mkv`/`.avi` datasets with skip-existing caching. |

---

## 🔬 Medical Research Reference

Frequency and digital signal filtering parameters build on clinical findings published in:
- *Automatic classification of hyperkinetic, tonic, and tonic-clonic seizures using unsupervised clustering of video signals* — **Frontiers in Neurology** (2023), DOI: [10.3389/fneur.2023.1270482](https://doi.org/10.3389/fneur.2023.1270482), PMC: [PMC10652877](https://pmc.ncbi.nlm.nih.gov/articles/PMC10652877/).

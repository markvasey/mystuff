package com.tapoviewer.ui;

import com.tapoviewer.math.FaceIdentityDetector;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * Lightweight status &amp; health "Twitter feed" reporter for WhatsApp (Issue #16).
 *
 * <p>Sends low-noise, reassuring updates to the dedicated {@code Monitor Status} WhatsApp group
 * (completely separate from urgent seizure alerts sent to {@code Monitor Alerts}):
 * <ul>
 *   <li><b>Lifecycle:</b> single settled startup summary (~20 s after launch) + graceful shutdown 1-liner.</li>
 *   <li><b>Debounced &amp; batched camera transitions:</b> offline after 30 s (Ollie's Room) / 60 s (other cameras),
 *       paired recovery only if an offline alert was sent, coalesced over a 15 s burst window.</li>
 *   <li><b>System health alerts:</b> NVIDIA eGPU disconnect/recovery, all-cameras-offline, and GPU thermal warning
 *       (always break through quiet hours).</li>
 *   <li><b>Periodic heartbeat digest:</b> configurable interval (Off / 1h / 2h / 4h) with quiet hours (23:00–07:00),
 *       summarising camera status, last-hour room activity with recognised names, 1h alert/suppression counts,
 *       and CPU/GPU/CUDA telemetry.</li>
 * </ul>
 */
public class WhatsAppStatusReporter {
    private static final Logger logger = LoggerFactory.getLogger(WhatsAppStatusReporter.class);
    private static final DateTimeFormatter HHMM = DateTimeFormatter.ofPattern("HH:mm");

    public static final long DEFAULT_STARTUP_SETTLE_MS = 20_000L;
    public static final long DEFAULT_PRIMARY_OFFLINE_DEBOUNCE_MS = 30_000L;
    public static final long DEFAULT_CAMERA_OFFLINE_DEBOUNCE_MS = 60_000L;
    public static final long DEFAULT_BURST_BATCH_WINDOW_MS = 15_000L;
    public static final long DEFAULT_HEALTH_DEBOUNCE_MS = 60_000L;
    public static final long DEFAULT_ACTIVITY_WINDOW_MS = 60 * 60_000L;
    public static final long SUPPRESSION_DEDUP_WINDOW_MS = 30_000L;
    public static final long SEIZURE_EPISODE_DEDUP_WINDOW_MS = 60_000L;
    public static final double GPU_THERMAL_WARN_C = 85.0;
    public static final double GPU_THERMAL_RECOVER_C = 78.0;
    public static final int QUIET_START_HOUR = 23;
    public static final int QUIET_END_HOUR = 7;

    public record CameraStatus(
            String name,
            boolean online,
            String offlineReason,
            boolean personPresent,
            Set<String> recognizedNames
    ) {
        public CameraStatus(String name, boolean online, String offlineReason,
                            boolean personPresent, Set<String> recognizedNames) {
            this.name = (name != null) ? name : "Camera";
            this.online = online;
            this.offlineReason = (offlineReason != null) ? offlineReason : "";
            this.personPresent = personPresent;
            this.recognizedNames = (recognizedNames != null && !recognizedNames.isEmpty())
                    ? Collections.unmodifiableSet(new LinkedHashSet<>(recognizedNames))
                    : Set.of();
        }
    }

    public record MonitorSnapshot(
            Map<String, CameraStatus> cameras,
            SystemTelemetryMonitor.Snapshot telemetry,
            String aiSummary,
            boolean suppressFamilyAlerts
    ) {
        public MonitorSnapshot(Map<String, CameraStatus> cameras,
                               SystemTelemetryMonitor.Snapshot telemetry,
                               String aiSummary,
                               boolean suppressFamilyAlerts) {
            this.cameras = (cameras != null) ? Collections.unmodifiableMap(new LinkedHashMap<>(cameras)) : Map.of();
            this.telemetry = telemetry;
            this.aiSummary = (aiSummary != null) ? aiSummary : "";
            this.suppressFamilyAlerts = suppressFamilyAlerts;
        }
    }

    private final Supplier<Boolean> enabledSupplier;
    private final Consumer<String> asyncSender;
    private final AsyncCallbackSender asyncCallbackSender;
    private final SyncSender syncSender;
    private final Supplier<MonitorSnapshot> snapshotSupplier;
    private final LongSupplier clockMs;
    private final Supplier<LocalTime> localTimeSupplier;

    private final long startupSettleMs;
    private final long primaryOfflineDebounceMs;
    private final long cameraOfflineDebounceMs;
    private final long burstBatchWindowMs;
    private final long healthDebounceMs;
    private final long activityWindowMs;

    @FunctionalInterface
    public interface SyncSender {
        boolean sendSync(String message, long timeoutMs);
    }

    @FunctionalInterface
    public interface AsyncCallbackSender {
        boolean submit(String message, Consumer<Boolean> deliveryCallback);
    }

    private volatile int heartbeatIntervalMinutes = 60;
    private volatile boolean quietHoursEnabled = true;

    private final long startedAtMs;
    private long firstCamerasObservedMs = -1L;
    private boolean startupSummarySent = false;
    private long lastHeartbeatSentMs = -1L;

    // Per-camera transition state
    private final Map<String, Long> cameraOfflineSinceMs = new LinkedHashMap<>();
    private final Set<String> cameraAlertedOffline = new LinkedHashSet<>();
    private final Map<String, String> pendingOfflineBatch = new LinkedHashMap<>();
    private final Set<String> pendingRecoveryBatch = new LinkedHashSet<>();
    private long batchWindowStartMs = -1L;

    // System health state
    private boolean everSawGpu = false;
    private long gpuUnavailableSinceMs = -1L;
    private boolean gpuLostAlerted = false;
    private long allOfflineSinceMs = -1L;
    private boolean allOfflineAlerted = false;
    private long gpuHighTempSinceMs = -1L;
    private boolean gpuHighTempAlerted = false;
    private String lastKnownGpuName = "NVIDIA GPU";

    // Rolling 1-hour activity & alert counters
    private final Map<String, Long> lastCameraActivityMs = new LinkedHashMap<>();
    private final Map<String, Map<String, Long>> lastCameraIdentityMs = new LinkedHashMap<>();
    private final Deque<Long> seizureAlertTimestamps = new ConcurrentLinkedDeque<>();
    private final Deque<Long> familySuppressedTimestamps = new ConcurrentLinkedDeque<>();
    private final Map<String, Long> lastSuppressedKeyMs = new ConcurrentHashMap<>();
    private final Map<String, Long> lastSeizureByCameraMs = new ConcurrentHashMap<>();

    private ScheduledExecutorService scheduler;

    public WhatsAppStatusReporter(WhatsAppAlertService whatsAppService,
                                  Supplier<MonitorSnapshot> snapshotSupplier) {
        this(
                whatsAppService::isStatusFeedActive,
                whatsAppService::submitStatusMessage,
                whatsAppService::submitStatusMessage,
                whatsAppService::sendStatusMessageSync,
                snapshotSupplier,
                System::currentTimeMillis,
                LocalTime::now,
                DEFAULT_STARTUP_SETTLE_MS,
                DEFAULT_PRIMARY_OFFLINE_DEBOUNCE_MS,
                DEFAULT_CAMERA_OFFLINE_DEBOUNCE_MS,
                DEFAULT_BURST_BATCH_WINDOW_MS,
                DEFAULT_HEALTH_DEBOUNCE_MS,
                DEFAULT_ACTIVITY_WINDOW_MS
        );
    }

    WhatsAppStatusReporter(Supplier<Boolean> enabledSupplier,
                           Consumer<String> asyncSender,
                           SyncSender syncSender,
                           Supplier<MonitorSnapshot> snapshotSupplier,
                           LongSupplier clockMs,
                           Supplier<LocalTime> localTimeSupplier,
                           long startupSettleMs,
                           long primaryOfflineDebounceMs,
                           long cameraOfflineDebounceMs,
                           long burstBatchWindowMs,
                           long healthDebounceMs,
                           long activityWindowMs) {
        this(enabledSupplier, asyncSender,
                (msg, cb) -> {
                    asyncSender.accept(msg);
                    if (cb != null) cb.accept(true);
                    return true;
                },
                syncSender, snapshotSupplier, clockMs, localTimeSupplier,
                startupSettleMs, primaryOfflineDebounceMs, cameraOfflineDebounceMs,
                burstBatchWindowMs, healthDebounceMs, activityWindowMs);
    }

    WhatsAppStatusReporter(Supplier<Boolean> enabledSupplier,
                           Consumer<String> asyncSender,
                           AsyncCallbackSender asyncCallbackSender,
                           SyncSender syncSender,
                           Supplier<MonitorSnapshot> snapshotSupplier,
                           LongSupplier clockMs,
                           Supplier<LocalTime> localTimeSupplier,
                           long startupSettleMs,
                           long primaryOfflineDebounceMs,
                           long cameraOfflineDebounceMs,
                           long burstBatchWindowMs,
                           long healthDebounceMs,
                           long activityWindowMs) {
        this.enabledSupplier = enabledSupplier;
        this.asyncSender = asyncSender;
        this.asyncCallbackSender = asyncCallbackSender;
        this.syncSender = syncSender;
        this.snapshotSupplier = snapshotSupplier;
        this.clockMs = clockMs;
        this.localTimeSupplier = localTimeSupplier;
        this.startupSettleMs = Math.max(0L, startupSettleMs);
        this.primaryOfflineDebounceMs = Math.max(0L, primaryOfflineDebounceMs);
        this.cameraOfflineDebounceMs = Math.max(0L, cameraOfflineDebounceMs);
        this.burstBatchWindowMs = Math.max(0L, burstBatchWindowMs);
        this.healthDebounceMs = Math.max(0L, healthDebounceMs);
        this.activityWindowMs = Math.max(1000L, activityWindowMs);
        this.startedAtMs = clockMs.getAsLong();
    }

    public synchronized void start() {
        if (scheduler != null && !scheduler.isShutdown()) return;
        scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "whatsapp-status-reporter");
            t.setDaemon(true);
            return t;
        });
        scheduler.scheduleWithFixedDelay(this::tickSafe, 5, 5, TimeUnit.SECONDS);
    }

    public void setHeartbeatIntervalMinutes(int minutes) {
        this.heartbeatIntervalMinutes = Math.max(0, minutes);
    }

    public int getHeartbeatIntervalMinutes() {
        return heartbeatIntervalMinutes;
    }

    public void setQuietHoursEnabled(boolean enabled) {
        this.quietHoursEnabled = enabled;
    }

    public boolean isQuietHoursEnabled() {
        return quietHoursEnabled;
    }

    /**
     * Records a confirmed seizure alert for the last-hour digest count. Called on every confirmed
     * frame, so episodes are deduplicated per camera (a new episode needs 60 s of no alerts).
     */
    public void recordSeizureAlert(String cameraName) {
        long nowMs = clockMs.getAsLong();
        String key = (cameraName != null) ? cameraName : "";
        Long prev = lastSeizureByCameraMs.put(key, nowMs);
        if (prev != null && (nowMs - prev) < SEIZURE_EPISODE_DEDUP_WINDOW_MS) {
            return;
        }
        seizureAlertTimestamps.addLast(nowMs);
        pruneDeque(seizureAlertTimestamps, nowMs - activityWindowMs);
    }

    /** Records a family-suppressed seizure episode (deduplicated per camera+person over 30 s). */
    public void recordFamilySuppressed(String cameraName, String personName) {
        long nowMs = clockMs.getAsLong();
        String key = (cameraName != null ? cameraName : "") + "|" + (personName != null ? personName : "");
        Long prev = lastSuppressedKeyMs.put(key, nowMs);
        if (prev != null && (nowMs - prev) < SUPPRESSION_DEDUP_WINDOW_MS) {
            // Same continuous suppressed episode (refreshed within 30 s) — don't double count
            return;
        }
        familySuppressedTimestamps.addLast(nowMs);
        pruneDeque(familySuppressedTimestamps, nowMs - activityWindowMs);
    }

    /**
     * Immediately sends a compact health/activity digest to {@code Monitor Status},
     * bypassing quiet hours and the periodic interval timer.
     */
    public synchronized boolean sendStatusNow() {
        return sendStatusNowAsync(null);
    }

    /**
     * Immediately sends a compact health/activity digest to {@code Monitor Status},
     * invoking {@code deliveryCallback} with the actual GOWA HTTP delivery result.
     */
    public synchronized boolean sendStatusNowAsync(Consumer<Boolean> deliveryCallback) {
        if (!Boolean.TRUE.equals(enabledSupplier.get())) {
            if (deliveryCallback != null) deliveryCallback.accept(false);
            return false;
        }
        MonitorSnapshot snap = snapshotSupplier.get();
        if (snap == null) {
            if (deliveryCallback != null) deliveryCallback.accept(false);
            return false;
        }
        long nowMs = clockMs.getAsLong();
        recordActivityFromSnapshot(snap, nowMs);
        String digest = formatHealthDigest(snap, nowMs, localTimeSupplier.get());
        boolean accepted = asyncCallbackSender.submit(digest, deliveryCallback);
        if (accepted) {
            lastHeartbeatSentMs = nowMs;
        }
        return accepted;
    }

    /** Sends a bounded-timeout 1-line shutdown message on clean app exit. */
    public synchronized void sendShutdownNotice(long timeoutMs) {
        if (!Boolean.TRUE.equals(enabledSupplier.get())) {
            return;
        }
        long nowMs = clockMs.getAsLong();
        String timeStr = localTimeSupplier.get().format(HHMM);
        String msg = String.format("⚪ TapoViewerMonitor stopped (%s, up %s)",
                timeStr, formatUptime(Math.max(0L, nowMs - startedAtMs)));
        try {
            syncSender.sendSync(msg, timeoutMs);
        } catch (Exception e) {
            logger.debug("Shutdown status notice skipped: {}", e.getMessage());
        }
    }

    public synchronized void shutdown() {
        if (scheduler != null) {
            scheduler.shutdownNow();
            scheduler = null;
        }
    }

    private void tickSafe() {
        try {
            tick();
        } catch (Exception e) {
            logger.debug("WhatsAppStatusReporter tick error: {}", e.getMessage());
        }
    }

    /** Executes one evaluation cycle (package-private for deterministic unit tests). */
    synchronized void tick() {
        MonitorSnapshot snap = snapshotSupplier.get();
        if (snap == null) return;

        long nowMs = clockMs.getAsLong();
        LocalTime localTime = localTimeSupplier.get();

        // Always track 1-hour activity & GPU baseline even if WhatsApp is toggled ON later
        recordActivityFromSnapshot(snap, nowMs);
        if (!snap.cameras().isEmpty() && firstCamerasObservedMs < 0L) {
            firstCamerasObservedMs = nowMs;
        }
        if (snap.telemetry() != null && snap.telemetry().gpuAvailable()) {
            everSawGpu = true;
            if (snap.telemetry().gpuName() != null && !snap.telemetry().gpuName().isBlank()) {
                lastKnownGpuName = snap.telemetry().gpuName();
            }
        }

        if (!Boolean.TRUE.equals(enabledSupplier.get())) {
            return;
        }

        // 1. Settled Startup Summary (waits ~20s after cameras appear so discovery finishes first)
        if (!startupSummarySent) {
            if (firstCamerasObservedMs < 0L || (nowMs - firstCamerasObservedMs) < startupSettleMs) {
                return;
            }
            startupSummarySent = true;
            lastHeartbeatSentMs = nowMs;
            for (CameraStatus cam : snap.cameras().values()) {
                if (!cam.online()) {
                    cameraAlertedOffline.add(cam.name());
                }
            }
            if (snap.cameras().size() >= 2 && countOnline(snap.cameras()) == 0) {
                allOfflineAlerted = true;
            }
            asyncSender.accept(formatStartupSummary(snap, localTime));
            return;
        }

        // 2. Debounced & batched camera stream transitions
        evaluateCameraTransitions(snap.cameras(), nowMs, localTime);

        // 3. System health degradation / recovery (urgent — always breaks through quiet hours)
        evaluateSystemHealth(snap, nowMs, localTime);

        // 4. Periodic heartbeat digest (respects quiet hours)
        int intervalMin = this.heartbeatIntervalMinutes;
        if (intervalMin > 0) {
            long intervalMs = intervalMin * 60_000L;
            if (lastHeartbeatSentMs < 0L) {
                lastHeartbeatSentMs = nowMs;
            } else if ((nowMs - lastHeartbeatSentMs) >= intervalMs) {
                if (!isInQuietHours(localTime)) {
                    asyncSender.accept(formatHealthDigest(snap, nowMs, localTime));
                    lastHeartbeatSentMs = nowMs;
                }
            }
        }
    }

    private void recordActivityFromSnapshot(MonitorSnapshot snap, long nowMs) {
        long cutoff = nowMs - activityWindowMs;
        for (CameraStatus cam : snap.cameras().values()) {
            if (cam.personPresent()) {
                lastCameraActivityMs.put(cam.name(), nowMs);
            }
            if (!cam.recognizedNames().isEmpty()) {
                lastCameraActivityMs.put(cam.name(), nowMs);
                Map<String, Long> nameMap = lastCameraIdentityMs.computeIfAbsent(cam.name(), k -> new LinkedHashMap<>());
                for (String name : cam.recognizedNames()) {
                    if (name != null && !name.isBlank()) {
                        nameMap.put(name, nowMs);
                    }
                }
            }
        }
        // Prune expired entries
        lastCameraActivityMs.entrySet().removeIf(e -> e.getValue() < cutoff);
        for (Map<String, Long> nameMap : lastCameraIdentityMs.values()) {
            nameMap.entrySet().removeIf(e -> e.getValue() < cutoff);
        }
        pruneDeque(seizureAlertTimestamps, cutoff);
        pruneDeque(familySuppressedTimestamps, cutoff);
    }

    private void evaluateCameraTransitions(Map<String, CameraStatus> cameras, long nowMs, LocalTime localTime) {
        if (cameras.isEmpty()) {
            // Session intentionally disconnected — clear pending transition state so no stale offline alert flushes
            cameraOfflineSinceMs.clear();
            cameraAlertedOffline.clear();
            pendingOfflineBatch.clear();
            pendingRecoveryBatch.clear();
            batchWindowStartMs = -1L;
            allOfflineSinceMs = -1L;
            allOfflineAlerted = false;
            return;
        }
        for (CameraStatus cam : cameras.values()) {
            String name = cam.name();
            if (!cam.online()) {
                long since = cameraOfflineSinceMs.computeIfAbsent(name, k -> nowMs);
                long debounce = FaceIdentityDetector.isProtectedPrimaryRoom(name, null)
                        ? primaryOfflineDebounceMs
                        : cameraOfflineDebounceMs;
                if (!cameraAlertedOffline.contains(name) && (nowMs - since) >= debounce) {
                    cameraAlertedOffline.add(name);
                    pendingRecoveryBatch.remove(name);
                    pendingOfflineBatch.put(name, cam.offlineReason());
                    if (batchWindowStartMs < 0L) {
                        batchWindowStartMs = nowMs;
                    }
                }
            } else {
                cameraOfflineSinceMs.remove(name);
                if (cameraAlertedOffline.remove(name)) {
                    if (pendingOfflineBatch.remove(name) == null) {
                        // Offline alert was already flushed previously -> emit paired recovery
                        pendingRecoveryBatch.add(name);
                        if (batchWindowStartMs < 0L) {
                            batchWindowStartMs = nowMs;
                        }
                    }
                }
            }
        }

        if (batchWindowStartMs >= 0L && (nowMs - batchWindowStartMs) >= burstBatchWindowMs) {
            flushCameraTransitionBatch(localTime);
        }
    }

    private void flushCameraTransitionBatch(LocalTime localTime) {
        String timeStr = localTime.format(HHMM);
        if (!pendingOfflineBatch.isEmpty()) {
            if (pendingOfflineBatch.size() == 1) {
                Map.Entry<String, String> e = pendingOfflineBatch.entrySet().iterator().next();
                String reasonPart = (e.getValue() != null && !e.getValue().isBlank())
                        ? " (" + e.getValue() + ")" : "";
                asyncSender.accept(String.format("⚠️ Camera offline (%s): %s%s", timeStr, e.getKey(), reasonPart));
            } else {
                asyncSender.accept(String.format("⚠️ %d cameras offline (%s): %s",
                        pendingOfflineBatch.size(), timeStr, String.join(", ", pendingOfflineBatch.keySet())));
            }
            pendingOfflineBatch.clear();
        }
        if (!pendingRecoveryBatch.isEmpty()) {
            if (pendingRecoveryBatch.size() == 1) {
                String cam = pendingRecoveryBatch.iterator().next();
                asyncSender.accept(String.format("✅ Camera back online (%s): %s", timeStr, cam));
            } else {
                asyncSender.accept(String.format("✅ %d cameras back online (%s): %s",
                        pendingRecoveryBatch.size(), timeStr, String.join(", ", pendingRecoveryBatch)));
            }
            pendingRecoveryBatch.clear();
        }
        batchWindowStartMs = -1L;
    }

    private void evaluateSystemHealth(MonitorSnapshot snap, long nowMs, LocalTime localTime) {
        String timeStr = localTime.format(HHMM);

        // A. NVIDIA eGPU disconnect / recovery (only if a GPU was ever observed)
        SystemTelemetryMonitor.Snapshot tel = snap.telemetry();
        if (tel != null && everSawGpu) {
            if (!tel.gpuAvailable()) {
                if (gpuUnavailableSinceMs < 0L) gpuUnavailableSinceMs = nowMs;
                if (!gpuLostAlerted && (nowMs - gpuUnavailableSinceMs) >= healthDebounceMs) {
                    gpuLostAlerted = true;
                    asyncSender.accept(String.format(
                            "🔴 System Health (%s): %s disconnected / unavailable (check Thunderbolt cable or reboot)",
                            timeStr, lastKnownGpuName));
                }
            } else {
                gpuUnavailableSinceMs = -1L;
                if (gpuLostAlerted) {
                    gpuLostAlerted = false;
                    asyncSender.accept(String.format(
                            "✅ System Health (%s): %s back online (%.0f°C)",
                            timeStr, lastKnownGpuName, tel.gpuTempC()));
                }
            }

            // B. GPU thermal warning / recovery
            if (tel.gpuAvailable() && tel.gpuTempC() >= GPU_THERMAL_WARN_C) {
                if (gpuHighTempSinceMs < 0L) gpuHighTempSinceMs = nowMs;
                if (!gpuHighTempAlerted && (nowMs - gpuHighTempSinceMs) >= healthDebounceMs) {
                    gpuHighTempAlerted = true;
                    asyncSender.accept(String.format(
                            "⚠️ System Health (%s): High GPU temperature (%.0f°C on %s)",
                            timeStr, tel.gpuTempC(), lastKnownGpuName));
                }
            } else {
                gpuHighTempSinceMs = -1L;
                if (gpuHighTempAlerted && tel.gpuAvailable() && tel.gpuTempC() <= GPU_THERMAL_RECOVER_C) {
                    gpuHighTempAlerted = false;
                    asyncSender.accept(String.format(
                            "✅ System Health (%s): GPU temperature back to normal (%.0f°C)",
                            timeStr, tel.gpuTempC()));
                }
            }
        }

        // C. All cameras offline / restored (only meaningful with ≥ 2 cameras; 1-camera case is covered by camera alerts)
        int totalCams = snap.cameras().size();
        int onlineCams = countOnline(snap.cameras());
        if (totalCams >= 2 && onlineCams == 0) {
            if (allOfflineSinceMs < 0L) allOfflineSinceMs = nowMs;
            if (!allOfflineAlerted && (nowMs - allOfflineSinceMs) >= healthDebounceMs) {
                allOfflineAlerted = true;
                asyncSender.accept(String.format(
                        "🔴 System Health (%s): All %d cameras offline (check Wi-Fi/network)",
                        timeStr, totalCams));
            }
        } else {
            allOfflineSinceMs = -1L;
            if (allOfflineAlerted && onlineCams > 0) {
                allOfflineAlerted = false;
                asyncSender.accept(String.format(
                        "✅ System Health (%s): Camera streams restored (%d/%d online)",
                        timeStr, onlineCams, totalCams));
            }
        }
    }

    String formatStartupSummary(MonitorSnapshot snap, LocalTime localTime) {
        List<String> online = new ArrayList<>();
        List<String> offline = new ArrayList<>();
        for (CameraStatus cam : snap.cameras().values()) {
            if (cam.online()) online.add(cam.name());
            else offline.add(cam.name());
        }
        int total = snap.cameras().size();
        long uptimeMs = Math.max(0L, clockMs.getAsLong() - startedAtMs);
        // If WhatsApp was switched on well after launch, label it as the feed being enabled instead
        boolean lateEnable = uptimeMs > (startupSettleMs + 3 * 60_000L);
        StringBuilder sb = new StringBuilder();
        if (lateEnable) {
            sb.append(String.format("🟢 Status feed enabled (%s, monitor up %s)%n",
                    localTime.format(HHMM), formatUptime(uptimeMs)));
        } else {
            sb.append(String.format("🟢 TapoViewerMonitor Started (%s)%n", localTime.format(HHMM)));
        }
        sb.append(String.format("Monitoring %d/%d: %s",
                online.size(), total, online.isEmpty() ? "none" : String.join(", ", online)));
        if (!offline.isEmpty()) {
            sb.append(String.format("%nOffline: %s", String.join(", ", offline)));
        }
        String aiRaw = (snap.aiSummary() != null && !snap.aiSummary().isBlank()) ? snap.aiSummary().trim() : "Ready";
        String aiLine = aiRaw.startsWith("AI") ? aiRaw : ("AI: " + aiRaw);
        sb.append(String.format("%n%s | Ignore Family: %s",
                aiLine, snap.suppressFamilyAlerts() ? "ON" : "OFF"));
        return sb.toString();
    }

    String formatHealthDigest(MonitorSnapshot snap, long nowMs, LocalTime localTime) {
        long cutoff = nowMs - activityWindowMs;
        int total = snap.cameras().size();
        int onlineCount = countOnline(snap.cameras());

        List<String> offlineNames = new ArrayList<>();
        List<String> activeEntries = new ArrayList<>();
        List<String> quietNames = new ArrayList<>();

        for (CameraStatus cam : snap.cameras().values()) {
            String name = cam.name();
            if (!cam.online()) {
                offlineNames.add(name);
            }
            Long lastAct = lastCameraActivityMs.get(name);
            if (lastAct != null && lastAct >= cutoff) {
                Map<String, Long> namesMap = lastCameraIdentityMs.get(name);
                List<String> seenNames = new ArrayList<>();
                if (namesMap != null) {
                    for (Map.Entry<String, Long> e : namesMap.entrySet()) {
                        if (e.getValue() >= cutoff) {
                            seenNames.add(e.getKey());
                        }
                    }
                }
                if (!seenNames.isEmpty()) {
                    activeEntries.add(name + " (" + String.join(", ", seenNames) + ")");
                } else {
                    activeEntries.add(name);
                }
            } else {
                quietNames.add(name);
            }
        }

        pruneDeque(seizureAlertTimestamps, cutoff);
        pruneDeque(familySuppressedTimestamps, cutoff);
        int seizures1h = seizureAlertTimestamps.size();
        int suppressed1h = familySuppressedTimestamps.size();

        StringBuilder sb = new StringBuilder();
        sb.append(String.format("💚 Monitor Health — %s (up %s)%n",
                localTime.format(HHMM), formatUptime(Math.max(0L, nowMs - startedAtMs))));
        if (offlineNames.isEmpty()) {
            sb.append(String.format("Cameras: %d/%d online%n", onlineCount, total));
        } else {
            sb.append(String.format("Cameras: %d/%d online (Offline: %s)%n",
                    onlineCount, total, String.join(", ", offlineNames)));
        }
        sb.append(String.format("Active (1h): %s%n",
                activeEntries.isEmpty() ? "none" : String.join(", ", activeEntries)));
        if (!quietNames.isEmpty()) {
            sb.append(String.format("Quiet (1h): %s%n", String.join(", ", quietNames)));
        }
        sb.append(String.format("Alerts (1h): %d seizure | %d family-suppressed%n", seizures1h, suppressed1h));
        sb.append("System: ").append(formatTelemetryLine(snap.telemetry(), snap.aiSummary()));
        return sb.toString();
    }

    public boolean isInQuietHours(LocalTime time) {
        if (!quietHoursEnabled || time == null) return false;
        int hour = time.getHour();
        return hour >= QUIET_START_HOUR || hour < QUIET_END_HOUR;
    }

    static String formatUptime(long uptimeMs) {
        long totalMin = Math.max(0L, uptimeMs / 60_000L);
        long days = totalMin / (24 * 60);
        long hours = (totalMin % (24 * 60)) / 60;
        long mins = totalMin % 60;
        if (days > 0) return String.format("%dd %dh %02dm", days, hours, mins);
        if (hours > 0) return String.format("%dh %02dm", hours, mins);
        return String.format("%dm", mins);
    }

    private static String formatTelemetryLine(SystemTelemetryMonitor.Snapshot tel, String aiSummary) {
        if (tel == null) {
            return (aiSummary != null && !aiSummary.isBlank()) ? aiSummary : "Telemetry pending";
        }
        String aiTag = (aiSummary != null && aiSummary.contains("CUDA")) ? "CUDA OK" : "CPU";
        if (tel.gpuAvailable()) {
            return String.format("CPU %.0f%% | GPU %.0f%% (%.0f°C) | %s",
                    tel.cpuPercent(), tel.gpuUtilPercent(), tel.gpuTempC(), aiTag);
        }
        return String.format("CPU %.0f%% | GPU: N/A | Heap %dMB",
                tel.cpuPercent(), tel.heapUsedMb());
    }

    private static int countOnline(Map<String, CameraStatus> cameras) {
        int count = 0;
        for (CameraStatus c : cameras.values()) {
            if (c.online()) count++;
        }
        return count;
    }

    private static void pruneDeque(Deque<Long> deque, long cutoffMs) {
        while (true) {
            Long head = deque.peekFirst();
            if (head == null || head >= cutoffMs) break;
            deque.pollFirst();
        }
    }
}

package com.tapoviewer.ui;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.*;
import java.util.function.Consumer;

/**
 * Lightweight background poller (every 1.5s) collecting system CPU utilization
 * (from {@code /proc/stat}), JVM heap usage, and NVIDIA GPU metrics
 * (via {@code nvidia-smi --query-gpu=...}).
 */
public class SystemTelemetryMonitor {

    public record Snapshot(
            double cpuPercent,
            long heapUsedMb,
            long heapMaxMb,
            boolean gpuAvailable,
            String gpuName,
            double gpuUtilPercent,
            double vramUsedMb,
            double vramTotalMb,
            double gpuTempC,
            double gpuPowerW
    ) {
        public static Snapshot initial() {
            Runtime rt = Runtime.getRuntime();
            long used = (rt.totalMemory() - rt.freeMemory()) / (1024 * 1024);
            long max = rt.maxMemory() / (1024 * 1024);
            return new Snapshot(0.0, used, max, false, "Detecting GPU...", 0.0, 0.0, 0.0, 0.0, 0.0);
        }

        public String toCompactBadge() {
            if (gpuAvailable) {
                return String.format("CPU %2.0f%% | GPU %2.0f%% (%.1f/%.0fGB %.0f°C)",
                        cpuPercent, gpuUtilPercent, vramUsedMb / 1024.0, vramTotalMb / 1024.0, gpuTempC);
            }
            return String.format("CPU %2.0f%% | GPU: N/A | Heap %dMB", cpuPercent, heapUsedMb);
        }
    }

    public static final int HISTORY_CAPACITY = 60;

    private final List<Consumer<Snapshot>> listeners = new CopyOnWriteArrayList<>();
    private final float[] cpuHistory = new float[HISTORY_CAPACITY];
    private final float[] gpuHistory = new float[HISTORY_CAPACITY];
    private int historyHead = 0;
    private int historyCount = 0;

    private volatile Snapshot latest = Snapshot.initial();
    private long prevCpuTotal = -1L;
    private long prevCpuIdle = -1L;
    private boolean nvidiaSmiBinaryMissing = false;
    private boolean lastNvidiaSmiSucceeded = false;
    private long lastNvidiaSmiProbeMs = 0L;
    private static final long NVIDIA_SMI_RETRY_BACKOFF_MS = 10_000L;

    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "system-telemetry-poller");
        t.setDaemon(true);
        return t;
    });

    public void start() {
        scheduler.scheduleWithFixedDelay(this::pollOnce, 200, 1500, TimeUnit.MILLISECONDS);
    }

    public void addListener(Consumer<Snapshot> listener) {
        if (listener != null) {
            listeners.add(listener);
            listener.accept(latest);
        }
    }

    public Snapshot getLatest() {
        return latest;
    }

    public synchronized float[] getCpuHistory() {
        return copyHistory(cpuHistory);
    }

    public synchronized float[] getGpuHistory() {
        return copyHistory(gpuHistory);
    }

    private float[] copyHistory(float[] buf) {
        float[] out = new float[historyCount];
        int start = (historyCount < HISTORY_CAPACITY) ? 0 : historyHead;
        for (int i = 0; i < historyCount; i++) {
            out[i] = buf[(start + i) % HISTORY_CAPACITY];
        }
        return out;
    }

    private void pollOnce() {
        try {
            double cpuPct = readLinuxCpuPercent();
            Runtime rt = Runtime.getRuntime();
            long heapUsedMb = (rt.totalMemory() - rt.freeMemory()) / (1024 * 1024);
            long heapMaxMb = rt.maxMemory() / (1024 * 1024);

            GpuMetrics gpu = pollNvidiaGpu();
            Snapshot snap = new Snapshot(
                    cpuPct,
                    heapUsedMb,
                    heapMaxMb,
                    gpu.available,
                    gpu.name,
                    gpu.utilPercent,
                    gpu.vramUsedMb,
                    gpu.vramTotalMb,
                    gpu.tempC,
                    gpu.powerW
            );

            synchronized (this) {
                cpuHistory[historyHead] = (float) cpuPct;
                gpuHistory[historyHead] = (float) gpu.utilPercent;
                historyHead = (historyHead + 1) % HISTORY_CAPACITY;
                if (historyCount < HISTORY_CAPACITY) historyCount++;
            }

            this.latest = snap;
            for (Consumer<Snapshot> l : listeners) {
                l.accept(snap);
            }
        } catch (Exception ignored) {
        }
    }

    private double readLinuxCpuPercent() {
        try {
            String firstLine = Files.readAllLines(Path.of("/proc/stat")).get(0);
            long[] parsed = parseProcStatLine(firstLine);
            if (parsed == null) return 0.0;
            long total = parsed[0];
            long idle = parsed[1];
            if (prevCpuTotal < 0) {
                prevCpuTotal = total;
                prevCpuIdle = idle;
                return 0.0;
            }
            long deltaTotal = total - prevCpuTotal;
            long deltaIdle = idle - prevCpuIdle;
            prevCpuTotal = total;
            prevCpuIdle = idle;
            if (deltaTotal <= 0) return 0.0;
            double busy = (double) (deltaTotal - deltaIdle) / deltaTotal * 100.0;
            return Math.max(0.0, Math.min(100.0, busy));
        } catch (Exception e) {
            return 0.0;
        }
    }

    /** Parses the aggregate {@code cpu ...} line from {@code /proc/stat} into {@code [total, idle]}. */
    public static long[] parseProcStatLine(String line) {
        if (line == null || !line.startsWith("cpu ")) return null;
        String[] parts = line.trim().split("\\s+");
        if (parts.length < 5) return null;
        long total = 0L;
        for (int i = 1; i < parts.length; i++) {
            total += Long.parseLong(parts[i]);
        }
        long idle = Long.parseLong(parts[4]);
        if (parts.length > 5) {
            idle += Long.parseLong(parts[5]); // iowait
        }
        return new long[]{total, idle};
    }

    record GpuMetrics(boolean available, String name, double utilPercent,
                      double vramUsedMb, double vramTotalMb, double tempC, double powerW) {
        static GpuMetrics unavailable() {
            return new GpuMetrics(false, "No NVIDIA GPU Detected", 0, 0, 0, 0, 0);
        }
    }

    private GpuMetrics pollNvidiaGpu() {
        if (nvidiaSmiBinaryMissing) {
            return GpuMetrics.unavailable();
        }
        long nowMs = System.currentTimeMillis();
        // If GPU isn't currently responding (CPU-only box or eGPU temporarily disconnected),
        // retry every 10s rather than spawning nvidia-smi every 1.5s, while still detecting recovery.
        if (!lastNvidiaSmiSucceeded && lastNvidiaSmiProbeMs > 0L
                && (nowMs - lastNvidiaSmiProbeMs) < NVIDIA_SMI_RETRY_BACKOFF_MS) {
            return GpuMetrics.unavailable();
        }
        lastNvidiaSmiProbeMs = nowMs;
        try {
            Process p = new ProcessBuilder(
                    "nvidia-smi",
                    "--query-gpu=name,utilization.gpu,memory.used,memory.total,temperature.gpu,power.draw",
                    "--format=csv,noheader,nounits"
            ).redirectErrorStream(true).start();

            String line;
            try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                line = br.readLine();
            }
            boolean finished = p.waitFor(1200, TimeUnit.MILLISECONDS);
            if (!finished) {
                p.destroyForcibly();
                lastNvidiaSmiSucceeded = false;
                return GpuMetrics.unavailable();
            }
            if (p.exitValue() != 0 || line == null || line.isBlank()) {
                lastNvidiaSmiSucceeded = false;
                return GpuMetrics.unavailable();
            }
            GpuMetrics parsed = parseNvidiaSmiCsv(line);
            lastNvidiaSmiSucceeded = parsed.available();
            return parsed;
        } catch (java.io.IOException e) {
            // Binary not installed / not on PATH
            nvidiaSmiBinaryMissing = true;
            lastNvidiaSmiSucceeded = false;
            return GpuMetrics.unavailable();
        } catch (Exception e) {
            lastNvidiaSmiSucceeded = false;
            return GpuMetrics.unavailable();
        }
    }

    /** Parses one CSV line from {@code nvidia-smi --query-gpu=name,utilization.gpu,memory.used,memory.total,temperature.gpu,power.draw}. */
    static GpuMetrics parseNvidiaSmiCsv(String csvLine) {
        if (csvLine == null || csvLine.isBlank()) return GpuMetrics.unavailable();
        String[] cols = csvLine.split(",");
        if (cols.length < 5) return GpuMetrics.unavailable();
        String name = cols[0].trim();
        double util = safeDouble(cols[1]);
        double vramUsed = safeDouble(cols[2]);
        double vramTotal = safeDouble(cols[3]);
        double temp = safeDouble(cols[4]);
        double power = (cols.length >= 6) ? safeDouble(cols[5]) : 0.0;
        return new GpuMetrics(true, name, util, vramUsed, vramTotal, temp, power);
    }

    private static double safeDouble(String s) {
        if (s == null) return 0.0;
        String t = s.trim();
        if (t.isEmpty() || t.equalsIgnoreCase("N/A") || t.contains("Not Supported")) return 0.0;
        try {
            return Double.parseDouble(t);
        } catch (NumberFormatException e) {
            return 0.0;
        }
    }

    public void shutdown() {
        scheduler.shutdownNow();
    }
}

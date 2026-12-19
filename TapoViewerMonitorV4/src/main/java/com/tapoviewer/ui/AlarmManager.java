package com.tapoviewer.ui;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.sound.sampled.*;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;

/**
 * Manages audible seizure alerts, mute/snooze state, desktop notifications
 * ({@code notify-send}), and UI alarm banners.
 */
public class AlarmManager {
    private static final Logger logger = LoggerFactory.getLogger(AlarmManager.class);

    private static final long AUDIO_COOLDOWN_MS = 2500L;
    private static final long DESKTOP_NOTIFY_COOLDOWN_MS = 15000L;

    private final AtomicBoolean muted = new AtomicBoolean(false);
    private final AtomicBoolean desktopPopupEnabled = new AtomicBoolean(false);
    private final AtomicLong snoozeUntilEpochMs = new AtomicLong(0L);
    private final AtomicLong lastAudioAlertMs = new AtomicLong(0L);
    private final Map<String, Long> lastNotifyByCamera = new ConcurrentHashMap<>();

    private volatile BiConsumer<String, String> uiAlertListener;
    private volatile WhatsAppAlertService whatsAppAlertService;
    private volatile WhatsAppStatusReporter statusReporter;

    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "seizure-alarm-worker");
        t.setDaemon(true);
        return t;
    });

    public void setUiAlertListener(BiConsumer<String, String> listener) {
        this.uiAlertListener = listener;
    }

    public void setWhatsAppAlertService(WhatsAppAlertService service) {
        this.whatsAppAlertService = service;
    }

    /** Optional status feed reporter (Issue #16) that counts seizure / family-suppressed episodes for digests. */
    public void setStatusReporter(WhatsAppStatusReporter reporter) {
        this.statusReporter = reporter;
    }

    /** Records a family-suppressed seizure episode for the hourly status digest (deduplicated by the reporter). */
    public void recordFamilySuppressed(String cameraName, String personName) {
        WhatsAppStatusReporter r = this.statusReporter;
        if (r != null) {
            r.recordFamilySuppressed(cameraName, personName);
        }
    }

    /** Returns {@code true} when a WhatsApp snapshot JPEG should be encoded for this alert frame. */
    public boolean shouldCaptureWhatsAppSnapshot() {
        WhatsAppAlertService wa = this.whatsAppAlertService;
        return wa != null && !isSnoozed() && wa.canSendNow(System.currentTimeMillis());
    }

    public boolean isMuted() {
        return muted.get();
    }

    public void setMuted(boolean mute) {
        this.muted.set(mute);
    }

    public boolean isDesktopPopupEnabled() {
        return desktopPopupEnabled.get();
    }

    public void setDesktopPopupEnabled(boolean enabled) {
        this.desktopPopupEnabled.set(enabled);
    }

    public void snoozeMinutes(int minutes) {
        snoozeUntilEpochMs.set(System.currentTimeMillis() + minutes * 60_000L);
        logger.info("Alarm snoozed for {} minute(s).", minutes);
    }

    public boolean isSnoozed() {
        return System.currentTimeMillis() < snoozeUntilEpochMs.get();
    }

    public long getSnoozeRemainingSeconds() {
        long rem = snoozeUntilEpochMs.get() - System.currentTimeMillis();
        return Math.max(0L, rem / 1000L);
    }

    public void clearSnooze() {
        snoozeUntilEpochMs.set(0L);
    }

    /**
     * Triggers an alarm notification for the given camera and reason.
     * Respects cooldown, mute, and snooze settings.
     */
    public void triggerAlarm(String cameraName, String triggerReason) {
        triggerAlarm(cameraName, triggerReason, null);
    }

    /**
     * Triggers an alarm notification with an optional JPEG snapshot for WhatsApp delivery.
     * Respects per-channel cooldowns, mute (audio only), and snooze (audio + WhatsApp).
     */
    public void triggerAlarm(String cameraName, String triggerReason, byte[] snapshotJpeg) {
        BiConsumer<String, String> listener = this.uiAlertListener;
        if (listener != null) {
            listener.accept(cameraName, triggerReason);
        }

        WhatsAppStatusReporter reporter = this.statusReporter;
        if (reporter != null) {
            reporter.recordSeizureAlert(cameraName);
        }

        long now = System.currentTimeMillis();
        if (!muted.get() && !isSnoozed() && !executor.isShutdown()) {
            long prevAudio = lastAudioAlertMs.get();
            if (now - prevAudio >= AUDIO_COOLDOWN_MS && lastAudioAlertMs.compareAndSet(prevAudio, now)) {
                try {
                    executor.submit(this::playAlarmTone);
                } catch (java.util.concurrent.RejectedExecutionException ignored) {
                }
            }
        }

        // Optional Linux desktop notification popup (off by default, rate-limited per camera)
        if (desktopPopupEnabled.get() && !executor.isShutdown()) {
            long prevNotify = lastNotifyByCamera.getOrDefault(cameraName, 0L);
            if (now - prevNotify >= DESKTOP_NOTIFY_COOLDOWN_MS) {
                lastNotifyByCamera.put(cameraName, now);
                try {
                    executor.submit(() -> sendDesktopNotification(cameraName, triggerReason));
                } catch (java.util.concurrent.RejectedExecutionException ignored) {
                }
            }
        }

        // Optional WhatsApp seizure alert with JPEG snapshot (off by default, max 1/minute, respects Snooze)
        WhatsAppAlertService wa = this.whatsAppAlertService;
        if (wa != null && !isSnoozed()) {
            wa.submitAlert(cameraName, triggerReason, snapshotJpeg);
        }
    }

    /** Plays a single test chime ignoring snooze (but respecting system audio availability). */
    public void playTestAlarm() {
        executor.submit(this::playAlarmTone);
    }

    private void playAlarmTone() {
        final float sampleRate = 22050f;
        final int[] freqs = {880, 1175, 880};
        final int toneMs = 180;
        final int gapMs = 60;

        try {
            AudioFormat format = new AudioFormat(sampleRate, 16, 1, true, false);
            DataLine.Info info = new DataLine.Info(SourceDataLine.class, format);
            if (!AudioSystem.isLineSupported(info)) {
                java.awt.Toolkit.getDefaultToolkit().beep();
                return;
            }
            try (SourceDataLine line = (SourceDataLine) AudioSystem.getLine(info)) {
                line.open(format);
                line.start();

                for (int freq : freqs) {
                    byte[] pcm = generateTonePcm(freq, toneMs, sampleRate, 0.35);
                    line.write(pcm, 0, pcm.length);
                    byte[] silence = new byte[(int) (sampleRate * gapMs / 1000.0) * 2];
                    line.write(silence, 0, silence.length);
                }
                line.drain();
                line.stop();
            }
        } catch (Exception e) {
            logger.debug("AudioSystem alarm playback unavailable: {}", e.getMessage());
            try {
                java.awt.Toolkit.getDefaultToolkit().beep();
            } catch (Exception ignored) {
            }
        }
    }

    private static byte[] generateTonePcm(int freqHz, int durationMs, float sampleRate, double volume) {
        int numSamples = (int) (sampleRate * durationMs / 1000.0);
        byte[] buf = new byte[numSamples * 2];
        int fadeSamples = Math.min(numSamples / 8, 200);
        for (int i = 0; i < numSamples; i++) {
            double env = 1.0;
            if (i < fadeSamples) {
                env = (double) i / fadeSamples;
            } else if (i > numSamples - fadeSamples) {
                env = (double) (numSamples - i) / fadeSamples;
            }
            double angle = 2.0 * Math.PI * freqHz * i / sampleRate;
            short sample = (short) (Math.sin(angle) * Short.MAX_VALUE * volume * env);
            buf[2 * i] = (byte) (sample & 0xFF);
            buf[2 * i + 1] = (byte) ((sample >> 8) & 0xFF);
        }
        return buf;
    }

    private void sendDesktopNotification(String cameraName, String reason) {
        try {
            String title = "SEIZURE ALERT — " + cameraName;
            String body = (reason != null && !reason.isBlank())
                    ? reason + " (" + Instant.now().toString().substring(11, 19) + " UTC)"
                    : "Confirmed seizure activity detected.";
            new ProcessBuilder("notify-send", "-u", "critical", "-a", "TapoViewerMonitor", title, body)
                    .redirectErrorStream(true)
                    .start();
        } catch (Exception ignored) {
            // notify-send not installed or headless
        }
    }

    public void shutdown() {
        executor.shutdownNow();
        WhatsAppAlertService wa = this.whatsAppAlertService;
        if (wa != null) {
            wa.shutdown();
        }
    }
}

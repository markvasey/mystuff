package com.tapoviewer.ui;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Lightweight GNOME/Pop!_OS screen-lock detector.
 *
 * <p>On Linux X11, locking the screen overlays a lock window without making Swing's
 * {@code JComponent.isShowing()} return {@code false}. By polling
 * {@code org.gnome.ScreenSaver.GetActive} every 2 seconds, the monitor can pause
 * unnecessary Swing display scaling and X11 repaints while locked — eliminating
 * Xorg/EDT CPU load and DPMS wake stalls — while keeping RTSP decoding, YOLO pose
 * inference, seizure detection, audible alarms, and WhatsApp alerts running 100% live.</p>
 */
public class ScreenLockMonitor {
    private static final Logger logger = LoggerFactory.getLogger(ScreenLockMonitor.class);

    private static final long POLL_INTERVAL_MS = 2_000L;
    private static final long CMD_TIMEOUT_MS = 1_000L;
    private static final int MAX_CONSECUTIVE_ERRORS = 3;

    private volatile boolean screenLocked = false;
    private volatile boolean started = false;
    private int consecutiveErrors = 0;

    private final List<Consumer<Boolean>> listeners = new CopyOnWriteArrayList<>();
    private ScheduledExecutorService scheduler;

    public boolean isScreenLocked() {
        return screenLocked;
    }

    public void addListener(Consumer<Boolean> listener) {
        if (listener != null) {
            listeners.add(listener);
        }
    }

    public synchronized void start() {
        if (started) return;
        String dbusAddr = System.getenv("DBUS_SESSION_BUS_ADDRESS");
        if (dbusAddr == null || dbusAddr.isBlank()) {
            logger.debug("ScreenLockMonitor: DBUS_SESSION_BUS_ADDRESS not set; lock detection disabled.");
            return;
        }
        started = true;
        scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "screen-lock-monitor");
            t.setDaemon(true);
            return t;
        });
        scheduler.scheduleWithFixedDelay(this::pollOnce, POLL_INTERVAL_MS, POLL_INTERVAL_MS, TimeUnit.MILLISECONDS);
    }

    public synchronized void stop() {
        started = false;
        if (scheduler != null) {
            scheduler.shutdownNow();
            scheduler = null;
        }
        screenLocked = false;
    }

    private void pollOnce() {
        try {
            ProcessBuilder pb = new ProcessBuilder(
                    "gdbus", "call", "--session",
                    "--dest", "org.gnome.ScreenSaver",
                    "--object-path", "/org/gnome/ScreenSaver",
                    "--method", "org.gnome.ScreenSaver.GetActive");
            pb.redirectErrorStream(true);
            Process p = pb.start();
            StringBuilder sb = new StringBuilder();
            try (BufferedReader br = new BufferedReader(
                    new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    sb.append(line).append('\n');
                }
            }
            boolean finished = p.waitFor(CMD_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            if (!finished) {
                p.destroyForcibly();
                handlePollFailure("gdbus timed out");
                return;
            }
            if (p.exitValue() != 0) {
                handlePollFailure("gdbus exit " + p.exitValue());
                return;
            }
            consecutiveErrors = 0;
            boolean locked = parseScreenSaverOutput(sb.toString());
            updateLockedState(locked);
        } catch (Exception e) {
            handlePollFailure(e.getMessage());
        }
    }

    private void handlePollFailure(String reason) {
        consecutiveErrors++;
        if (consecutiveErrors >= MAX_CONSECUTIVE_ERRORS) {
            logger.debug("ScreenLockMonitor: disabling lock polling after {} failures ({}).",
                    consecutiveErrors, reason);
            updateLockedState(false);
            stop();
        }
    }

    void updateLockedState(boolean locked) {
        boolean prev = this.screenLocked;
        this.screenLocked = locked;
        if (prev != locked) {
            logger.info("Desktop screen {} — {} Swing video rendering (AI seizure monitoring remains 100% active).",
                    locked ? "LOCKED" : "UNLOCKED",
                    locked ? "pausing" : "resuming");
            for (Consumer<Boolean> l : listeners) {
                try {
                    l.accept(locked);
                } catch (Exception ignored) {
                }
            }
        }
    }

    /** Parses {@code gdbus call ... GetActive} output such as {@code (true,)} or {@code (false,)}. */
    public static boolean parseScreenSaverOutput(String output) {
        if (output == null) return false;
        String norm = output.trim().toLowerCase();
        return norm.startsWith("(true") || norm.equals("true");
    }
}

package com.tapoviewer.ui;

import org.junit.jupiter.api.Test;

import java.time.LocalTime;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Deterministic tests for {@link WhatsAppStatusReporter} (Issue #16) using a fake clock:
 * settled startup summary, debounced + batched camera offline/recovery, eGPU loss/recovery,
 * all-cameras-offline, hourly digest with recognised names, quiet hours, and Send Status Now.
 */
public class WhatsAppStatusReporterTest {

    private static final long SETTLE = 20_000L;
    private static final long PRIMARY_DEBOUNCE = 30_000L;
    private static final long CAM_DEBOUNCE = 60_000L;
    private static final long BATCH = 15_000L;
    private static final long HEALTH = 60_000L;
    private static final long HOUR = 3_600_000L;

    private static final class Harness {
        final AtomicLong now = new AtomicLong(1_000_000L);
        final AtomicReference<LocalTime> time = new AtomicReference<>(LocalTime.of(12, 0));
        final List<String> sent = new ArrayList<>();
        final List<String> syncSent = new ArrayList<>();
        boolean enabled = true;
        Map<String, WhatsAppStatusReporter.CameraStatus> cams = new LinkedHashMap<>();
        SystemTelemetryMonitor.Snapshot tel = gpu(true, 50);
        final WhatsAppStatusReporter reporter;

        Harness() {
            reporter = new WhatsAppStatusReporter(
                    () -> enabled,
                    sent::add,
                    (msg, timeout) -> syncSent.add(msg),
                    () -> new WhatsAppStatusReporter.MonitorSnapshot(cams, tel,
                            "AI Ready | YOLO11s: CUDA | TX: CUDA (85-D) | ID: 5", true),
                    now::get,
                    time::get,
                    SETTLE, PRIMARY_DEBOUNCE, CAM_DEBOUNCE, BATCH, HEALTH, HOUR);
        }

        void cam(String name, boolean online) {
            cams.put(name, new WhatsAppStatusReporter.CameraStatus(name, online, online ? "" : "LAN/ARP unreachable", false, Set.of()));
        }

        void camWithPeople(String name, String... names) {
            cams.put(name, new WhatsAppStatusReporter.CameraStatus(name, true, "", true, new LinkedHashSet<>(List.of(names))));
        }

        void advance(long ms) {
            now.addAndGet(ms);
        }

        void tickEvery(long totalMs, long stepMs) {
            for (long t = 0; t < totalMs; t += stepMs) {
                advance(stepMs);
                reporter.tick();
            }
        }

        void startedAndSettled() {
            reporter.tick();
            advance(SETTLE);
            reporter.tick();
            assertEquals(1, sent.size(), "Startup summary expected");
            sent.clear();
        }
    }

    private static SystemTelemetryMonitor.Snapshot gpu(boolean available, double tempC) {
        return new SystemTelemetryMonitor.Snapshot(12, 500, 4000, available,
                available ? "NVIDIA GeForce RTX 5060 Ti" : "No NVIDIA GPU Detected",
                available ? 25 : 0, available ? 3000 : 0, available ? 16311 : 0, available ? tempC : 0, 0);
    }

    @Test
    public void testStartupSummaryWaitsForSettleAndListsOnlineOffline() {
        Harness h = new Harness();
        h.reporter.tick();
        assertTrue(h.sent.isEmpty(), "Nothing before cameras discovered");

        h.cam("Ollie's Room", true);
        h.cam("Kitchen", true);
        h.cam("Dining Room", false);
        h.reporter.tick();
        h.advance(SETTLE - 1);
        h.reporter.tick();
        assertTrue(h.sent.isEmpty(), "Must wait ~20 s after discovery");

        h.advance(1);
        h.reporter.tick();
        assertEquals(1, h.sent.size());
        String msg = h.sent.get(0);
        assertTrue(msg.startsWith("🟢 TapoViewerMonitor Started (12:00)"), msg);
        assertTrue(msg.contains("Monitoring 2/3: Ollie's Room, Kitchen"), msg);
        assertTrue(msg.contains("Offline: Dining Room"), msg);
        assertTrue(msg.contains("Ignore Family: ON"), msg);
        assertFalse(msg.contains("AI: AI "), "Must not double-prefix 'AI: AI Ready': " + msg);

        // Cameras already offline at startup are covered by summary: no duplicate offline alert later
        h.sent.clear();
        h.tickEvery(CAM_DEBOUNCE + BATCH + 10_000L, 5_000L);
        assertTrue(h.sent.isEmpty(), "No duplicate offline alert for camera already reported in startup summary: " + h.sent);
    }

    @Test
    public void testDisabledSendsNothing() {
        Harness h = new Harness();
        h.enabled = false;
        h.cam("Kitchen", true);
        h.tickEvery(5 * 60_000L, 5_000L);
        assertTrue(h.sent.isEmpty());
        assertFalse(h.reporter.sendStatusNow(), "Send Status requires WhatsApp enabled");
        h.reporter.sendShutdownNotice(100);
        assertTrue(h.syncSent.isEmpty());
    }

    @Test
    public void testBriefBlipIsIgnoredAndOfflineIsDebounced() {
        Harness h = new Harness();
        h.cam("Kitchen", true);
        h.cam("Hallway", true);
        h.startedAndSettled();

        // 40 s blip on a normal camera: below 60 s debounce -> silent
        h.cam("Kitchen", false);
        h.tickEvery(40_000L, 5_000L);
        h.cam("Kitchen", true);
        h.tickEvery(30_000L, 5_000L);
        assertTrue(h.sent.isEmpty(), "Short reconnect blips must not alert");

        // Sustained outage: alerts once after 60 s debounce + 15 s batch window
        h.cam("Kitchen", false);
        h.tickEvery(CAM_DEBOUNCE + BATCH + 5_000L, 5_000L);
        assertEquals(1, h.sent.size(), h.sent.toString());
        assertTrue(h.sent.get(0).startsWith("⚠️ Camera offline"), h.sent.get(0));
        assertTrue(h.sent.get(0).contains("Kitchen (LAN/ARP unreachable)"));

        // Stays offline: no repeats
        h.tickEvery(10 * 60_000L, 5_000L);
        assertEquals(1, h.sent.size());

        // Paired recovery
        h.cam("Kitchen", true);
        h.tickEvery(BATCH + 5_000L, 5_000L);
        assertEquals(2, h.sent.size(), h.sent.toString());
        assertTrue(h.sent.get(1).startsWith("✅ Camera back online"));
        assertTrue(h.sent.get(1).contains("Kitchen"));
    }

    @Test
    public void testOlliesRoomUsesShorterDebounce() {
        Harness h = new Harness();
        h.cam("Ollie's Room", true);
        h.cam("Kitchen", true);
        h.startedAndSettled();

        h.cam("Ollie's Room", false);
        h.tickEvery(PRIMARY_DEBOUNCE + BATCH + 5_000L, 5_000L);
        assertEquals(1, h.sent.size(), "Ollie's Room alerts after 30 s (not 60 s)");
        assertTrue(h.sent.get(0).contains("Ollie's Room"));
    }

    @Test
    public void testSimultaneousDropsAreBatchedIntoOneMessage() {
        Harness h = new Harness();
        h.cam("Kitchen", true);
        h.cam("Hallway", true);
        h.cam("Living Room", true);
        h.cam("Cinema Room", true);
        h.startedAndSettled();

        h.cam("Kitchen", false);
        h.cam("Hallway", false);
        h.cam("Living Room", false);
        h.tickEvery(CAM_DEBOUNCE + BATCH + 5_000L, 5_000L);
        assertEquals(1, h.sent.size(), h.sent.toString());
        assertTrue(h.sent.get(0).startsWith("⚠️ 3 cameras offline"), h.sent.get(0));

        h.cam("Kitchen", true);
        h.cam("Hallway", true);
        h.cam("Living Room", true);
        h.tickEvery(BATCH + 5_000L, 5_000L);
        assertEquals(2, h.sent.size(), h.sent.toString());
        assertTrue(h.sent.get(1).startsWith("✅ 3 cameras back online"), h.sent.get(1));
    }

    @Test
    public void testRecoveryInsideBatchWindowCancelsOfflineAlert() {
        Harness h = new Harness();
        h.cam("Kitchen", true);
        h.startedAndSettled();
        h.cam("Kitchen", false);
        h.tickEvery(CAM_DEBOUNCE + 5_000L, 5_000L); // reached debounce -> queued in batch window
        h.cam("Kitchen", true);
        h.tickEvery(BATCH + 10_000L, 5_000L);
        assertTrue(h.sent.isEmpty(), "Recovered before flush -> neither offline nor recovery sent: " + h.sent);
    }

    @Test
    public void testEgpuLossAndRecoveryBreakThroughQuietHours() {
        Harness h = new Harness();
        h.cam("Kitchen", true);
        h.startedAndSettled();
        h.time.set(LocalTime.of(2, 30)); // inside quiet hours

        h.tel = gpu(false, 0);
        h.tickEvery(HEALTH - 5_000L, 5_000L);
        assertTrue(h.sent.isEmpty(), "GPU loss debounced 60 s");
        h.tickEvery(10_000L, 5_000L);
        assertEquals(1, h.sent.size(), h.sent.toString());
        assertTrue(h.sent.get(0).startsWith("🔴 System Health (02:30): NVIDIA GeForce RTX 5060 Ti disconnected"), h.sent.get(0));

        h.tel = gpu(true, 52);
        h.reporter.tick();
        assertEquals(2, h.sent.size());
        assertTrue(h.sent.get(1).contains("back online"), h.sent.get(1));
    }

    @Test
    public void testCpuOnlyMachineNeverReportsGpuLoss() {
        Harness h = new Harness();
        h.tel = gpu(false, 0);
        h.cam("Kitchen", true);
        h.startedAndSettled();
        h.tickEvery(10 * 60_000L, 5_000L);
        assertTrue(h.sent.isEmpty(), "GPU never seen -> no GPU alerts: " + h.sent);
    }

    @Test
    public void testGpuThermalWarningAndRecovery() {
        Harness h = new Harness();
        h.cam("Kitchen", true);
        h.startedAndSettled();
        h.tel = gpu(true, 88);
        h.tickEvery(HEALTH + 5_000L, 5_000L);
        assertEquals(1, h.sent.size(), h.sent.toString());
        assertTrue(h.sent.get(0).contains("High GPU temperature (88°C"), h.sent.get(0));
        h.tel = gpu(true, 82); // hysteresis: not yet recovered
        h.reporter.tick();
        assertEquals(1, h.sent.size());
        h.tel = gpu(true, 70);
        h.reporter.tick();
        assertEquals(2, h.sent.size());
        assertTrue(h.sent.get(1).contains("back to normal"));
    }

    @Test
    public void testAllCamerasOfflineHealthAlert() {
        Harness h = new Harness();
        h.cam("Kitchen", true);
        h.cam("Hallway", true);
        h.startedAndSettled();
        h.cam("Kitchen", false);
        h.cam("Hallway", false);
        h.tickEvery(CAM_DEBOUNCE + BATCH + 5_000L, 5_000L);
        assertTrue(h.sent.stream().anyMatch(s -> s.contains("All 2 cameras offline")), h.sent.toString());
        assertTrue(h.sent.stream().anyMatch(s -> s.startsWith("⚠️ 2 cameras offline")), h.sent.toString());

        h.sent.clear();
        h.cam("Kitchen", true);
        h.tickEvery(BATCH + 5_000L, 5_000L);
        assertTrue(h.sent.stream().anyMatch(s -> s.contains("Camera streams restored (1/2 online)")), h.sent.toString());
        assertTrue(h.sent.stream().anyMatch(s -> s.startsWith("✅ Camera back online") && s.contains("Kitchen")), h.sent.toString());
    }

    @Test
    public void testHourlyDigestWithRecognisedNamesCountsAndQuietHours() {
        Harness h = new Harness();
        h.cam("Ollie's Room", true);
        h.cam("Living Room", true);
        h.cam("Hallway", true);
        h.reporter.setHeartbeatIntervalMinutes(60);
        h.startedAndSettled();

        h.camWithPeople("Ollie's Room", "Ollie");
        h.camWithPeople("Living Room", "Dad", "Mum");
        h.reporter.tick();
        h.cam("Ollie's Room", true);
        h.cam("Living Room", true);

        h.reporter.recordSeizureAlert("Living Room");
        h.reporter.recordSeizureAlert("Living Room"); // same episode -> deduped
        h.reporter.recordFamilySuppressed("Living Room", "Dad");
        h.reporter.recordFamilySuppressed("Living Room", "Dad"); // same episode -> deduped

        h.time.set(LocalTime.of(13, 0));
        h.tickEvery(HOUR - 10_000L, 5_000L);
        assertTrue(h.sent.isEmpty(), "Digest not before interval: " + h.sent);
        h.tickEvery(15_000L, 5_000L);
        assertEquals(1, h.sent.size(), h.sent.toString());
        String digest = h.sent.get(0);
        assertTrue(digest.startsWith("💚 Monitor Health — 13:00 (up 1h"), digest);
        assertTrue(digest.contains("Cameras: 3/3 online"), digest);
        assertTrue(digest.contains("Active (1h): Ollie's Room (Ollie), Living Room (Dad, Mum)"), digest);
        assertTrue(digest.contains("Quiet (1h): Hallway"), digest);
        assertTrue(digest.contains("Alerts (1h): 1 seizure | 1 family-suppressed"), digest);
        assertTrue(digest.contains("GPU 25% (50°C) | CUDA OK"), digest);

        // Quiet hours: digest due at 23:30 is skipped...
        h.sent.clear();
        h.time.set(LocalTime.of(23, 30));
        h.tickEvery(HOUR + 10_000L, 5_000L);
        assertTrue(h.sent.isEmpty(), "Routine digest suppressed during quiet hours");
        // ...and the 2-hour-old activity has rolled out of the window when it resumes at 07:00
        h.time.set(LocalTime.of(7, 0));
        h.reporter.tick();
        assertEquals(1, h.sent.size());
        assertTrue(h.sent.get(0).contains("Active (1h): none"), h.sent.get(0));
        assertTrue(h.sent.get(0).contains("Alerts (1h): 0 seizure | 0 family-suppressed"), h.sent.get(0));

        // Quiet hours disabled -> digest sends overnight
        h.sent.clear();
        h.reporter.setQuietHoursEnabled(false);
        h.time.set(LocalTime.of(3, 0));
        h.tickEvery(HOUR + 5_000L, 5_000L);
        assertEquals(1, h.sent.size());
    }

    @Test
    public void testDigestIntervalOffAndSendStatusNowAndShutdown() {
        Harness h = new Harness();
        h.cam("Kitchen", true);
        h.reporter.setHeartbeatIntervalMinutes(0);
        h.startedAndSettled();
        h.tickEvery(3 * HOUR, 60_000L);
        assertTrue(h.sent.isEmpty(), "Interval Off -> no periodic digests");

        h.time.set(LocalTime.of(2, 0)); // Send Status Now bypasses quiet hours
        assertTrue(h.reporter.sendStatusNow());
        assertEquals(1, h.sent.size());
        assertTrue(h.sent.get(0).startsWith("💚 Monitor Health — 02:00"));

        h.reporter.sendShutdownNotice(500);
        assertEquals(1, h.syncSent.size());
        assertTrue(h.syncSent.get(0).startsWith("⚪ TapoViewerMonitor stopped (02:00, up 3h"), h.syncSent.get(0));
    }

    @Test
    public void testLateEnableLabelsFeedEnabledAndHelpers() {
        Harness h = new Harness();
        h.enabled = false;
        h.cam("Kitchen", true);
        h.tickEvery(10 * 60_000L, 5_000L);
        h.enabled = true;
        h.reporter.tick();
        assertEquals(1, h.sent.size());
        assertTrue(h.sent.get(0).startsWith("🟢 Status feed enabled"), h.sent.get(0));

        assertEquals("0m", WhatsAppStatusReporter.formatUptime(30_000L));
        assertEquals("1h 05m", WhatsAppStatusReporter.formatUptime(65 * 60_000L));
        assertEquals("2d 3h 04m", WhatsAppStatusReporter.formatUptime((2 * 24 * 60 + 3 * 60 + 4) * 60_000L));
        assertTrue(h.reporter.isInQuietHours(LocalTime.of(23, 0)));
        assertTrue(h.reporter.isInQuietHours(LocalTime.of(6, 59)));
        assertFalse(h.reporter.isInQuietHours(LocalTime.of(7, 0)));
        assertFalse(h.reporter.isInQuietHours(LocalTime.of(22, 59)));
    }

    @Test
    public void testManualSessionDisconnectClearsPendingOfflineBatchWithoutSpuriousAlert() {
        Harness h = new Harness();
        h.cam("Kitchen", true);
        h.cam("Hallway", true);
        h.startedAndSettled();

        // Kitchen drops long enough to enter pendingOfflineBatch (60s), then user clicks Disconnect (cams empty)
        h.cam("Kitchen", false);
        h.tickEvery(CAM_DEBOUNCE, 5_000L);
        h.cams.clear();
        h.tickEvery(BATCH + 30_000L, 5_000L);
        assertTrue(h.sent.isEmpty(), "Intentional Disconnect must not flush a stale offline alert: " + h.sent);
    }

    @Test
    public void testShadowFamilySuppressionOnlyCountsFullClinicalConfirmationDuration() {
        com.tapoviewer.model.TrackedPerson person = new com.tapoviewer.model.TrackedPerson(new java.awt.Rectangle(10, 10, 100, 200));
        person.setExternalEscalationClock(true);
        person.setEscalationDelays(5.0, 20.0); // 25s clinical confirmation
        person.recordIdentityObservation(new com.tapoviewer.math.FaceIdentityDetector.IdentityMatch(
                "Dad", com.tapoviewer.math.FaceIdentityDetector.IdentityRole.FAMILY, 0.72f, 0.50f), 1_000L);
        person.recordIdentityObservation(new com.tapoviewer.math.FaceIdentityDetector.IdentityMatch(
                "Dad", com.tapoviewer.math.FaceIdentityDetector.IdentityRole.FAMILY, 0.74f, 0.52f), 2_500L);
        person.updateIdentitySuppression(true, false);
        assertTrue(person.isIdentityAlertSuppressed());

        person.setTransformerMode(com.tapoviewer.model.TrackedPerson.TransformerMode.INDEPENDENT);
        // Ensure track has real motion + real production Transformer probability (not legacy directTransformerOverride)
        for (int i = 0; i < 6; i++) {
            person.addMotion(12.0);
        }
        for (int i = 0; i < 4; i++) {
            person.updateTransformerProbability(0.95f);
        }
        assertTrue(person.isTransformerSeizureDetected());

        // Brief 4-second burst: must NOT count as a suppressed confirmed seizure alert!
        for (int i = 0; i < 20; i++) {
            person.advanceEscalation(0.2);
        }
        assertFalse(person.isSeizureConfirmed());
        assertFalse(person.isSuppressedConfirmedEpisode(),
                "Brief 4s motion on a family member would not have triggered a 25s Red alarm and must not inflate suppressed counts.");

        // Sustained past 25s total: genuinely would have fired Red if Ignore Family were off -> counts!
        for (int i = 0; i < 110; i++) {
            person.advanceEscalation(0.2);
        }
        assertFalse(person.isSeizureConfirmed(), "Actual alarm remains suppressed for family member.");
        assertTrue(person.isSuppressedConfirmedEpisode(),
                "Sustained 26s episode on a family member genuinely avoided a Red alarm and should be counted.");
    }
}

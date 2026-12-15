package com.tapoviewer.ui;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for {@link AlarmManager} covering UI alert callbacks, mute vs snooze
 * separation, desktop popup toggle & rate-limiting, WhatsApp forwarding, and shutdown safety.
 */
public class AlarmManagerTest {

    private static class FakeWhatsAppService extends WhatsAppAlertService {
        final List<String> submitted = Collections.synchronizedList(new ArrayList<>());
        final AtomicBoolean shutdownCalled = new AtomicBoolean(false);
        volatile boolean canSend = true;

        FakeWhatsAppService(Path accountsPath) {
            super("http://127.0.0.1:1", "dev-1", null, 60_000L, accountsPath, null);
        }

        @Override
        public boolean canSendNow(long nowMs) {
            return canSend;
        }

        @Override
        public boolean submitAlert(String cameraName, String triggerReason, byte[] snapshotJpeg) {
            submitted.add(cameraName + "|" + triggerReason + "|" + (snapshotJpeg != null ? snapshotJpeg.length : 0));
            return true;
        }

        @Override
        public void shutdown() {
            shutdownCalled.set(true);
            super.shutdown();
        }
    }

    @Test
    public void testDefaultsMuteSnoozeAndPopupFlags() {
        AlarmManager am = new AlarmManager();
        try {
            assertFalse(am.isMuted());
            assertFalse(am.isDesktopPopupEnabled(), "Desktop popups must be off by default.");
            assertFalse(am.isSnoozed());
            assertEquals(0L, am.getSnoozeRemainingSeconds());
            assertFalse(am.shouldCaptureWhatsAppSnapshot());

            am.setMuted(true);
            assertTrue(am.isMuted());

            am.setDesktopPopupEnabled(true);
            assertTrue(am.isDesktopPopupEnabled());

            am.snoozeMinutes(2);
            assertTrue(am.isSnoozed());
            long rem = am.getSnoozeRemainingSeconds();
            assertTrue(rem >= 100 && rem <= 120, "Expected ~120s snooze remaining, got " + rem);

            am.clearSnooze();
            assertFalse(am.isSnoozed());
            assertEquals(0L, am.getSnoozeRemainingSeconds());
        } finally {
            am.shutdown();
        }
    }

    @Test
    public void testTriggerAlarmNotifiesUiAndForwardsToWhatsAppUnlessSnoozed(@TempDir Path tempDir) {
        AlarmManager am = new AlarmManager();
        FakeWhatsAppService fakeWa = new FakeWhatsAppService(tempDir.resolve("missing.json"));
        am.setWhatsAppAlertService(fakeWa);

        List<String> uiAlerts = Collections.synchronizedList(new ArrayList<>());
        am.setUiAlertListener((cam, reason) -> uiAlerts.add(cam + ":" + reason));

        // Mute audio so test runs silently while still exercising triggerAlarm paths
        am.setMuted(true);
        try {
            assertTrue(am.shouldCaptureWhatsAppSnapshot());
            byte[] snap = new byte[]{1, 2, 3};
            am.triggerAlarm("Ollie's Room", "FFT 3.1Hz", snap);
            assertEquals(1, uiAlerts.size());
            assertEquals("Ollie's Room:FFT 3.1Hz", uiAlerts.get(0));
            assertEquals(1, fakeWa.submitted.size());
            assertEquals("Ollie's Room|FFT 3.1Hz|3", fakeWa.submitted.get(0));

            // Two-arg overload delegates with null snapshot
            am.triggerAlarm("Hallway", "TX 0.92");
            assertEquals(2, uiAlerts.size());
            assertEquals(2, fakeWa.submitted.size());
            assertEquals("Hallway|TX 0.92|0", fakeWa.submitted.get(1));

            // Snooze suppresses WhatsApp forwarding while still notifying UI banner
            am.snoozeMinutes(2);
            assertFalse(am.shouldCaptureWhatsAppSnapshot());
            am.triggerAlarm("Cinema Room", "FFT 3.0Hz", snap);
            assertEquals(3, uiAlerts.size());
            assertEquals(2, fakeWa.submitted.size(), "Snooze must suppress WhatsApp delivery.");
        } finally {
            am.shutdown();
            assertTrue(fakeWa.shutdownCalled.get(), "AlarmManager.shutdown() must shut down WhatsAppAlertService.");
        }
    }

    @Test
    public void testTriggerAlarmWithAudioAndDesktopPopupAndPostShutdownSafety() throws Exception {
        AlarmManager am = new AlarmManager();
        am.setDesktopPopupEnabled(true);
        try {
            // Unmuted trigger exercises audio cooldown CAS + desktop notify cooldown map
            am.triggerAlarm("Kitchen", "Corroborated FFT + TX");
            am.triggerAlarm("Kitchen", ""); // second immediate call hits both cooldown gates
            am.playTestAlarm();
            Thread.sleep(150);
        } finally {
            am.shutdown();
        }

        // Subsequent trigger after shutdown must not throw RejectedExecutionException
        CountDownLatch uiFired = new CountDownLatch(1);
        am.setUiAlertListener((c, r) -> uiFired.countDown());
        assertDoesNotThrow(() -> am.triggerAlarm("Kitchen", "After shutdown"));
        assertTrue(uiFired.await(1, TimeUnit.SECONDS));
    }
}

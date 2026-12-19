package com.tapoviewer.model;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.awt.geom.Rectangle2D;
import java.awt.image.BufferedImage;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests covering {@link PersonSnapshot}, {@link CameraSettings}, and {@link ZoneStore}
 * including all conditional formatting, persistence, and error-recovery paths.
 */
public class ModelCoverageTest {

    // ── PersonSnapshot ──────────────────────────────────────────────────────

    @Test
    public void testPersonSnapshotConstructorsAndFormatting() {
        BufferedImage img = new BufferedImage(32, 32, BufferedImage.TYPE_INT_RGB);
        LocalDateTime ts = LocalDateTime.of(2026, 12, 15, 7, 30, 45);

        PersonSnapshot withReason = new PersonSnapshot(img, ts, "Ollie's Room", "FFT 3.2Hz + TX 0.94");
        assertEquals("Ollie's Room - 2026-12-15 07:30:45 [FFT 3.2Hz + TX 0.94]", withReason.toString());
        assertSame(img, withReason.image());

        PersonSnapshot noReason = new PersonSnapshot(img, ts, "Hallway");
        assertEquals("Hallway - 2026-12-15 07:30:45", noReason.toString());

        PersonSnapshot blankReason = new PersonSnapshot(img, ts, "Kitchen", "   ");
        assertEquals("Kitchen - 2026-12-15 07:30:45", blankReason.toString());

        PersonSnapshot nullCamAndReason = new PersonSnapshot(img, ts, null, null);
        assertEquals("2026-12-15 07:30:45", nullCamAndReason.toString());
    }

    // ── CameraSettings ──────────────────────────────────────────────────────

    @Test
    public void testCameraSettingsAllAccessorsAndRtspUrlVariants() {
        CameraSettings s = new CameraSettings();
        s.setName("Ollie's Room");
        s.setIp("192.168.1.41");
        s.setRtspPort(8554);
        s.setOnvifPort(2020);
        s.setRtspUsername("admin");
        s.setRtspPassword("secret");
        s.setOnvifUsername("onvifUser");
        s.setOnvifPassword("onvifPass");

        assertEquals("Ollie's Room", s.getName());
        assertEquals("192.168.1.41", s.getIp());
        assertEquals(8554, s.getRtspPort());
        assertEquals(2020, s.getOnvifPort());
        assertEquals("admin", s.getRtspUsername());
        assertEquals("secret", s.getRtspPassword());
        assertEquals("onvifUser", s.getOnvifUsername());
        assertEquals("onvifPass", s.getOnvifPassword());

        assertEquals("rtsp://192.168.1.41:8554/stream1", s.getRtspUrl(true));
        assertEquals("rtsp://192.168.1.41:8554/stream2", s.getRtspUrl(false));
    }

    // ── ZoneStore ───────────────────────────────────────────────────────────

    @Test
    public void testZoneStorePersistenceAndAllConditionalBranches(@TempDir Path tempDir) throws Exception {
        File storeFile = tempDir.resolve("camera_zones.json").toFile();
        ZoneStore store = new ZoneStore(storeFile);

        // Non-existent camera defaults to AI enabled and null zones
        assertNull(store.getZones("Unknown"));
        assertTrue(store.isAiMonitoringEnabled("Unknown"));

        // Clear on non-existent camera is a safe no-op (does not create file)
        store.clearZones("Unknown");
        assertFalse(storeFile.exists());

        // Set Monitoring ROI + Exclusion Zones + AI Monitoring flag
        store.setMonitoringRoi("Ollie's Room", new Rectangle2D.Double(0.1, 0.2, 0.5, 0.6));
        store.addExclusionZone("Ollie's Room", null); // ignored
        store.addExclusionZone("Ollie's Room", new Rectangle2D.Double(0.7, 0.1, 0.2, 0.2));
        store.setAiMonitoringEnabled("Front Garden", false);

        assertTrue(storeFile.isFile());
        assertFalse(store.isAiMonitoringEnabled("Front Garden"));
        assertTrue(store.isAiMonitoringEnabled("Ollie's Room"));

        // Reload into fresh ZoneStore instance and verify full round-trip
        ZoneStore reloaded = new ZoneStore(storeFile);
        ZoneStore.CameraZones ollie = reloaded.getZones("Ollie's Room");
        assertNotNull(ollie);
        assertNotNull(ollie.monitoringRoi);
        Rectangle2D.Double roiRect = ollie.monitoringRoi.toRect2D();
        assertEquals(0.1, roiRect.x, 1e-6);
        assertEquals(0.6, roiRect.height, 1e-6);
        assertEquals(1, ollie.exclusionZones.size());
        assertFalse(reloaded.isAiMonitoringEnabled("Front Garden"));

        // Clear ROI via null and clear all zones
        reloaded.setMonitoringRoi("Ollie's Room", null);
        assertNull(reloaded.getZones("Ollie's Room").monitoringRoi);
        reloaded.clearZones("Ollie's Room");
        assertTrue(reloaded.getZones("Ollie's Room").exclusionZones.isEmpty());

        // Corrupt JSON file loads gracefully without throwing
        Files.writeString(storeFile.toPath(), "{ not valid json !!!");
        ZoneStore corruptReload = new ZoneStore(storeFile);
        assertNull(corruptReload.getZones("Ollie's Room"));

        // Unwritable path on save logs warning without throwing
        ZoneStore unwritable = new ZoneStore(tempDir.toFile()); // directory, not regular file
        assertDoesNotThrow(() -> unwritable.setAiMonitoringEnabled("Cam", false));
    }

    // ── AppConfigStore ──────────────────────────────────────────────────────

    @Test
    public void testAppConfigStorePersistenceDefaultsAndClamping(@TempDir Path tempDir) throws Exception {
        File cfgFile = tempDir.resolve("app_config.json").toFile();
        AppConfigStore store = new AppConfigStore(cfgFile);

        // Verify defaults match clinical 5s Green->Yellow and 20s Yellow->Red + Dock OFF
        assertEquals(5, store.getWarningDelaySeconds());
        assertEquals(20, store.getConfirmDelaySeconds());
        assertEquals("OFF", store.getDockEdge());
        assertEquals("MEDIUM", store.getDockSize());
        assertTrue(store.isDockReserveSpace());
        assertTrue(store.isSuppressFamilyAlerts());
        assertFalse(cfgFile.exists());

        // Save custom timings, dock, and family suppression preferences and reload cleanly
        store.setEscalationDelays(10, 30);
        store.setDockSettings("right", "compact", false);
        store.setSuppressFamilyAlerts(false);
        assertTrue(cfgFile.isFile());
        AppConfigStore reloaded = new AppConfigStore(cfgFile);
        assertEquals(10, reloaded.getWarningDelaySeconds());
        assertEquals(30, reloaded.getConfirmDelaySeconds());
        assertEquals("RIGHT", reloaded.getDockEdge());
        assertEquals("COMPACT", reloaded.getDockSize());
        assertFalse(reloaded.isDockReserveSpace());
        assertFalse(reloaded.isSuppressFamilyAlerts());

        // Invalid dock values normalize safely
        reloaded.setDockSettings("diagonal", "gigantic", true);
        assertEquals("OFF", reloaded.getDockEdge());
        assertEquals("MEDIUM", reloaded.getDockSize());
        assertTrue(reloaded.isDockReserveSpace());

        // Legacy JSON without dock fields loads cleanly with defaults
        Files.writeString(cfgFile.toPath(), "{\"warningDelaySeconds\": 3, \"confirmDelaySeconds\": 15}");
        AppConfigStore legacy = new AppConfigStore(cfgFile);
        assertEquals(3, legacy.getWarningDelaySeconds());
        assertEquals(15, legacy.getConfirmDelaySeconds());
        assertEquals("OFF", legacy.getDockEdge());
        assertEquals("MEDIUM", legacy.getDockSize());
        assertTrue(legacy.isDockReserveSpace());

        // Out-of-range values clamp safely
        reloaded.setEscalationDelays(-5, 999);
        assertEquals(0, reloaded.getWarningDelaySeconds());
        assertEquals(300, reloaded.getConfirmDelaySeconds());

        // Corrupt JSON falls back cleanly to defaults
        Files.writeString(cfgFile.toPath(), "{ bad json");
        AppConfigStore corrupt = new AppConfigStore(cfgFile);
        assertEquals(5, corrupt.getWarningDelaySeconds());
        assertEquals(20, corrupt.getConfirmDelaySeconds());

        // Unwritable directory logs warning without throwing
        AppConfigStore unwritable = new AppConfigStore(tempDir.toFile());
        assertDoesNotThrow(() -> unwritable.setEscalationDelays(5, 20));
    }

    @Test
    public void testAppConfigStoreWhatsAppStatusFeedSettings(@TempDir Path tempDir) throws Exception {
        File cfgFile = tempDir.resolve("app_config.json").toFile();
        AppConfigStore store = new AppConfigStore(cfgFile);

        // Defaults (Issue #16)
        assertFalse(store.isWhatsAppEnabled());
        assertEquals("Monitor Alerts", store.getWhatsAppAlertsGroup());
        assertEquals("Monitor Status", store.getWhatsAppStatusGroup());
        assertEquals(60, store.getWhatsAppStatusIntervalMinutes());
        assertTrue(store.isWhatsAppQuietHoursEnabled());

        // Persist toggle (bonus), groups, interval, quiet hours
        store.setWhatsAppEnabled(true);
        store.setWhatsAppGroups("  Family Alerts ", "Status Feed");
        store.setWhatsAppStatusIntervalMinutes(240);
        store.setWhatsAppQuietHoursEnabled(false);
        AppConfigStore reloaded = new AppConfigStore(cfgFile);
        assertTrue(reloaded.isWhatsAppEnabled());
        assertEquals("Family Alerts", reloaded.getWhatsAppAlertsGroup());
        assertEquals("Status Feed", reloaded.getWhatsAppStatusGroup());
        assertEquals(240, reloaded.getWhatsAppStatusIntervalMinutes());
        assertFalse(reloaded.isWhatsAppQuietHoursEnabled());

        // Interval clamping: Off stays 0, tiny values clamp to 5 min, huge to 24h
        reloaded.setWhatsAppStatusIntervalMinutes(0);
        assertEquals(0, reloaded.getWhatsAppStatusIntervalMinutes());
        reloaded.setWhatsAppStatusIntervalMinutes(-7);
        assertEquals(0, reloaded.getWhatsAppStatusIntervalMinutes());
        reloaded.setWhatsAppStatusIntervalMinutes(1);
        assertEquals(5, reloaded.getWhatsAppStatusIntervalMinutes());
        reloaded.setWhatsAppStatusIntervalMinutes(99_999);
        assertEquals(1440, reloaded.getWhatsAppStatusIntervalMinutes());

        // Null group falls back to default; blank disables (empty string)
        reloaded.setWhatsAppGroups(null, "   ");
        assertEquals("Monitor Alerts", reloaded.getWhatsAppAlertsGroup());
        assertEquals("", reloaded.getWhatsAppStatusGroup());

        // Legacy config without WhatsApp fields keeps safe defaults
        Files.writeString(cfgFile.toPath(), "{\"warningDelaySeconds\": 5}");
        AppConfigStore legacy = new AppConfigStore(cfgFile);
        assertFalse(legacy.isWhatsAppEnabled());
        assertEquals("Monitor Status", legacy.getWhatsAppStatusGroup());
        assertEquals(60, legacy.getWhatsAppStatusIntervalMinutes());
    }
}

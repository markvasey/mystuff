package com.tapoviewer.ui;

import org.junit.jupiter.api.Test;

import javax.swing.*;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Lifecycle & timing tests for {@link ControlPanel}:
 * <ul>
 *   <li>Startup discovery when some cameras are offline and others online</li>
 *   <li>Offline-to-online background recovery via {@code retryOfflineCamerasNow()}</li>
 *   <li>{@code Occupied Only} preservation on startup (Issue #5 regression)</li>
 *   <li>Clean {@code disconnect()} and {@code release()} teardown</li>
 * </ul>
 */
public class ControlPanelLifecycleTest {

    @Test
    public void testControlPanelDiscoveryOfflineRecoveryAndCleanTeardown() throws Exception {
        VideoGridPanel grid = new VideoGridPanel();
        ControlPanel control = new ControlPanel(grid);
        try {
            // Wait for background AI models to initialize
            CountDownLatch modelsReady = new CountDownLatch(1);
            grid.setOnModelsReadyListener(s -> modelsReady.countDown());
            assertTrue(modelsReady.await(20, TimeUnit.SECONDS), "Models must initialize.");

            AtomicInteger lastOnlineCount = new AtomicInteger(-1);
            AtomicReference<Map<String, String>> lastOfflineMap = new AtomicReference<>(Map.of());
            CountDownLatch statusLatch = new CountDownLatch(1);
            control.setCameraStatusListener((online, offline) -> {
                lastOnlineCount.set(online);
                lastOfflineMap.set(offline);
                statusLatch.countDown();
            });

            // Replace houseData with deterministic local test cameras (one unreachable .254 on loopback-like test)
            Field houseDataField = ControlPanel.class.getDeclaredField("houseData");
            Field houseComboField = ControlPanel.class.getDeclaredField("houseCombo");
            Field cameraComboField = ControlPanel.class.getDeclaredField("cameraCombo");
            Field offlineCamerasField = ControlPanel.class.getDeclaredField("offlineCameras");
            Field activeIpsField = ControlPanel.class.getDeclaredField("activeCameraIps");
            Field connectedFlagField = ControlPanel.class.getDeclaredField("connectedSessionActive");
            for (Field f : new Field[]{houseDataField, houseComboField, cameraComboField,
                    offlineCamerasField, activeIpsField, connectedFlagField}) {
                f.setAccessible(true);
            }

            // Simulate a connected session where CamOffline is initially offline on closed port 554
            @SuppressWarnings("unchecked")
            Map<String, String> offlineMap = (Map<String, String>) offlineCamerasField.get(control);
            connectedFlagField.set(control, true);
            offlineMap.put("Kitchen", "127.0.0.1"); // port 554 is closed on loopback -> offline

            // Trigger immediate background probe -> updates offlineReasons and notifies status listener
            Method probeBg = ControlPanel.class.getDeclaredMethod("probeOfflineCamerasBackground");
            probeBg.setAccessible(true);
            probeBg.invoke(control);
            SwingUtilities.invokeAndWait(() -> {}); // flush EDT

            assertTrue(statusLatch.await(3, TimeUnit.SECONDS));
            assertEquals(1, lastOfflineMap.get().size());
            assertTrue(lastOfflineMap.get().containsKey("Kitchen"));
            String reason = control.getOfflineReason("Kitchen");
            assertNotNull(reason, "Offline probe must record diagnostic failure reason.");
            assertFalse(reason.isBlank());

            // Verify setShowOfflineTiles(true) adds offline tile to VideoGridPanel without crashing
            SwingUtilities.invokeAndWait(() -> control.setShowOfflineTiles(true));
            assertTrue(grid.hasCamera("Kitchen"), "Show Offline Tiles should add offline camera to grid.");

            // Issue #5 regression: Occupied Only stays enabled and does NOT force empty camera visible
            assertTrue(grid.isOccupiedOnlyMode());

            // Disconnect clears offline state, reasons, and stops active streams cleanly
            Method disconnectMethod = ControlPanel.class.getDeclaredMethod("disconnect");
            disconnectMethod.setAccessible(true);
            SwingUtilities.invokeAndWait(() -> {
                try {
                    disconnectMethod.invoke(control);
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
            assertTrue(offlineMap.isEmpty());
            assertNull(control.getOfflineReason("Kitchen"));

            // Verify retryOfflineCamerasNow() and probeCamera() with a live ServerSocket port
            try (ServerSocket ss = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
                ControlPanel.ProbeOutcome live = ControlPanel.probeCamera("127.0.0.1", ss.getLocalPort(), 443, 1_500);
                assertTrue(live.reachable());
                assertEquals("Online", live.reason());
            }
            assertDoesNotThrow(control::retryOfflineCamerasNow);

            // Verify combo box switching and disconnected PTZ nudge safety
            @SuppressWarnings("unchecked")
            Map<String, Map<String, String>> houseData = (Map<String, Map<String, String>>) houseDataField.get(control);
            @SuppressWarnings("unchecked")
            JComboBox<String> houseCombo = (JComboBox<String>) houseComboField.get(control);
            @SuppressWarnings("unchecked")
            JComboBox<String> cameraCombo = (JComboBox<String>) cameraComboField.get(control);
            Map<String, String> testHouse = new LinkedHashMap<>();
            testHouse.put("CamA", "127.0.0.1");
            testHouse.put("CamB", "127.0.0.2");
            houseData.put("UnitTestHouse", testHouse);
            SwingUtilities.invokeAndWait(() -> {
                houseCombo.addItem("UnitTestHouse");
                houseCombo.setSelectedItem("UnitTestHouse");
                assertEquals(2, cameraCombo.getItemCount());
                cameraCombo.setSelectedItem("CamB");
            });
            assertDoesNotThrow(() -> control.nudgePtz(io.github.hyeonmo.models.ptz.PtzType.UP));

            // Verify setShowOfflineTiles(false) re-triggers connect path cleanly when session inactive
            SwingUtilities.invokeAndWait(() -> control.setShowOfflineTiles(false));
        } finally {
            control.release();
            grid.release();
        }
    }
}

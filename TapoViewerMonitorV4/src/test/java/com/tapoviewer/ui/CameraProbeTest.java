package com.tapoviewer.ui;

import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.ServerSocket;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for {@link ControlPanel#probeCamera(String, int, int, int)} offline diagnostics
 * and retry timeout configuration (Issue #8).
 */
public class CameraProbeTest {

    @Test
    public void testOpenRtspPortReportsOnline() throws Exception {
        try (ServerSocket rtsp = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            ControlPanel.ProbeOutcome out = ControlPanel.probeCamera(
                    "127.0.0.1", rtsp.getLocalPort(), 1, 1_000);
            assertTrue(out.reachable());
            assertEquals("Online", out.reason());
        }
    }

    @Test
    public void testRefusedRtspWithLiveControlPortReportsRtspClosed() throws Exception {
        int closedPort;
        try (ServerSocket tmp = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            closedPort = tmp.getLocalPort();
        }
        try (ServerSocket ctrl = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            ControlPanel.ProbeOutcome out = ControlPanel.probeCamera(
                    "127.0.0.1", closedPort, ctrl.getLocalPort(), 1_000);
            assertFalse(out.reachable());
            assertTrue(out.reason().contains("RTSP closed") && out.reason().contains("Tapo alive"),
                    "Expected diagnostic indicating RTSP closed while Tapo control port is alive, got: " + out.reason());
        }
    }

    @Test
    public void testBothPortsRefusedReportsRtspRefused() throws Exception {
        int closedRtsp;
        int closedCtrl;
        try (ServerSocket a = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
             ServerSocket b = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            closedRtsp = a.getLocalPort();
            closedCtrl = b.getLocalPort();
        }
        ControlPanel.ProbeOutcome out = ControlPanel.probeCamera("127.0.0.1", closedRtsp, closedCtrl, 1_000);
        assertFalse(out.reachable());
        assertEquals("RTSP refused", out.reason());
    }

    @Test
    public void testBlankIpAndBackgroundProbeTimeout() {
        ControlPanel.ProbeOutcome blank = ControlPanel.probeCamera("  ", 1_000);
        assertFalse(blank.reachable());
        assertEquals("Invalid IP", blank.reason());

        assertTrue(ControlPanel.BACKGROUND_PROBE_TIMEOUT_MS >= 2_500,
                "Background offline probe timeout should be >= 2500ms so sleeping 2.4GHz Tapo cameras can wake and answer SYN+ACK.");
    }
}

package com.tapoviewer.ui;

import org.junit.jupiter.api.Test;

import java.awt.*;
import java.awt.image.BufferedImage;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for {@link SystemTelemetryMonitor} and {@link SystemTelemetryPanel}
 * covering `/proc/stat` parsing, `nvidia-smi` CSV parsing, history ring buffer,
 * listener dispatch, and headless rendering across normal/warning/alarm load bands.
 */
public class SystemTelemetryTest {

    @Test
    public void testProcStatParsingEdgeCases() {
        long[] full = SystemTelemetryMonitor.parseProcStatLine("cpu  100 20 30 400 50 0 0 0 0 0");
        assertNotNull(full);
        assertEquals(600L, full[0], "Total jiffies should sum all columns.");
        assertEquals(450L, full[1], "Idle should include idle + iowait.");

        long[] minimal = SystemTelemetryMonitor.parseProcStatLine("cpu  10 20 30 40");
        assertNotNull(minimal);
        assertEquals(100L, minimal[0]);
        assertEquals(40L, minimal[1]);

        assertNull(SystemTelemetryMonitor.parseProcStatLine(null));
        assertNull(SystemTelemetryMonitor.parseProcStatLine("cpu0 10 20 30 40"));
        assertNull(SystemTelemetryMonitor.parseProcStatLine("cpu 10 20"));
    }

    @Test
    public void testNvidiaSmiCsvParsingAndCompactBadges() {
        SystemTelemetryMonitor.GpuMetrics ok =
                SystemTelemetryMonitor.parseNvidiaSmiCsv("NVIDIA GeForce RTX 5060 Ti, 42, 2048, 16384, 54, 65.5");
        assertTrue(ok.available());
        assertEquals("NVIDIA GeForce RTX 5060 Ti", ok.name());
        assertEquals(42.0, ok.utilPercent(), 0.01);
        assertEquals(2048.0, ok.vramUsedMb(), 0.01);
        assertEquals(54.0, ok.tempC(), 0.01);
        assertEquals(65.5, ok.powerW(), 0.01);

        SystemTelemetryMonitor.GpuMetrics na =
                SystemTelemetryMonitor.parseNvidiaSmiCsv("RTX 5060 Ti, N/A, [Not Supported], 16384, 50");
        assertTrue(na.available());
        assertEquals(0.0, na.utilPercent(), 0.01);
        assertEquals(0.0, na.vramUsedMb(), 0.01);

        assertFalse(SystemTelemetryMonitor.parseNvidiaSmiCsv("invalid,line").available());
        assertFalse(SystemTelemetryMonitor.parseNvidiaSmiCsv("").available());
        assertFalse(SystemTelemetryMonitor.parseNvidiaSmiCsv(null).available());

        SystemTelemetryMonitor.Snapshot gpuSnap = new SystemTelemetryMonitor.Snapshot(
                25.0, 256, 4096, true, "RTX 5060 Ti", 45.0, 2048.0, 16384.0, 52.0, 48.0);
        String gpuBadge = gpuSnap.toCompactBadge();
        assertTrue(gpuBadge.contains("CPU 25%"));
        assertTrue(gpuBadge.contains("GPU 45%"));
        assertTrue(gpuBadge.contains("52°C"));

        SystemTelemetryMonitor.Snapshot cpuOnlySnap = new SystemTelemetryMonitor.Snapshot(
                18.0, 128, 2048, false, "No NVIDIA GPU", 0, 0, 0, 0, 0);
        String cpuBadge = cpuOnlySnap.toCompactBadge();
        assertTrue(cpuBadge.contains("GPU: N/A"));
        assertTrue(cpuBadge.contains("Heap 128MB"));
    }

    @Test
    public void testMonitorLifecycleHistoryAndHeadlessPanelPaint() throws Exception {
        SystemTelemetryMonitor monitor = new SystemTelemetryMonitor();
        List<SystemTelemetryMonitor.Snapshot> received = Collections.synchronizedList(new ArrayList<>());
        monitor.addListener(received::add);
        monitor.addListener(null); // null-safe
        assertEquals(1, received.size(), "addListener should immediately emit initial snapshot.");

        // Invoke pollOnce multiple times via reflection to exercise history buffer and ring wrap-around cleanly
        Method pollOnce = SystemTelemetryMonitor.class.getDeclaredMethod("pollOnce");
        pollOnce.setAccessible(true);
        for (int i = 0; i < 4; i++) {
            pollOnce.invoke(monitor);
            Thread.sleep(15);
        }
        assertEquals(4, monitor.getCpuHistory().length);
        assertEquals(4, monitor.getGpuHistory().length);
        assertTrue(received.size() >= 5);

        // Headless render of SystemTelemetryPanel across normal, warn (>=70%), and alarm (>=88%) bands
        SystemTelemetryPanel panel = new SystemTelemetryPanel(monitor);
        panel.setSize(420, 300);

        BufferedImage img = new BufferedImage(420, 300, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g2 = img.createGraphics();
        try {
            // Paint with real polled snapshot (GPU unavailable inside sandbox)
            panel.paintComponent(g2);

            // Inject high-load GPU snapshot with >34-char name to cover truncation + warn/alarm colors
            Field latestField = SystemTelemetryMonitor.class.getDeclaredField("latest");
            latestField.setAccessible(true);
            latestField.set(monitor, new SystemTelemetryMonitor.Snapshot(
                    92.0, 1024, 4096, true,
                    "NVIDIA GeForce RTX 5060 Ti Founders Edition Super Long Name",
                    75.0, 14000.0, 16384.0, 72.0, 145.0));
            panel.paintComponent(g2);

            // Also paint with null monitor
            SystemTelemetryPanel nullPanel = new SystemTelemetryPanel(null);
            nullPanel.setSize(300, 180);
            nullPanel.paintComponent(g2);
        } finally {
            g2.dispose();
            monitor.shutdown();
        }
    }
}

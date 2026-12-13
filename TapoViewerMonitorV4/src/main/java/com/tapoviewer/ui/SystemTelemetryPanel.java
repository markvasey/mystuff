package com.tapoviewer.ui;

import javax.swing.*;
import java.awt.*;

/**
 * Sleek dark telemetry tile rendered inside any spare camera grid cell (e.g., cell #9
 * in a 3×3 grid showing 8 cameras). Displays live GPU utilization, VRAM, temperature,
 * power draw, CPU load, JVM heap, and a 90-second dual GPU/CPU trend sparkline.
 */
public class SystemTelemetryPanel extends JPanel {
    private static final Font FONT_TITLE  = new Font("SansSerif", Font.BOLD, 13);
    private static final Font FONT_SUB    = new Font("Monospaced", Font.PLAIN, 11);
    private static final Font FONT_METRIC = new Font("Monospaced", Font.BOLD, 12);
    private static final BasicStroke STROKE_BORDER = new BasicStroke(1.2f);
    private static final BasicStroke STROKE_LINE   = new BasicStroke(2.0f);

    private final SystemTelemetryMonitor monitor;

    public SystemTelemetryPanel(SystemTelemetryMonitor monitor) {
        this.monitor = monitor;
        setBackground(DarkTheme.BG_SURFACE);
        if (monitor != null) {
            monitor.addListener(snap -> SwingUtilities.invokeLater(this::repaint));
        }
    }

    @Override
    protected void paintComponent(Graphics g) {
        super.paintComponent(g);
        Graphics2D g2 = (Graphics2D) g;
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);

        int w = getWidth();
        int h = getHeight();
        int pad = 14;

        // Card container
        g2.setColor(DarkTheme.BG_DARKEST);
        g2.fillRect(0, 0, w, h);
        g2.setColor(DarkTheme.BG_SURFACE);
        g2.fillRoundRect(4, 4, w - 8, h - 8, 12, 12);
        g2.setColor(DarkTheme.BORDER_SUBTLE);
        g2.setStroke(STROKE_BORDER);
        g2.drawRoundRect(4, 4, w - 9, h - 9, 12, 12);

        SystemTelemetryMonitor.Snapshot snap = (monitor != null)
                ? monitor.getLatest()
                : SystemTelemetryMonitor.Snapshot.initial();

        int y = pad + 14;

        // Header
        g2.setFont(FONT_TITLE);
        g2.setColor(DarkTheme.ACCENT_SKY);
        g2.drawString("SYSTEM TELEMETRY", pad, y);

        g2.setFont(FONT_SUB);
        g2.setColor(DarkTheme.TEXT_MUTED);
        String gpuHeader = snap.gpuName();
        if (gpuHeader.length() > 34) gpuHeader = gpuHeader.substring(0, 34) + "...";
        y += 16;
        g2.drawString(gpuHeader, pad, y);

        int barW = Math.max(60, w - pad * 2);
        int barH = 12;

        // GPU Utilization bar
        y += 22;
        String gpuLabel = snap.gpuAvailable()
                ? String.format("GPU  %3.0f%%  |  %.0f°C  |  %.0fW", snap.gpuUtilPercent(), snap.gpuTempC(), snap.gpuPowerW())
                : "GPU  N/A (CPU Fallback)";
        drawGauge(g2, pad, y, barW, barH, gpuLabel, snap.gpuUtilPercent() / 100.0,
                loadColor(snap.gpuUtilPercent(), DarkTheme.STATUS_OK));

        // VRAM bar
        y += 34;
        double vramFrac = (snap.vramTotalMb() > 0) ? (snap.vramUsedMb() / snap.vramTotalMb()) : 0.0;
        String vramLabel = snap.gpuAvailable()
                ? String.format("VRAM %.1f / %.1f GB (%2.0f%%)",
                snap.vramUsedMb() / 1024.0, snap.vramTotalMb() / 1024.0, vramFrac * 100.0)
                : "VRAM N/A";
        drawGauge(g2, pad, y, barW, barH, vramLabel, vramFrac,
                loadColor(vramFrac * 100.0, new Color(168, 85, 247)));

        // CPU Utilization bar
        y += 34;
        String cpuLabel = String.format("CPU  %3.0f%%  |  Heap %d / %d MB",
                snap.cpuPercent(), snap.heapUsedMb(), snap.heapMaxMb());
        drawGauge(g2, pad, y, barW, barH, cpuLabel, snap.cpuPercent() / 100.0,
                loadColor(snap.cpuPercent(), DarkTheme.ACCENT_SKY));

        // Live 90s Dual Sparkline Graph in remaining space
        int graphTop = y + 26;
        int graphH = h - graphTop - pad;
        if (graphH >= 36 && monitor != null) {
            drawHistoryGraph(g2, pad, graphTop, barW, graphH);
        }
    }

    private void drawGauge(Graphics2D g2, int x, int y, int w, int h,
                           String label, double fraction, Color fillColor) {
        double clamped = Math.max(0.0, Math.min(1.0, fraction));
        g2.setFont(FONT_METRIC);
        g2.setColor(DarkTheme.TEXT_PRIMARY);
        g2.drawString(label, x, y);

        int by = y + 5;
        g2.setColor(DarkTheme.BG_DARKEST);
        g2.fillRoundRect(x, by, w, h, 6, 6);
        int fillW = (int) Math.round(w * clamped);
        if (fillW > 0) {
            g2.setColor(fillColor);
            g2.fillRoundRect(x, by, Math.max(4, fillW), h, 6, 6);
        }
        g2.setColor(DarkTheme.BORDER_SUBTLE);
        g2.setStroke(STROKE_BORDER);
        g2.drawRoundRect(x, by, w, h, 6, 6);
    }

    private void drawHistoryGraph(Graphics2D g2, int x, int y, int w, int h) {
        g2.setColor(DarkTheme.BG_DARKEST);
        g2.fillRoundRect(x, y, w, h, 8, 8);
        g2.setColor(DarkTheme.BORDER_SUBTLE);
        g2.setStroke(STROKE_BORDER);
        g2.drawRoundRect(x, y, w, h, 8, 8);

        // 50% dashed reference guide
        int midY = y + h / 2;
        g2.setColor(new Color(46, 62, 88, 120));
        g2.drawLine(x + 4, midY, x + w - 4, midY);

        // Legend
        g2.setFont(FONT_SUB);
        g2.setColor(DarkTheme.STATUS_OK);
        g2.drawString("GPU%", x + 8, y + 13);
        g2.setColor(DarkTheme.ACCENT_SKY);
        g2.drawString("CPU%", x + 46, y + 13);

        float[] gpuHist = monitor.getGpuHistory();
        float[] cpuHist = monitor.getCpuHistory();
        int n = Math.min(gpuHist.length, cpuHist.length);
        if (n < 2) return;

        int plotX = x + 6;
        int plotW = w - 12;
        int plotTop = y + 18;
        int plotH = Math.max(10, h - 24);
        int baseY = plotTop + plotH;

        g2.setStroke(STROKE_LINE);
        // CPU trace (sky blue)
        g2.setColor(DarkTheme.ACCENT_SKY);
        for (int i = 1; i < n; i++) {
            int x1 = plotX + (i - 1) * plotW / (SystemTelemetryMonitor.HISTORY_CAPACITY - 1);
            int x2 = plotX + i * plotW / (SystemTelemetryMonitor.HISTORY_CAPACITY - 1);
            int y1 = baseY - (int) (Math.min(100f, cpuHist[i - 1]) / 100f * plotH);
            int y2 = baseY - (int) (Math.min(100f, cpuHist[i]) / 100f * plotH);
            g2.drawLine(x1, y1, x2, y2);
        }

        // GPU trace (emerald)
        g2.setColor(DarkTheme.STATUS_OK);
        for (int i = 1; i < n; i++) {
            int x1 = plotX + (i - 1) * plotW / (SystemTelemetryMonitor.HISTORY_CAPACITY - 1);
            int x2 = plotX + i * plotW / (SystemTelemetryMonitor.HISTORY_CAPACITY - 1);
            int y1 = baseY - (int) (Math.min(100f, gpuHist[i - 1]) / 100f * plotH);
            int y2 = baseY - (int) (Math.min(100f, gpuHist[i]) / 100f * plotH);
            g2.drawLine(x1, y1, x2, y2);
        }
    }

    private static Color loadColor(double pct, Color normalColor) {
        if (pct >= 88.0) return DarkTheme.STATUS_ALARM;
        if (pct >= 70.0) return DarkTheme.STATUS_WARN;
        return normalColor;
    }
}

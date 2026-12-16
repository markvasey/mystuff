package com.tapoviewer.ui;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.awt.*;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * Manages built-in edge-docking ("Dock Strip Mode") for {@link MainFrame} on Linux X11
 * and other platforms (GitHub Issue #13).
 *
 * <p>Computes exact edge-snapped window geometry respecting existing desktop panels/insets,
 * and on Linux X11 optionally applies EWMH {@code _NET_WM_WINDOW_TYPE_DOCK} +
 * {@code _NET_WM_STRUT_PARTIAL} / {@code _NET_WM_STRUT} via {@code xdotool}/{@code xprop}
 * so maximized windows on GNOME / Pop!_OS never overlap the docked camera strip.</p>
 */
public class DockManager {
    private static final Logger logger = LoggerFactory.getLogger(DockManager.class);
    private static final long CMD_TIMEOUT_MS = 1_500L;

    public enum DockEdge {
        OFF("Off", "Off"),
        LEFT("Left", "L"),
        RIGHT("Right", "R"),
        TOP("Top", "T"),
        BOTTOM("Bottom", "B");

        private final String label;
        private final String shortLabel;

        DockEdge(String label, String shortLabel) {
            this.label = label;
            this.shortLabel = shortLabel;
        }

        public boolean isDocked() { return this != OFF; }
        public boolean isVertical() { return this == LEFT || this == RIGHT; }
        public boolean isHorizontal() { return this == TOP || this == BOTTOM; }
        public String getShortLabel() { return shortLabel; }

        /** Cycles among the 4 docked edges (Left → Right → Top → Bottom → Left). */
        public DockEdge nextDockedEdge() {
            return switch (this) {
                case LEFT -> RIGHT;
                case RIGHT -> TOP;
                case TOP -> BOTTOM;
                case BOTTOM, OFF -> LEFT;
            };
        }

        public static DockEdge fromName(String name) {
            if (name == null || name.isBlank()) return OFF;
            try {
                return DockEdge.valueOf(name.trim().toUpperCase());
            } catch (IllegalArgumentException e) {
                return OFF;
            }
        }

        @Override
        public String toString() { return label; }
    }

    public enum StripSize {
        COMPACT("Compact", "S", 220, 160),
        MEDIUM("Medium", "M", 280, 210),
        LARGE("Large", "L", 340, 260);

        private final String label;
        private final String shortLabel;
        private final int verticalWidthPx;
        private final int horizontalHeightPx;

        StripSize(String label, String shortLabel, int verticalWidthPx, int horizontalHeightPx) {
            this.label = label;
            this.shortLabel = shortLabel;
            this.verticalWidthPx = verticalWidthPx;
            this.horizontalHeightPx = horizontalHeightPx;
        }

        public String getShortLabel() { return shortLabel; }
        public int getVerticalWidthPx() { return verticalWidthPx; }
        public int getHorizontalHeightPx() { return horizontalHeightPx; }

        public int thicknessFor(DockEdge edge) {
            if (edge == null || !edge.isDocked()) return verticalWidthPx;
            return edge.isVertical() ? verticalWidthPx : horizontalHeightPx;
        }

        public StripSize next() {
            StripSize[] vals = values();
            return vals[(ordinal() + 1) % vals.length];
        }

        public static StripSize fromName(String name) {
            if (name == null || name.isBlank()) return MEDIUM;
            try {
                return StripSize.valueOf(name.trim().toUpperCase());
            } catch (IllegalArgumentException e) {
                return MEDIUM;
            }
        }

        @Override
        public String toString() { return label; }
    }

    /** Formats the action-oriented dock-edge cycle button label (shows the destination edge). */
    public static String formatMoveEdgeLabel(DockEdge current, boolean horizontal) {
        DockEdge next = (current != null ? current : DockEdge.OFF).nextDockedEdge();
        return horizontal ? ("Move → " + next) : ("→" + next.getShortLabel());
    }

    /** Formats the action-oriented strip-size cycle button label (shows the next size). */
    public static String formatNextSizeLabel(StripSize current, boolean horizontal) {
        StripSize next = (current != null ? current : StripSize.MEDIUM).next();
        return horizontal ? ("Size → " + next) : ("→" + next.getShortLabel());
    }

    private final ExecutorService x11Executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "x11-dock-strut");
        t.setDaemon(true);
        return t;
    });

    private volatile String activeWindowId;

    /**
     * Computes the exact edge-docked window bounds within a monitor's usable work area
     * (screen bounds minus existing OS panels/taskbar insets), capping strip thickness
     * at 45% of the monitor axis so it can never consume the entire display.
     */
    public static Rectangle computeDockBounds(DockEdge edge, StripSize size,
                                              Rectangle screenBounds, Insets screenInsets) {
        if (edge == null || !edge.isDocked() || screenBounds == null) {
            return screenBounds != null ? new Rectangle(screenBounds) : new Rectangle(0, 0, 1280, 720);
        }
        StripSize effectiveSize = (size != null) ? size : StripSize.MEDIUM;
        Insets ins = (screenInsets != null) ? screenInsets : new Insets(0, 0, 0, 0);

        int workX = screenBounds.x + ins.left;
        int workY = screenBounds.y + ins.top;
        int workW = Math.max(200, screenBounds.width - ins.left - ins.right);
        int workH = Math.max(160, screenBounds.height - ins.top - ins.bottom);

        int requested = effectiveSize.thicknessFor(edge);
        return switch (edge) {
            case LEFT -> {
                int w = Math.min(requested, Math.max(180, (int) Math.round(workW * 0.45)));
                yield new Rectangle(workX, workY, w, workH);
            }
            case RIGHT -> {
                int w = Math.min(requested, Math.max(180, (int) Math.round(workW * 0.45)));
                yield new Rectangle(workX + workW - w, workY, w, workH);
            }
            case TOP -> {
                int h = Math.min(requested, Math.max(140, (int) Math.round(workH * 0.45)));
                yield new Rectangle(workX, workY, workW, h);
            }
            case BOTTOM -> {
                int h = Math.min(requested, Math.max(140, (int) Math.round(workH * 0.45)));
                yield new Rectangle(workX, workY + workH - h, workW, h);
            }
            case OFF -> new Rectangle(workX, workY, workW, workH);
        };
    }

    /**
     * Computes the 12-element EWMH {@code _NET_WM_STRUT_PARTIAL} cardinal array:
     * {@code [left, right, top, bottom, left_start_y, left_end_y, right_start_y, right_end_y,
     * top_start_x, top_end_x, bottom_start_x, bottom_end_x]}.
     *
     * <p>Per EWMH specification, strut depths are measured from the root screen edges
     * ({@code rootBounds}), so any pre-existing OS panel along the same edge is included.</p>
     */
    public static long[] computeNetWmStrutPartial(DockEdge edge, Rectangle dockBounds, Rectangle rootBounds) {
        long[] strut = new long[12];
        if (edge == null || !edge.isDocked() || dockBounds == null || rootBounds == null) {
            return strut;
        }
        int rootRight = rootBounds.x + rootBounds.width;
        int rootBottom = rootBounds.y + rootBounds.height;

        switch (edge) {
            case LEFT -> {
                strut[0] = Math.max(0, (dockBounds.x + dockBounds.width) - rootBounds.x);
                strut[4] = Math.max(0, dockBounds.y);
                strut[5] = Math.max(strut[4], dockBounds.y + dockBounds.height - 1);
            }
            case RIGHT -> {
                strut[1] = Math.max(0, rootRight - dockBounds.x);
                strut[6] = Math.max(0, dockBounds.y);
                strut[7] = Math.max(strut[6], dockBounds.y + dockBounds.height - 1);
            }
            case TOP -> {
                strut[2] = Math.max(0, (dockBounds.y + dockBounds.height) - rootBounds.y);
                strut[8] = Math.max(0, dockBounds.x);
                strut[9] = Math.max(strut[8], dockBounds.x + dockBounds.width - 1);
            }
            case BOTTOM -> {
                strut[3] = Math.max(0, rootBottom - dockBounds.y);
                strut[10] = Math.max(0, dockBounds.x);
                strut[11] = Math.max(strut[10], dockBounds.x + dockBounds.width - 1);
            }
            case OFF -> {}
        }
        return strut;
    }

    /** Formats a cardinal array as a comma-separated string for {@code xprop -set}. */
    public static String formatCardinalList(long[] values) {
        if (values == null || values.length == 0) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < values.length; i++) {
            if (i > 0) sb.append(',');
            sb.append(values[i]);
        }
        return sb.toString();
    }

    /** Returns {@code true} when running under an X11 desktop session on Linux. */
    public static boolean isX11Desktop() {
        String os = System.getProperty("os.name", "").toLowerCase();
        if (!os.contains("linux")) return false;
        String display = System.getenv("DISPLAY");
        if (display == null || display.isBlank()) return false;
        String sessionType = System.getenv("XDG_SESSION_TYPE");
        return sessionType == null || sessionType.isBlank() || sessionType.equalsIgnoreCase("x11");
    }

    /**
     * Asynchronously applies or clears the X11 dock window type &amp; EWMH screen-space strut.
     * Safe no-op on Wayland, Windows/macOS, or headless test environments.
     */
    public void applyX11StrutAsync(String windowTitle, DockEdge edge, boolean reserveSpace,
                                   Rectangle dockBounds, Rectangle rootBounds) {
        if (!isX11Desktop() || GraphicsEnvironment.isHeadless()) {
            return;
        }
        long[] strutPartial = (edge != null && edge.isDocked() && reserveSpace)
                ? computeNetWmStrutPartial(edge, dockBounds, rootBounds)
                : null;
        Rectangle boundsCopy = (dockBounds != null) ? new Rectangle(dockBounds) : null;

        x11Executor.submit(() -> {
            try {
                // Brief settle wait so the newly mapped Swing JFrame appears in the X11 window tree
                Thread.sleep(120);
                String wid = resolveWindowId(windowTitle);
                if (wid == null) {
                    logger.debug("DockManager: could not locate X11 window id for '{}'", windowTitle);
                    return;
                }
                activeWindowId = wid;

                if (strutPartial != null) {
                    long[] legacyStrut = {strutPartial[0], strutPartial[1], strutPartial[2], strutPartial[3]};
                    // Per EWMH spec, _NET_WM_WINDOW_TYPE must be set while unmapped so Mutter/GNOME Shell
                    // cleanly unmanages the initial NORMAL window (avoiding leaked ghost icons in Cosmic Dock)
                    // and manages the remapped window as a true DOCK from birth.
                    runTool("xdotool", "windowunmap", "--sync", wid);
                    runTool("xprop", "-id", wid,
                            "-f", "_NET_WM_WINDOW_TYPE", "32a",
                            "-set", "_NET_WM_WINDOW_TYPE", "_NET_WM_WINDOW_TYPE_DOCK");
                    runTool("xprop", "-id", wid,
                            "-f", "_NET_WM_STRUT_PARTIAL", "32c",
                            "-set", "_NET_WM_STRUT_PARTIAL", formatCardinalList(strutPartial));
                    runTool("xprop", "-id", wid,
                            "-f", "_NET_WM_STRUT", "32c",
                            "-set", "_NET_WM_STRUT", formatCardinalList(legacyStrut));
                    runTool("xdotool", "windowmap", "--sync", wid);
                    if (boundsCopy != null) {
                        runTool("xdotool", "windowmove", wid,
                                String.valueOf(boundsCopy.x), String.valueOf(boundsCopy.y));
                        runTool("xdotool", "windowsize", wid,
                                String.valueOf(boundsCopy.width), String.valueOf(boundsCopy.height));
                    }
                    logger.info("DockManager: reserved X11 edge {} (wid={}, strut={})",
                            edge, wid, formatCardinalList(legacyStrut));
                } else {
                    clearStrutForWindow(wid, true);
                }
            } catch (Exception e) {
                logger.debug("DockManager: X11 strut update skipped ({})", e.getMessage());
            }
        });
    }

    /** Synchronously clears any active X11 strut without changing window type (safe before {@code dispose()}). */
    public void clearX11StrutSync(String windowTitle) {
        clearX11StrutSync(windowTitle, false);
    }

    /**
     * Synchronously clears any active X11 strut. Pass {@code restoreNormalWindowType = false} when the
     * frame is about to be disposed so GNOME/Pop!_OS Cosmic Dock does not register a duplicate icon for
     * the dying X11 window.
     */
    public void clearX11StrutSync(String windowTitle, boolean restoreNormalWindowType) {
        if (!isX11Desktop() || GraphicsEnvironment.isHeadless()) {
            return;
        }
        Future<?> f = x11Executor.submit(() -> {
            String wid = activeWindowId != null ? activeWindowId : resolveWindowId(windowTitle);
            if (wid != null) {
                clearStrutForWindow(wid, restoreNormalWindowType);
                activeWindowId = null;
            }
        });
        try {
            f.get(400, TimeUnit.MILLISECONDS);
        } catch (Exception ignored) {
        }
    }

    public void shutdown() {
        x11Executor.shutdownNow();
    }

    private void clearStrutForWindow(String wid, boolean restoreNormalWindowType) {
        if (restoreNormalWindowType) {
            runTool("xdotool", "windowunmap", "--sync", wid);
            runTool("xprop", "-id", wid, "-remove", "_NET_WM_STRUT_PARTIAL");
            runTool("xprop", "-id", wid, "-remove", "_NET_WM_STRUT");
            runTool("xprop", "-id", wid,
                    "-f", "_NET_WM_WINDOW_TYPE", "32a",
                    "-set", "_NET_WM_WINDOW_TYPE", "_NET_WM_WINDOW_TYPE_NORMAL");
            runTool("xdotool", "windowmap", "--sync", wid);
        } else {
            runTool("xprop", "-id", wid, "-remove", "_NET_WM_STRUT_PARTIAL");
            runTool("xprop", "-id", wid, "-remove", "_NET_WM_STRUT");
        }
        logger.debug("DockManager: cleared X11 strut on wid={} (restoreNormal={})", wid, restoreNormalWindowType);
    }

    private String resolveWindowId(String windowTitle) {
        long pid = ProcessHandle.current().pid();
        String out = runToolOutput("xdotool", "search", "--onlyvisible", "--pid", String.valueOf(pid));
        String wid = parseLastWindowId(out);
        if (wid != null) return wid;
        if (windowTitle != null && !windowTitle.isBlank()) {
            out = runToolOutput("xdotool", "search", "--onlyvisible", "--name", windowTitle);
            wid = parseLastWindowId(out);
        }
        return wid;
    }

    /** Parses the last numeric X11 window ID line from {@code xdotool search} output. */
    static String parseLastWindowId(String output) {
        if (output == null || output.isBlank()) return null;
        String last = null;
        for (String line : output.split("\\R")) {
            String trimmed = line.trim();
            if (!trimmed.isEmpty() && trimmed.chars().allMatch(Character::isDigit)) {
                last = trimmed;
            }
        }
        return last;
    }

    private static void runTool(String... cmd) {
        runToolOutput(cmd);
    }

    private static String runToolOutput(String... cmd) {
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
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
            if (!p.waitFor(CMD_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                p.destroyForcibly();
                return null;
            }
            return p.exitValue() == 0 ? sb.toString() : null;
        } catch (Exception e) {
            return null;
        }
    }
}

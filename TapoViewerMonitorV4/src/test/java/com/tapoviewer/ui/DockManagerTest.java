package com.tapoviewer.ui;

import com.tapoviewer.ui.DockManager.DockEdge;
import com.tapoviewer.ui.DockManager.StripSize;
import org.junit.jupiter.api.Test;

import javax.swing.*;
import java.awt.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for {@link DockManager} edge-strip geometry, EWMH X11 strut calculations,
 * enum parsing/cycling, and {@link VideoGridPanel} strip layout transitions (Issue #13).
 */
public class DockManagerTest {

    @Test
    public void testDockEdgeAndStripSizeParsingAndCycling() {
        assertEquals(DockEdge.OFF, DockEdge.fromName(null));
        assertEquals(DockEdge.OFF, DockEdge.fromName("unknown"));
        assertEquals(DockEdge.LEFT, DockEdge.fromName("left"));
        assertEquals(DockEdge.RIGHT, DockEdge.fromName(" RIGHT "));
        assertEquals(DockEdge.TOP, DockEdge.fromName("top"));
        assertEquals(DockEdge.BOTTOM, DockEdge.fromName("Bottom"));

        assertFalse(DockEdge.OFF.isDocked());
        assertTrue(DockEdge.LEFT.isDocked());
        assertTrue(DockEdge.LEFT.isVertical());
        assertFalse(DockEdge.LEFT.isHorizontal());
        assertTrue(DockEdge.TOP.isHorizontal());
        assertFalse(DockEdge.TOP.isVertical());

        assertEquals(DockEdge.RIGHT, DockEdge.LEFT.nextDockedEdge());
        assertEquals(DockEdge.TOP, DockEdge.RIGHT.nextDockedEdge());
        assertEquals(DockEdge.BOTTOM, DockEdge.TOP.nextDockedEdge());
        assertEquals(DockEdge.LEFT, DockEdge.BOTTOM.nextDockedEdge());
        assertEquals(DockEdge.LEFT, DockEdge.OFF.nextDockedEdge());

        assertEquals(StripSize.MEDIUM, StripSize.fromName(null));
        assertEquals(StripSize.MEDIUM, StripSize.fromName("invalid"));
        assertEquals(StripSize.COMPACT, StripSize.fromName("compact"));
        assertEquals(StripSize.LARGE, StripSize.fromName("LARGE"));

        assertEquals(220, StripSize.COMPACT.thicknessFor(DockEdge.LEFT));
        assertEquals(160, StripSize.COMPACT.thicknessFor(DockEdge.TOP));
        assertEquals(280, StripSize.MEDIUM.thicknessFor(DockEdge.RIGHT));
        assertEquals(210, StripSize.MEDIUM.thicknessFor(DockEdge.BOTTOM));
        assertEquals(340, StripSize.LARGE.thicknessFor(DockEdge.RIGHT));
        assertEquals(260, StripSize.LARGE.thicknessFor(DockEdge.TOP));

        assertEquals(StripSize.MEDIUM, StripSize.COMPACT.next());
        assertEquals(StripSize.LARGE, StripSize.MEDIUM.next());
        assertEquals(StripSize.COMPACT, StripSize.LARGE.next());

        // Action-oriented dock header labels show the destination edge / next size
        assertEquals("→R", DockManager.formatMoveEdgeLabel(DockEdge.LEFT, false));
        assertEquals("→T", DockManager.formatMoveEdgeLabel(DockEdge.RIGHT, false));
        assertEquals("Move → Bottom", DockManager.formatMoveEdgeLabel(DockEdge.TOP, true));
        assertEquals("Move → Left", DockManager.formatMoveEdgeLabel(DockEdge.BOTTOM, true));
        assertEquals("→M", DockManager.formatNextSizeLabel(StripSize.COMPACT, false));
        assertEquals("→L", DockManager.formatNextSizeLabel(StripSize.MEDIUM, false));
        assertEquals("Size → Compact", DockManager.formatNextSizeLabel(StripSize.LARGE, true));
    }

    @Test
    public void testComputeDockBoundsRespectsMonitorInsetsAndClamping() {
        // Matches Pop!_OS 1920x1080 desktop with 32px top bar and 57px bottom dock
        Rectangle screen = new Rectangle(0, 0, 1920, 1080);
        Insets insets = new Insets(32, 0, 57, 0);

        assertEquals(new Rectangle(0, 32, 280, 991),
                DockManager.computeDockBounds(DockEdge.LEFT, StripSize.MEDIUM, screen, insets));
        assertEquals(new Rectangle(1700, 32, 220, 991),
                DockManager.computeDockBounds(DockEdge.RIGHT, StripSize.COMPACT, screen, insets));
        assertEquals(new Rectangle(0, 32, 1920, 210),
                DockManager.computeDockBounds(DockEdge.TOP, StripSize.MEDIUM, screen, insets));
        assertEquals(new Rectangle(0, 763, 1920, 260),
                DockManager.computeDockBounds(DockEdge.BOTTOM, StripSize.LARGE, screen, insets));

        // Narrow screen clamps strip thickness to <= 45% of axis
        Rectangle tinyScreen = new Rectangle(0, 0, 600, 400);
        Rectangle clampedLeft = DockManager.computeDockBounds(DockEdge.LEFT, StripSize.LARGE, tinyScreen, new Insets(0, 0, 0, 0));
        assertEquals(270, clampedLeft.width);
    }

    @Test
    public void testComputeNetWmStrutPartialAllEdges() {
        Rectangle root = new Rectangle(0, 0, 1920, 1080);
        Insets insets = new Insets(32, 0, 57, 0);

        // LEFT: left=280, y=[32..1022]
        Rectangle leftBounds = DockManager.computeDockBounds(DockEdge.LEFT, StripSize.MEDIUM, root, insets);
        assertArrayEquals(new long[]{280, 0, 0, 0, 32, 1022, 0, 0, 0, 0, 0, 0},
                DockManager.computeNetWmStrutPartial(DockEdge.LEFT, leftBounds, root));

        // RIGHT: right=220, y=[32..1022]
        Rectangle rightBounds = DockManager.computeDockBounds(DockEdge.RIGHT, StripSize.COMPACT, root, insets);
        assertArrayEquals(new long[]{0, 220, 0, 0, 0, 0, 32, 1022, 0, 0, 0, 0},
                DockManager.computeNetWmStrutPartial(DockEdge.RIGHT, rightBounds, root));

        // TOP: top=32+210=242, x=[0..1919]
        Rectangle topBounds = DockManager.computeDockBounds(DockEdge.TOP, StripSize.MEDIUM, root, insets);
        assertArrayEquals(new long[]{0, 0, 242, 0, 0, 0, 0, 0, 0, 1919, 0, 0},
                DockManager.computeNetWmStrutPartial(DockEdge.TOP, topBounds, root));

        // BOTTOM: bottom=57+260=317, x=[0..1919]
        Rectangle bottomBounds = DockManager.computeDockBounds(DockEdge.BOTTOM, StripSize.LARGE, root, insets);
        assertArrayEquals(new long[]{0, 0, 0, 317, 0, 0, 0, 0, 0, 0, 0, 1919},
                DockManager.computeNetWmStrutPartial(DockEdge.BOTTOM, bottomBounds, root));

        // OFF: all zeros
        assertArrayEquals(new long[12],
                DockManager.computeNetWmStrutPartial(DockEdge.OFF, leftBounds, root));

        assertEquals("0,220,0,0", DockManager.formatCardinalList(new long[]{0, 220, 0, 0}));
        assertEquals("", DockManager.formatCardinalList(new long[0]));
        assertEquals("83886085", DockManager.parseLastWindowId("12345\n  83886085 \n"));
        assertNull(DockManager.parseLastWindowId("not-a-number"));
        assertNull(DockManager.parseLastWindowId(null));

        // clearX11StrutSync overloads are safe no-ops in headless/non-X11 test runs
        DockManager dm = new DockManager();
        try {
            assertDoesNotThrow(() -> dm.clearX11StrutSync("TapoViewerMonitor V4"));
            assertDoesNotThrow(() -> dm.clearX11StrutSync("TapoViewerMonitor V4", false));
            assertDoesNotThrow(() -> dm.clearX11StrutSync("TapoViewerMonitor V4", true));
        } finally {
            dm.shutdown();
        }
    }

    @Test
    public void testVideoGridStripDimensionsAndOrientationSwitching() throws Exception {
        assertArrayEquals(new int[]{4, 1}, VideoGridPanel.computeStripDimensions(4, VideoGridPanel.StripOrientation.VERTICAL));
        assertArrayEquals(new int[]{1, 4}, VideoGridPanel.computeStripDimensions(4, VideoGridPanel.StripOrientation.HORIZONTAL));
        assertArrayEquals(new int[]{1, 1}, VideoGridPanel.computeStripDimensions(0, VideoGridPanel.StripOrientation.VERTICAL));
        assertArrayEquals(new int[]{2, 2}, VideoGridPanel.computeStripDimensions(4, VideoGridPanel.StripOrientation.NONE));

        // 2 cameras in a 280x950 vertical strip pack tightly to 16:9 (280x158), not 280x473
        assertArrayEquals(new int[]{280, 158},
                VideoGridPanel.computeStripTileSize(280, 950, 2, VideoGridPanel.StripOrientation.VERTICAL, 4));
        // 8 cameras in 280x950 shrink cleanly to fit all 8 without clipping
        assertArrayEquals(new int[]{280, 115},
                VideoGridPanel.computeStripTileSize(280, 950, 8, VideoGridPanel.StripOrientation.VERTICAL, 4));
        // 2 cameras in 1920x180 horizontal strip pack tightly to 16:9 (320x180)
        assertArrayEquals(new int[]{320, 180},
                VideoGridPanel.computeStripTileSize(1920, 180, 2, VideoGridPanel.StripOrientation.HORIZONTAL, 4));
        // 8 cameras in 1920x180 shrink to fit all 8 horizontally
        assertArrayEquals(new int[]{236, 180},
                VideoGridPanel.computeStripTileSize(1920, 180, 8, VideoGridPanel.StripOrientation.HORIZONTAL, 4));

        // REC button anchors inside bottom-right of drawn video rect (not floating in letterbox void)
        Rectangle letterboxedVideo = new Rectangle(0, 158, 280, 158);
        assertEquals(new Rectangle(186, 282, 86, 26),
                VideoPanel.computeRecordButtonBounds(280, 475, letterboxedVideo, 86, 26, 8));
        // Offline fallback (no video drawn yet) anchors to outer panel bottom-right
        assertEquals(new Rectangle(186, 441, 86, 26),
                VideoPanel.computeRecordButtonBounds(280, 475, null, 86, 26, 8));

        // Compact minimal overlay threshold & REC dot sizing
        assertTrue(VideoPanel.shouldUseCompactOverlay(true, 800));
        assertTrue(VideoPanel.shouldUseCompactOverlay(false, 280));
        assertFalse(VideoPanel.shouldUseCompactOverlay(false, 640));

        VideoPanel compactPanel = new VideoPanel(null, null);
        try {
            compactPanel.setSize(280, 158);
            compactPanel.setCompactOverlayMode(true);
            assertTrue(compactPanel.isCompactOverlayMode());
            compactPanel.doLayout();
            assertEquals(1, compactPanel.getComponentCount());
            Rectangle recBounds = compactPanel.getComponent(0).getBounds();
            assertEquals(VideoPanel.COMPACT_REC_BTN_SIZE, recBounds.width);
            assertEquals(VideoPanel.COMPACT_REC_BTN_SIZE, recBounds.height);
            assertNotNull(compactPanel.getToolTipText(null));

            // Paint both compact panel & compact circular REC button headlessly
            java.awt.image.BufferedImage img = new java.awt.image.BufferedImage(280, 158, java.awt.image.BufferedImage.TYPE_INT_ARGB);
            Graphics2D g2 = img.createGraphics();
            try {
                compactPanel.paint(g2);
            } finally {
                g2.dispose();
            }
        } finally {
            compactPanel.release();
        }

        VideoGridPanel grid = new VideoGridPanel();
        try {
            SwingUtilities.invokeAndWait(() -> {
                assertEquals(VideoGridPanel.StripOrientation.NONE, grid.getStripOrientation());
                grid.setStripOrientation(VideoGridPanel.StripOrientation.VERTICAL);
                assertEquals(VideoGridPanel.StripOrientation.VERTICAL, grid.getStripOrientation());
                grid.setStripOrientation(VideoGridPanel.StripOrientation.HORIZONTAL);
                assertEquals(VideoGridPanel.StripOrientation.HORIZONTAL, grid.getStripOrientation());
                grid.setStripOrientation(VideoGridPanel.StripOrientation.NONE);
                assertEquals(VideoGridPanel.StripOrientation.NONE, grid.getStripOrientation());
            });
        } finally {
            grid.release();
        }
    }
}

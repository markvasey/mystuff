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
    }

    @Test
    public void testVideoGridStripDimensionsAndOrientationSwitching() throws Exception {
        assertArrayEquals(new int[]{4, 1}, VideoGridPanel.computeStripDimensions(4, VideoGridPanel.StripOrientation.VERTICAL));
        assertArrayEquals(new int[]{1, 4}, VideoGridPanel.computeStripDimensions(4, VideoGridPanel.StripOrientation.HORIZONTAL));
        assertArrayEquals(new int[]{1, 1}, VideoGridPanel.computeStripDimensions(0, VideoGridPanel.StripOrientation.VERTICAL));
        assertArrayEquals(new int[]{2, 2}, VideoGridPanel.computeStripDimensions(4, VideoGridPanel.StripOrientation.NONE));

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

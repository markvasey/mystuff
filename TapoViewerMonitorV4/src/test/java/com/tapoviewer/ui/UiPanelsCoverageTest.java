package com.tapoviewer.ui;

import com.tapoviewer.model.PersonSnapshot;
import org.junit.jupiter.api.Test;

import javax.swing.*;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.lang.reflect.Field;
import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Headless UI tests covering {@link DarkTheme}, {@link DetectionHistoryPanel},
 * and pure helper methods in {@link MainFrame}.
 */
public class UiPanelsCoverageTest {

    @Test
    public void testDarkThemeApplySetsExpectedPalette() {
        DarkTheme.apply();
        assertEquals(DarkTheme.BG_SURFACE, UIManager.get("Panel.background"));
        assertEquals(DarkTheme.TEXT_PRIMARY, UIManager.get("Label.foreground"));
        assertEquals(DarkTheme.ACCENT_SKY, UIManager.get("TitledBorder.titleColor"));
    }

    @Test
    public void testDetectionHistoryPanelRingBufferNavigationClearAndPaint() throws Exception {
        DetectionHistoryPanel panel = new DetectionHistoryPanel();
        panel.setSize(280, 260);

        Field imageDisplayField = DetectionHistoryPanel.class.getDeclaredField("imageDisplay");
        imageDisplayField.setAccessible(true);
        JPanel imageDisplay = (JPanel) imageDisplayField.get(panel);
        imageDisplay.setSize(240, 190);

        Field prevBtnField = DetectionHistoryPanel.class.getDeclaredField("prevBtn");
        Field nextBtnField = DetectionHistoryPanel.class.getDeclaredField("nextBtn");
        Field saveBtnField = DetectionHistoryPanel.class.getDeclaredField("saveBtn");
        Field clearBtnField = DetectionHistoryPanel.class.getDeclaredField("clearBtn");
        Field modelField = DetectionHistoryPanel.class.getDeclaredField("model");
        prevBtnField.setAccessible(true);
        nextBtnField.setAccessible(true);
        saveBtnField.setAccessible(true);
        clearBtnField.setAccessible(true);
        modelField.setAccessible(true);

        JButton prevBtn = (JButton) prevBtnField.get(panel);
        JButton nextBtn = (JButton) nextBtnField.get(panel);
        JButton saveBtn = (JButton) saveBtnField.get(panel);
        JButton clearBtn = (JButton) clearBtnField.get(panel);
        @SuppressWarnings("unchecked")
        DefaultComboBoxModel<PersonSnapshot> model = (DefaultComboBoxModel<PersonSnapshot>) modelField.get(panel);

        // Initial empty state
        assertFalse(prevBtn.isEnabled());
        assertFalse(nextBtn.isEnabled());
        assertFalse(saveBtn.isEnabled());
        assertFalse(clearBtn.isEnabled());

        BufferedImage canvas = new BufferedImage(240, 190, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g2 = canvas.createGraphics();
        try {
            // Paint empty placeholder message
            imageDisplay.paint(g2);

            // Add 35 snapshots -> must cap at MAX_HISTORY = 30
            BufferedImage snapImg = new BufferedImage(80, 60, BufferedImage.TYPE_INT_RGB);
            LocalDateTime base = LocalDateTime.of(2026, 12, 15, 7, 0, 0);
            for (int i = 0; i < 35; i++) {
                panel.addSnapshot(new PersonSnapshot(snapImg, base.plusSeconds(i), "Ollie's Room", "Alert #" + i));
            }
            SwingUtilities.invokeAndWait(() -> {}); // flush EDT

            assertEquals(30, model.getSize(), "History must evict oldest entries beyond 30.");
            assertTrue(model.getElementAt(0).toString().contains("Alert #34"), "Newest snapshot must be index 0.");
            assertFalse(prevBtn.isEnabled(), "Prev disabled at newest index 0.");
            assertTrue(nextBtn.isEnabled(), "Next enabled when older snapshots exist.");
            assertTrue(saveBtn.isEnabled());
            assertTrue(clearBtn.isEnabled());

            // Paint selected snapshot image
            imageDisplay.paint(g2);

            // Navigate Next (older) then Prev (newer)
            SwingUtilities.invokeAndWait(() -> nextBtn.doClick());
            assertTrue(prevBtn.isEnabled());
            SwingUtilities.invokeAndWait(() -> prevBtn.doClick());
            assertFalse(prevBtn.isEnabled());

            // Clear history
            SwingUtilities.invokeAndWait(() -> clearBtn.doClick());
            assertEquals(0, model.getSize());
            assertFalse(clearBtn.isEnabled());
            assertFalse(saveBtn.isEnabled());
        } finally {
            g2.dispose();
        }
    }

    @Test
    public void testMainFrameStaticHelpers() {
        assertEquals(">>", MainFrame.chevronSymbol(true));
        assertEquals("<<", MainFrame.chevronSymbol(false));
    }
}

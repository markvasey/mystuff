package com.tapoviewer.ui;

import com.tapoviewer.model.PersonSnapshot;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import javax.swing.*;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.lang.reflect.Field;
import java.time.LocalDateTime;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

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
        assertEquals("allWindows", UIManager.get("ToolTipManager.enableToolTipMode"));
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

        assertTrue(MainFrame.shouldAllowWindowFocus(null));
        assertTrue(MainFrame.shouldAllowWindowFocus(DockManager.DockEdge.OFF));
        assertFalse(MainFrame.shouldAllowWindowFocus(DockManager.DockEdge.LEFT));
        assertFalse(MainFrame.shouldAllowWindowFocus(DockManager.DockEdge.RIGHT));
        assertFalse(MainFrame.shouldAllowWindowFocus(DockManager.DockEdge.TOP));
        assertFalse(MainFrame.shouldAllowWindowFocus(DockManager.DockEdge.BOTTOM));
    }

    @Test
    public void testMainFrameAlertsNeverStealWindowFocus() throws Exception {
        Assumptions.assumeFalse(GraphicsEnvironment.isHeadless(), "Requires display for JFrame instantiation");

        AtomicInteger toFrontCalls = new AtomicInteger();
        AtomicInteger requestFocusCalls = new AtomicInteger();
        AtomicInteger requestFocusInWindowCalls = new AtomicInteger();
        AtomicReference<MainFrame> frameRef = new AtomicReference<>();

        SwingUtilities.invokeAndWait(() -> {
            MainFrame frame = new MainFrame(false) {
                @Override
                public void toFront() {
                    toFrontCalls.incrementAndGet();
                    super.toFront();
                }

                @Override
                public void requestFocus() {
                    requestFocusCalls.incrementAndGet();
                    super.requestFocus();
                }

                @Override
                public boolean requestFocusInWindow() {
                    requestFocusInWindowCalls.incrementAndGet();
                    return super.requestFocusInWindow();
                }
            };
            frameRef.set(frame);
        });

        MainFrame frame = frameRef.get();
        assertNotNull(frame);
        try {
            Field bannerField = MainFrame.class.getDeclaredField("alarmBannerLabel");
            Field ackBtnField = MainFrame.class.getDeclaredField("ackBtn");
            Field flashTimerField = MainFrame.class.getDeclaredField("dockAlertFlashTimer");
            Field dockStatusField = MainFrame.class.getDeclaredField("dockStatusLabel");
            bannerField.setAccessible(true);
            ackBtnField.setAccessible(true);
            flashTimerField.setAccessible(true);
            dockStatusField.setAccessible(true);

            JLabel banner = (JLabel) bannerField.get(frame);
            JButton ackBtn = (JButton) ackBtnField.get(frame);
            javax.swing.Timer flashTimer = (javax.swing.Timer) flashTimerField.get(frame);
            JLabel dockStatus = (JLabel) dockStatusField.get(frame);

            // 1. Undocked mode: autoRequestFocus is disabled and alert updates banner without stealing focus
            SwingUtilities.invokeAndWait(() -> {
                frame.applyDockMode(DockManager.DockEdge.OFF, DockManager.StripSize.MEDIUM, true, false);
                assertFalse(frame.isAutoRequestFocus(), "MainFrame must never auto-request focus.");
                assertTrue(frame.getFocusableWindowState());

                frame.handleUiAlert("Ollie's Room", "FFT 3.2Hz");
                assertTrue(banner.getText().contains("SEIZURE ALERT: Ollie's Room"));
                assertTrue(ackBtn.isVisible());
                assertFalse(ackBtn.isFocusable());
                assertFalse(flashTimer.isRunning(), "Border flash timer runs only when docked.");
            });
            assertEquals(0, toFrontCalls.get(), "Undocked alert must never call toFront().");
            assertEquals(0, requestFocusCalls.get(), "Undocked alert must never call requestFocus().");
            assertEquals(0, requestFocusInWindowCalls.get());

            // 2. Docked mode: window becomes non-focusable, flashes border on alert, and never calls toFront()
            SwingUtilities.invokeAndWait(() -> {
                ackBtn.doClick(); // reset banner
                frame.applyDockMode(DockManager.DockEdge.LEFT, DockManager.StripSize.MEDIUM, true, false);
                assertFalse(frame.isAutoRequestFocus(), "Docked MainFrame must never auto-request focus.");
                assertFalse(frame.getFocusableWindowState(), "Docked strip must not accept keyboard focus.");

                frame.handleUiAlert("Ollie's Room", "Corroborated FFT + TX");
                assertEquals("ALERT!", dockStatus.getText());
                assertTrue(flashTimer.isRunning(), "Docked alert must still flash the red border.");
                assertNotNull(frame.getRootPane().getBorder());
            });
            assertEquals(0, toFrontCalls.get(), "Docked alert must never call toFront().");
            assertEquals(0, requestFocusCalls.get(), "Docked alert must never call requestFocus().");
            assertEquals(0, requestFocusInWindowCalls.get());
        } finally {
            SwingUtilities.invokeAndWait(frame::releaseForTest);
        }
    }
}

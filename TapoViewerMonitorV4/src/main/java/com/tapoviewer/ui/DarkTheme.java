package com.tapoviewer.ui;

import javax.swing.*;
import java.awt.*;

/**
 * Installs a low-glare Dark Medical Monitoring Look &amp; Feel using built-in
 * Nimbus with custom dark palette overrides (zero external dependencies).
 */
public final class DarkTheme {
    public static final Color BG_DARKEST   = new Color(10, 15, 26);    // #0A0F1A
    public static final Color BG_SURFACE   = new Color(18, 27, 43);    // #121B2B
    public static final Color BG_ELEVATED  = new Color(28, 40, 61);    // #1C283D
    public static final Color BORDER_SUBTLE = new Color(46, 62, 88);   // #2E3E58
    public static final Color TEXT_PRIMARY = new Color(226, 232, 240); // #E2E8F0
    public static final Color TEXT_MUTED   = new Color(148, 163, 184); // #94A3B8
    public static final Color ACCENT_SKY   = new Color(56, 189, 248);  // #38BDF8
    public static final Color STATUS_OK    = new Color(16, 185, 129);  // #10B981
    public static final Color STATUS_WARN  = new Color(245, 158, 11);  // #F59E0B
    public static final Color STATUS_ALARM = new Color(239, 68, 68);   // #EF4444

    private DarkTheme() {}

    public static void apply() {
        try {
            UIManager.put("control", BG_SURFACE);
            UIManager.put("info", BG_ELEVATED);
            UIManager.put("nimbusBase", new Color(15, 23, 42));
            UIManager.put("nimbusAlertYellow", STATUS_WARN);
            UIManager.put("nimbusDisabledText", new Color(100, 116, 139));
            UIManager.put("nimbusFocus", ACCENT_SKY);
            UIManager.put("nimbusGreen", STATUS_OK);
            UIManager.put("nimbusInfoBlue", ACCENT_SKY);
            UIManager.put("nimbusLightBackground", BG_DARKEST);
            UIManager.put("nimbusOrange", STATUS_WARN);
            UIManager.put("nimbusRed", STATUS_ALARM);
            UIManager.put("nimbusSelectedText", Color.WHITE);
            UIManager.put("nimbusSelectionBackground", new Color(37, 99, 235));
            UIManager.put("text", TEXT_PRIMARY);

            for (UIManager.LookAndFeelInfo info : UIManager.getInstalledLookAndFeels()) {
                if ("Nimbus".equals(info.getName())) {
                    UIManager.setLookAndFeel(info.getClassName());
                    break;
                }
            }

            // Explicit overrides for crisp contrast on controls
            UIManager.put("Panel.background", BG_SURFACE);
            UIManager.put("Label.foreground", TEXT_PRIMARY);
            UIManager.put("CheckBox.foreground", TEXT_PRIMARY);
            UIManager.put("ToggleButton.foreground", TEXT_PRIMARY);
            UIManager.put("Button.foreground", TEXT_PRIMARY);
            UIManager.put("Button.background", BG_ELEVATED);
            UIManager.put("ComboBox.background", BG_ELEVATED);
            UIManager.put("ComboBox.foreground", TEXT_PRIMARY);
            UIManager.put("TextField.background", BG_DARKEST);
            UIManager.put("TextField.foreground", TEXT_PRIMARY);
            UIManager.put("TextField.caretForeground", ACCENT_SKY);
            UIManager.put("PasswordField.background", BG_DARKEST);
            UIManager.put("PasswordField.foreground", TEXT_PRIMARY);
            UIManager.put("PasswordField.caretForeground", ACCENT_SKY);
            UIManager.put("TitledBorder.titleColor", ACCENT_SKY);
            UIManager.put("SplitPane.background", BG_DARKEST);
            UIManager.put("ToolTip.background", BG_ELEVATED);
            UIManager.put("ToolTip.foreground", TEXT_PRIMARY);
            UIManager.put("ToolTipManager.enableToolTipMode", "allWindows");
        } catch (Exception ignored) {
            // Fall back gracefully to default Look & Feel
        }
    }
}

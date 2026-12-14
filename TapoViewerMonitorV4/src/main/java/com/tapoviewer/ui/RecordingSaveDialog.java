package com.tapoviewer.ui;

import com.tapoviewer.camera.ClipRecorder;
import com.tapoviewer.camera.ClipRecorder.FinalizedClip;
import com.tapoviewer.camera.ClipRecorder.RecordingResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.swing.*;
import javax.swing.border.EmptyBorder;
import java.awt.*;
import java.awt.event.KeyEvent;
import java.io.IOException;
import java.util.function.Consumer;

/**
 * Non-blocking dark-themed dialog shown immediately after a camera clip finishes recording,
 * allowing the user to optionally rename the MP4 (defaulting to {@code <Camera>_<yyyyMMdd_HHmmss>}),
 * attach a descriptive comment (saved as a matching {@code .txt} sidecar), or discard the clip.
 */
public class RecordingSaveDialog extends JDialog {
    private static final Logger logger = LoggerFactory.getLogger(RecordingSaveDialog.class);

    public RecordingSaveDialog(Window owner, RecordingResult result, Consumer<String> onStatusToast) {
        super(owner, "Save Recorded Clip — " + result.cameraName(), ModalityType.MODELESS);
        setDefaultCloseOperation(DISPOSE_ON_CLOSE);
        setResizable(false);

        String defaultFileName = result.mp4File().getName();
        String defaultBase = defaultFileName.toLowerCase().endsWith(".mp4")
                ? defaultFileName.substring(0, defaultFileName.length() - 4)
                : defaultFileName;

        JPanel root = new JPanel(new BorderLayout(0, 12));
        root.setBackground(DarkTheme.BG_SURFACE);
        root.setBorder(new EmptyBorder(16, 18, 16, 18));

        // Header metadata summary
        JPanel headerPanel = new JPanel(new BorderLayout(0, 4));
        headerPanel.setOpaque(false);

        JLabel titleLabel = new JLabel(String.format("Recorded %.1fs from %s (%d frames)",
                result.durationSeconds(), result.cameraName(), result.framesRecorded()));
        titleLabel.setFont(new Font("SansSerif", Font.BOLD, 14));
        titleLabel.setForeground(DarkTheme.TEXT_PRIMARY);

        JLabel folderLabel = new JLabel("Folder: " + result.mp4File().getParent());
        folderLabel.setFont(new Font("Monospaced", Font.PLAIN, 11));
        folderLabel.setForeground(DarkTheme.TEXT_MUTED);

        headerPanel.add(titleLabel, BorderLayout.NORTH);
        headerPanel.add(folderLabel, BorderLayout.SOUTH);
        root.add(headerPanel, BorderLayout.NORTH);

        // Form fields
        JPanel formPanel = new JPanel(new GridBagLayout());
        formPanel.setOpaque(false);
        GridBagConstraints gbc = new GridBagConstraints();
        gbc.insets = new Insets(4, 0, 4, 0);
        gbc.fill = GridBagConstraints.HORIZONTAL;
        gbc.weightx = 1.0;
        gbc.gridx = 0;

        gbc.gridy = 0;
        JLabel nameLabel = new JLabel("Filename (leave blank for default):");
        nameLabel.setForeground(DarkTheme.TEXT_PRIMARY);
        nameLabel.setFont(new Font("SansSerif", Font.BOLD, 12));
        formPanel.add(nameLabel, gbc);

        gbc.gridy = 1;
        JPanel nameRow = new JPanel(new BorderLayout(6, 0));
        nameRow.setOpaque(false);
        JTextField nameField = new JTextField(defaultBase, 30);
        nameField.setBackground(DarkTheme.BG_DARKEST);
        nameField.setForeground(DarkTheme.TEXT_PRIMARY);
        nameField.setCaretColor(DarkTheme.ACCENT_SKY);
        nameField.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(DarkTheme.BORDER_SUBTLE),
                new EmptyBorder(5, 8, 5, 8)));
        JLabel extLabel = new JLabel(".mp4");
        extLabel.setForeground(DarkTheme.TEXT_MUTED);
        extLabel.setFont(new Font("Monospaced", Font.BOLD, 12));
        nameRow.add(nameField, BorderLayout.CENTER);
        nameRow.add(extLabel, BorderLayout.EAST);
        formPanel.add(nameRow, gbc);

        gbc.gridy = 2;
        gbc.insets = new Insets(10, 0, 4, 0);
        JLabel commentLabel = new JLabel("Optional comment (saved as matching .txt note):");
        commentLabel.setForeground(DarkTheme.TEXT_PRIMARY);
        commentLabel.setFont(new Font("SansSerif", Font.BOLD, 12));
        formPanel.add(commentLabel, gbc);

        gbc.gridy = 3;
        gbc.insets = new Insets(0, 0, 4, 0);
        JTextArea commentArea = new JTextArea(3, 30);
        commentArea.setLineWrap(true);
        commentArea.setWrapStyleWord(true);
        commentArea.setBackground(DarkTheme.BG_DARKEST);
        commentArea.setForeground(DarkTheme.TEXT_PRIMARY);
        commentArea.setCaretColor(DarkTheme.ACCENT_SKY);
        commentArea.setFont(new Font("SansSerif", Font.PLAIN, 12));
        commentArea.setBorder(new EmptyBorder(6, 8, 6, 8));
        JScrollPane commentScroll = new JScrollPane(commentArea);
        commentScroll.setBorder(BorderFactory.createLineBorder(DarkTheme.BORDER_SUBTLE));
        formPanel.add(commentScroll, gbc);

        root.add(formPanel, BorderLayout.CENTER);

        // Action buttons
        JPanel buttonRow = new JPanel(new BorderLayout());
        buttonRow.setOpaque(false);

        JButton discardBtn = new JButton("Discard");
        discardBtn.setForeground(DarkTheme.STATUS_ALARM);
        discardBtn.setBackground(DarkTheme.BG_ELEVATED);
        discardBtn.setToolTipText("Delete this recorded clip");
        discardBtn.addActionListener(e -> {
            ClipRecorder.discardRecording(result.mp4File());
            logger.info("[{}] Discarded recorded clip: {}", result.cameraName(), result.mp4File().getName());
            if (onStatusToast != null) {
                onStatusToast.accept("Discarded clip");
            }
            dispose();
        });

        JPanel rightButtons = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0));
        rightButtons.setOpaque(false);

        JButton keepDefaultBtn = new JButton("Keep Default");
        keepDefaultBtn.setBackground(DarkTheme.BG_ELEVATED);
        keepDefaultBtn.setForeground(DarkTheme.TEXT_PRIMARY);
        keepDefaultBtn.setToolTipText("Keep " + defaultFileName + " without renaming");
        keepDefaultBtn.addActionListener(e -> {
            logger.info("[{}] Kept default clip: {}", result.cameraName(), result.mp4File().getPath());
            if (onStatusToast != null) {
                onStatusToast.accept("Saved " + result.mp4File().getName());
            }
            dispose();
        });

        JButton saveBtn = new JButton("Save");
        saveBtn.setBackground(new Color(2, 132, 199));
        saveBtn.setForeground(Color.WHITE);
        saveBtn.setFont(new Font("SansSerif", Font.BOLD, 12));
        saveBtn.addActionListener(e -> {
            try {
                FinalizedClip finalized = ClipRecorder.finalizeRecording(
                        result, nameField.getText(), commentArea.getText());
                String msg = "Saved " + finalized.mp4File().getName()
                        + (finalized.commentFile() != null ? " (+ .txt)" : "");
                logger.info("[{}] {}", result.cameraName(), msg);
                if (onStatusToast != null) {
                    onStatusToast.accept(msg);
                }
                dispose();
            } catch (IOException ex) {
                logger.error("[{}] Failed to finalize clip", result.cameraName(), ex);
                JOptionPane.showMessageDialog(this,
                        "Could not rename/save clip: " + ex.getMessage()
                                + "\nOriginal file remains at: " + result.mp4File().getPath(),
                        "Save Error", JOptionPane.ERROR_MESSAGE);
            }
        });

        rightButtons.add(keepDefaultBtn);
        rightButtons.add(saveBtn);
        buttonRow.add(discardBtn, BorderLayout.WEST);
        buttonRow.add(rightButtons, BorderLayout.EAST);
        root.add(buttonRow, BorderLayout.SOUTH);

        setContentPane(root);
        getRootPane().setDefaultButton(saveBtn);

        // Escape closes safely (keeps the default file)
        getRootPane().registerKeyboardAction(
                e -> {
                    if (onStatusToast != null) {
                        onStatusToast.accept("Saved " + result.mp4File().getName());
                    }
                    dispose();
                },
                KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0),
                JComponent.WHEN_IN_FOCUSED_WINDOW);

        pack();
        setLocationRelativeTo(owner);

        // Highlight default filename so user can immediately type a custom name or hit Enter
        SwingUtilities.invokeLater(() -> {
            nameField.requestFocusInWindow();
            nameField.selectAll();
        });
    }
}

package com.tapoviewer.ui;

import com.tapoviewer.model.PersonSnapshot;

import javax.imageio.ImageIO;
import javax.swing.*;
import javax.swing.border.TitledBorder;
import java.awt.*;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.io.File;

/**
 * Displays the last 30 seizure detection snapshots with Prev/Next navigation,
 * PNG export, clear control, and double-click full-resolution lightbox preview.
 */
public class DetectionHistoryPanel extends JPanel {
    private static final int MAX_HISTORY = 30;

    private final DefaultComboBoxModel<PersonSnapshot> model = new DefaultComboBoxModel<>();
    private final JComboBox<PersonSnapshot> snapshotCombo = new JComboBox<>(model);
    private final JButton prevBtn = new JButton("◀");
    private final JButton nextBtn = new JButton("▶");
    private final JButton saveBtn = new JButton("Save");
    private final JButton clearBtn = new JButton("Clear");

    private final JPanel imageDisplay = new JPanel() {
        @Override
        protected void paintComponent(Graphics g) {
            super.paintComponent(g);
            Graphics2D g2 = (Graphics2D) g;
            g2.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);

            PersonSnapshot selected = (PersonSnapshot) snapshotCombo.getSelectedItem();
            if (selected != null && selected.image() != null) {
                int pw = getWidth();
                int ph = getHeight();
                int iw = selected.image().getWidth();
                int ih = selected.image().getHeight();
                double ratio = Math.min((double) pw / iw, (double) ph / ih);
                int nw = (int) (iw * ratio);
                int nh = (int) (ih * ratio);
                int x = (pw - nw) / 2;
                int y = (ph - nh) / 2;
                g2.drawImage(selected.image(), x, y, nw, nh, null);
            } else {
                g2.setColor(DarkTheme.TEXT_MUTED);
                g2.setFont(new Font("SansSerif", Font.ITALIC, 12));
                String msg = "No seizure alerts captured yet";
                FontMetrics fm = g2.getFontMetrics();
                g2.drawString(msg, (getWidth() - fm.stringWidth(msg)) / 2, getHeight() / 2);
            }
        }
    };

    public DetectionHistoryPanel() {
        setLayout(new BorderLayout(4, 4));
        setBackground(DarkTheme.BG_SURFACE);
        TitledBorder border = BorderFactory.createTitledBorder(
                BorderFactory.createLineBorder(DarkTheme.BORDER_SUBTLE),
                "Seizure Alert History (Last " + MAX_HISTORY + ")");
        border.setTitleColor(DarkTheme.ACCENT_SKY);
        setBorder(border);

        snapshotCombo.addActionListener(e -> {
            imageDisplay.repaint();
            updateNavButtons();
        });
        snapshotCombo.setFocusable(true);

        prevBtn.setToolTipText("Newer snapshot");
        nextBtn.setToolTipText("Older snapshot");
        saveBtn.setToolTipText("Export selected snapshot as PNG");
        clearBtn.setToolTipText("Clear history list");

        prevBtn.addActionListener(e -> stepSelection(-1));
        nextBtn.addActionListener(e -> stepSelection(1));
        saveBtn.addActionListener(e -> saveSelectedSnapshot());
        clearBtn.addActionListener(e -> {
            model.removeAllElements();
            imageDisplay.repaint();
            updateNavButtons();
        });

        JPanel navBar = new JPanel(new FlowLayout(FlowLayout.CENTER, 4, 2));
        navBar.setBackground(DarkTheme.BG_SURFACE);
        navBar.add(prevBtn);
        navBar.add(nextBtn);
        navBar.add(saveBtn);
        navBar.add(clearBtn);

        JPanel topBox = new JPanel(new BorderLayout(2, 2));
        topBox.setBackground(DarkTheme.BG_SURFACE);
        topBox.add(snapshotCombo, BorderLayout.NORTH);
        topBox.add(navBar, BorderLayout.SOUTH);

        imageDisplay.setBackground(DarkTheme.BG_DARKEST);
        imageDisplay.setPreferredSize(new Dimension(240, 190));
        imageDisplay.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        imageDisplay.setToolTipText("Click to focus; double-click to inspect full size");
        imageDisplay.addMouseListener(new MouseAdapter() {
            @Override
            public void mouseClicked(MouseEvent e) {
                snapshotCombo.requestFocusInWindow();
                if (e.getClickCount() == 2) {
                    openLightbox();
                }
            }
        });

        add(topBox, BorderLayout.NORTH);
        add(imageDisplay, BorderLayout.CENTER);
        updateNavButtons();
    }

    private void stepSelection(int delta) {
        int idx = snapshotCombo.getSelectedIndex();
        int next = idx + delta;
        if (next >= 0 && next < model.getSize()) {
            snapshotCombo.setSelectedIndex(next);
        }
    }

    private void updateNavButtons() {
        int size = model.getSize();
        int idx = snapshotCombo.getSelectedIndex();
        prevBtn.setEnabled(size > 0 && idx > 0);
        nextBtn.setEnabled(size > 0 && idx >= 0 && idx < size - 1);
        saveBtn.setEnabled(size > 0 && idx >= 0);
        clearBtn.setEnabled(size > 0);
    }

    private void saveSelectedSnapshot() {
        PersonSnapshot selected = (PersonSnapshot) snapshotCombo.getSelectedItem();
        if (selected == null || selected.image() == null) return;

        JFileChooser chooser = new JFileChooser();
        chooser.setSelectedFile(new File("seizure_snapshot.png"));
        if (chooser.showSaveDialog(this) == JFileChooser.APPROVE_OPTION) {
            try {
                ImageIO.write(selected.image(), "png", chooser.getSelectedFile());
            } catch (Exception ex) {
                JOptionPane.showMessageDialog(this, "Failed to save snapshot: " + ex.getMessage());
            }
        }
    }

    private void openLightbox() {
        PersonSnapshot selected = (PersonSnapshot) snapshotCombo.getSelectedItem();
        if (selected == null || selected.image() == null) return;

        JDialog dialog = new JDialog(SwingUtilities.getWindowAncestor(this), selected.toString(),
                Dialog.ModalityType.MODELESS);
        JLabel imgLabel = new JLabel(new ImageIcon(selected.image()));
        JScrollPane scroll = new JScrollPane(imgLabel);
        scroll.getViewport().setBackground(DarkTheme.BG_DARKEST);
        dialog.add(scroll);
        dialog.pack();
        dialog.setSize(Math.min(dialog.getWidth() + 20, 900), Math.min(dialog.getHeight() + 20, 700));
        dialog.setLocationRelativeTo(this);
        dialog.setVisible(true);
    }

    public void addSnapshot(PersonSnapshot snapshot) {
        SwingUtilities.invokeLater(() -> {
            model.insertElementAt(snapshot, 0);
            if (model.getSize() > MAX_HISTORY) {
                model.removeElementAt(MAX_HISTORY);
            }
            snapshotCombo.setSelectedIndex(0);
            imageDisplay.repaint();
            updateNavButtons();
        });
    }
}

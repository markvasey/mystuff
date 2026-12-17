package com.tapoviewer.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;

/**
 * Persists global monitoring settings (seizure alert escalation delays and
 * edge-docking preferences) to {@code app_config.json} in the working directory.
 */
public class AppConfigStore {
    private static final Logger logger = LoggerFactory.getLogger(AppConfigStore.class);
    private static final ObjectMapper MAPPER = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);

    public static final int[] WARNING_DELAY_OPTIONS_SEC = {3, 5, 10, 15};
    public static final int[] CONFIRM_DELAY_OPTIONS_SEC = {10, 15, 20, 30, 45, 60};

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class AppConfig {
        public int warningDelaySeconds = TrackedPerson.DEFAULT_WARNING_DELAY_SEC;
        public int confirmDelaySeconds = TrackedPerson.DEFAULT_CONFIRM_AFTER_WARNING_SEC;
        public String dockEdge = "OFF";
        public String dockSize = "MEDIUM";
        public boolean dockReserveSpace = true;
        public boolean suppressFamilyAlerts = true;
    }

    private final File configFile;
    private AppConfig config = new AppConfig();

    public AppConfigStore() {
        this(new File("app_config.json"));
    }

    public AppConfigStore(File configFile) {
        this.configFile = configFile;
        load();
    }

    public synchronized void load() {
        config = new AppConfig();
        if (!configFile.isFile()) return;
        try {
            AppConfig loaded = MAPPER.readValue(configFile, AppConfig.class);
            if (loaded != null) {
                config.warningDelaySeconds = clampWarningDelay(loaded.warningDelaySeconds);
                config.confirmDelaySeconds = clampConfirmDelay(loaded.confirmDelaySeconds);
                config.dockEdge = normalizeDockEdge(loaded.dockEdge);
                config.dockSize = normalizeDockSize(loaded.dockSize);
                config.dockReserveSpace = loaded.dockReserveSpace;
                config.suppressFamilyAlerts = loaded.suppressFamilyAlerts;
            }
        } catch (Exception e) {
            logger.warn("Could not load {}: {}", configFile.getPath(), e.getMessage());
        }
    }

    public synchronized int getWarningDelaySeconds() {
        return config.warningDelaySeconds;
    }

    public synchronized int getConfirmDelaySeconds() {
        return config.confirmDelaySeconds;
    }

    public synchronized void setEscalationDelays(int warningDelaySeconds, int confirmDelaySeconds) {
        config.warningDelaySeconds = clampWarningDelay(warningDelaySeconds);
        config.confirmDelaySeconds = clampConfirmDelay(confirmDelaySeconds);
        save();
    }

    public synchronized String getDockEdge() {
        return config.dockEdge;
    }

    public synchronized String getDockSize() {
        return config.dockSize;
    }

    public synchronized boolean isDockReserveSpace() {
        return config.dockReserveSpace;
    }

    public synchronized void setDockSettings(String dockEdge, String dockSize, boolean reserveSpace) {
        config.dockEdge = normalizeDockEdge(dockEdge);
        config.dockSize = normalizeDockSize(dockSize);
        config.dockReserveSpace = reserveSpace;
        save();
    }

    public synchronized boolean isSuppressFamilyAlerts() {
        return config.suppressFamilyAlerts;
    }

    public synchronized void setSuppressFamilyAlerts(boolean suppress) {
        config.suppressFamilyAlerts = suppress;
        save();
    }

    private static String normalizeDockEdge(String edge) {
        if (edge == null) return "OFF";
        return switch (edge.trim().toUpperCase()) {
            case "LEFT", "RIGHT", "TOP", "BOTTOM" -> edge.trim().toUpperCase();
            default -> "OFF";
        };
    }

    private static String normalizeDockSize(String size) {
        if (size == null) return "MEDIUM";
        return switch (size.trim().toUpperCase()) {
            case "COMPACT", "MEDIUM", "LARGE" -> size.trim().toUpperCase();
            default -> "MEDIUM";
        };
    }

    private static int clampWarningDelay(int sec) {
        return Math.max(0, Math.min(60, sec));
    }

    private static int clampConfirmDelay(int sec) {
        return Math.max(0, Math.min(300, sec));
    }

    private void save() {
        try {
            MAPPER.writeValue(configFile, config);
        } catch (Exception e) {
            logger.warn("Could not save {}: {}", configFile.getPath(), e.getMessage());
        }
    }
}

package com.tapoviewer.model;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;

/**
 * Persists global monitoring settings (such as seizure alert escalation delays)
 * to {@code app_config.json} in the working directory.
 */
public class AppConfigStore {
    private static final Logger logger = LoggerFactory.getLogger(AppConfigStore.class);
    private static final ObjectMapper MAPPER = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);

    public static final int[] WARNING_DELAY_OPTIONS_SEC = {3, 5, 10, 15};
    public static final int[] CONFIRM_DELAY_OPTIONS_SEC = {10, 15, 20, 30, 45, 60};

    public static class AppConfig {
        public int warningDelaySeconds = TrackedPerson.DEFAULT_WARNING_DELAY_SEC;
        public int confirmDelaySeconds = TrackedPerson.DEFAULT_CONFIRM_AFTER_WARNING_SEC;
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

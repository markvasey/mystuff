package com.tapoviewer.model;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.awt.geom.Rectangle2D;
import java.io.File;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Persists per-camera Monitoring ROIs (e.g., bed area) and Exclusion Dead Zones
 * (e.g., wall LED stars, ceiling fans, TVs) to {@code camera_zones.json}.
 */
public class ZoneStore {
    private static final Logger logger = LoggerFactory.getLogger(ZoneStore.class);
    private static final ObjectMapper MAPPER = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);

    public static class NormRect {
        public double x, y, w, h;

        public NormRect() {}
        public NormRect(Rectangle2D.Double r) {
            this.x = r.x;
            this.y = r.y;
            this.w = r.width;
            this.h = r.height;
        }
        public Rectangle2D.Double toRect2D() {
            return new Rectangle2D.Double(x, y, w, h);
        }
    }

    public static class CameraZones {
        public NormRect monitoringRoi;
        public List<NormRect> exclusionZones = new ArrayList<>();
        public boolean aiMonitoringEnabled = true;
    }

    private final File storeFile;
    private final Map<String, CameraZones> cache = new LinkedHashMap<>();

    public ZoneStore() {
        this(new File("camera_zones.json"));
    }

    public ZoneStore(File storeFile) {
        this.storeFile = storeFile;
        load();
    }

    public synchronized void load() {
        cache.clear();
        if (!storeFile.isFile()) return;
        try {
            Map<String, CameraZones> loaded = MAPPER.readValue(
                    storeFile, new TypeReference<LinkedHashMap<String, CameraZones>>() {});
            if (loaded != null) {
                cache.putAll(loaded);
            }
        } catch (Exception e) {
            logger.warn("Could not load {}: {}", storeFile.getPath(), e.getMessage());
        }
    }

    public synchronized CameraZones getZones(String cameraName) {
        return cache.get(cameraName);
    }

    public synchronized void setMonitoringRoi(String cameraName, Rectangle2D.Double roi) {
        CameraZones z = cache.computeIfAbsent(cameraName, k -> new CameraZones());
        z.monitoringRoi = (roi != null) ? new NormRect(roi) : null;
        save();
    }

    public synchronized void addExclusionZone(String cameraName, Rectangle2D.Double zone) {
        if (zone == null) return;
        CameraZones z = cache.computeIfAbsent(cameraName, k -> new CameraZones());
        z.exclusionZones.add(new NormRect(zone));
        save();
    }

    public synchronized void clearZones(String cameraName) {
        CameraZones existing = cache.get(cameraName);
        if (existing != null) {
            existing.monitoringRoi = null;
            existing.exclusionZones.clear();
            save();
        }
    }

    public synchronized boolean isAiMonitoringEnabled(String cameraName) {
        CameraZones z = cache.get(cameraName);
        return z == null || z.aiMonitoringEnabled;
    }

    public synchronized void setAiMonitoringEnabled(String cameraName, boolean enabled) {
        CameraZones z = cache.computeIfAbsent(cameraName, k -> new CameraZones());
        z.aiMonitoringEnabled = enabled;
        save();
    }

    private void save() {
        try {
            MAPPER.writeValue(storeFile, cache);
        } catch (Exception e) {
            logger.warn("Could not save {}: {}", storeFile.getPath(), e.getMessage());
        }
    }
}

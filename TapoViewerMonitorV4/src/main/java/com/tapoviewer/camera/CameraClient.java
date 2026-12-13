package com.tapoviewer.camera;

import com.tapoviewer.model.CameraSettings;
import io.github.hyeonmo.client.OnvifClient;
import io.github.hyeonmo.models.OnvifDevice;
import io.github.hyeonmo.models.ptz.PtzType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

public class CameraClient {
    private static final Logger logger = LoggerFactory.getLogger(CameraClient.class);
    private final CameraSettings settings;
    private volatile OnvifDevice onvifDevice;
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "onvif-ptz-scheduler");
        t.setDaemon(true);
        return t;
    });
    private final AtomicReference<ScheduledFuture<?>> pendingStop = new AtomicReference<>();

    public CameraClient(CameraSettings settings) {
        this.settings = settings;
    }

    /**
     * Connects to the camera via ONVIF and determines whether PTZ zoom is supported.
     * Completes exceptionally if the ONVIF connection itself fails (so callers do not
     * falsely enable PTZ controls on unreachable/unauthorized devices).
     */
    public CompletableFuture<Boolean> connect() {
        String onvifUrl = settings.getIp() + ":" + settings.getOnvifPort();
        return OnvifClient.connect(onvifUrl)
                .credentials(settings.getOnvifUsername(), settings.getOnvifPassword())
                .buildAsync()
                .thenAccept(device -> {
                    this.onvifDevice = device;
                    logger.info("Connected to camera via ONVIF: {}", settings.getIp());
                })
                .thenCompose(v -> onvifDevice.device().getCapabilities())
                .thenAccept(caps -> {
                    if (caps.getPtzXaddr() != null) {
                        String ptzPath = caps.getPtzXaddr();
                        if (ptzPath.contains("/onvif/")) {
                            ptzPath = ptzPath.substring(ptzPath.indexOf("/onvif/"));
                        }
                        onvifDevice.getPath().setPtzPath(ptzPath);
                    }
                })
                .thenCompose(v -> onvifDevice.ptz().getStatus()
                        .thenApply(status -> {
                            boolean zoomSupported = status != null && status.toLowerCase().contains("zoom");
                            logger.info("Zoom support detected for {}: {}", settings.getIp(), zoomSupported);
                            return zoomSupported;
                        })
                        .exceptionally(ex -> {
                            // Connected fine, just couldn't query zoom capability
                            logger.warn("Could not determine zoom support for {}, defaulting to false: {}",
                                    settings.getIp(), ex.getMessage());
                            return false;
                        }));
    }

    public boolean isConnected() {
        return onvifDevice != null;
    }

    /**
     * Sends a brief 400 ms step movement (useful for keyboard nudges or click taps).
     */
    public CompletableFuture<Void> ptzMove(PtzType type) {
        OnvifDevice dev = this.onvifDevice;
        if (dev == null) {
            return CompletableFuture.failedFuture(new IllegalStateException("Not connected to ONVIF."));
        }

        cancelPendingStop();
        logger.info("Sending PTZ Step Move: {} to path {}", type, dev.getPath().getPtzPath());

        return dev.ptz().move(type)
                .thenCompose(v -> {
                    CompletableFuture<Void> stopFuture = new CompletableFuture<>();
                    ScheduledFuture<?> task = scheduler.schedule(() -> {
                        dev.ptz().stop()
                                .thenAccept(res -> stopFuture.complete(null))
                                .exceptionally(ex -> {
                                    stopFuture.completeExceptionally(ex);
                                    return null;
                                });
                    }, 400, TimeUnit.MILLISECONDS);
                    pendingStop.set(task);
                    return stopFuture;
                });
    }

    /**
     * Starts continuous PTZ movement until {@link #ptzStop()} is called (for press-and-hold UX).
     */
    public CompletableFuture<Void> ptzStartMove(PtzType type) {
        OnvifDevice dev = this.onvifDevice;
        if (dev == null) {
            return CompletableFuture.failedFuture(new IllegalStateException("Not connected to ONVIF."));
        }
        cancelPendingStop();
        logger.debug("Starting continuous PTZ move: {}", type);
        return dev.ptz().move(type).thenAccept(v -> {});
    }

    public CompletableFuture<Void> ptzStop() {
        cancelPendingStop();
        OnvifDevice dev = this.onvifDevice;
        if (dev == null) {
            return CompletableFuture.failedFuture(new IllegalStateException("Not connected to ONVIF."));
        }
        return dev.ptz().stop().thenAccept(v -> {});
    }

    private void cancelPendingStop() {
        ScheduledFuture<?> prev = pendingStop.getAndSet(null);
        if (prev != null) {
            prev.cancel(false);
        }
    }

    public void release() {
        cancelPendingStop();
        onvifDevice = null;
        scheduler.shutdown();
        try {
            if (!scheduler.awaitTermination(1, TimeUnit.SECONDS)) {
                scheduler.shutdownNow();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            scheduler.shutdownNow();
        }
    }
}

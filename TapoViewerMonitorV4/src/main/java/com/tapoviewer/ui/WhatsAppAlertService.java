package com.tapoviewer.ui;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * Asynchronous WhatsApp seizure alert service talking to the local GOWA
 * ({@code go-whatsapp-web-multidevice} / {@code whatsmeow}) REST server managed by
 * {@code ../WhatsAppService}.
 *
 * <ul>
 *   <li>Disabled by default; enabled via the {@code WhatsApp} toolbar checkbox.</li>
 *   <li>Auto-starts {@code ../WhatsAppService/start-gowa.sh} when enabled if GOWA is not running.</li>
 *   <li>Enforces a strict global cooldown (default 60 seconds: max 1 alert/minute).</li>
 *   <li>Sends the alert JPEG snapshot via {@code POST /send/image} with automatic fallback
 *       to {@code POST /send/message}.</li>
 * </ul>
 */
public class WhatsAppAlertService {
    private static final Logger logger = LoggerFactory.getLogger(WhatsAppAlertService.class);

    public static final String DEFAULT_GOWA_URL = "http://127.0.0.1:3000";
    public static final long DEFAULT_COOLDOWN_MS = 60_000L;
    private static final long FAILURE_RETRY_BACKOFF_MS = 15_000L;
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration STATUS_TIMEOUT = Duration.ofSeconds(4);
    private static final Duration SEND_TIMEOUT = Duration.ofSeconds(15);
    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("HH:mm:ss");

    public record Recipient(String name, String phone) {}

    public record WhatsAppGroup(String jid, String name, int participantCount) {}

    public record GowaStatus(
            boolean reachable,
            boolean ready,
            String deviceId,
            String detail
    ) {}

    private final String baseUrl;
    private final String basicAuthHeader;
    private final long cooldownMs;
    private final Path accountsJsonPath;
    private final Path startGowaScriptPath;
    private final HttpClient httpClient;
    private final ObjectMapper objectMapper = new ObjectMapper();

    private final AtomicBoolean enabled = new AtomicBoolean(false);
    private final AtomicBoolean gowaReady = new AtomicBoolean(false);
    private final AtomicBoolean initializingGowa = new AtomicBoolean(false);
    private final AtomicLong lastAlertEpochMs = new AtomicLong(0L);
    private volatile String deviceId;
    private volatile Process managedGowaProcess;
    private volatile List<Recipient> recipients = List.of();
    private volatile String alertsGroupName;
    private volatile String statusGroupName;
    private volatile Map<String, WhatsAppGroup> groupCacheByLowerName = Map.of();
    private final AtomicLong lastGroupRefreshMs = new AtomicLong(0L);
    private static final long GROUP_CACHE_TTL_MS = 5 * 60_000L;

    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "whatsapp-alert-worker");
        t.setDaemon(true);
        return t;
    });

    /** Dedicated worker for status/health feed so status traffic never blocks urgent seizure alerts. */
    private final ExecutorService statusExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "whatsapp-status-worker");
        t.setDaemon(true);
        return t;
    });

    public WhatsAppAlertService() {
        this(
                resolveEnv("GOWA_URL", DEFAULT_GOWA_URL),
                resolveEnv("GOWA_DEVICE_ID", null),
                resolveEnv("GOWA_AUTH", null),
                DEFAULT_COOLDOWN_MS,
                Path.of("..", "WhatsAppService", "src", "main", "resources", "accounts.json"),
                Path.of("..", "WhatsAppService", "start-gowa.sh")
        );
        this.alertsGroupName = com.tapoviewer.model.AppConfigStore.DEFAULT_WHATSAPP_ALERTS_GROUP;
        this.statusGroupName = com.tapoviewer.model.AppConfigStore.DEFAULT_WHATSAPP_STATUS_GROUP;
    }

    public WhatsAppAlertService(String baseUrl,
                                String deviceId,
                                String basicAuthCredentials,
                                long cooldownMs,
                                Path accountsJsonPath,
                                Path startGowaScriptPath) {
        this.baseUrl = (baseUrl != null && !baseUrl.isBlank())
                ? (baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl.trim())
                : DEFAULT_GOWA_URL;
        this.deviceId = (deviceId != null && !deviceId.isBlank()) ? deviceId.trim() : null;
        this.basicAuthHeader = encodeBasicAuth(basicAuthCredentials);
        this.cooldownMs = Math.max(100L, cooldownMs);
        this.accountsJsonPath = accountsJsonPath;
        this.startGowaScriptPath = startGowaScriptPath;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(CONNECT_TIMEOUT)
                .build();
        reloadRecipients();
    }

    public boolean isEnabled() {
        return enabled.get();
    }

    /**
     * Returns {@code true} when WhatsApp is enabled and any initial asynchronous GOWA startup/login
     * check has finished (preventing early startup summaries from firing while GOWA is still booting).
     */
    public boolean isStatusFeedActive() {
        return enabled.get() && !initializingGowa.get();
    }

    public boolean isGowaReady() {
        return gowaReady.get();
    }

    public void setEnabled(boolean enable) {
        this.enabled.set(enable);
        this.initializingGowa.set(false);
        if (!enable) {
            this.gowaReady.set(false);
        }
    }

    public String getAlertsGroupName() {
        return alertsGroupName;
    }

    public void setAlertsGroupName(String groupName) {
        this.alertsGroupName = (groupName != null && !groupName.isBlank()) ? groupName.trim() : null;
    }

    public String getStatusGroupName() {
        return statusGroupName;
    }

    public void setStatusGroupName(String groupName) {
        this.statusGroupName = (groupName != null && !groupName.isBlank()) ? groupName.trim() : null;
    }

    /**
     * Enables or disables WhatsApp alerts. When enabling, runs an asynchronous check
     * against GOWA and automatically launches {@code ../WhatsAppService/start-gowa.sh}
     * if GOWA is not already running, reporting the resulting status to {@code statusCallback}.
     */
    public void setEnabledAsync(boolean enable, Consumer<GowaStatus> statusCallback) {
        this.enabled.set(enable);
        if (!enable) {
            this.initializingGowa.set(false);
            this.gowaReady.set(false);
            if (statusCallback != null) {
                statusCallback.accept(new GowaStatus(false, false, deviceId, "Disabled"));
            }
            return;
        }

        if (executor.isShutdown()) return;
        this.initializingGowa.set(true);
        executor.submit(() -> {
            GowaStatus status = new GowaStatus(false, false, deviceId, "Initialization error");
            try {
                reloadRecipients();
                status = ensureGowaRunning();
                this.gowaReady.set(status.ready());
                if (status.ready()) {
                    refreshGroupsQuietly();
                }
            } finally {
                this.initializingGowa.set(false);
            }
            if (statusCallback != null) {
                statusCallback.accept(status);
            }
        });
    }

    /** Returns {@code true} if WhatsApp is enabled and the 60-second cooldown allows sending now. */
    public boolean canSendNow(long nowMs) {
        if (!enabled.get() || executor.isShutdown()) return false;
        long prev = lastAlertEpochMs.get();
        return prev == 0L || (nowMs - prev) >= cooldownMs;
    }

    public List<Recipient> getRecipients() {
        return recipients;
    }

    public final void reloadRecipients() {
        List<Recipient> loaded = loadRecipientsFromFile(accountsJsonPath);
        this.recipients = loaded;
        logger.info("WhatsAppAlertService loaded {} recipient(s).", loaded.size());
    }

    /**
     * Checks GOWA reachability and login state. If unreachable, starts {@code start-gowa.sh}
     * in the background and polls up to ~10 seconds for the REST server to become reachable
     * and finish auto-connecting WhatsApp. If already reachable and mid-connection, waits
     * briefly for auto-connect to complete.
     */
    public GowaStatus ensureGowaRunning() {
        GowaStatus current = checkStatus();
        if (current.ready()) {
            logger.info("GOWA already running and connected at {} (device={})", baseUrl, current.deviceId());
            return current;
        }
        if (current.reachable()) {
            // If GOWA was started moments ago and is still auto-connecting, wait briefly for login
            if (current.detail() != null && current.detail().toLowerCase(java.util.Locale.ROOT).contains("connecting")) {
                try {
                    GowaStatus polled = current;
                    for (int attempt = 0; attempt < 20; attempt++) {
                        Thread.sleep(500);
                        polled = checkStatus();
                        if (polled.ready()
                                || !polled.reachable()
                                || polled.detail() == null
                                || !polled.detail().toLowerCase(java.util.Locale.ROOT).contains("connecting")) {
                            break;
                        }
                    }
                    logger.info("GOWA running at {} (ready={}: {})", baseUrl, polled.ready(), polled.detail());
                    return polled;
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return current;
                }
            }
            logger.info("GOWA already running at {} (ready={}: {})", baseUrl, current.ready(), current.detail());
            return current;
        }

        if (startGowaScriptPath == null || !Files.isRegularFile(startGowaScriptPath)) {
            String msg = "GOWA offline and start script not found at " + startGowaScriptPath;
            logger.warn(msg);
            return new GowaStatus(false, false, deviceId, msg);
        }

        try {
            File scriptFile = startGowaScriptPath.toAbsolutePath().normalize().toFile();
            File workDir = scriptFile.getParentFile();
            File logFile = new File("/tmp/gowa-tapoviewer.log");

            logger.info("GOWA not running at {} — launching {} ...", baseUrl, scriptFile.getPath());
            ProcessBuilder pb = new ProcessBuilder("/bin/bash", scriptFile.getAbsolutePath());
            pb.directory(workDir);
            pb.redirectErrorStream(true);
            pb.redirectOutput(ProcessBuilder.Redirect.appendTo(logFile));
            Process proc = pb.start();
            this.managedGowaProcess = proc;

            // Poll up to 10 seconds for GOWA to become reachable AND finish auto-connecting WhatsApp
            GowaStatus lastPolled = null;
            for (int attempt = 0; attempt < 20; attempt++) {
                Thread.sleep(500);
                if (!proc.isAlive()) {
                    String err = "GOWA exited immediately (code " + proc.exitValue()
                            + "); check /tmp/gowa-tapoviewer.log";
                    logger.warn(err);
                    return new GowaStatus(false, false, deviceId, err);
                }
                GowaStatus polled = checkStatus();
                lastPolled = polled;
                if (polled.ready()) {
                    logger.info("GOWA started and logged in (device={}: {})", polled.deviceId(), polled.detail());
                    return polled;
                }
            }
            if (lastPolled != null && lastPolled.reachable()) {
                logger.info("GOWA started but not yet logged in (device={}: {})",
                        lastPolled.deviceId(), lastPolled.detail());
                return lastPolled;
            }
            return new GowaStatus(false, false, deviceId,
                    "Started GOWA but server did not respond within 10s (see /tmp/gowa-tapoviewer.log)");
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return new GowaStatus(false, false, deviceId, "Interrupted while starting GOWA");
        } catch (Exception e) {
            String msg = "Failed to start GOWA: " + e.getMessage();
            logger.warn(msg);
            return new GowaStatus(false, false, deviceId, msg);
        }
    }

    /**
     * Submits a rate-limited (max 1 alert per {@code cooldownMs}) seizure alert asynchronously.
     *
     * @param cameraName   camera that triggered the confirmed seizure
     * @param triggerReason human-readable trigger description
     * @param snapshotJpeg optional JPEG bytes of the alert frame (sends via {@code /send/image} if present)
     * @return {@code true} if the alert was accepted for delivery (not rate-limited or disabled)
     */
    public boolean submitAlert(String cameraName, String triggerReason, byte[] snapshotJpeg) {
        return submitAlert(cameraName, triggerReason, snapshotJpeg, System.currentTimeMillis());
    }

    boolean submitAlert(String cameraName, String triggerReason, byte[] snapshotJpeg, long nowMs) {
        if (!enabled.get() || executor.isShutdown()) {
            return false;
        }

        // Atomic global 1-per-minute rate limit gate
        while (true) {
            long prev = lastAlertEpochMs.get();
            if (prev != 0L && (nowMs - prev) < cooldownMs) {
                return false;
            }
            if (lastAlertEpochMs.compareAndSet(prev, nowMs)) {
                break;
            }
        }

        final byte[] jpegCopy = (snapshotJpeg != null && snapshotJpeg.length > 0) ? snapshotJpeg : null;
        try {
            executor.submit(() -> deliverAlertBlocking(cameraName, triggerReason, jpegCopy, nowMs));
            return true;
        } catch (java.util.concurrent.RejectedExecutionException e) {
            return false;
        }
    }

    /** Synchronous delivery worker (package-private for deterministic unit tests). */
    boolean deliverAlertBlocking(String cameraName, String triggerReason, byte[] snapshotJpeg, long attemptMs) {
        List<Recipient> targets = resolveAlertTargets();
        if (targets.isEmpty()) {
            logger.warn("WhatsApp alert skipped: no alert group ({}) or recipients configured in {}",
                    alertsGroupName, accountsJsonPath);
            return false;
        }

        String caption = formatAlertText(cameraName, triggerReason);
        int sentCount = 0;

        for (Recipient r : targets) {
            try {
                if (snapshotJpeg != null && snapshotJpeg.length > 0) {
                    try {
                        sendImageMessage(r.phone(), caption, snapshotJpeg);
                        sentCount++;
                        logger.info("WhatsApp snapshot alert sent to {} for [{}]", r.name(), cameraName);
                        continue;
                    } catch (Exception imgEx) {
                        logger.warn("WhatsApp /send/image failed for {} ({}), falling back to text message.",
                                r.name(), imgEx.getMessage());
                    }
                }
                sendTextMessage(r.phone(), caption);
                sentCount++;
                logger.info("WhatsApp text alert sent to {} for [{}]", r.name(), cameraName);
            } catch (Exception ex) {
                logger.warn("Failed to send WhatsApp alert to {}: {}", r.name(), ex.getMessage());
            }
        }

        if (sentCount == 0) {
            // Short retry backoff so a transient GOWA hiccup doesn't lock out alerts for a full minute
            long retrySlot = Math.max(1L, attemptMs - cooldownMs + Math.min(cooldownMs, FAILURE_RETRY_BACKOFF_MS));
            lastAlertEpochMs.compareAndSet(attemptMs, retrySlot);
            return false;
        }
        return true;
    }

    /**
     * Resolves urgent seizure alert targets: prefers the configured WhatsApp alerts group
     * (e.g. {@code Monitor Alerts}) and automatically falls back to direct {@code accounts.json}
     * recipients if the group is unset or cannot be resolved (fail-safe).
     */
    private List<Recipient> resolveAlertTargets() {
        String grp = this.alertsGroupName;
        if (grp != null && !grp.isBlank()) {
            Optional<String> groupJid = resolveGroupJid(grp);
            if (groupJid.isPresent()) {
                return List.of(new Recipient(grp, groupJid.get()));
            }
            logger.warn("WhatsApp alerts group '{}' not found via GOWA; falling back to accounts.json recipients.", grp);
        }
        List<Recipient> direct = this.recipients;
        if (direct.isEmpty()) {
            reloadRecipients();
            direct = this.recipients;
        }
        return direct;
    }

    /**
     * Submits a non-urgent status/health message to the dedicated status group (e.g. {@code Monitor Status})
     * on its own worker thread. Never touches or delays the urgent seizure alert cooldown.
     */
    public boolean submitStatusMessage(String text) {
        return submitStatusMessage(text, null);
    }

    /**
     * Submits a non-urgent status/health message on the dedicated status worker thread and
     * optionally reports actual HTTP delivery success/failure via {@code deliveryCallback}.
     */
    public boolean submitStatusMessage(String text, Consumer<Boolean> deliveryCallback) {
        if (!enabled.get() || statusExecutor.isShutdown() || text == null || text.isBlank()) {
            if (deliveryCallback != null) deliveryCallback.accept(false);
            return false;
        }
        try {
            statusExecutor.submit(() -> {
                boolean ok = false;
                try {
                    ok = deliverStatusBlocking(text);
                } finally {
                    if (deliveryCallback != null) {
                        deliveryCallback.accept(ok);
                    }
                }
            });
            return true;
        } catch (java.util.concurrent.RejectedExecutionException e) {
            if (deliveryCallback != null) deliveryCallback.accept(false);
            return false;
        }
    }

    /**
     * Sends a status message and waits up to {@code timeoutMs} (used for graceful shutdown 1-liner).
     */
    public boolean sendStatusMessageSync(String text, long timeoutMs) {
        if (!enabled.get() || statusExecutor.isShutdown() || text == null || text.isBlank()) {
            return false;
        }
        try {
            Future<Boolean> fut = statusExecutor.submit(() -> deliverStatusBlocking(text));
            return Boolean.TRUE.equals(fut.get(Math.max(200L, timeoutMs), TimeUnit.MILLISECONDS));
        } catch (Exception e) {
            logger.debug("Synchronous status message did not complete within {}ms: {}", timeoutMs, e.getMessage());
            return false;
        }
    }

    /** Synchronous status delivery worker (package-private for deterministic unit tests). */
    boolean deliverStatusBlocking(String text) {
        if (text == null || text.isBlank()) return false;
        String grp = this.statusGroupName;
        if (grp == null || grp.isBlank()) {
            logger.warn("WhatsApp status message skipped: no status group configured.");
            return false;
        }
        Optional<String> groupJid = resolveGroupJid(grp);
        if (groupJid.isEmpty()) {
            logger.warn("WhatsApp status message skipped: group '{}' not found in GOWA.", grp);
            return false;
        }
        try {
            sendTextMessage(groupJid.get(), text);
            logger.info("WhatsApp status message sent to '{}'", grp);
            return true;
        } catch (Exception ex) {
            logger.warn("Failed to send WhatsApp status message to '{}': {}", grp, ex.getMessage());
            return false;
        }
    }

    /** Queries GOWA {@code GET /user/my/groups} and returns all joined WhatsApp groups. */
    public List<WhatsAppGroup> listGroups() throws IOException, InterruptedException {
        if (deviceId == null) {
            discoverDevice().ifPresent(id -> this.deviceId = id);
        }
        HttpResponse<String> resp = sendGet("/user/my/groups");
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            throw new IOException("GOWA /user/my/groups HTTP " + resp.statusCode() + ": " + resp.body());
        }
        JsonNode arr = extractDeviceArray(parseJsonQuietly(resp.body()));
        if (arr == null || !arr.isArray()) {
            return List.of();
        }
        Map<String, WhatsAppGroup> refreshed = new LinkedHashMap<>();
        List<WhatsAppGroup> list = new ArrayList<>();
        for (JsonNode g : arr) {
            String jid = firstNonBlank(g.path("jid").asText(""), g.path("JID").asText(""));
            String name = firstNonBlank(g.path("name").asText(""), g.path("Name").asText(""));
            int participants = g.path("participant_count").asInt(0);
            if (!jid.isBlank() && !name.isBlank()) {
                WhatsAppGroup group = new WhatsAppGroup(jid, name, participants);
                list.add(group);
                refreshed.put(name.trim().toLowerCase(Locale.ROOT), group);
            }
        }
        this.groupCacheByLowerName = Map.copyOf(refreshed);
        lastGroupRefreshMs.set(System.currentTimeMillis());
        return List.copyOf(list);
    }

    public void refreshGroupsQuietly() {
        try {
            List<WhatsAppGroup> groups = listGroups();
            logger.info("WhatsAppAlertService discovered {} group(s) via GOWA.", groups.size());
        } catch (Exception e) {
            logger.debug("Could not refresh WhatsApp groups: {}", e.getMessage());
        }
    }

    /**
     * Resolves a WhatsApp group name (case-insensitive) or explicit JID ({@code ...@g.us}) to its JID.
     * Refreshes the cached GOWA group list on miss or when stale.
     */
    public Optional<String> resolveGroupJid(String groupNameOrJid) {
        if (groupNameOrJid == null || groupNameOrJid.isBlank()) {
            return Optional.empty();
        }
        String trimmed = groupNameOrJid.trim();
        if (trimmed.contains("@")) {
            return Optional.of(trimmed);
        }
        String key = trimmed.toLowerCase(Locale.ROOT);
        WhatsAppGroup cached = groupCacheByLowerName.get(key);
        long ageMs = System.currentTimeMillis() - lastGroupRefreshMs.get();
        if (cached != null && ageMs < GROUP_CACHE_TTL_MS) {
            return Optional.of(cached.jid());
        }
        refreshGroupsQuietly();
        WhatsAppGroup refreshed = groupCacheByLowerName.get(key);
        return (refreshed != null) ? Optional.of(refreshed.jid()) : Optional.empty();
    }

    public boolean isGroupResolved(String groupNameOrJid) {
        if (groupNameOrJid == null || groupNameOrJid.isBlank()) return false;
        String trimmed = groupNameOrJid.trim();
        if (trimmed.contains("@")) return true;
        return groupCacheByLowerName.containsKey(trimmed.toLowerCase(Locale.ROOT));
    }

    public static String formatAlertText(String cameraName, String triggerReason) {
        String cam = (cameraName != null && !cameraName.isBlank()) ? cameraName : "Camera";
        String reason = (triggerReason != null && !triggerReason.isBlank())
                ? triggerReason
                : "Confirmed seizure activity detected";
        String timeStr = LocalTime.now().format(TIME_FMT);
        return String.format("SEIZURE ALERT - %s%nTime: %s%nTrigger: %s", cam, timeStr, reason);
    }

    public static String formatRecipientJid(String phone) {
        String trimmed = phone.trim();
        if (trimmed.contains("@")) {
            return trimmed;
        }
        String digits = trimmed.replaceAll("\\D", "");
        if (digits.isEmpty()) {
            throw new IllegalArgumentException("Phone number contains no digits");
        }
        return digits + "@s.whatsapp.net";
    }

    public GowaStatus checkStatus() {
        try {
            if (deviceId == null) {
                discoverDevice().ifPresent(id -> this.deviceId = id);
            }
            HttpResponse<String> resp = sendGet("/app/status");
            if (resp.statusCode() == 400 || resp.statusCode() == 404) {
                Optional<String> rediscovered = discoverDevice();
                if (rediscovered.isPresent() && !rediscovered.get().equals(this.deviceId)) {
                    this.deviceId = rediscovered.get();
                    resp = sendGet("/app/status");
                }
            }
            if (resp.statusCode() >= 200 && resp.statusCode() < 300) {
                JsonNode root = parseJsonQuietly(resp.body());
                JsonNode res = (root != null && root.has("results")) ? root.path("results") : root;
                boolean connected = res != null && (res.path("is_connected").asBoolean(false)
                        || res.path("connected").asBoolean(false));
                boolean loggedIn = res != null && (res.path("is_logged_in").asBoolean(false)
                        || res.path("logged_in").asBoolean(false));
                String jid = res != null ? firstNonBlank(res.path("jid").asText(""), res.path("device_id").asText("")) : "";
                if (!loggedIn && connected && !jid.isBlank()) {
                    loggedIn = true;
                }
                boolean ready = connected && loggedIn;
                String detail = ready ? "Connected" : "Not logged in (open " + baseUrl + " to scan QR)";
                return new GowaStatus(true, ready, deviceId, detail);
            }
            if (resp.statusCode() == 401 || resp.statusCode() == 403) {
                return new GowaStatus(true, false, deviceId, "Auth failed (HTTP " + resp.statusCode() + ")");
            }

            // Fallback: GOWA v3.7+ reports device login state on /devices (and returns 404 on /app/status)
            GowaStatus fromDevices = checkStatusFromDevicesEndpoint();
            if (fromDevices != null) {
                return fromDevices;
            }
            return new GowaStatus(true, false, deviceId, "HTTP " + resp.statusCode());
        } catch (ConnectException | HttpTimeoutException e) {
            return new GowaStatus(false, false, deviceId, "GOWA unreachable at " + baseUrl);
        } catch (IOException e) {
            return new GowaStatus(false, false, deviceId, "GOWA error: " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new GowaStatus(false, false, deviceId, "Interrupted");
        }
    }

    private GowaStatus checkStatusFromDevicesEndpoint() throws IOException, InterruptedException {
        for (String path : new String[]{"/devices", "/app/devices"}) {
            HttpResponse<String> resp = sendGet(path);
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                continue;
            }
            JsonNode devices = extractDeviceArray(parseJsonQuietly(resp.body()));
            if (devices == null || !devices.isArray()) {
                continue;
            }
            if (devices.isEmpty()) {
                return new GowaStatus(true, false, null,
                        "No WhatsApp device linked yet (open " + baseUrl + " to scan QR)");
            }

            // Prefer a device matching configured deviceId; fall back to any device if configured ID is stale
            GowaStatus matched = evaluateDevices(devices, true);
            if (matched != null) {
                return matched;
            }
            GowaStatus any = evaluateDevices(devices, false);
            if (any != null) {
                return any;
            }
        }
        return null;
    }

    private GowaStatus evaluateDevices(JsonNode devices, boolean filterByConfiguredId) {
        String fallbackId = null;
        String fallbackState = "";
        boolean sawCandidate = false;
        for (JsonNode dev : devices) {
            String id = firstNonBlank(dev.path("device_id").asText(""), dev.path("id").asText(""));
            if (filterByConfiguredId && deviceId != null && !deviceId.isBlank()
                    && !id.isBlank() && !deviceId.equals(id)) {
                continue;
            }
            sawCandidate = true;
            String state = dev.path("state").asText("");
            if (fallbackId == null) {
                fallbackId = id;
                fallbackState = state;
            }
            if (isDeviceLoggedIn(dev)) {
                if (!id.isBlank()) {
                    this.deviceId = id;
                }
                return new GowaStatus(true, true, id.isBlank() ? deviceId : id, "Connected");
            }
        }
        if (!sawCandidate) {
            return null;
        }
        String detail = (!fallbackState.isBlank() && !"disconnected".equalsIgnoreCase(fallbackState))
                ? "Device status: " + fallbackState
                : "Not logged in (open " + baseUrl + " to scan QR)";
        return new GowaStatus(true, false, fallbackId != null ? fallbackId : deviceId, detail);
    }

    private static boolean isDeviceLoggedIn(JsonNode dev) {
        String state = dev.path("state").asText("");
        if ("logged_in".equalsIgnoreCase(state) || "connected".equalsIgnoreCase(state)) {
            return true;
        }
        if ("disconnected".equalsIgnoreCase(state) || "connecting".equalsIgnoreCase(state)
                || "logged_out".equalsIgnoreCase(state)) {
            return false;
        }
        boolean connected = dev.path("is_connected").asBoolean(false)
                || dev.path("connected").asBoolean(false);
        boolean loggedIn = dev.path("is_logged_in").asBoolean(false)
                || dev.path("logged_in").asBoolean(false);
        return connected && loggedIn;
    }

    public void sendTextMessage(String phone, String text) throws IOException, InterruptedException {
        if (deviceId == null) {
            discoverDevice().ifPresent(id -> this.deviceId = id);
        }
        ObjectNode payload = objectMapper.createObjectNode();
        payload.put("phone", formatRecipientJid(phone));
        payload.put("message", text);

        HttpRequest.Builder req = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + "/send/message"))
                .timeout(SEND_TIMEOUT)
                .header("Accept", "application/json")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(
                        objectMapper.writeValueAsString(payload), StandardCharsets.UTF_8));
        applyCommonHeaders(req);

        HttpResponse<String> resp = httpClient.send(req.build(), HttpResponse.BodyHandlers.ofString());
        validateGowaResponse(resp);
    }

    public void sendImageMessage(String phone, String caption, byte[] jpegBytes) throws IOException, InterruptedException {
        if (deviceId == null) {
            discoverDevice().ifPresent(id -> this.deviceId = id);
        }
        String boundary = "----TapoViewerBoundary" + UUID.randomUUID().toString().replace("-", "");
        byte[] multipartBody = buildMultipartImageBody(boundary, formatRecipientJid(phone), caption, jpegBytes);

        HttpRequest.Builder req = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + "/send/image"))
                .timeout(SEND_TIMEOUT)
                .header("Accept", "application/json")
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .POST(HttpRequest.BodyPublishers.ofByteArray(multipartBody));
        applyCommonHeaders(req);

        HttpResponse<String> resp = httpClient.send(req.build(), HttpResponse.BodyHandlers.ofString());
        validateGowaResponse(resp);
    }

    private static byte[] buildMultipartImageBody(String boundary, String phoneJid,
                                                  String caption, byte[] jpegBytes) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(jpegBytes.length + 512);
        String crlf = "\r\n";

        // phone field
        out.write(("--" + boundary + crlf).getBytes(StandardCharsets.UTF_8));
        out.write(("Content-Disposition: form-data; name=\"phone\"" + crlf + crlf).getBytes(StandardCharsets.UTF_8));
        out.write((phoneJid + crlf).getBytes(StandardCharsets.UTF_8));

        // caption field
        out.write(("--" + boundary + crlf).getBytes(StandardCharsets.UTF_8));
        out.write(("Content-Disposition: form-data; name=\"caption\"" + crlf + crlf).getBytes(StandardCharsets.UTF_8));
        out.write((caption + crlf).getBytes(StandardCharsets.UTF_8));

        // compress field
        out.write(("--" + boundary + crlf).getBytes(StandardCharsets.UTF_8));
        out.write(("Content-Disposition: form-data; name=\"compress\"" + crlf + crlf).getBytes(StandardCharsets.UTF_8));
        out.write(("true" + crlf).getBytes(StandardCharsets.UTF_8));

        // image file part
        out.write(("--" + boundary + crlf).getBytes(StandardCharsets.UTF_8));
        out.write(("Content-Disposition: form-data; name=\"image\"; filename=\"seizure_alert.jpg\"" + crlf).getBytes(StandardCharsets.UTF_8));
        out.write(("Content-Type: image/jpeg" + crlf + crlf).getBytes(StandardCharsets.UTF_8));
        out.write(jpegBytes);
        out.write(crlf.getBytes(StandardCharsets.UTF_8));

        // closing boundary
        out.write(("--" + boundary + "--" + crlf).getBytes(StandardCharsets.UTF_8));
        return out.toByteArray();
    }

    private void validateGowaResponse(HttpResponse<String> resp) throws IOException {
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            throw new IOException("GOWA HTTP " + resp.statusCode() + ": " + resp.body());
        }
        JsonNode root = parseJsonQuietly(resp.body());
        if (root != null) {
            String code = root.path("code").asText("");
            if (!code.isBlank() && !"SUCCESS".equalsIgnoreCase(code)) {
                throw new IOException("GOWA error (" + code + "): " + root.path("message").asText(code));
            }
        }
    }

    private Optional<String> discoverDevice() throws IOException, InterruptedException {
        for (String path : new String[]{"/devices", "/app/devices"}) {
            HttpResponse<String> resp = sendGet(path);
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) continue;
            JsonNode root = parseJsonQuietly(resp.body());
            JsonNode devices = extractDeviceArray(root);
            if (devices == null || !devices.isArray() || devices.isEmpty()) continue;

            String fallback = null;
            for (JsonNode dev : devices) {
                String id = firstNonBlank(dev.path("device_id").asText(""), dev.path("id").asText(""));
                if (id.isBlank()) continue;
                if (fallback == null) fallback = id;
                boolean connected = dev.path("is_connected").asBoolean(false)
                        || dev.path("connected").asBoolean(false)
                        || "logged_in".equalsIgnoreCase(dev.path("state").asText(""))
                        || "connected".equalsIgnoreCase(dev.path("state").asText(""));
                if (connected) {
                    return Optional.of(id);
                }
            }
            if (fallback != null) {
                return Optional.of(fallback);
            }
        }
        return Optional.empty();
    }

    private JsonNode extractDeviceArray(JsonNode root) {
        if (root == null) return null;
        if (root.isArray()) return root;
        JsonNode results = root.path("results");
        if (results.isArray()) return results;
        if (results.path("data").isArray()) return results.path("data");
        if (root.path("data").isArray()) return root.path("data");
        return null;
    }

    private HttpResponse<String> sendGet(String path) throws IOException, InterruptedException {
        HttpRequest.Builder req = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + path))
                .timeout(STATUS_TIMEOUT)
                .header("Accept", "application/json")
                .GET();
        applyCommonHeaders(req);
        return httpClient.send(req.build(), HttpResponse.BodyHandlers.ofString());
    }

    private void applyCommonHeaders(HttpRequest.Builder req) {
        String id = this.deviceId;
        if (id != null && !id.isBlank()) {
            req.header("X-Device-Id", id);
        }
        if (basicAuthHeader != null) {
            req.header("Authorization", basicAuthHeader);
        }
    }

    private JsonNode parseJsonQuietly(String body) {
        if (body == null || body.isBlank()) return null;
        try {
            return objectMapper.readTree(body);
        } catch (IOException e) {
            return null;
        }
    }

    public static List<Recipient> loadRecipientsFromFile(Path path) {
        if (path == null || !Files.isRegularFile(path)) {
            return List.of();
        }
        try {
            ObjectMapper mapper = new ObjectMapper();
            JsonNode root = mapper.readTree(path.toFile());
            JsonNode accounts = (root != null) ? root.path("accounts") : null;
            if (accounts == null || !accounts.isArray()) {
                return List.of();
            }
            List<Recipient> result = new ArrayList<>();
            for (JsonNode node : accounts) {
                String name = node.path("name").asText("").trim();
                String phone = node.path("phone").asText("").trim();
                if (!name.isBlank() && !phone.isBlank()) {
                    result.add(new Recipient(name, phone));
                }
            }
            return List.copyOf(result);
        } catch (Exception e) {
            logger.warn("Could not load WhatsApp recipients from {}: {}", path, e.getMessage());
            return List.of();
        }
    }

    private static String encodeBasicAuth(String credentials) {
        if (credentials == null || credentials.isBlank()) return null;
        return "Basic " + Base64.getEncoder().encodeToString(credentials.getBytes(StandardCharsets.UTF_8));
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) return v;
        }
        return "";
    }

    private static String resolveEnv(String key, String defaultVal) {
        String v = System.getenv(key);
        return (v != null && !v.isBlank()) ? v : defaultVal;
    }

    public void shutdown() {
        executor.shutdownNow();
        statusExecutor.shutdownNow();
        Process proc = this.managedGowaProcess;
        if (proc != null && proc.isAlive()) {
            logger.info("Stopping managed GOWA server process...");
            proc.destroy();
        }
    }
}

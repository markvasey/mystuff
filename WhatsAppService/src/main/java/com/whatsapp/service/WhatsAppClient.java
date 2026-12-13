package com.whatsapp.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.Optional;

/**
 * HTTP client for a locally running GOWA (go-whatsapp-web-multidevice / whatsmeow) server.
 */
public class WhatsAppClient {
    public static final String DEFAULT_BASE_URL = "http://localhost:3000";
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration STATUS_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(20);

    public record ConnectionStatus(
            boolean reachable,
            boolean connected,
            boolean loggedIn,
            String deviceId,
            String jid,
            String detail
    ) {
        public boolean isReady() {
            return reachable && connected && loggedIn;
        }
    }

    public record SendResult(
            String messageId,
            String status,
            String detail
    ) {}

    private final String baseUrl;
    private final String basicAuthHeader;
    private final HttpClient httpClient;
    private final ObjectMapper objectMapper;
    private volatile String deviceId;

    public WhatsAppClient() {
        this(DEFAULT_BASE_URL, null, null);
    }

    public WhatsAppClient(String baseUrl) {
        this(baseUrl, null, null);
    }

    public WhatsAppClient(String baseUrl, String deviceId, String basicAuthCredentials) {
        if (baseUrl == null || baseUrl.isBlank()) {
            throw new IllegalArgumentException("GOWA base URL must not be blank");
        }
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        this.deviceId = (deviceId != null && !deviceId.isBlank()) ? deviceId.trim() : null;
        this.basicAuthHeader = encodeBasicAuth(basicAuthCredentials);
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(CONNECT_TIMEOUT)
                .build();
        this.objectMapper = new ObjectMapper();
    }

    public String getBaseUrl() {
        return baseUrl;
    }

    public String getDeviceId() {
        return deviceId;
    }

    public boolean isConnected() {
        return checkStatus().isReady();
    }

    /**
     * Queries GOWA for server reachability and WhatsApp login/connection state.
     * Automatically discovers an active device ID via /devices (or /app/devices) if none was configured.
     */
    public ConnectionStatus checkStatus() {
        try {
            if (deviceId == null) {
                discoverDevice().ifPresent(discovered -> this.deviceId = discovered);
            }

            HttpResponse<String> response = sendGet("/app/status");
            if (response.statusCode() == 400 || response.statusCode() == 404) {
                // Retry once after refreshing device discovery (e.g. device was just linked in browser)
                Optional<String> rediscovered = discoverDevice();
                if (rediscovered.isPresent()) {
                    this.deviceId = rediscovered.get();
                    response = sendGet("/app/status");
                }
            }

            if (response.statusCode() == 401 || response.statusCode() == 403) {
                return new ConnectionStatus(
                        true, false, false, deviceId, null,
                        "Authentication failed (HTTP " + response.statusCode() + "). Check GOWA_AUTH credentials."
                );
            }

            if (response.statusCode() >= 200 && response.statusCode() < 300) {
                return parseStatusResponse(response.body());
            }

            // Fallback: check /devices directly in case this GOWA version reports status there
            ConnectionStatus fromDevices = checkStatusFromDevicesEndpoint();
            if (fromDevices != null) {
                return fromDevices;
            }

            return new ConnectionStatus(
                    true, false, false, deviceId, null,
                    extractErrorMessage(response.body(), "HTTP " + response.statusCode())
            );
        } catch (ConnectException | HttpTimeoutException e) {
            String msg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            return new ConnectionStatus(
                    false, false, false, deviceId, null,
                    "Cannot connect to GOWA at " + baseUrl + " (" + msg + ")"
            );
        } catch (IOException e) {
            String msg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            return new ConnectionStatus(
                    false, false, false, deviceId, null,
                    "Error contacting GOWA at " + baseUrl + ": " + msg
            );
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new ConnectionStatus(false, false, false, deviceId, null, "Status check interrupted");
        }
    }

    /**
     * Sends a plain text WhatsApp message through GOWA's POST /send/message endpoint.
     */
    public SendResult sendMessage(String phone, String text) throws IOException, InterruptedException {
        if (phone == null || phone.isBlank()) {
            throw new IllegalArgumentException("Phone number must not be blank");
        }
        if (text == null || text.isBlank()) {
            throw new IllegalArgumentException("Message text must not be blank");
        }

        String recipientJid = formatRecipientJid(phone);

        if (deviceId == null) {
            discoverDevice().ifPresent(discovered -> this.deviceId = discovered);
        }

        ObjectNode payload = objectMapper.createObjectNode();
        payload.put("phone", recipientJid);
        payload.put("message", text);

        HttpResponse<String> response = sendPost("/send/message", objectMapper.writeValueAsString(payload));
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            String detail = extractErrorMessage(response.body(), "HTTP " + response.statusCode());
            throw new IOException("GOWA rejected send request (HTTP " + response.statusCode() + "): " + detail);
        }

        JsonNode root = parseJsonQuietly(response.body());
        if (root == null) {
            throw new IOException("Unexpected non-JSON response from GOWA: " + response.body());
        }

        String code = root.path("code").asText("");
        if (!code.isBlank() && !"SUCCESS".equalsIgnoreCase(code)) {
            String msg = root.path("message").asText(code);
            throw new IOException("GOWA send failed (" + code + "): " + msg);
        }

        JsonNode results = root.path("results");
        String messageId = firstNonBlank(
                results.path("message_id").asText(""),
                results.path("id").asText(""),
                root.path("message_id").asText("")
        );
        String status = results.path("status").asText("SENT");
        String detail = root.path("message").asText("Success");

        if ("ERROR".equalsIgnoreCase(status) || "FAILED".equalsIgnoreCase(status)) {
            throw new IOException("WhatsApp reported message failure (" + status + "): " + detail);
        }

        return new SendResult(messageId, status, detail);
    }

    public static String formatRecipientJid(String phone) {
        String trimmed = phone.trim();
        if (trimmed.contains("@")) {
            return trimmed;
        }
        String digits = trimmed.replaceAll("\\D", "");
        if (digits.isEmpty()) {
            throw new IllegalArgumentException("Phone number contains no digits: " + phone);
        }
        return digits + "@s.whatsapp.net";
    }

    private Optional<String> discoverDevice() throws IOException, InterruptedException {
        for (String path : new String[]{"/devices", "/app/devices"}) {
            HttpResponse<String> response = sendGet(path);
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                continue;
            }
            JsonNode devices = extractDeviceArray(parseJsonQuietly(response.body()));
            if (devices == null || !devices.isArray() || devices.isEmpty()) {
                continue;
            }

            // Prefer a logged-in / connected device; otherwise fall back to the first device slot
            String fallbackId = null;
            for (JsonNode device : devices) {
                String id = firstNonBlank(
                        device.path("device_id").asText(""),
                        device.path("id").asText("")
                );
                if (id.isBlank()) {
                    continue;
                }
                if (fallbackId == null) {
                    fallbackId = id;
                }
                if (isDeviceActive(device)) {
                    return Optional.of(id);
                }
            }
            if (fallbackId != null) {
                return Optional.of(fallbackId);
            }
        }
        return Optional.empty();
    }

    private ConnectionStatus checkStatusFromDevicesEndpoint() throws IOException, InterruptedException {
        for (String path : new String[]{"/devices", "/app/devices"}) {
            HttpResponse<String> response = sendGet(path);
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                continue;
            }
            JsonNode devices = extractDeviceArray(parseJsonQuietly(response.body()));
            if (devices == null || !devices.isArray()) {
                continue;
            }
            if (devices.isEmpty()) {
                return new ConnectionStatus(
                        true, false, false, null, null,
                        "No WhatsApp device linked yet. Open " + baseUrl + " in your browser to add and scan a device."
                );
            }
            for (JsonNode device : devices) {
                String id = firstNonBlank(device.path("device_id").asText(""), device.path("id").asText(""));
                if (deviceId != null && !deviceId.equals(id)) {
                    continue;
                }
                boolean active = isDeviceActive(device);
                String jid = firstNonBlank(device.path("jid").asText(""), device.path("device").asText(""));
                if (active && !id.isBlank()) {
                    this.deviceId = id;
                }
                return new ConnectionStatus(
                        true,
                        active,
                        active,
                        id.isBlank() ? deviceId : id,
                        jid.isBlank() ? null : jid,
                        active ? "Connected" : "Device found but not logged in. Open " + baseUrl + " to scan QR."
                );
            }
        }
        return null;
    }

    private ConnectionStatus parseStatusResponse(String body) {
        JsonNode root = parseJsonQuietly(body);
        if (root == null) {
            return new ConnectionStatus(true, false, false, deviceId, null, "Invalid JSON from /app/status");
        }
        JsonNode results = root.has("results") ? root.path("results") : root;
        boolean connected = results.path("is_connected").asBoolean(false)
                || results.path("connected").asBoolean(false);
        boolean loggedIn = results.path("is_logged_in").asBoolean(false)
                || results.path("logged_in").asBoolean(false);
        String jid = firstNonBlank(
                results.path("jid").asText(""),
                results.path("device_id").asText("")
        );
        if (!loggedIn && !jid.isBlank() && connected) {
            loggedIn = true;
        }
        String detail = root.path("message").asText(
                (connected && loggedIn) ? "Connected" : "Not logged in"
        );
        return new ConnectionStatus(
                true,
                connected,
                loggedIn,
                deviceId,
                jid.isBlank() ? null : jid,
                detail
        );
    }

    private JsonNode extractDeviceArray(JsonNode root) {
        if (root == null) {
            return null;
        }
        if (root.isArray()) {
            return root;
        }
        JsonNode results = root.path("results");
        if (results.isArray()) {
            return results;
        }
        if (results.path("data").isArray()) {
            return results.path("data");
        }
        if (root.path("data").isArray()) {
            return root.path("data");
        }
        return null;
    }

    private boolean isDeviceActive(JsonNode device) {
        boolean loggedIn = device.path("is_logged_in").asBoolean(false);
        boolean connected = device.path("is_connected").asBoolean(false)
                || device.path("connected").asBoolean(false);
        String state = device.path("state").asText("");
        String jid = firstNonBlank(device.path("jid").asText(""), device.path("device").asText(""));
        return (loggedIn && connected)
                || connected
                || "logged_in".equalsIgnoreCase(state)
                || "connected".equalsIgnoreCase(state)
                || (!jid.isBlank() && !"disconnected".equalsIgnoreCase(state));
    }

    private HttpResponse<String> sendGet(String path) throws IOException, InterruptedException {
        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + path))
                .timeout(STATUS_TIMEOUT)
                .header("Accept", "application/json")
                .GET();
        applyCommonHeaders(builder);
        return httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> sendPost(String path, String jsonBody) throws IOException, InterruptedException {
        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + path))
                .timeout(REQUEST_TIMEOUT)
                .header("Accept", "application/json")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(jsonBody, StandardCharsets.UTF_8));
        applyCommonHeaders(builder);
        return httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private void applyCommonHeaders(HttpRequest.Builder builder) {
        String currentDeviceId = this.deviceId;
        if (currentDeviceId != null && !currentDeviceId.isBlank()) {
            builder.header("X-Device-Id", currentDeviceId);
        }
        if (basicAuthHeader != null) {
            builder.header("Authorization", basicAuthHeader);
        }
    }

    private JsonNode parseJsonQuietly(String body) {
        if (body == null || body.isBlank()) {
            return null;
        }
        try {
            return objectMapper.readTree(body);
        } catch (IOException e) {
            return null;
        }
    }

    private String extractErrorMessage(String body, String fallback) {
        JsonNode root = parseJsonQuietly(body);
        if (root != null) {
            String msg = firstNonBlank(
                    root.path("message").asText(""),
                    root.path("error").asText(""),
                    root.path("code").asText("")
            );
            if (!msg.isBlank()) {
                return msg;
            }
        }
        return (body != null && !body.isBlank()) ? body.trim() : fallback;
    }

    private static String encodeBasicAuth(String credentials) {
        if (credentials == null || credentials.isBlank()) {
            return null;
        }
        return "Basic " + Base64.getEncoder().encodeToString(credentials.getBytes(StandardCharsets.UTF_8));
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value;
            }
        }
        return "";
    }
}

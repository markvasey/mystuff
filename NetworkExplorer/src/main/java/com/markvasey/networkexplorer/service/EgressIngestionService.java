package com.markvasey.networkexplorer.service;

import com.markvasey.networkexplorer.model.EgressSourceRecord;
import com.markvasey.networkexplorer.model.EgressSourceType;
import com.markvasey.networkexplorer.model.ScanRunRecord;
import com.markvasey.networkexplorer.repository.NetworkRepository;
import com.markvasey.networkexplorer.repository.NetworkRepository.EgressObservationInput;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.*;

@Service
public class EgressIngestionService {

    private static final int MAX_LOG_LINES = 2500;

    private final NetworkRepository repository;
    private final NetworkScanService scanService;
    private final HttpClient httpClient;

    public EgressIngestionService(NetworkRepository repository, NetworkScanService scanService) {
        this.repository = repository;
        this.scanService = scanService;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build();
    }

    /**
     * Ingests pasted or uploaded Pi-hole, AdGuard Home, dnsmasq, Unbound, or router syslog content.
     */
    public synchronized ScanRunRecord ingestRawLogs(String rawContent, String sourceLabel) {
        Instant started = Instant.now();
        String effectiveSource = (sourceLabel == null || sourceLabel.isBlank()) ? "MANUAL_IMPORT" : sourceLabel.trim();
        long runId = repository.startScanRun("EGRESS_LOG_INGEST", "PASSIVE_LOG_ANALYSIS", started);

        List<EgressObservationInput> parsed = EgressLogParsers.parseAutoDetect(rawContent, effectiveSource);
        int stored = repository.recordEgressBatch(parsed, Instant.now());
        int openFindings = scanService.refreshSecurityFindings(Instant.now());

        String summary = "Ingested " + stored + " external domain/flow record(s) from " + effectiveSource + ".";
        repository.completeScanRun(runId, "COMPLETED", repository.findAllDevices().size(), openFindings, summary, Instant.now());
        return repository.findRecentScanRuns(1).getFirst();
    }

    /**
     * Syncs a configured Pi-hole API, AdGuard Home API, or local DNS/router log file source.
     */
    public synchronized ScanRunRecord syncConfiguredSource(long sourceId) {
        EgressSourceRecord source = repository.findEgressSourceById(sourceId)
                .orElseThrow(() -> new NoSuchElementException("Egress source not found: " + sourceId));
        String authToken = repository.findEgressSourceAuthToken(sourceId).orElse(null);

        Instant started = Instant.now();
        long runId = repository.startScanRun("EGRESS_SOURCE_SYNC", "PASSIVE_LOG_ANALYSIS", started);
        try {
            String payload = fetchSourcePayload(source.sourceType(), source.endpointOrPath(), authToken);
            List<EgressObservationInput> parsed = switch (source.sourceType()) {
                case PIHOLE_API -> EgressLogParsers.parseJsonPayload(payload, "PIHOLE");
                case ADGUARD_API -> EgressLogParsers.parseJsonPayload(payload, "ADGUARD");
                case PIHOLE_LOG -> EgressLogParsers.parseSyslogOrDnsmasq(payload, "PIHOLE_LOG");
                case SYSLOG_FILE -> EgressLogParsers.parseSyslogOrDnsmasq(payload, "SYSLOG");
            };

            int stored = repository.recordEgressBatch(parsed, Instant.now());
            int openFindings = scanService.refreshSecurityFindings(Instant.now());
            String status = "OK (" + stored + " domain records synced)";
            repository.updateEgressSourceSyncStatus(sourceId, status, Instant.now());
            repository.completeScanRun(
                    runId, "COMPLETED", repository.findAllDevices().size(), openFindings,
                    "Synced '" + source.name() + "': " + stored + " domain record(s).", Instant.now()
            );
        } catch (Exception e) {
            String errStatus = "ERROR: " + e.getMessage();
            repository.updateEgressSourceSyncStatus(sourceId, errStatus, Instant.now());
            repository.completeScanRun(runId, "FAILED", 0, 0, errStatus, Instant.now());
        }
        return repository.findRecentScanRuns(1).getFirst();
    }

    protected String fetchSourcePayload(EgressSourceType type, String endpointOrPath, String authToken) throws IOException, InterruptedException {
        if (type == EgressSourceType.PIHOLE_LOG || type == EgressSourceType.SYSLOG_FILE) {
            Path p = validateSafeLogFilePath(endpointOrPath);
            if (!Files.isRegularFile(p) || !Files.isReadable(p)) {
                throw new IllegalArgumentException("Log file is not readable: " + p);
            }
            List<String> allLines = Files.readAllLines(p, StandardCharsets.UTF_8);
            int from = Math.max(0, allLines.size() - MAX_LOG_LINES);
            return String.join("\n", allLines.subList(from, allLines.size()));
        }

        URI uri = validateLocalLanHttpUri(endpointOrPath);
        if (type == EgressSourceType.PIHOLE_API) {
            return fetchPiHoleApi(uri, authToken);
        }
        if (type == EgressSourceType.ADGUARD_API) {
            return fetchAdGuardApi(uri, authToken);
        }
        throw new IllegalArgumentException("Unsupported source type: " + type);
    }

    private String fetchPiHoleApi(URI baseUri, String authToken) throws IOException, InterruptedException {
        String raw = baseUri.toString();
        URI targetUri;
        if (raw.contains("api.php") || raw.contains("/api/queries")) {
            targetUri = baseUri;
        } else if (raw.endsWith("/admin") || raw.endsWith("/admin/")) {
            String sep = raw.endsWith("/") ? "" : "/";
            String authParam = (authToken != null && !authToken.isBlank())
                    ? "&auth=" + URLEncoder.encode(authToken, StandardCharsets.UTF_8)
                    : "";
            targetUri = URI.create(raw + sep + "api.php?getAllQueries=500" + authParam);
        } else {
            String trimmed = raw.endsWith("/") ? raw.substring(0, raw.length() - 1) : raw;
            targetUri = URI.create(trimmed + "/api/queries?length=500");
        }

        HttpRequest.Builder req = HttpRequest.newBuilder(targetUri)
                .timeout(Duration.ofSeconds(8))
                .header("Accept", "application/json")
                .GET();
        if (authToken != null && !authToken.isBlank()) {
            req.header("sid", authToken);
        }
        HttpResponse<String> resp = httpClient.send(req.build(), HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() >= 400) {
            throw new IOException("Pi-hole API returned HTTP " + resp.statusCode());
        }
        return resp.body();
    }

    private String fetchAdGuardApi(URI baseUri, String authToken) throws IOException, InterruptedException {
        String raw = baseUri.toString();
        URI targetUri;
        if (raw.contains("/control/querylog")) {
            targetUri = baseUri;
        } else {
            String trimmed = raw.endsWith("/") ? raw.substring(0, raw.length() - 1) : raw;
            targetUri = URI.create(trimmed + "/control/querylog?limit=500");
        }

        HttpRequest.Builder req = HttpRequest.newBuilder(targetUri)
                .timeout(Duration.ofSeconds(8))
                .header("Accept", "application/json")
                .GET();
        if (authToken != null && !authToken.isBlank()) {
            String basic = Base64.getEncoder().encodeToString(authToken.getBytes(StandardCharsets.UTF_8));
            req.header("Authorization", "Basic " + basic);
        }
        HttpResponse<String> resp = httpClient.send(req.build(), HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() >= 400) {
            throw new IOException("AdGuard Home API returned HTTP " + resp.statusCode());
        }
        return resp.body();
    }

    /**
     * Restricts outbound API connectors strictly to local/LAN endpoints (prevents external SSRF).
     */
    static URI validateLocalLanHttpUri(String rawUrl) {
        URI uri = URI.create(rawUrl.trim());
        String scheme = uri.getScheme();
        if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) {
            throw new IllegalArgumentException("Only http:// or https:// LAN URLs are supported");
        }
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new IllegalArgumentException("Invalid host in URL: " + rawUrl);
        }
        String lower = host.toLowerCase(Locale.ROOT);
        boolean allowedHost = "localhost".equals(lower)
                || lower.endsWith(".local")
                || lower.endsWith(".lan")
                || "pi.hole".equals(lower)
                || ScanSafetyPolicy.isPrivateLanIpv4(lower);
        if (!allowedHost) {
            throw new IllegalArgumentException("Egress API connectors are restricted to private LAN IPs or .local/.lan hosts");
        }
        return uri;
    }

    /**
     * Restricts local log connectors to non-hidden log/text/json files (or /var/log/*)
     * and blocks sensitive system/credential paths.
     */
    static Path validateSafeLogFilePath(String rawPath) {
        if (rawPath == null || rawPath.isBlank()) {
            throw new IllegalArgumentException("Log file path is required");
        }
        Path p = Path.of(rawPath.trim()).toAbsolutePath().normalize();
        String pathStr = p.toString();
        String fileName = p.getFileName() != null ? p.getFileName().toString().toLowerCase(Locale.ROOT) : "";

        for (Path segment : p) {
            String seg = segment.toString();
            if (seg.startsWith(".")) {
                throw new IllegalArgumentException("Hidden dotfiles and hidden directories are not allowed for log connectors");
            }
        }
        if (pathStr.startsWith("/etc/") || pathStr.startsWith("/root/") || pathStr.startsWith("/proc/") || pathStr.startsWith("/sys/")) {
            throw new IllegalArgumentException("System configuration directories are not allowed for log connectors");
        }
        boolean allowedName = pathStr.startsWith("/var/log/")
                || fileName.endsWith(".log")
                || fileName.endsWith(".txt")
                || fileName.endsWith(".json")
                || fileName.contains(".log.");
        if (!allowedName) {
            throw new IllegalArgumentException("Log file path must be under /var/log/ or end with .log, .txt, or .json");
        }
        return p;
    }
}

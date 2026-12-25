package com.markvasey.networkexplorer.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.markvasey.networkexplorer.model.*;
import com.markvasey.networkexplorer.repository.NetworkRepository;
import com.markvasey.networkexplorer.repository.NetworkRepository.NucleiFindingInput;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.*;

/**
 * Runs optional on-demand defensive Nuclei web-admin misconfiguration checks
 * ONLY against explicitly opted-in, non-fragile STANDARD_AUDIT private LAN servers.
 */
@Service
public class NucleiAuditService {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final NetworkRepository repository;
    private final ToolDetectorService toolDetector;
    private final CommandRunner commandRunner;
    private final ScanSafetyPolicy safetyPolicy;
    private final NetworkScanService scanService;

    public NucleiAuditService(
            NetworkRepository repository,
            ToolDetectorService toolDetector,
            CommandRunner commandRunner,
            ScanSafetyPolicy safetyPolicy,
            NetworkScanService scanService
    ) {
        this.repository = repository;
        this.toolDetector = toolDetector;
        this.commandRunner = commandRunner;
        this.safetyPolicy = safetyPolicy;
        this.scanService = scanService;
    }

    public synchronized ScanRunRecord runOptInWebMisconfigCheck(long deviceId) {
        DeviceRecord device = repository.findById(deviceId)
                .orElseThrow(() -> new NoSuchElementException("Device not found: " + deviceId));

        if (!device.nucleiOptIn() || device.fragile() || device.scanProfile() != ScanProfile.STANDARD_AUDIT) {
            throw new IllegalStateException(
                    "Safety interlock: Device '" + device.effectiveName()
                            + "' must be set to STANDARD_AUDIT, non-fragile, and explicitly opted in to Nuclei web checks."
            );
        }
        if (!ScanSafetyPolicy.isPrivateLanIpv4(device.currentIp())) {
            throw new IllegalStateException("Safety interlock: Nuclei checks are restricted to private LAN IPv4 addresses.");
        }

        Optional<String> nucleiBin = toolDetector.nucleiBinary();
        if (nucleiBin.isEmpty()) {
            throw new IllegalStateException(
                    "Nuclei binary is not installed yet (expected at /usr/bin/nuclei, /usr/local/bin/nuclei, or ~/.local/bin/nuclei)."
            );
        }

        Set<Integer> webPorts = new LinkedHashSet<>();
        for (DeviceServiceRecord svc : repository.findServicesForDevice(deviceId)) {
            if (svc.active() && "TCP".equalsIgnoreCase(svc.transport())
                    && ScanSafetyPolicy.WEB_ADMIN_PORTS.contains(svc.port())) {
                webPorts.add(svc.port());
            }
        }
        if (webPorts.isEmpty()) {
            // Politely probe only 80 & 443 via Nuclei if no web service was recorded yet
            webPorts.add(80);
            webPorts.add(443);
        }

        Instant started = Instant.now();
        long runId = repository.startScanRun("NUCLEI_WEB_AUDIT", "OPT_IN_NON_DESTRUCTIVE", started);
        try {
            List<NucleiFindingInput> aggregated = new ArrayList<>();
            for (int port : webPorts) {
                Optional<List<String>> cmd = safetyPolicy.buildSafeNucleiCommand(nucleiBin.get(), device, port);
                if (cmd.isEmpty()) {
                    continue;
                }
                CommandRunner.CommandResult res = commandRunner.run(cmd.get(), Duration.ofSeconds(45));
                aggregated.addAll(parseNucleiJsonl(res.stdout()));
            }

            repository.replaceNucleiFindingsForDevice(deviceId, aggregated, Instant.now());
            int openFindings = scanService.refreshSecurityFindings(Instant.now());
            String summary = "Completed opt-in Nuclei misconfiguration check on " + device.effectiveName()
                    + " (" + webPorts.size() + " web port(s)): " + aggregated.size() + " template match(es).";
            repository.completeScanRun(runId, "COMPLETED", 1, openFindings, summary, Instant.now());
        } catch (Exception e) {
            repository.completeScanRun(runId, "FAILED", 0, 0, "Nuclei check failed: " + e.getMessage(), Instant.now());
        }
        return repository.findRecentScanRuns(1).getFirst();
    }

    public static List<NucleiFindingInput> parseNucleiJsonl(String jsonl) {
        if (jsonl == null || jsonl.isBlank()) {
            return List.of();
        }
        Map<String, NucleiFindingInput> dedup = new LinkedHashMap<>();
        for (String rawLine : jsonl.split("\\R")) {
            String line = rawLine.trim();
            if (!line.startsWith("{")) {
                continue;
            }
            try {
                JsonNode node = MAPPER.readTree(line);
                String templateId = node.path("template-id").asText("").trim();
                if (templateId.isEmpty()) {
                    continue;
                }
                JsonNode info = node.path("info");
                String name = info.path("name").asText(templateId).trim();
                FindingSeverity severity = mapSeverity(info.path("severity").asText("info"));
                String matchedUrl = node.path("matched-at").asText(node.path("host").asText("")).trim();
                String description = info.path("description").asText("").trim();
                String remediation = info.path("remediation").asText("").trim();
                if (remediation.isEmpty()) {
                    remediation = "Review the web administration configuration at " + matchedUrl
                            + ", disable unnecessary public/debug endpoints, enforce strong credentials, and restrict management access to trusted admin IPs.";
                }
                String key = templateId + "|" + matchedUrl;
                dedup.put(key, new NucleiFindingInput(
                        templateId, name, severity, matchedUrl,
                        description.isEmpty() ? ("Matched Nuclei defensive check '" + templateId + "' at " + matchedUrl) : description,
                        remediation
                ));
            } catch (Exception ignored) {
            }
        }
        return List.copyOf(dedup.values());
    }

    private static FindingSeverity mapSeverity(String raw) {
        if (raw == null) {
            return FindingSeverity.INFO;
        }
        return switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "critical" -> FindingSeverity.CRITICAL;
            case "high" -> FindingSeverity.HIGH;
            case "medium" -> FindingSeverity.MEDIUM;
            case "low" -> FindingSeverity.LOW;
            default -> FindingSeverity.INFO;
        };
    }
}

package com.markvasey.networkexplorer.controller;

import com.markvasey.networkexplorer.model.*;
import com.markvasey.networkexplorer.repository.NetworkRepository;
import com.markvasey.networkexplorer.service.*;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.util.*;

@RestController
@RequestMapping("/api")
public class NetworkApiController {

    public record GovernanceUpdateRequest(
            String displayName,
            TrustState trustState,
            ScanProfile scanProfile,
            boolean fragile,
            boolean nucleiOptIn,
            String notes
    ) {
    }

    public record FindingStatusRequest(FindingStatus status) {
    }

    public record EgressSourceRequest(
            String name,
            EgressSourceType sourceType,
            String endpointOrPath,
            String authToken
    ) {
    }

    public record RawEgressIngestRequest(
            String sourceLabel,
            String logContent
    ) {
    }

    public record DeviceDetailResponse(
            DeviceRecord device,
            List<DeviceServiceRecord> services,
            List<IpHistoryEntry> ipHistory,
            List<SecurityFinding> findings,
            List<DeviceEgressDomainRecord> egressDomains,
            List<NucleiFindingRecord> nucleiFindings
    ) {
    }

    public record SummaryResponse(
            SecurityPostureSummary posture,
            List<ToolStatus> tools,
            List<ScanRunRecord> recentScans
    ) {
    }

    private final NetworkRepository repository;
    private final NetworkScanService scanService;
    private final SecurityAuditRulesEngine rulesEngine;
    private final ToolDetectorService toolDetector;
    private final EgressIngestionService egressService;
    private final NucleiAuditService nucleiService;

    public NetworkApiController(
            NetworkRepository repository,
            NetworkScanService scanService,
            SecurityAuditRulesEngine rulesEngine,
            ToolDetectorService toolDetector,
            EgressIngestionService egressService,
            NucleiAuditService nucleiService
    ) {
        this.repository = repository;
        this.scanService = scanService;
        this.rulesEngine = rulesEngine;
        this.toolDetector = toolDetector;
        this.egressService = egressService;
        this.nucleiService = nucleiService;
    }

    @GetMapping("/summary")
    public SummaryResponse getSummary() {
        List<DeviceRecord> devices = repository.findAllDevices();
        List<SecurityFinding> findings = repository.findAllFindings();
        List<ToolStatus> tools = toolDetector.inspectAllTools();
        SecurityPostureSummary posture = rulesEngine.summarizePosture(devices, findings, tools);
        return new SummaryResponse(posture, tools, repository.findRecentScanRuns(10));
    }

    @GetMapping("/devices")
    public List<DeviceRecord> listDevices() {
        return repository.findAllDevices();
    }

    @GetMapping("/devices/{id}")
    public ResponseEntity<DeviceDetailResponse> getDevice(@PathVariable long id) {
        return repository.findById(id)
                .map(device -> {
                    List<SecurityFinding> deviceFindings = repository.findAllFindings().stream()
                            .filter(f -> Objects.equals(f.deviceId(), id))
                            .toList();
                    return ResponseEntity.ok(new DeviceDetailResponse(
                            device,
                            repository.findServicesForDevice(id),
                            repository.findIpHistoryForDevice(id),
                            deviceFindings,
                            repository.findEgressDomainsForDevice(id, 100),
                            repository.findNucleiFindingsForDevice(id)
                    ));
                })
                .orElseGet(() -> ResponseEntity.status(HttpStatus.NOT_FOUND).build());
    }

    @PostMapping("/devices/{id}/governance")
    public ResponseEntity<DeviceRecord> updateGovernance(
            @PathVariable long id,
            @RequestBody GovernanceUpdateRequest req
    ) {
        if (repository.findById(id).isEmpty()) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).build();
        }
        DeviceRecord updated = repository.updateDeviceGovernance(
                id,
                req.displayName(),
                req.trustState(),
                req.scanProfile(),
                req.fragile(),
                req.nucleiOptIn(),
                req.notes()
        );
        scanService.refreshSecurityFindings(Instant.now());
        return ResponseEntity.ok(updated);
    }

    @PostMapping("/devices/{id}/baseline")
    public ResponseEntity<DeviceRecord> approveBaseline(@PathVariable long id) {
        if (repository.findById(id).isEmpty()) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).build();
        }
        DeviceRecord updated = repository.approveDeviceBaseline(id, Instant.now());
        scanService.refreshSecurityFindings(Instant.now());
        return ResponseEntity.ok(updated);
    }

    @PostMapping("/devices/{id}/audit")
    public ResponseEntity<DeviceRecord> auditDevice(@PathVariable long id) {
        if (repository.findById(id).isEmpty()) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).build();
        }
        return ResponseEntity.ok(scanService.auditSingleDevice(id));
    }

    @PostMapping("/devices/{id}/nuclei-audit")
    public ResponseEntity<?> runNucleiAudit(@PathVariable long id) {
        if (repository.findById(id).isEmpty()) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).build();
        }
        try {
            ScanRunRecord run = nucleiService.runOptInWebMisconfigCheck(id);
            return ResponseEntity.ok(run);
        } catch (IllegalStateException e) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(Map.of("error", e.getMessage()));
        }
    }

    @GetMapping("/egress")
    public List<DeviceEgressDomainRecord> listTopEgressDomains() {
        return repository.findTopEgressDomains(200);
    }

    @GetMapping("/egress/sources")
    public List<EgressSourceRecord> listEgressSources() {
        return repository.findAllEgressSources();
    }

    @PostMapping("/egress/sources")
    public ResponseEntity<?> addEgressSource(@RequestBody EgressSourceRequest req) {
        if (req.name() == null || req.name().isBlank()
                || req.sourceType() == null
                || req.endpointOrPath() == null || req.endpointOrPath().isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("error", "name, sourceType, and endpointOrPath are required"));
        }
        EgressSourceRecord saved = repository.saveEgressSource(
                req.name(), req.sourceType(), req.endpointOrPath(), req.authToken());
        return ResponseEntity.status(HttpStatus.CREATED).body(saved);
    }

    @PostMapping("/egress/sources/{id}/sync")
    public ResponseEntity<?> syncEgressSource(@PathVariable long id) {
        if (repository.findEgressSourceById(id).isEmpty()) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).build();
        }
        return ResponseEntity.ok(egressService.syncConfiguredSource(id));
    }

    @DeleteMapping("/egress/sources/{id}")
    public ResponseEntity<Void> deleteEgressSource(@PathVariable long id) {
        repository.deleteEgressSource(id);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/egress/ingest")
    public ResponseEntity<?> ingestRawEgressLogs(@RequestBody RawEgressIngestRequest req) {
        if (req == null || req.logContent() == null || req.logContent().isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("error", "logContent is required"));
        }
        return ResponseEntity.ok(egressService.ingestRawLogs(req.logContent(), req.sourceLabel()));
    }

    @GetMapping("/findings")
    public List<SecurityFinding> listFindings() {
        return repository.findAllFindings();
    }

    @PostMapping("/findings/{id}/status")
    public ResponseEntity<SecurityFinding> updateFindingStatus(
            @PathVariable long id,
            @RequestBody FindingStatusRequest req
    ) {
        try {
            return ResponseEntity.ok(repository.updateFindingStatus(id, req.status(), Instant.now()));
        } catch (NoSuchElementException e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).build();
        }
    }

    @PostMapping("/scans/passive")
    public ScanRunRecord triggerPassiveDiscovery() {
        return scanService.runPassiveDiscovery();
    }

    @PostMapping("/scans/safe-audit")
    public ScanRunRecord triggerSafeAudit() {
        return scanService.runSafeNetworkAudit();
    }

    @GetMapping("/tools")
    public List<ToolStatus> listTools() {
        return toolDetector.inspectAllTools();
    }
}

package com.markvasey.networkexplorer.controller;

import com.markvasey.networkexplorer.model.*;
import com.markvasey.networkexplorer.repository.NetworkRepository;
import com.markvasey.networkexplorer.service.*;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

import java.time.Instant;
import java.util.*;
import java.util.stream.Collectors;

@Controller
public class DashboardController {

    private final NetworkRepository repository;
    private final NetworkScanService scanService;
    private final SecurityAuditRulesEngine rulesEngine;
    private final ToolDetectorService toolDetector;
    private final EgressIngestionService egressService;
    private final NucleiAuditService nucleiService;

    public DashboardController(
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

    @GetMapping({"/", "/dashboard"})
    public String dashboard(@RequestParam(defaultValue = "findings") String tab, Model model) {
        String normalizedTab = normalizeTab(tab);
        List<DeviceRecord> devices = repository.findAllDevices();
        List<DeviceServiceRecord> activeServices = repository.findAllActiveServices();
        List<SecurityFinding> findings = repository.findAllFindings();
        List<ToolStatus> tools = toolDetector.inspectAllTools();
        SecurityPostureSummary posture = rulesEngine.summarizePosture(devices, findings, tools);

        Map<Long, List<DeviceServiceRecord>> servicesByDevice = activeServices.stream()
                .collect(Collectors.groupingBy(DeviceServiceRecord::deviceId));
        Map<Long, String> deviceNames = devices.stream()
                .collect(Collectors.toMap(DeviceRecord::id, DeviceRecord::effectiveName));

        List<SecurityFinding> actionableFindings = findings.stream()
                .filter(f -> f.status() != FindingStatus.RESOLVED)
                .toList();

        long installedToolsCount = tools.stream().filter(ToolStatus::installed).count();

        model.addAttribute("activeTab", normalizedTab);
        model.addAttribute("installedToolsCount", installedToolsCount);
        model.addAttribute("posture", posture);
        model.addAttribute("devices", devices);
        model.addAttribute("servicesByDevice", servicesByDevice);
        model.addAttribute("deviceNames", deviceNames);
        model.addAttribute("findings", actionableFindings);
        model.addAttribute("egressDomains", repository.findTopEgressDomains(40));
        model.addAttribute("egressSources", repository.findAllEgressSources());
        model.addAttribute("egressSourceTypes", EgressSourceType.values());
        model.addAttribute("tools", tools);
        model.addAttribute("recentScans", repository.findRecentScanRuns(8));
        return "dashboard";
    }

    @GetMapping("/devices/{id}")
    public String deviceDetail(@PathVariable long id, Model model) {
        DeviceRecord device = repository.findById(id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Device not found"));

        List<SecurityFinding> deviceFindings = repository.findAllFindings().stream()
                .filter(f -> Objects.equals(f.deviceId(), id))
                .toList();

        model.addAttribute("device", device);
        model.addAttribute("services", repository.findServicesForDevice(id));
        model.addAttribute("ipHistory", repository.findIpHistoryForDevice(id));
        model.addAttribute("findings", deviceFindings);
        model.addAttribute("egressDomains", repository.findEgressDomainsForDevice(id, 60));
        model.addAttribute("nucleiFindings", repository.findNucleiFindingsForDevice(id));
        model.addAttribute("nucleiInstalled", toolDetector.nucleiBinary().isPresent());
        model.addAttribute("trustStates", TrustState.values());
        model.addAttribute("scanProfiles", ScanProfile.values());
        return "device-detail";
    }

    @PostMapping("/scans/passive")
    public String runPassiveScan(RedirectAttributes redirect) {
        ScanRunRecord run = scanService.runPassiveDiscovery();
        redirect.addFlashAttribute("bannerMessage", run.summary());
        return "redirect:/dashboard";
    }

    @PostMapping("/scans/safe-audit")
    public String runSafeAudit(RedirectAttributes redirect) {
        ScanRunRecord run = scanService.runSafeNetworkAudit();
        redirect.addFlashAttribute("bannerMessage", run.summary());
        return "redirect:/dashboard";
    }

    @PostMapping("/devices/{id}/governance")
    public String saveDeviceGovernance(
            @PathVariable long id,
            @RequestParam(required = false) String displayName,
            @RequestParam TrustState trustState,
            @RequestParam ScanProfile scanProfile,
            @RequestParam(defaultValue = "false") boolean fragile,
            @RequestParam(defaultValue = "false") boolean nucleiOptIn,
            @RequestParam(required = false) String notes,
            RedirectAttributes redirect
    ) {
        DeviceRecord updated = repository.updateDeviceGovernance(
                id, displayName, trustState, scanProfile, fragile, nucleiOptIn, notes);
        scanService.refreshSecurityFindings(Instant.now());
        redirect.addFlashAttribute("bannerMessage",
                "Saved governance & safety settings for " + updated.effectiveName()
                        + " (Profile: " + updated.scanProfile()
                        + ", Nuclei Opt-In: " + (updated.nucleiOptIn() ? "Enabled" : "Off") + ").");
        return "redirect:/devices/" + id;
    }

    @PostMapping("/devices/{id}/baseline")
    public String approveBaseline(@PathVariable long id, RedirectAttributes redirect) {
        DeviceRecord updated = repository.approveDeviceBaseline(id, Instant.now());
        scanService.refreshSecurityFindings(Instant.now());
        redirect.addFlashAttribute("bannerMessage",
                "Approved current active services as baseline for " + updated.effectiveName() + ".");
        return "redirect:/devices/" + id;
    }

    @PostMapping("/devices/{id}/audit")
    public String auditDevice(@PathVariable long id, RedirectAttributes redirect) {
        DeviceRecord updated = scanService.auditSingleDevice(id);
        redirect.addFlashAttribute("bannerMessage",
                "Completed safe audit for " + updated.effectiveName()
                        + " under profile " + updated.scanProfile() + ".");
        return "redirect:/devices/" + id;
    }

    @PostMapping("/devices/{id}/nuclei-audit")
    public String runDeviceNucleiAudit(@PathVariable long id, RedirectAttributes redirect) {
        try {
            ScanRunRecord run = nucleiService.runOptInWebMisconfigCheck(id);
            redirect.addFlashAttribute("bannerMessage", run.summary());
        } catch (Exception e) {
            redirect.addFlashAttribute("bannerMessage", e.getMessage());
        }
        return "redirect:/devices/" + id;
    }

    @PostMapping("/egress/sources")
    public String addEgressSource(
            @RequestParam String name,
            @RequestParam EgressSourceType sourceType,
            @RequestParam String endpointOrPath,
            @RequestParam(required = false) String authToken,
            RedirectAttributes redirect
    ) {
        EgressSourceRecord saved = repository.saveEgressSource(name, sourceType, endpointOrPath, authToken);
        redirect.addFlashAttribute("bannerMessage", "Added DNS/Router log connector '" + saved.name() + "'.");
        return "redirect:/dashboard?tab=egress";
    }

    @PostMapping("/egress/sources/{id}/sync")
    public String syncEgressSource(@PathVariable long id, RedirectAttributes redirect) {
        ScanRunRecord run = egressService.syncConfiguredSource(id);
        redirect.addFlashAttribute("bannerMessage", run.summary());
        return "redirect:/dashboard?tab=egress";
    }

    @PostMapping("/egress/sources/{id}/delete")
    public String deleteEgressSource(@PathVariable long id, RedirectAttributes redirect) {
        repository.deleteEgressSource(id);
        redirect.addFlashAttribute("bannerMessage", "Removed DNS/Router log connector #" + id + ".");
        return "redirect:/dashboard?tab=egress";
    }

    @PostMapping("/egress/ingest")
    public String ingestPastedLogs(
            @RequestParam(defaultValue = "MANUAL_IMPORT") String sourceLabel,
            @RequestParam String logContent,
            RedirectAttributes redirect
    ) {
        if (logContent == null || logContent.isBlank()) {
            redirect.addFlashAttribute("bannerMessage", "Paste log lines or JSON before importing.");
            return "redirect:/dashboard?tab=egress";
        }
        ScanRunRecord run = egressService.ingestRawLogs(logContent, sourceLabel);
        redirect.addFlashAttribute("bannerMessage", run.summary());
        return "redirect:/dashboard?tab=egress";
    }

    @PostMapping("/findings/{id}/status")
    public String changeFindingStatus(
            @PathVariable long id,
            @RequestParam FindingStatus status,
            @RequestParam(required = false) String returnTo,
            RedirectAttributes redirect
    ) {
        repository.updateFindingStatus(id, status, Instant.now());
        redirect.addFlashAttribute("bannerMessage", "Updated finding #" + id + " to " + status + ".");
        if (returnTo != null && returnTo.startsWith("/")) {
            return "redirect:" + returnTo;
        }
        return "redirect:/dashboard?tab=findings";
    }

    private static String normalizeTab(String raw) {
        if (raw == null) {
            return "findings";
        }
        return switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "devices", "egress", "logs", "tools" -> raw.trim().toLowerCase(Locale.ROOT);
            default -> "findings";
        };
    }
}

package com.markvasey.networkexplorer.service;

import com.markvasey.networkexplorer.model.ToolStatus;
import org.springframework.stereotype.Service;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

@Service
public class ToolDetectorService {

    public Optional<String> findBinary(List<String> candidatePaths) {
        for (String candidate : candidatePaths) {
            Path p = Path.of(candidate);
            if (Files.isRegularFile(p) && Files.isExecutable(p)) {
                return Optional.of(candidate);
            }
        }
        return Optional.empty();
    }

    public Optional<String> ipBinary() {
        return findBinary(List.of("/usr/sbin/ip", "/usr/bin/ip", "/sbin/ip", "/bin/ip"));
    }

    public Optional<String> ssBinary() {
        return findBinary(List.of("/usr/bin/ss", "/bin/ss", "/usr/sbin/ss"));
    }

    public Optional<String> avahiBrowseBinary() {
        return findBinary(List.of("/usr/bin/avahi-browse"));
    }

    public Optional<String> arpScanBinary() {
        return findBinary(List.of("/usr/sbin/arp-scan", "/usr/bin/arp-scan"));
    }

    public Optional<String> nmapBinary() {
        return findBinary(List.of("/usr/bin/nmap", "/usr/local/bin/nmap"));
    }

    public Optional<String> nucleiBinary() {
        List<String> candidates = new java.util.ArrayList<>(List.of(
                "/usr/bin/nuclei",
                "/usr/local/bin/nuclei"
        ));
        String home = System.getProperty("user.home", "");
        if (!home.isBlank()) {
            candidates.add(home + "/.local/bin/nuclei");
            candidates.add(home + "/go/bin/nuclei");
        }
        return findBinary(candidates);
    }

    public List<ToolStatus> inspectAllTools() {
        return List.of(
                buildStatus("ip", ipBinary(),
                        "Reads local interfaces & kernel Layer-2 ARP neighbor cache (zero active packets)",
                        "Pre-installed via iproute2"),
                buildStatus("ss", ssBinary(),
                        "Audits listening TCP/UDP ports exposed by this Linux workstation",
                        "Pre-installed via iproute2"),
                buildStatus("avahi-browse", avahiBrowseBinary(),
                        "Discovers friendly mDNS/Bonjour names & services (printers, Apple/Google/IoT)",
                        "sudo apt install avahi-utils"),
                buildStatus("arp-scan", arpScanBinary(),
                        "Fast, safe Layer-2 ARP sweep to find silent/firewalled LAN devices & MAC vendors",
                        "sudo apt install arp-scan && sudo setcap cap_net_raw+eip /usr/sbin/arp-scan"),
                buildStatus("nmap", nmapBinary(),
                        "Polite, rate-limited port & safe NSE service auditing (falls back to gentle Java TCP checks if absent)",
                        "sudo apt install nmap"),
                buildStatus("nuclei", nucleiBinary(),
                        "Opt-in on-demand web-admin misconfiguration & TLS audit for STANDARD_AUDIT servers",
                        "Install Nuclei binary to ~/.local/bin/nuclei or /usr/local/bin/nuclei")
        );
    }

    private ToolStatus buildStatus(String name, Optional<String> path, String role, String setupHint) {
        return new ToolStatus(name, path.isPresent(), path.orElse(null), role, setupHint);
    }
}

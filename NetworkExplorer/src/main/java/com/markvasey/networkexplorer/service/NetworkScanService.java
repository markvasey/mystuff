package com.markvasey.networkexplorer.service;

import com.markvasey.networkexplorer.model.*;
import com.markvasey.networkexplorer.repository.NetworkRepository;
import com.markvasey.networkexplorer.repository.NetworkRepository.DiscoveredDeviceInput;
import com.markvasey.networkexplorer.repository.NetworkRepository.FindingInput;
import com.markvasey.networkexplorer.repository.NetworkRepository.ObservedServiceInput;
import com.markvasey.networkexplorer.service.CliOutputParsers.ArpEntry;
import com.markvasey.networkexplorer.service.CliOutputParsers.LocalInterfaceAddress;
import com.markvasey.networkexplorer.service.CliOutputParsers.MdnsAdvertisement;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.stream.Collectors;

@Service
public class NetworkScanService {

    private final NetworkRepository repository;
    private final ToolDetectorService toolDetector;
    private final CommandRunner commandRunner;
    private final ScanSafetyPolicy safetyPolicy;
    private final SecurityAuditRulesEngine rulesEngine;
    private final LinksysJnapService linksysJnapService;
    private final Duration commandTimeout;
    private final int tcpConnectTimeoutMs;
    private final int tcpDelayBetweenPortsMs;

    public NetworkScanService(
            NetworkRepository repository,
            ToolDetectorService toolDetector,
            CommandRunner commandRunner,
            ScanSafetyPolicy safetyPolicy,
            SecurityAuditRulesEngine rulesEngine,
            LinksysJnapService linksysJnapService,
            @Value("${networkexplorer.scan.command-timeout-seconds:25}") int commandTimeoutSeconds,
            @Value("${networkexplorer.scan.tcp-connect-timeout-ms:350}") int tcpConnectTimeoutMs,
            @Value("${networkexplorer.scan.tcp-delay-between-ports-ms:35}") int tcpDelayBetweenPortsMs
    ) {
        this.repository = repository;
        this.toolDetector = toolDetector;
        this.commandRunner = commandRunner;
        this.safetyPolicy = safetyPolicy;
        this.rulesEngine = rulesEngine;
        this.linksysJnapService = linksysJnapService;
        this.commandTimeout = Duration.ofSeconds(commandTimeoutSeconds);
        this.tcpConnectTimeoutMs = tcpConnectTimeoutMs;
        this.tcpDelayBetweenPortsMs = tcpDelayBetweenPortsMs;
    }

    /**
     * Passive-only LAN & local workstation discovery: zero active TCP port probes sent to remote hosts.
     */
    public synchronized ScanRunRecord runPassiveDiscovery() {
        Instant started = Instant.now();
        long runId = repository.startScanRun("PASSIVE_DISCOVERY", "PASSIVE_ONLY", started);
        try {
            Set<Long> seenIds = discoverHostsAndPassiveServices(started);
            repository.markUnseenDevicesOffline(seenIds);
            int openFindings = refreshSecurityFindings(Instant.now());
            String summary = "Passive discovery observed " + seenIds.size()
                    + " device(s) using local ARP/mDNS/socket tables (zero active port probes).";
            repository.completeScanRun(runId, "COMPLETED", seenIds.size(), openFindings, summary, Instant.now());
        } catch (Exception e) {
            repository.completeScanRun(runId, "FAILED", 0, 0, "Failed: " + e.getMessage(), Instant.now());
        }
        return repository.findRecentScanRuns(1).getFirst();
    }

    /**
     * Runs passive discovery first, then politely checks allowed ports on non-PASSIVE_ONLY online devices.
     */
    public synchronized ScanRunRecord runSafeNetworkAudit() {
        Instant started = Instant.now();
        long runId = repository.startScanRun("SAFE_NETWORK_AUDIT", "SAFE_GENTLE_GOVERNED", started);
        try {
            Set<Long> seenIds = discoverHostsAndPassiveServices(started);
            repository.markUnseenDevicesOffline(seenIds);

            int portAudited = 0;
            int skippedPassive = 0;
            for (DeviceRecord device : repository.findAllDevices()) {
                if (!device.online() || device.localHost() || device.currentIp() == null) {
                    continue;
                }
                if (device.scanProfile() == ScanProfile.PASSIVE_ONLY) {
                    skippedPassive++;
                    continue;
                }
                probeAllowedPortsOnDevice(device, Instant.now());
                portAudited++;
            }

            int openFindings = refreshSecurityFindings(Instant.now());
            String summary = "Observed " + seenIds.size() + " device(s); politely port-checked "
                    + portAudited + " device(s); protected " + skippedPassive + " PASSIVE_ONLY device(s).";
            repository.completeScanRun(runId, "COMPLETED", seenIds.size(), openFindings, summary, Instant.now());
        } catch (Exception e) {
            repository.completeScanRun(runId, "FAILED", 0, 0, "Failed: " + e.getMessage(), Instant.now());
        }
        return repository.findRecentScanRuns(1).getFirst();
    }

    /**
     * Audits a single device on demand, strictly honoring its configured ScanProfile and fragile interlock.
     */
    public synchronized DeviceRecord auditSingleDevice(long deviceId) {
        DeviceRecord device = repository.findById(deviceId)
                .orElseThrow(() -> new NoSuchElementException("Device not found: " + deviceId));

        Instant now = Instant.now();
        if (device.localHost()) {
            auditLocalWorkstationListeners(device.id(), now);
        } else if (device.scanProfile() != ScanProfile.PASSIVE_ONLY && device.currentIp() != null) {
            probeAllowedPortsOnDevice(device, now);
        }
        refreshSecurityFindings(Instant.now());
        return repository.findById(deviceId).orElseThrow();
    }

    public synchronized int refreshSecurityFindings(Instant now) {
        List<DeviceRecord> devices = repository.findAllDevices();
        List<DeviceServiceRecord> activeServices = repository.findAllActiveServices();
        List<DeviceEgressDomainRecord> egressDomains = repository.findAllEgressDomains();
        List<NucleiFindingRecord> nucleiFindings = repository.findAllNucleiFindings();
        Optional<RouterAuditState> routerState = repository.findLatestRouterAuditState();
        List<FindingInput> evaluated = rulesEngine.evaluateAll(
                devices, activeServices, egressDomains, nucleiFindings, routerState.orElse(null));
        Set<String> keys = evaluated.stream().map(FindingInput::findingKey).collect(Collectors.toSet());
        repository.syncFindings(keys, evaluated, now);
        return repository.findFindingsByStatus(FindingStatus.OPEN).size();
    }

    private Set<Long> discoverHostsAndPassiveServices(Instant now) {
        Set<Long> seenDeviceIds = new LinkedHashSet<>();

        // 1. Local workstation interface + listening sockets (`ip` + `ss`)
        String localIp = "127.0.0.1";
        Optional<String> ipBin = toolDetector.ipBinary();
        if (ipBin.isPresent()) {
            CommandRunner.CommandResult addrRes = commandRunner.run(
                    List.of(ipBin.get(), "-4", "-o", "addr", "show"), commandTimeout);
            List<LocalInterfaceAddress> addrs = CliOutputParsers.parseLocalIpv4Addresses(addrRes.stdout());
            if (!addrs.isEmpty()) {
                localIp = addrs.getFirst().ipAddress();
            }
        }

        DeviceRecord workstation = repository.upsertDiscoveredDevice(
                new DiscoveredDeviceInput(
                        "LOCAL:WORKSTATION", // falls back to IP/key normalization cleanly below via localHost handling
                        localIp,
                        resolveLocalHostname(),
                        null,
                        "Local Linux Workstation",
                        true,
                        false,
                        false
                ),
                now
        );
        seenDeviceIds.add(workstation.id());
        auditLocalWorkstationListeners(workstation.id(), now);

        // 2. Collect ARP neighbors (`arp-scan` if installed & capable, plus `ip -4 neigh show`)
        Map<String, ArpEntry> arpByIp = new LinkedHashMap<>();
        Optional<String> arpScanBin = toolDetector.arpScanBinary();
        if (arpScanBin.isPresent()) {
            CommandRunner.CommandResult arpScanRes = commandRunner.run(
                    List.of(arpScanBin.get(), "--localnet"), commandTimeout);
            if (arpScanRes.isSuccess()) {
                for (ArpEntry entry : CliOutputParsers.parseArpScan(arpScanRes.stdout())) {
                    arpByIp.put(entry.ipAddress(), entry);
                }
            }
        }

        if (ipBin.isPresent()) {
            CommandRunner.CommandResult neighRes = commandRunner.run(
                    List.of(ipBin.get(), "-4", "neigh", "show"), commandTimeout);
            for (ArpEntry entry : CliOutputParsers.parseIpNeigh(neighRes.stdout())) {
                arpByIp.putIfAbsent(entry.ipAddress(), entry);
            }
        }

        // 3. Collect mDNS advertisements (`avahi-browse -artp` — terminates as soon as cache is dumped)
        Map<String, List<MdnsAdvertisement>> mdnsByIp = new LinkedHashMap<>();
        Optional<String> avahiBin = toolDetector.avahiBrowseBinary();
        if (avahiBin.isPresent()) {
            CommandRunner.CommandResult avahiRes = commandRunner.run(
                    List.of(avahiBin.get(), "-artp"), Duration.ofSeconds(6));
            for (MdnsAdvertisement adv : CliOutputParsers.parseAvahiBrowse(avahiRes.stdout())) {
                mdnsByIp.computeIfAbsent(adv.ipAddress(), k -> new ArrayList<>()).add(adv);
            }
        }

        // 4. Merge ARP + mDNS + Reverse-DNS PTR by IP and upsert into SQLite
        Set<String> allRemoteIps = new LinkedHashSet<>();
        allRemoteIps.addAll(arpByIp.keySet());
        allRemoteIps.addAll(mdnsByIp.keySet());
        allRemoteIps.remove(localIp);

        Map<String, String> ptrHostnames = resolveReverseDnsHostnames(allRemoteIps);

        for (String ip : allRemoteIps) {
            ArpEntry arp = arpByIp.get(ip);
            List<MdnsAdvertisement> mdnsList = mdnsByIp.getOrDefault(ip, List.of());

            String mac = arp != null ? arp.macAddress() : null;
            String vendor = (arp != null && arp.vendor() != null)
                    ? arp.vendor()
                    : safetyPolicy.lookupVendorHint(mac);
            String hostname = mdnsList.stream()
                    .map(MdnsAdvertisement::hostname)
                    .filter(Objects::nonNull)
                    .findFirst()
                    .orElseGet(() -> ptrHostnames.get(ip));
            String friendlyMdns = mdnsList.stream()
                    .map(MdnsAdvertisement::friendlyName)
                    .filter(Objects::nonNull)
                    .findFirst()
                    .orElse(null);
            List<String> mdnsTypes = mdnsList.stream().map(MdnsAdvertisement::serviceType).toList();

            boolean fragileHint = safetyPolicy.isFragileDeviceHint(vendor, hostname, friendlyMdns, mdnsTypes);
            boolean randomizedMac = safetyPolicy.isRandomizedMac(mac);

            DeviceRecord saved = repository.upsertDiscoveredDevice(
                    new DiscoveredDeviceInput(
                            mac, ip, hostname, friendlyMdns, vendor,
                            false, fragileHint, randomizedMac
                    ),
                    now
            );
            seenDeviceIds.add(saved.id());

            if (!mdnsList.isEmpty()) {
                List<ObservedServiceInput> mdnsServices = mdnsList.stream()
                        .map(adv -> new ObservedServiceInput(
                                "MDNS",
                                adv.serviceType().contains("_udp") ? "UDP" : "TCP",
                                adv.port(),
                                adv.serviceType(),
                                adv.friendlyName() + (adv.txtDetail() != null && !adv.txtDetail().isBlank() ? " " + adv.txtDetail() : ""),
                                "LAN_EXPOSED"
                        ))
                        .toList();
                repository.syncDeviceServices(saved.id(), "MDNS", mdnsServices, now);
            }
        }

        // 5. Auto-enrich with Linksys JNAP human-readable names/Wi-Fi metadata when keyring credentials exist,
        //    and backfill missing IEEE OUI vendors across all MAC-backed devices.
        if (linksysJnapService != null) {
            seenDeviceIds.addAll(linksysJnapService.autoEnrichDuringDiscoveryIfConfigured(now));
        }
        repository.backfillMissingVendors(safetyPolicy::lookupVendorHint);

        return seenDeviceIds;
    }

    private void auditLocalWorkstationListeners(long workstationDeviceId, Instant now) {
        Optional<String> ssBin = toolDetector.ssBinary();
        if (ssBin.isEmpty()) {
            return;
        }
        CommandRunner.CommandResult ssRes = commandRunner.run(
                List.of(ssBin.get(), "-tulnpH"), commandTimeout);
        List<ObservedServiceInput> listeners = CliOutputParsers.parseSsListeners(ssRes.stdout());
        repository.syncDeviceServices(workstationDeviceId, "LOCAL_SS", listeners, now);
    }

    private void probeAllowedPortsOnDevice(DeviceRecord device, Instant now) {
        if (device.scanProfile() == ScanProfile.PASSIVE_ONLY || !ScanSafetyPolicy.isValidIpv4(device.currentIp())) {
            return;
        }

        Optional<String> nmapBin = toolDetector.nmapBinary();
        if (nmapBin.isPresent()) {
            Optional<List<String>> safeCmd = safetyPolicy.buildSafeNmapCommand(
                    nmapBin.get(), device.currentIp(), device.scanProfile(), device.fragile());
            if (safeCmd.isPresent()) {
                CommandRunner.CommandResult res = commandRunner.run(safeCmd.get(), Duration.ofSeconds(30));
                if (res.isSuccess() && res.stdout().contains("<nmaprun")) {
                    List<ObservedServiceInput> openServices = CliOutputParsers.parseNmapXml(res.stdout());
                    repository.syncDeviceServices(device.id(), "PORT_SCAN", openServices, now);
                    return;
                }
            }
        }

        // Gentle sequential TCP connect fallback when Nmap is not installed
        List<Integer> allowedPorts = safetyPolicy.allowedPortsFor(device.scanProfile(), device.fragile());
        List<ObservedServiceInput> openServices = gentleSequentialTcpProbe(device.currentIp(), allowedPorts);
        repository.syncDeviceServices(device.id(), "PORT_SCAN", openServices, now);
    }

    /**
     * Strictly sequential (concurrency = 1) TCP connect handshake with inter-port pause
     * so embedded devices with tiny TCP socket tables are never flooded.
     */
    protected List<ObservedServiceInput> gentleSequentialTcpProbe(String ip, List<Integer> allowedPorts) {
        List<ObservedServiceInput> found = new ArrayList<>();
        for (int port : allowedPorts) {
            if (ScanSafetyPolicy.FORBIDDEN_CRASH_PORTS.contains(port)) {
                continue;
            }
            try (Socket socket = new Socket()) {
                socket.connect(new InetSocketAddress(ip, port), tcpConnectTimeoutMs);
                found.add(new ObservedServiceInput(
                        "PORT_SCAN",
                        "TCP",
                        port,
                        ScanSafetyPolicy.wellKnownServiceName(port),
                        "Polite TCP connect handshake succeeded",
                        "LAN_EXPOSED"
                ));
            } catch (IOException ignored) {
                // Closed, filtered, or timed out
            }
            if (tcpDelayBetweenPortsMs > 0) {
                try {
                    Thread.sleep(tcpDelayBetweenPortsMs);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        return found;
    }

    private Map<String, String> resolveReverseDnsHostnames(Collection<String> ips) {
        if (ips == null || ips.isEmpty()) {
            return Map.of();
        }
        Optional<String> getentBin = toolDetector.findBinary(List.of("/usr/bin/getent", "/bin/getent"));
        if (getentBin.isEmpty()) {
            return Map.of();
        }
        List<String> cmd = new ArrayList<>();
        cmd.add(getentBin.get());
        cmd.add("hosts");
        for (String ip : ips) {
            if (ScanSafetyPolicy.isValidIpv4(ip)) {
                cmd.add(ip);
            }
        }
        if (cmd.size() <= 2) {
            return Map.of();
        }
        CommandRunner.CommandResult res = commandRunner.run(cmd, Duration.ofSeconds(4));
        return CliOutputParsers.parseGetentHosts(res.stdout());
    }

    private String resolveLocalHostname() {
        try {
            return java.net.InetAddress.getLocalHost().getHostName();
        } catch (Exception e) {
            return "linux-workstation";
        }
    }
}

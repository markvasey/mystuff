package com.markvasey.networkexplorer.service;

import com.markvasey.networkexplorer.model.*;
import com.markvasey.networkexplorer.repository.NetworkRepository.FindingInput;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.stream.Collectors;

/**
 * Evaluates discovered devices, active services, DNS/router egress logs, and opt-in
 * Nuclei misconfiguration checks against practical LAN security controls.
 */
@Service
public class SecurityAuditRulesEngine {

    public List<FindingInput> evaluateAll(
            List<DeviceRecord> devices,
            List<DeviceServiceRecord> activeServices
    ) {
        return evaluateAll(devices, activeServices, List.of(), List.of());
    }

    public List<FindingInput> evaluateAll(
            List<DeviceRecord> devices,
            List<DeviceServiceRecord> activeServices,
            List<DeviceEgressDomainRecord> egressDomains,
            List<NucleiFindingRecord> nucleiFindings
    ) {
        return evaluateAll(devices, activeServices, egressDomains, nucleiFindings, null);
    }

    public List<FindingInput> evaluateAll(
            List<DeviceRecord> devices,
            List<DeviceServiceRecord> activeServices,
            List<DeviceEgressDomainRecord> egressDomains,
            List<NucleiFindingRecord> nucleiFindings,
            RouterAuditState routerState
    ) {
        Map<Long, List<DeviceServiceRecord>> servicesByDevice = activeServices.stream()
                .collect(Collectors.groupingBy(DeviceServiceRecord::deviceId));
        Map<Long, List<DeviceEgressDomainRecord>> egressByDevice = egressDomains.stream()
                .filter(e -> e.deviceId() != null)
                .collect(Collectors.groupingBy(DeviceEgressDomainRecord::deviceId));
        Map<Long, List<NucleiFindingRecord>> nucleiByDevice = nucleiFindings.stream()
                .collect(Collectors.groupingBy(NucleiFindingRecord::deviceId));

        List<FindingInput> findings = new ArrayList<>();

        for (DeviceRecord device : devices) {
            List<DeviceServiceRecord> svcs = servicesByDevice.getOrDefault(device.id(), List.of());
            Set<Integer> openTcpPorts = svcs.stream()
                    .filter(s -> "TCP".equalsIgnoreCase(s.transport()) && !"MDNS".equalsIgnoreCase(s.source()))
                    .map(DeviceServiceRecord::port)
                    .collect(Collectors.toSet());

            // 1. Unauthorized device online
            if (device.trustState() == TrustState.UNAUTHORIZED && device.online()) {
                findings.add(new FindingInput(
                        device.id(),
                        "UNAUTHORIZED_ONLINE:" + device.deviceKey(),
                        "ASSET_CONTROL",
                        "UNAUTHORIZED_ONLINE",
                        FindingSeverity.CRITICAL,
                        "Unauthorized device is active on LAN: " + device.effectiveName(),
                        "Device " + describeIdentity(device) + " is marked UNAUTHORIZED but was observed online.",
                        "Block this MAC address in your router/AP access control list, rotate Wi-Fi PSKs if unexpected, or disable its switch port."
                ));
            }

            // 2. Unclassified new device on LAN
            if (device.trustState() == TrustState.NEW && !device.localHost()) {
                findings.add(new FindingInput(
                        device.id(),
                        "UNKNOWN_DEVICE:" + device.deviceKey(),
                        "ASSET_CONTROL",
                        "UNKNOWN_DEVICE",
                        FindingSeverity.MEDIUM,
                        "Unclassified device on network: " + device.effectiveName(),
                        "Device " + describeIdentity(device) + " has not been assigned a trust tier or owner label.",
                        "Verify physical ownership, label the device, assign TRUSTED / IOT_RESTRICTED / GUEST, and approve its port baseline."
                ));
            }

            // 3. Randomized / Private Wi-Fi MAC address
            if (device.randomizedMac() && !device.localHost()) {
                findings.add(new FindingInput(
                        device.id(),
                        "RANDOMIZED_MAC:" + device.deviceKey(),
                        "ASSET_CONTROL",
                        "RANDOMIZED_MAC",
                        FindingSeverity.LOW,
                        "Private / randomized MAC detected on " + device.effectiveName(),
                        "MAC " + device.macAddress() + " uses the locally-administered bit, meaning the OS may rotate MACs and bypass static DHCP/MAC rules.",
                        "If this is your own phone/laptop, consider disabling 'Private Wi-Fi Address' specifically for your trusted home SSID so static DHCP & audit history stay stable."
                ));
            }

            // 4. Baseline drift: new active port/service not approved in baseline
            if (device.isBaselined()) {
                for (DeviceServiceRecord svc : svcs) {
                    if (!svc.baselineApproved() && svc.port() > 0) {
                        findings.add(new FindingInput(
                                device.id(),
                                "BASELINE_DRIFT_PORT:" + device.deviceKey() + ":" + svc.transport() + ":" + svc.port(),
                                "BASELINE_DRIFT",
                                "BASELINE_DRIFT_PORT",
                                FindingSeverity.HIGH,
                                "Unapproved port opened on baselined device: " + svc.port() + "/" + svc.transport(),
                                device.effectiveName() + " opened " + svc.port() + "/" + svc.transport()
                                        + " (" + svc.serviceName() + ") after its baseline was approved.",
                                "Investigate whether a firmware update, setting change, or compromise opened this service. Close the service if unneeded, or re-approve the baseline if intentional."
                        ));
                    }
                }
            }

            // 5. Cleartext legacy management protocols (Telnet / FTP)
            if (openTcpPorts.contains(23)) {
                findings.add(new FindingInput(
                        device.id(),
                        "CLEARTEXT_TELNET:" + device.deviceKey(),
                        "HARDENING",
                        "CLEARTEXT_ACCESS",
                        FindingSeverity.CRITICAL,
                        "Telnet (23/TCP) exposed on " + device.effectiveName(),
                        "Telnet transmits logins and commands in unencrypted cleartext across the LAN.",
                        "Disable Telnet in the device's administration settings immediately and restrict management to SSH (22/TCP) or HTTPS."
                ));
            }
            if (openTcpPorts.contains(21)) {
                findings.add(new FindingInput(
                        device.id(),
                        "CLEARTEXT_FTP:" + device.deviceKey(),
                        "HARDENING",
                        "CLEARTEXT_ACCESS",
                        FindingSeverity.HIGH,
                        "Cleartext FTP (21/TCP) exposed on " + device.effectiveName(),
                        "FTP sends credentials and files without encryption on your local network.",
                        "Disable FTP on the device/NAS and replace it with SFTP (over SSH) or SMBv3 with encryption."
                ));
            }

            // 6. Remote Desktop protocols exposed (RDP / VNC)
            if (openTcpPorts.contains(3389) || openTcpPorts.contains(5900)) {
                String proto = openTcpPorts.contains(3389) && openTcpPorts.contains(5900)
                        ? "RDP (3389) & VNC (5900)"
                        : (openTcpPorts.contains(3389) ? "RDP (3389)" : "VNC (5900)");
                findings.add(new FindingInput(
                        device.id(),
                        "REMOTE_DESKTOP:" + device.deviceKey(),
                        "HARDENING",
                        "REMOTE_DESKTOP_EXPOSED",
                        FindingSeverity.HIGH,
                        proto + " open on " + device.effectiveName(),
                        "Interactive desktop protocols are high-value lateral-movement targets if any IoT or guest device on the same subnet is compromised.",
                        "Bind VNC to localhost and tunnel over SSH, enforce Network Level Authentication (NLA) + host firewall IP allowlists, and ensure no router port-forwarding points here."
                ));
            }

            // 7. Unencrypted IoT / Camera streams & Docker API
            if (openTcpPorts.contains(2375)) {
                findings.add(new FindingInput(
                        device.id(),
                        "UNAUTHENTICATED_DOCKER:" + device.deviceKey(),
                        "HARDENING",
                        "DOCKER_TCP_EXPOSED",
                        FindingSeverity.CRITICAL,
                        "Unencrypted Docker daemon socket (2375/TCP) on " + device.effectiveName(),
                        "Port 2375 grants root-equivalent container control to any host on the LAN without TLS.",
                        "Bind Docker strictly to unix:///var/run/docker.sock or 127.0.0.1, or enforce mutual-TLS on 2376."
                ));
            }
            if (openTcpPorts.contains(1883) || openTcpPorts.contains(554)) {
                String detail = openTcpPorts.contains(1883)
                        ? "Unencrypted MQTT broker (1883/TCP)"
                        : "RTSP camera stream (554/TCP)";
                findings.add(new FindingInput(
                        device.id(),
                        "IOT_CLEARTEXT:" + device.deviceKey(),
                        "HARDENING",
                        "IOT_CLEARTEXT_SERVICE",
                        FindingSeverity.HIGH,
                        detail + " exposed on " + device.effectiveName(),
                        detail + " can expose smart-home automation commands or live video feeds in cleartext on flat LANs.",
                        "Require authentication, migrate MQTT to TLS on 8883/TCP, and isolate cameras/IoT onto a restricted VLAN blocked from initiating connections to trusted PCs."
                ));
            }

            // 8. SMB file sharing exposure
            if (openTcpPorts.contains(445) || openTcpPorts.contains(139)) {
                boolean untrustedTier = device.trustState() == TrustState.IOT_RESTRICTED
                        || device.trustState() == TrustState.GUEST
                        || device.trustState() == TrustState.NEW;
                findings.add(new FindingInput(
                        device.id(),
                        "SMB_EXPOSED:" + device.deviceKey(),
                        "HARDENING",
                        "SMB_EXPOSED",
                        untrustedTier ? FindingSeverity.HIGH : FindingSeverity.MEDIUM,
                        "SMB file sharing (139/445) open on " + device.effectiveName(),
                        "SMB is exposed on " + describeIdentity(device) + (untrustedTier ? " (currently not marked TRUSTED)." : "."),
                        "Disable SMBv1 completely (enforce SMBv2/v3 with signing), disable anonymous/guest shares, and block IoT/Guest VLANs from reaching port 445."
                ));
            }

            // 9. HTTP web interface without HTTPS
            boolean hasHttp = openTcpPorts.contains(80) || openTcpPorts.contains(8080) || openTcpPorts.contains(8000);
            boolean hasHttps = openTcpPorts.contains(443) || openTcpPorts.contains(8443) || openTcpPorts.contains(5001);
            if (hasHttp && !hasHttps && !device.localHost()) {
                findings.add(new FindingInput(
                        device.id(),
                        "HTTP_ONLY:" + device.deviceKey(),
                        "HARDENING",
                        "HTTP_WITHOUT_HTTPS",
                        FindingSeverity.LOW,
                        "HTTP-only web interface on " + device.effectiveName(),
                        "Device exposes HTTP (80/8000/8080) with no HTTPS (443/8443) counterpart detected.",
                        "Enable HTTPS admin access in the device settings if supported, and avoid reusing passwords on cleartext local admin pages."
                ));
            }

            // 10. Local workstation LAN-exposed listeners
            if (device.localHost()) {
                for (DeviceServiceRecord svc : svcs) {
                    if ("LOCAL_SS".equals(svc.source()) && "LAN_EXPOSED".equals(svc.bindScope())) {
                        if ("UDP".equalsIgnoreCase(svc.transport()) && svc.port() == 5353) {
                            continue;
                        }
                        if (!svc.baselineApproved()) {
                            findings.add(new FindingInput(
                                    device.id(),
                                    "LOCAL_WILDCARD:" + svc.transport() + ":" + svc.port(),
                                    "LOCAL_EXPOSURE",
                                    "LOCAL_WILDCARD_LISTENER",
                                    FindingSeverity.MEDIUM,
                                    "This workstation exposes " + svc.port() + "/" + svc.transport() + " (" + svc.serviceName() + ") to the LAN",
                                    "Local socket is bound to a non-loopback/wildcard address (" + (svc.detail() != null ? svc.detail() : "0.0.0.0/[::]") + "), making it reachable by other LAN devices.",
                                    "If this service is only for local development, bind to 127.0.0.1, enable `ufw` host firewall rules, or approve this baseline if LAN access is intended."
                            ));
                        }
                    }
                }
            }

            // 11. Phase 3 — DNS & Router Egress Anomaly Controls
            List<DeviceEgressDomainRecord> deviceEgress = egressByDevice.getOrDefault(device.id(), List.of());
            for (DeviceEgressDomainRecord eg : deviceEgress) {
                if (!"ALLOWED".equalsIgnoreCase(eg.actionTaken())) {
                    continue; // Already blocked by Pi-hole / AdGuard / firewall!
                }
                if ("ENCRYPTED_DNS_BYPASS".equals(eg.riskTag())) {
                    findings.add(new FindingInput(
                            device.id(),
                            "EGRESS_DNS_BYPASS:" + device.deviceKey() + ":" + eg.domain(),
                            "EGRESS_CONTROL",
                            "ENCRYPTED_DNS_BYPASS",
                            FindingSeverity.MEDIUM,
                            device.effectiveName() + " is contacting DoH/DoT resolver (" + eg.domain() + ")",
                            "Device made " + eg.hitCount() + " allowed request(s) to " + eg.domain()
                                    + ", which can bypass local Pi-hole/AdGuard DNS visibility and filtering.",
                            "Block outbound TCP/UDP 853 (DoT) and add known DoH bootstrap domains to your Pi-hole/AdGuard blocklist, plus redirect outbound UDP/TCP 53 to your local DNS resolver on your router."
                    ));
                } else if ("CLOUD_TUNNEL_OR_DDNS".equals(eg.riskTag())) {
                    findings.add(new FindingInput(
                            device.id(),
                            "EGRESS_TUNNEL:" + device.deviceKey() + ":" + eg.domain(),
                            "EGRESS_CONTROL",
                            "CLOUD_TUNNEL_OR_DDNS",
                            FindingSeverity.HIGH,
                            "External tunnel or Dynamic DNS contacted by " + device.effectiveName() + ": " + eg.domain(),
                            "Device resolved/contacted " + eg.domain() + " (" + eg.hitCount() + " hit(s)), commonly used for inbound reverse tunnels or dynamic remote access.",
                            "Verify whether you intentionally run this tunnel/DDNS service. If unexpected, block the domain in DNS/firewall and inspect running processes on the host."
                    ));
                } else if ("SUSPICIOUS_HIGH_ENTROPY".equals(eg.riskTag())) {
                    findings.add(new FindingInput(
                            device.id(),
                            "EGRESS_HIGH_ENTROPY:" + device.deviceKey() + ":" + eg.domain(),
                            "EGRESS_CONTROL",
                            "SUSPICIOUS_HIGH_ENTROPY_DOMAIN",
                            FindingSeverity.HIGH,
                            "Unusual high-entropy domain queried by " + device.effectiveName(),
                            "Device queried '" + eg.domain() + "' (" + eg.hitCount() + " hit(s)), matching long high-entropy subdomain patterns seen in DNS tunneling or automated beacons.",
                            "Inspect which application generated this query; if unrecognized, block the parent domain in Pi-hole/AdGuard and isolate the device."
                    ));
                }
            }

            // 12. Phase 3 — Opt-In Nuclei Web-Admin Misconfiguration Findings
            for (NucleiFindingRecord nf : nucleiByDevice.getOrDefault(device.id(), List.of())) {
                if (nf.severity() == FindingSeverity.INFO) {
                    continue; // Keep INFO panel detections on the device page without penalizing LAN score
                }
                findings.add(new FindingInput(
                        device.id(),
                        "NUCLEI:" + device.deviceKey() + ":" + nf.templateId() + ":" + nf.matchedUrl(),
                        "WEB_HARDENING",
                        "NUCLEI_MISCONFIG",
                        nf.severity(),
                        "Web-admin misconfiguration on " + device.effectiveName() + ": " + nf.name(),
                        (nf.description() != null ? nf.description() : nf.templateId()) + " (Endpoint: " + nf.matchedUrl() + ")",
                        nf.remediation() != null ? nf.remediation() : "Harden web administration settings and restrict access."
                ));
            }
        }

        // 13. Router JNAP Posture Findings (UPnP IGD & WAN Port Forwards)
        if (routerState != null) {
            Long routerDeviceId = devices.stream()
                    .filter(d -> Objects.equals(d.currentIp(), routerState.routerIp()))
                    .map(DeviceRecord::id)
                    .findFirst()
                    .orElse(null);

            if (Boolean.TRUE.equals(routerState.upnpEnabled()) && Boolean.TRUE.equals(routerState.upnpAllowUserConfig())) {
                findings.add(new FindingInput(
                        routerDeviceId,
                        "ROUTER_UPNP_ENABLED:" + routerState.routerIp(),
                        "ROUTER_HARDENING",
                        "ROUTER_UPNP_ENABLED",
                        FindingSeverity.MEDIUM,
                        "UPnP automatic port-forwarding is enabled on " + routerState.routerModel(),
                        "Router " + routerState.routerIp() + " allows LAN devices to open external WAN port-forwards via UPnP IGD.",
                        "In Linksys Smart Wi-Fi (Security -> Apps and Gaming -> UPnP), uncheck 'Allow users to configure' or disable UPnP completely unless required by gaming consoles."
                ));
            }

            if (routerState.activePortForwardsSummary() != null && !routerState.activePortForwardsSummary().isBlank()) {
                findings.add(new FindingInput(
                        routerDeviceId,
                        "ROUTER_WAN_FORWARDS:" + routerState.routerIp(),
                        "ROUTER_HARDENING",
                        "ROUTER_WAN_PORT_FORWARD",
                        FindingSeverity.HIGH,
                        "Active external WAN port-forwarding rule(s) on " + routerState.routerModel(),
                        "Enabled WAN port forwards: " + routerState.activePortForwardsSummary(),
                        "Review Security -> Apps and Gaming in Linksys Smart Wi-Fi and disable any WAN port-forwarding rules that are no longer actively needed—especially never forward ports to legacy NAS or IoT devices."
                ));
            }
        }

        return findings;
    }

    public SecurityPostureSummary summarizePosture(
            List<DeviceRecord> devices,
            List<SecurityFinding> allFindings,
            List<ToolStatus> tools
    ) {
        int totalDevices = devices.size();
        int onlineDevices = (int) devices.stream().filter(DeviceRecord::online).count();
        int unclassified = (int) devices.stream().filter(d -> d.trustState() == TrustState.NEW).count();
        int baselined = (int) devices.stream().filter(DeviceRecord::isBaselined).count();
        int fragileProtected = (int) devices.stream()
                .filter(d -> d.fragile() || d.scanProfile() == ScanProfile.PASSIVE_ONLY)
                .count();

        List<SecurityFinding> open = allFindings.stream()
                .filter(f -> f.status() == FindingStatus.OPEN)
                .toList();

        int critical = (int) open.stream().filter(f -> f.severity() == FindingSeverity.CRITICAL).count();
        int high = (int) open.stream().filter(f -> f.severity() == FindingSeverity.HIGH).count();
        int medium = (int) open.stream().filter(f -> f.severity() == FindingSeverity.MEDIUM).count();
        int lowOrInfo = (int) open.stream()
                .filter(f -> f.severity() == FindingSeverity.LOW || f.severity() == FindingSeverity.INFO)
                .count();

        int score = 100;
        score -= critical * 22;
        score -= high * 11;
        score -= medium * 5;
        score -= lowOrInfo * 2;
        if (totalDevices == 0) {
            score = 80;
        }
        score = Math.max(0, Math.min(100, score));

        String grade = score >= 90 ? "A"
                : score >= 80 ? "B"
                : score >= 65 ? "C"
                : score >= 50 ? "D" : "F";

        List<String> actions = new ArrayList<>();
        if (totalDevices == 0) {
            actions.add("Run 'Passive Discovery' or 'Safe Gentle Audit' to build your initial SQLite LAN inventory.");
        }
        if (critical > 0) {
            actions.add("Resolve " + critical + " CRITICAL finding(s) immediately (disable Telnet/unauthenticated sockets or block unauthorized hosts).");
        }
        if (unclassified > 0) {
            actions.add("Classify " + unclassified + " NEW device(s) into TRUSTED, IOT_RESTRICTED, GUEST, or UNAUTHORIZED.");
        }
        if (totalDevices > 0 && baselined < totalDevices) {
            actions.add("Approve port baselines on known devices (" + baselined + "/" + totalDevices + " baselined) so unexpected new ports trigger drift alerts.");
        }
        boolean hasArpScan = tools.stream().anyMatch(t -> "arp-scan".equals(t.name()) && t.installed());
        if (!hasArpScan) {
            actions.add("Install 'arp-scan' (sudo apt install arp-scan) for complete Layer-2 discovery of quiet/firewalled IoT devices.");
        }
        if (actions.isEmpty()) {
            actions.add("LAN baseline is clean—sync DNS/router egress logs periodically to monitor external domains contacted by IoT gear.");
        }

        return new SecurityPostureSummary(
                score, grade, totalDevices, onlineDevices, unclassified,
                baselined, fragileProtected, critical, high, medium, lowOrInfo, actions
        );
    }

    private static String describeIdentity(DeviceRecord d) {
        List<String> parts = new ArrayList<>();
        if (d.currentIp() != null) {
            parts.add("IP " + d.currentIp());
        }
        if (d.macAddress() != null) {
            parts.add("MAC " + d.macAddress());
        }
        if (d.vendor() != null) {
            parts.add(d.vendor());
        }
        return parts.isEmpty() ? d.deviceKey() : String.join(" / ", parts);
    }
}

package com.markvasey.networkexplorer.service;

import com.markvasey.networkexplorer.model.DeviceRecord;
import com.markvasey.networkexplorer.model.FindingSeverity;
import com.markvasey.networkexplorer.model.ScanProfile;
import com.markvasey.networkexplorer.model.TrustState;
import com.markvasey.networkexplorer.repository.NetworkRepository.EgressObservationInput;
import com.markvasey.networkexplorer.repository.NetworkRepository.NucleiFindingInput;
import com.markvasey.networkexplorer.repository.NetworkRepository.ObservedServiceInput;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ScanSafetyAndParsersTest {

    private final ScanSafetyPolicy policy = new ScanSafetyPolicy();

    @Test
    void passiveOnlyNeverAllowsPortProbesOrNmapCommands() {
        assertThat(policy.allowedPortsFor(ScanProfile.PASSIVE_ONLY, false)).isEmpty();
        assertThat(policy.buildSafeNmapCommand("/usr/bin/nmap", "192.168.1.50", ScanProfile.PASSIVE_ONLY, false))
                .isEmpty();
    }

    @Test
    void safeProfilesExcludeCrashPortsAndDangerousNmapFlags() {
        List<Integer> gentlePorts = policy.allowedPortsFor(ScanProfile.SAFE_GENTLE, false);
        List<Integer> standardPorts = policy.allowedPortsFor(ScanProfile.STANDARD_AUDIT, false);

        assertThat(gentlePorts).doesNotContain(9100, 515);
        assertThat(standardPorts).doesNotContain(9100, 515);

        List<String> gentleCmd = policy.buildSafeNmapCommand(
                "/usr/bin/nmap", "192.168.1.10", ScanProfile.SAFE_GENTLE, false).orElseThrow();
        assertThat(gentleCmd)
                .contains("-T2", "--max-rate", "15", "--max-parallelism", "2")
                .doesNotContain("-O", "-A", "-T4", "-T5", "-sU", "-sV", "--script");

        List<String> clampedCmd = policy.buildSafeNmapCommand(
                "/usr/bin/nmap", "192.168.1.25", ScanProfile.STANDARD_AUDIT, true).orElseThrow();
        assertThat(clampedCmd)
                .contains("-T2")
                .doesNotContain("-sV", "--script");

        Optional<List<String>> invalidTarget = policy.buildSafeNmapCommand(
                "/usr/bin/nmap", "--script=vuln", ScanProfile.SAFE_GENTLE, false);
        assertThat(invalidTarget).isEmpty();
    }

    @Test
    void nucleiSafetyInterlockRequiresOptInStandardAuditNonFragileAndPrivateLanIp() {
        DeviceRecord notOptedIn = sampleDevice("192.168.1.50", ScanProfile.STANDARD_AUDIT, false, false);
        DeviceRecord fragileDevice = sampleDevice("192.168.1.50", ScanProfile.STANDARD_AUDIT, true, true);
        DeviceRecord gentleDevice = sampleDevice("192.168.1.50", ScanProfile.SAFE_GENTLE, false, true);
        DeviceRecord externalIpDevice = sampleDevice("93.184.216.34", ScanProfile.STANDARD_AUDIT, false, true);
        DeviceRecord validOptInServer = sampleDevice("192.168.1.50", ScanProfile.STANDARD_AUDIT, false, true);

        assertThat(policy.buildSafeNucleiCommand("/usr/bin/nuclei", notOptedIn, 443)).isEmpty();
        assertThat(policy.buildSafeNucleiCommand("/usr/bin/nuclei", fragileDevice, 443)).isEmpty();
        assertThat(policy.buildSafeNucleiCommand("/usr/bin/nuclei", gentleDevice, 443)).isEmpty();
        assertThat(policy.buildSafeNucleiCommand("/usr/bin/nuclei", externalIpDevice, 443)).isEmpty();
        assertThat(policy.buildSafeNucleiCommand("/usr/bin/nuclei", validOptInServer, 22)).isEmpty();
        assertThat(policy.buildSafeNucleiCommand("/usr/bin/nuclei", validOptInServer, 9100)).isEmpty();

        List<String> cmd = policy.buildSafeNucleiCommand("/usr/bin/nuclei", validOptInServer, 8443).orElseThrow();
        assertThat(cmd)
                .contains("-u", "https://192.168.1.50:8443",
                        "-tags", ScanSafetyPolicy.SAFE_NUCLEI_INCLUDE_TAGS,
                        "-etags", ScanSafetyPolicy.SAFE_NUCLEI_EXCLUDE_TAGS,
                        "-rl", "10", "-c", "2", "-jsonl");
    }

    @Test
    void detectsRandomizedMacsAndFragilePrinterHints() {
        assertThat(policy.isRandomizedMac("da:a1:19:44:55:66")).isTrue();
        assertThat(policy.isRandomizedMac("3c:2a:f4:11:22:33")).isFalse();

        assertThat(policy.isFragileDeviceHint("Brother Industries", null, null, List.of())).isTrue();
        assertThat(policy.isFragileDeviceHint(null, "office-laser", null, List.of("_pdl-datastream._tcp"))).isTrue();
        assertThat(policy.isFragileDeviceHint("Ubiquiti", "unifi-switch", null, List.of("_ssh._tcp"))).isFalse();
    }

    @Test
    void parsesIpNeighArpScanAvahiSsAndNmapXmlOutputs() {
        String ipNeigh = """
                192.168.1.1 dev wlan0 lladdr f0:9f:c2:01:02:03 REACHABLE
                192.168.1.99 dev wlan0 INCOMPLETE
                192.168.1.20 dev wlan0 lladdr 3c:2a:f4:aa:bb:cc STALE
                """;
        assertThat(CliOutputParsers.parseIpNeigh(ipNeigh))
                .hasSize(2)
                .extracting(CliOutputParsers.ArpEntry::macAddress)
                .containsExactly("F0:9F:C2:01:02:03", "3C:2A:F4:AA:BB:CC");

        String arpScan = "192.168.1.20\t3c:2a:f4:aa:bb:cc\tBrother Industries, LTD.\n";
        assertThat(CliOutputParsers.parseArpScan(arpScan))
                .singleElement()
                .satisfies(e -> {
                    assertThat(e.ipAddress()).isEqualTo("192.168.1.20");
                    assertThat(e.vendor()).isEqualTo("Brother Industries, LTD.");
                });

        String avahi = """
                +;wlan0;IPv4;Office\\032Printer;_ipp._tcp;local
                =;wlan0;IPv4;Office\\032Printer;_ipp._tcp;local;BRW123.local;192.168.1.20;631;"ty=Brother HL-L2350DW"
                """;
        assertThat(CliOutputParsers.parseAvahiBrowse(avahi))
                .singleElement()
                .satisfies(m -> {
                    assertThat(m.friendlyName()).isEqualTo("Office Printer");
                    assertThat(m.hostname()).isEqualTo("BRW123.local");
                    assertThat(m.port()).isEqualTo(631);
                });

        String ssOut = """
                tcp   LISTEN 0      4096      127.0.0.53%lo:53         0.0.0.0:*    users:(("systemd-resolve",pid=612,fd=14))
                tcp   LISTEN 0      128             0.0.0.0:8082       0.0.0.0:*    users:(("java",pid=4120,fd=29))
                """;
        List<ObservedServiceInput> listeners = CliOutputParsers.parseSsListeners(ssOut);
        assertThat(listeners).hasSize(2);
        assertThat(listeners).filteredOn(s -> s.port() == 53).singleElement()
                .extracting(ObservedServiceInput::bindScope).isEqualTo("LOOPBACK_ONLY");
        assertThat(listeners).filteredOn(s -> s.port() == 8082).singleElement()
                .extracting(ObservedServiceInput::bindScope).isEqualTo("LAN_EXPOSED");

        String nmapXml = """
                <?xml version="1.0" encoding="UTF-8"?>
                <nmaprun scanner="nmap">
                  <host>
                    <address addr="192.168.1.1" addrtype="ipv4"/>
                    <ports>
                      <port protocol="tcp" portid="22">
                        <state state="open"/>
                        <service name="ssh" product="Dropbear sshd" version="2022.83"/>
                      </port>
                      <port protocol="tcp" portid="23">
                        <state state="open"/>
                        <service name="telnet"/>
                      </port>
                      <port protocol="tcp" portid="80">
                        <state state="closed"/>
                      </port>
                    </ports>
                  </host>
                </nmaprun>
                """;
        List<ObservedServiceInput> ports = CliOutputParsers.parseNmapXml(nmapXml);
        assertThat(ports).hasSize(2)
                .extracting(ObservedServiceInput::port)
                .containsExactly(22, 23);
    }

    @Test
    void parsesPiHoleAdGuardDnsmasqUnboundRouterFirewallAndNucleiJsonl() {
        // 1. dnsmasq + Pi-hole FTL blocked + netfilter DoT 853 bypass
        String syslog = """
                Dec 25 16:05:10 pihole dnsmasq[999]: query[A] dns.google from 192.168.1.30
                Dec 25 16:05:11 pihole dnsmasq[999]: query[A] telemetry.vendor.com from 192.168.1.30
                Dec 25 16:05:11 pihole dnsmasq[999]: gravity blocked telemetry.vendor.com is 0.0.0.0
                Dec 25 16:05:12 router unbound: [10:0] info: 192.168.1.42 cam-home.duckdns.org. A IN
                Dec 25 16:05:14 router kernel: [UFW AUDIT] IN=br0 OUT=eth0 SRC=192.168.1.30 DST=1.1.1.1 PROTO=TCP SPT=51200 DPT=853
                """;
        List<EgressObservationInput> syslogObs = EgressLogParsers.parseAutoDetect(syslog, "SYSLOG");
        assertThat(syslogObs).hasSize(4);
        assertThat(syslogObs).filteredOn(o -> "dns.google".equals(o.domain())).singleElement()
                .satisfies(o -> {
                    assertThat(o.actionTaken()).isEqualTo("ALLOWED");
                    assertThat(o.riskTag()).isEqualTo("ENCRYPTED_DNS_BYPASS");
                });
        assertThat(syslogObs).filteredOn(o -> "telemetry.vendor.com".equals(o.domain())).singleElement()
                .satisfies(o -> assertThat(o.actionTaken()).isEqualTo("BLOCKED"));
        assertThat(syslogObs).filteredOn(o -> "cam-home.duckdns.org".equals(o.domain())).singleElement()
                .satisfies(o -> assertThat(o.riskTag()).isEqualTo("CLOUD_TUNNEL_OR_DDNS"));
        assertThat(syslogObs).filteredOn(o -> "dot-bypass-1.1.1.1".equals(o.domain())).singleElement()
                .satisfies(o -> assertThat(o.riskTag()).isEqualTo("ENCRYPTED_DNS_BYPASS"));

        // 2. Pi-hole v6 JSON
        String piholeV6 = """
                {
                  "queries": [
                    {"domain": "tunnel99.ngrok-free.app", "type": "A", "client": {"ip": "192.168.1.60"}, "status": "FORWARDED"},
                    {"domain": "ads.doubleclick.net", "type": "A", "client": {"ip": "192.168.1.60"}, "status": "GRAVITY"}
                  ]
                }
                """;
        List<EgressObservationInput> piholeObs = EgressLogParsers.parseAutoDetect(piholeV6, "PIHOLE");
        assertThat(piholeObs).hasSize(2);
        assertThat(piholeObs).filteredOn(o -> "tunnel99.ngrok-free.app".equals(o.domain())).singleElement()
                .satisfies(o -> {
                    assertThat(o.actionTaken()).isEqualTo("ALLOWED");
                    assertThat(o.riskTag()).isEqualTo("CLOUD_TUNNEL_OR_DDNS");
                });
        assertThat(piholeObs).filteredOn(o -> "ads.doubleclick.net".equals(o.domain())).singleElement()
                .satisfies(o -> assertThat(o.actionTaken()).isEqualTo("BLOCKED"));

        // 3. AdGuard Home querylog JSON
        String adguardJson = """
                {
                  "data": [
                    {"client": "192.168.1.75", "question": {"name": "a1b2c3d4e5f6g7h8i9j0k1l2m3n4o5p6.suspect.example", "type": "TXT"}, "reason": "NotFilteredNotFound"}
                  ]
                }
                """;
        List<EgressObservationInput> adguardObs = EgressLogParsers.parseAutoDetect(adguardJson, "ADGUARD");
        assertThat(adguardObs).singleElement()
                .satisfies(o -> assertThat(o.riskTag()).isEqualTo("SUSPICIOUS_HIGH_ENTROPY"));

        // 4. Nuclei JSONL parser
        String nucleiJsonl = """
                {"template-id":"http-missing-security-headers","info":{"name":"Missing HTTP Security Headers","severity":"low","description":"X-Frame-Options missing"},"matched-at":"http://192.168.1.50:8080"}
                {"template-id":"exposed-admin-panel","info":{"name":"Unauthenticated Admin Panel","severity":"high","remediation":"Enable authentication on admin UI"},"matched-at":"http://192.168.1.50:8080/admin"}
                """;
        List<NucleiFindingInput> nucleiParsed = NucleiAuditService.parseNucleiJsonl(nucleiJsonl);
        assertThat(nucleiParsed).hasSize(2);
        assertThat(nucleiParsed).filteredOn(n -> "exposed-admin-panel".equals(n.templateId())).singleElement()
                .satisfies(n -> {
                    assertThat(n.severity()).isEqualTo(FindingSeverity.HIGH);
                    assertThat(n.remediation()).contains("Enable authentication");
                });

        // 5. SSRF & local file path guards for Egress connectors
        assertThat(EgressIngestionService.validateLocalLanHttpUri("http://192.168.1.2/admin").getHost())
                .isEqualTo("192.168.1.2");
        assertThat(EgressIngestionService.validateLocalLanHttpUri("http://pi.hole/api").getHost())
                .isEqualTo("pi.hole");
        assertThatThrownBy(() -> EgressIngestionService.validateLocalLanHttpUri("https://8.8.8.8/querylog"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(EgressIngestionService.validateSafeLogFilePath("/var/log/pihole/pihole.log").toString())
                .isEqualTo("/var/log/pihole/pihole.log");
        assertThatThrownBy(() -> EgressIngestionService.validateSafeLogFilePath("/etc/passwd"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> EgressIngestionService.validateSafeLogFilePath("/tmp/.ssh/id_rsa.log"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void parsesLinksysJnapDevicesRouterInfoUpnpPortForwardsAndReverseDnsPtr() {
        String deviceInfoJson = """
                {
                  "result": "OK",
                  "output": {
                    "manufacturer": "Linksys",
                    "modelNumber": "MX56CF",
                    "description": "Linksys Velop 6SP",
                    "firmwareVersion": "1.0.2.216802"
                  }
                }
                """;
        var info = LinksysJnapParsers.parseDeviceInfo(deviceInfoJson).orElseThrow();
        assertThat(info.modelSummary()).isEqualTo("Linksys MX56CF (Linksys Velop 6SP)");
        assertThat(info.firmwareVersion()).isEqualTo("1.0.2.216802");

        String getDevicesJson = """
                {
                  "result": "OK",
                  "output": {
                    "devices": [
                      {
                        "deviceID": "node-1",
                        "nodeType": "Master",
                        "isAuthority": true,
                        "friendlyName": "Hallway Velop",
                        "model": {"deviceType": "Infrastructure", "manufacturer": "Linksys", "modelNumber": "MX56CF"},
                        "knownInterfaces": [{"macAddress": "80:69:1a:00:11:22", "interfaceType": "Wired"}],
                        "connections": [{"macAddress": "80:69:1a:00:11:22", "ipAddress": "192.168.1.1"}]
                      },
                      {
                        "deviceID": "cam-1",
                        "friendlyName": "Network Device",
                        "model": {"deviceType": "Camera", "manufacturer": "TP-Link"},
                        "unit": {"hostName": "TapoGarden.local", "operatingSystem": "Embedded"},
                        "properties": [{"name": "userDeviceName", "value": "Back Garden Camera"}],
                        "knownInterfaces": [{"macAddress": "6c:5a:b0:11:22:33", "interfaceType": "Wireless", "band": "2.4GHz"}],
                        "connections": [{"macAddress": "6c:5a:b0:11:22:33", "ipAddress": "192.168.1.16", "parentDeviceID": "node-1", "isGuest": false}]
                      },
                      {
                        "deviceID": "old-guest",
                        "friendlyName": "Visiting Laptop",
                        "model": {"manufacturer": "Dell"},
                        "knownInterfaces": [{"macAddress": "aa:bb:cc:44:55:66", "interfaceType": "Wireless"}],
                        "connections": []
                      }
                    ]
                  }
                }
                """;
        var parsedDevices = LinksysJnapParsers.parseGetDevices(getDevicesJson);
        assertThat(parsedDevices).hasSize(3);
        var cam = parsedDevices.stream().filter(d -> "192.168.1.16".equals(d.ipAddress())).findFirst().orElseThrow();
        assertThat(cam.routerFriendlyName()).isEqualTo("Back Garden Camera");
        assertThat(cam.macAddress()).isEqualTo("6C:5A:B0:11:22:33");
        assertThat(cam.connectionInfo()).isEqualTo("Wireless 2.4GHz (via Hallway Velop)");
        assertThat(cam.activeConnected()).isTrue();

        var offline = parsedDevices.stream().filter(d -> "AA:BB:CC:44:55:66".equals(d.macAddress())).findFirst().orElseThrow();
        assertThat(offline.activeConnected()).isFalse();
        assertThat(offline.routerFriendlyName()).isEqualTo("Visiting Laptop");

        assertThatThrownBy(() -> LinksysJnapParsers.parseGetDevices("{\"result\":\"_ErrorUnauthorized\"}"))
                .isInstanceOf(SecurityException.class);

        var upnp = LinksysJnapParsers.parseUpnpSettings("{\"result\":\"OK\",\"output\":{\"isUPnPEnabled\":true,\"canUsersConfigure\":true}}").orElseThrow();
        assertThat(upnp.upnpEnabled()).isTrue();
        assertThat(upnp.allowUsersConfigure()).isTrue();

        String singleFw = """
                {"result":"OK","output":{"rules":[
                  {"isEnabled":true,"description":"TestNAS","protocol":"TCP","externalPort":8080,"internalPort":80,"internalServerIPAddress":"192.168.1.200"},
                  {"isEnabled":false,"description":"OldRule","protocol":"TCP","externalPort":21,"internalPort":21,"internalServerIPAddress":"192.168.1.200"}
                ]}}
                """;
        assertThat(LinksysJnapParsers.parseEnabledPortForwards(singleFw, null))
                .containsExactly("WAN 8080/TCP -> 192.168.1.200:80 (TestNAS)");

        // Reverse DNS PTR parser & IPv4-mapped IPv6 loopback bind classification
        String getentOut = """
                192.168.1.16      TapoGarden.isp.example
                192.168.1.193     TL-WA901ND.isp.example
                """;
        assertThat(CliOutputParsers.parseGetentHosts(getentOut))
                .containsEntry("192.168.1.16", "TapoGarden")
                .containsEntry("192.168.1.193", "TL-WA901ND");

        String ssMappedLoopback = "tcp LISTEN 0 128 [::ffff:127.0.0.1]:8082 *:* users:((\"java\",pid=99,fd=10))\n";
        assertThat(CliOutputParsers.parseSsListeners(ssMappedLoopback))
                .singleElement()
                .extracting(ObservedServiceInput::bindScope)
                .isEqualTo("LOOPBACK_ONLY");
    }

    @Test
    void filtersLinksysUuidPlaceholdersIgnoresIpv6OnlyGhostConnectionsAndResolvesOuiVendors() {
        String jnapWithIpv6GhostAndUuid = """
                {
                  "result": "OK",
                  "output": {
                    "devices": [
                      {
                        "deviceID": "ee3ed877-83e0-4f17-8d88-81163f4ac6a7",
                        "friendlyName": "ee3ed877-83e0-4f17-8d88-81163f4ac6a7",
                        "model": {"deviceType": "Phone", "manufacturer": "Apple Inc.", "modelNumber": "iPhone"},
                        "unit": {"operatingSystem": "iOS"},
                        "knownInterfaces": [{"macAddress": "1e:98:f5:11:22:33", "interfaceType": "Unknown"}],
                        "connections": [{"macAddress": "1e:98:f5:11:22:33", "ipv6Address": "2001:db8::1234"}]
                      }
                    ]
                  }
                }
                """;

        var entries = LinksysJnapParsers.parseGetDevices(jnapWithIpv6GhostAndUuid);
        assertThat(entries).singleElement().satisfies(e -> {
            assertThat(e.activeConnected()).isFalse();
            assertThat(e.ipAddress()).isNull();
            assertThat(e.routerFriendlyName()).isNull();
            assertThat(e.vendor()).isEqualTo("Apple Inc.");
        });
        assertThat(LinksysJnapParsers.isMeaningfulName("ee3ed877-83e0-4f17-8d88-81163f4ac6a7")).isFalse();
        assertThat(LinksysJnapParsers.isMeaningfulName("GamingPC")).isTrue();

        // Modern & system OUI parsing + fragile 3D printer / vintage NAS hints
        assertThat(policy.lookupVendorHint("9c:c7:d3:aa:bb:cc")).isEqualTo("AzureWave Technology Inc.");
        assertThat(policy.lookupVendorHint("a0:85:e3:11:22:33")).isEqualTo("Espressif Inc.");
        assertThat(policy.lookupVendorHint("e8:f4:08:11:22:33")).isEqualTo("Intel Corporate");

        java.util.Map<String, String> parsedOui = new java.util.HashMap<>();
        ScanSafetyPolicy.parseOuiLine("002272\tAmerican Micro-Fuel Device", parsedOui);
        ScanSafetyPolicy.parseOuiLine("F4-BD-9E   (hex)\t\tCisco Systems", parsedOui);
        assertThat(parsedOui)
                .containsEntry("00:22:72", "American Micro-Fuel Device")
                .containsEntry("F4:BD:9E", "Cisco Systems");

        assertThat(policy.isFragileDeviceHint("Bambu Lab", null, null, List.of())).isTrue();
        assertThat(policy.isFragileDeviceHint(null, "nas", null, List.of("_blackarmor1dconfig._tcp"))).isFalse();
        assertThat(policy.isFragileDeviceHint(null, "blackarmor-nas", null, List.of())).isTrue();
    }

    private static DeviceRecord sampleDevice(String ip, ScanProfile profile, boolean fragile, boolean nucleiOptIn) {
        return new DeviceRecord(
                1L, "AA:BB:CC:DD:EE:FF", "AA:BB:CC:DD:EE:FF", ip,
                "srv", null, "Home Server", "Synology",
                TrustState.TRUSTED, profile, fragile, nucleiOptIn,
                false, false, true, null,
                "2026-12-25T10:00:00Z", "2026-12-25T10:00:00Z", null
        );
    }
}

package com.markvasey.networkexplorer;

import com.markvasey.networkexplorer.model.*;
import com.markvasey.networkexplorer.repository.NetworkRepository;
import com.markvasey.networkexplorer.service.CommandRunner;
import com.markvasey.networkexplorer.service.KeyringCredentialStore;
import com.markvasey.networkexplorer.service.LinksysJnapService;
import com.markvasey.networkexplorer.service.ToolDetectorService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
class NetworkExplorerIntegrationTest {

    @TempDir
    static Path tempDir;

    @DynamicPropertySource
    static void configureSqlite(DynamicPropertyRegistry registry) {
        Path dbFile = tempDir.resolve("test-network-explorer.db");
        registry.add("networkexplorer.db.path", dbFile::toString);
        registry.add("spring.datasource.url", () -> "jdbc:sqlite:" + dbFile);
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private NetworkRepository repository;

    @Autowired
    private JdbcClient jdbc;

    @MockitoBean
    private ToolDetectorService toolDetector;

    @MockitoBean
    private CommandRunner commandRunner;

    @MockitoBean
    private KeyringCredentialStore keyringStore;

    @MockitoBean
    private LinksysJnapService.JnapTransport jnapTransport;

    private final List<List<String>> executedCommands = new ArrayList<>();
    private String routerNmapXml;
    private String nucleiJsonlOutput;

    @BeforeEach
    void setUp() {
        jdbc.sql("DELETE FROM router_audit_state").update();
        jdbc.sql("DELETE FROM nuclei_findings").update();
        jdbc.sql("DELETE FROM device_egress_domains").update();
        jdbc.sql("DELETE FROM egress_sources").update();
        jdbc.sql("DELETE FROM security_findings").update();
        jdbc.sql("DELETE FROM device_services").update();
        jdbc.sql("DELETE FROM device_ip_history").update();
        jdbc.sql("DELETE FROM scan_runs").update();
        jdbc.sql("DELETE FROM devices").update();
        executedCommands.clear();

        when(toolDetector.ipBinary()).thenReturn(Optional.of("/usr/sbin/ip"));
        when(toolDetector.ssBinary()).thenReturn(Optional.of("/usr/bin/ss"));
        when(toolDetector.avahiBrowseBinary()).thenReturn(Optional.of("/usr/bin/avahi-browse"));
        when(toolDetector.arpScanBinary()).thenReturn(Optional.empty());
        when(toolDetector.nmapBinary()).thenReturn(Optional.of("/usr/bin/nmap"));
        when(toolDetector.nucleiBinary()).thenReturn(Optional.of("/usr/local/bin/nuclei"));
        when(toolDetector.findBinary(any())).thenReturn(Optional.empty());
        when(keyringStore.isAvailable()).thenReturn(true);
        when(keyringStore.hasRouterPassword(any())).thenReturn(false);
        when(keyringStore.retrieveRouterPassword(any())).thenReturn(Optional.empty());
        when(toolDetector.inspectAllTools()).thenReturn(List.of(
                new ToolStatus("ip", true, "/usr/sbin/ip", "ARP cache", ""),
                new ToolStatus("nmap", true, "/usr/bin/nmap", "Safe port audit", ""),
                new ToolStatus("nuclei", true, "/usr/local/bin/nuclei", "Opt-in web check", "")
        ));

        routerNmapXml = """
                <?xml version="1.0"?>
                <nmaprun>
                  <host>
                    <ports>
                      <port protocol="tcp" portid="23"><state state="open"/><service name="telnet"/></port>
                      <port protocol="tcp" portid="443"><state state="open"/><service name="https"/></port>
                    </ports>
                  </host>
                </nmaprun>
                """;

        nucleiJsonlOutput = """
                {"template-id":"router-exposed-panel","info":{"name":"Exposed Router Management Panel","severity":"medium","description":"Router web admin accessible without TLS hardening","remediation":"Restrict admin panel to management VLAN"},"matched-at":"https://192.168.1.1:443"}
                """;

        when(commandRunner.run(any(), any(Duration.class))).thenAnswer(inv -> {
            List<String> cmd = inv.getArgument(0);
            executedCommands.add(cmd);
            String bin = cmd.getFirst();

            if (bin.endsWith("/ip") && cmd.contains("addr")) {
                return new CommandRunner.CommandResult(0,
                        "2: wlan0    inet 192.168.1.100/24 brd 192.168.1.255 scope global wlan0\n", "", false);
            }
            if (bin.endsWith("/ip") && cmd.contains("neigh")) {
                return new CommandRunner.CommandResult(0, """
                        192.168.1.1 dev wlan0 lladdr f0:9f:c2:10:20:30 REACHABLE
                        192.168.1.55 dev wlan0 lladdr 3c:2a:f4:11:22:33 REACHABLE
                        """, "", false);
            }
            if (bin.endsWith("/avahi-browse")) {
                return new CommandRunner.CommandResult(0,
                        "=;wlan0;IPv4;Vintage\\032Brother\\032Laser;_ipp._tcp;local;BRW55.local;192.168.1.55;631;\"\"\n",
                        "", false);
            }
            if (bin.endsWith("/ss")) {
                return new CommandRunner.CommandResult(0,
                        "tcp LISTEN 0 128 127.0.0.1:631 0.0.0.0:* users:((\"cupsd\",pid=900,fd=7))\n",
                        "", false);
            }
            if (bin.endsWith("/nmap")) {
                return new CommandRunner.CommandResult(0, routerNmapXml, "", false);
            }
            if (bin.endsWith("/nuclei")) {
                return new CommandRunner.CommandResult(0, nucleiJsonlOutput, "", false);
            }
            return new CommandRunner.CommandResult(0, "", "", false);
        });
    }

    @Test
    void safeAuditProtectsFragileDevicesTracksDriftAndPersistsToSqlite() throws Exception {
        mockMvc.perform(post("/Api/Scans/Safe-Audit"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("COMPLETED"));

        List<DeviceRecord> devices = repository.findAllDevices();
        assertThat(devices).hasSize(3);

        DeviceRecord printer = devices.stream()
                .filter(d -> "192.168.1.55".equals(d.currentIp()))
                .findFirst().orElseThrow();
        DeviceRecord router = devices.stream()
                .filter(d -> "192.168.1.1".equals(d.currentIp()))
                .findFirst().orElseThrow();

        assertThat(printer.fragile()).isTrue();
        assertThat(printer.scanProfile()).isEqualTo(ScanProfile.PASSIVE_ONLY);
        assertThat(executedCommands.stream()
                .filter(c -> c.getFirst().endsWith("/nmap"))
                .noneMatch(c -> c.contains("192.168.1.55"))).isTrue();

        assertThat(executedCommands.stream()
                .filter(c -> c.getFirst().endsWith("/nmap"))
                .anyMatch(c -> c.contains("192.168.1.1") && c.contains("-T2"))).isTrue();

        mockMvc.perform(get("/API/FINDINGS"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[*].ruleId", hasItems("CLEARTEXT_ACCESS", "UNKNOWN_DEVICE")));

        mockMvc.perform(post("/api/devices/" + router.id() + "/governance")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "displayName": "Main Gateway Router",
                                  "trustState": "TRUSTED",
                                  "scanProfile": "SAFE_GENTLE",
                                  "fragile": false,
                                  "nucleiOptIn": false,
                                  "notes": "ISP router"
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.displayName").value("Main Gateway Router"))
                .andExpect(jsonPath("$.trustState").value("TRUSTED"));

        // Fragile interlock clamps both STANDARD_AUDIT -> SAFE_GENTLE and nucleiOptIn -> false
        mockMvc.perform(post("/API/DEVICES/" + printer.id() + "/GOVERNANCE")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "displayName": "Office Laser Printer",
                                  "trustState": "TRUSTED",
                                  "scanProfile": "STANDARD_AUDIT",
                                  "fragile": true,
                                  "nucleiOptIn": true,
                                  "notes": "Keep non-invasive"
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.scanProfile").value("SAFE_GENTLE"))
                .andExpect(jsonPath("$.nucleiOptIn").value(false));

        mockMvc.perform(post("/Api/Devices/" + router.id() + "/Baseline"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.baselineApprovedAt").isNotEmpty());

        routerNmapXml = """
                <?xml version="1.0"?>
                <nmaprun>
                  <host>
                    <ports>
                      <port protocol="tcp" portid="23"><state state="open"/><service name="telnet"/></port>
                      <port protocol="tcp" portid="443"><state state="open"/><service name="https"/></port>
                      <port protocol="tcp" portid="5900"><state state="open"/><service name="vnc"/></port>
                    </ports>
                  </host>
                </nmaprun>
                """;

        mockMvc.perform(post("/API/DEVICES/" + router.id() + "/AUDIT"))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/findings"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[*].ruleId", hasItems("BASELINE_DRIFT_PORT", "REMOTE_DESKTOP_EXPOSED")));
    }

    @Test
    void ingestsDnsAndRouterEgressLogsCorrelatesToDevicesAndFlagsAnomalies() throws Exception {
        mockMvc.perform(post("/api/scans/passive")).andExpect(status().isOk());

        // 1. Ingest raw Pi-hole / dnsmasq & tunnel queries via both exact and mixed-case endpoints
        mockMvc.perform(post("/api/egress/ingest")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "sourceLabel": "PIHOLE",
                                  "logContent": "Dec 25 16:05:10 pihole dnsmasq[100]: query[A] dns.google from 192.168.1.55\\nDec 25 16:05:12 pihole dnsmasq[100]: query[A] secret-cam.ngrok-free.app from 192.168.1.77"
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("COMPLETED"));

        // Verify 192.168.1.77 (unseen in ARP) was auto-discovered safely in PASSIVE_ONLY mode!
        DeviceRecord stealthCam = repository.findAllDevices().stream()
                .filter(d -> "192.168.1.77".equals(d.currentIp()))
                .findFirst().orElseThrow();
        assertThat(stealthCam.scanProfile()).isEqualTo(ScanProfile.PASSIVE_ONLY);
        assertThat(stealthCam.fragile()).isTrue();

        // Verify egress endpoints (exact & case-insensitive) and raised security findings
        mockMvc.perform(get("/api/egress"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[*].domain", hasItems("dns.google", "secret-cam.ngrok-free.app")));
        mockMvc.perform(get("/API/EgReSs"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(2)));

        mockMvc.perform(get("/api/findings"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[*].ruleId", hasItems("ENCRYPTED_DNS_BYPASS", "CLOUD_TUNNEL_OR_DDNS")));

        // 2. Configure, sync, list, and delete a local syslog file connector (exact & case-insensitive URLs)
        Path sampleLog = tempDir.resolve("router-dnsmasq.log");
        Files.writeString(sampleLog, "Dec 25 16:10:00 router dnsmasq[42]: query[A] pool.ntp.org from 192.168.1.1\n");

        mockMvc.perform(post("/API/EGRESS/SOURCES")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "name": "Local Router Log",
                                  "sourceType": "SYSLOG_FILE",
                                  "endpointOrPath": "%s"
                                }
                                """.formatted(sampleLog.toString())))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.name").value("Local Router Log"));

        mockMvc.perform(get("/api/egress/sources")).andExpect(status().isOk()).andExpect(jsonPath("$", hasSize(1)));
        mockMvc.perform(get("/Api/Egress/Sources")).andExpect(status().isOk()).andExpect(jsonPath("$", hasSize(1)));

        long sourceId = repository.findAllEgressSources().getFirst().id();
        mockMvc.perform(post("/api/egress/sources/" + sourceId + "/sync")).andExpect(status().isOk());
        mockMvc.perform(post("/API/EGRESS/SOURCES/" + sourceId + "/SYNC")).andExpect(status().isOk());

        mockMvc.perform(delete("/Api/Egress/Sources/" + sourceId)).andExpect(status().isNoContent());
        assertThat(repository.findAllEgressSources()).isEmpty();

        // Verify HTML form endpoints for egress (exact & case-insensitive)
        mockMvc.perform(post("/EgReSs/InGeSt")
                        .param("sourceLabel", "WEB_PASTE")
                        .param("logContent", "Dec 25 16:12:00 router dnsmasq[42]: query[A] example.org from 192.168.1.1"))
                .andExpect(status().is3xxRedirection());
        mockMvc.perform(post("/egress/sources")
                        .param("name", "UI Source")
                        .param("sourceType", "PIHOLE_LOG")
                        .param("endpointOrPath", sampleLog.toString()))
                .andExpect(status().is3xxRedirection());
        long uiSourceId = repository.findAllEgressSources().getFirst().id();
        mockMvc.perform(post("/EgReSs/SoUrCeS/" + uiSourceId + "/SyNc")).andExpect(status().is3xxRedirection());
        mockMvc.perform(post("/EgReSs/SoUrCeS/" + uiSourceId + "/DeLeTe")).andExpect(status().is3xxRedirection());
    }

    @Test
    void enforcesOptInSafetyInterlockAndRunsDefensiveNucleiWebAudit() throws Exception {
        mockMvc.perform(post("/api/scans/safe-audit")).andExpect(status().isOk());

        DeviceRecord router = repository.findAllDevices().stream()
                .filter(d -> "192.168.1.1".equals(d.currentIp()))
                .findFirst().orElseThrow();
        DeviceRecord printer = repository.findAllDevices().stream()
                .filter(d -> "192.168.1.55".equals(d.currentIp()))
                .findFirst().orElseThrow();

        // 1. Both non-opted-in router and fragile printer MUST reject Nuclei runs (exact & case-insensitive)
        mockMvc.perform(post("/api/devices/" + router.id() + "/nuclei-audit"))
                .andExpect(status().isConflict());
        mockMvc.perform(post("/API/DEVICES/" + printer.id() + "/NUCLEI-AUDIT"))
                .andExpect(status().isConflict());
        assertThat(executedCommands.stream().noneMatch(c -> c.getFirst().endsWith("/nuclei"))).isTrue();

        // 2. Explicitly opt in the non-fragile router under STANDARD_AUDIT
        mockMvc.perform(post("/api/devices/" + router.id() + "/governance")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "displayName": "Core Router",
                                  "trustState": "TRUSTED",
                                  "scanProfile": "STANDARD_AUDIT",
                                  "fragile": false,
                                  "nucleiOptIn": true,
                                  "notes": "Opted into defensive web checks"
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.nucleiOptIn").value(true));

        // 3. Run Nuclei check via mixed-case REST URL and HTML form endpoint
        mockMvc.perform(post("/Api/Devices/" + router.id() + "/Nuclei-Audit"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("COMPLETED"));

        mockMvc.perform(post("/DeViCeS/" + router.id() + "/NuClEi-AuDiT"))
                .andExpect(status().is3xxRedirection());

        assertThat(executedCommands.stream()
                .filter(c -> c.getFirst().endsWith("/nuclei"))
                .anyMatch(c -> c.contains("https://192.168.1.1:443") && c.contains("-etags"))).isTrue();

        mockMvc.perform(get("/api/devices/" + router.id()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.nucleiFindings[0].templateId").value("router-exposed-panel"));

        mockMvc.perform(get("/API/FINDINGS"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[*].ruleId", hasItem("NUCLEI_MISCONFIG")));
    }

    @Test
    void tracksDhcpIpHistoryAcrossIpChangesForSameMac() {
        var first = repository.upsertDiscoveredDevice(
                new NetworkRepository.DiscoveredDeviceInput(
                        "aa:bb:cc:11:22:33", "192.168.1.40", "laptop", null, null, false, false, false),
                java.time.Instant.parse("2026-12-25T10:00:00Z")
        );
        var second = repository.upsertDiscoveredDevice(
                new NetworkRepository.DiscoveredDeviceInput(
                        "AA-BB-CC-11-22-33", "192.168.1.88", "laptop", null, null, false, false, false),
                java.time.Instant.parse("2026-12-25T14:00:00Z")
        );

        assertThat(second.id()).isEqualTo(first.id());
        assertThat(second.currentIp()).isEqualTo("192.168.1.88");
        assertThat(repository.findIpHistoryForDevice(first.id()))
                .extracting(IpHistoryEntry::ipAddress)
                .containsExactlyInAnyOrder("192.168.1.40", "192.168.1.88");
    }

    @Test
    void verifiesExactAndCaseInsensitiveUrlsAcrossAllWebAndRestEndpoints() throws Exception {
        mockMvc.perform(post("/api/scans/passive")).andExpect(status().isOk());
        mockMvc.perform(post("/API/SCANS/PASSIVE")).andExpect(status().isOk());

        long deviceId = repository.findAllDevices().getFirst().id();

        mockMvc.perform(get("/")).andExpect(status().isOk()).andExpect(content().string(containsString("NetworkExplorer")));
        mockMvc.perform(get("/dashboard")).andExpect(status().isOk());
        mockMvc.perform(get("/DaShBoArD")).andExpect(status().isOk());
        mockMvc.perform(get("/devices/" + deviceId)).andExpect(status().isOk());
        mockMvc.perform(get("/DeViCeS/" + deviceId)).andExpect(status().isOk());

        mockMvc.perform(post("/ScAnS/PaSsIvE")).andExpect(status().is3xxRedirection());
        mockMvc.perform(post("/scans/safe-audit")).andExpect(status().is3xxRedirection());
        mockMvc.perform(post("/DeViCeS/" + deviceId + "/BaSeLiNe")).andExpect(status().is3xxRedirection());
        mockMvc.perform(post("/devices/" + deviceId + "/audit")).andExpect(status().is3xxRedirection());
        mockMvc.perform(post("/DeViCeS/" + deviceId + "/GoVeRnAnCe")
                        .param("displayName", "Audited Host")
                        .param("trustState", "TRUSTED")
                        .param("scanProfile", "SAFE_GENTLE")
                        .param("fragile", "false")
                        .param("nucleiOptIn", "false")
                        .param("notes", "Verified"))
                .andExpect(status().is3xxRedirection());

        mockMvc.perform(get("/api/summary")).andExpect(status().isOk()).andExpect(jsonPath("$.posture.score").isNumber());
        mockMvc.perform(get("/API/SuMmArY")).andExpect(status().isOk()).andExpect(jsonPath("$.posture.score").isNumber());

        mockMvc.perform(get("/api/devices")).andExpect(status().isOk());
        mockMvc.perform(get("/Api/DeViCeS")).andExpect(status().isOk());

        mockMvc.perform(get("/api/devices/" + deviceId)).andExpect(status().isOk());
        mockMvc.perform(get("/API/DEVICES/" + deviceId)).andExpect(status().isOk());

        mockMvc.perform(get("/api/tools")).andExpect(status().isOk());
        mockMvc.perform(get("/aPi/ToOlS")).andExpect(status().isOk());

        DeviceRecord router = repository.findAllDevices().stream()
                .filter(d -> !d.localHost())
                .findFirst().orElseThrow();
        List<SecurityFinding> findings = repository.findAllFindings();
        assertThat(findings).isNotEmpty();
        long findingId = findings.getFirst().id();

        mockMvc.perform(post("/api/findings/" + findingId + "/status")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"ACKNOWLEDGED\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACKNOWLEDGED"));

        mockMvc.perform(post("/API/FINDINGS/" + findingId + "/STATUS")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"OPEN\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("OPEN"));

        mockMvc.perform(post("/FiNdInGs/" + findingId + "/StAtUs")
                        .param("status", "ACKNOWLEDGED")
                        .param("returnTo", "/devices/" + router.id()))
                .andExpect(status().is3xxRedirection());
    }

    @Test
    void rendersTabbedDashboardViewAndPreservesSelectedTabCaseInsensitively() throws Exception {
        mockMvc.perform(get("/dashboard"))
                .andExpect(status().isOk())
                .andExpect(model().attribute("activeTab", "findings"))
                .andExpect(content().string(containsString("role=\"tablist\"")))
                .andExpect(content().string(containsString("id=\"tab-panel-findings\"")))
                .andExpect(content().string(containsString("id=\"tab-panel-devices\"")))
                .andExpect(content().string(containsString("id=\"tab-panel-egress\"")))
                .andExpect(content().string(containsString("id=\"tab-panel-logs\"")))
                .andExpect(content().string(containsString("id=\"tab-panel-tools\"")));

        String egressHtml = mockMvc.perform(get("/DaShBoArD").param("tab", "EGRESS"))
                .andExpect(status().isOk())
                .andExpect(model().attribute("activeTab", "egress"))
                .andReturn().getResponse().getContentAsString();
        assertThat(egressHtml).containsPattern("id=\"tab-panel-egress\"\\s+class=\"tab-panel\\s+active\"");
        assertThat(egressHtml).doesNotContainPattern("id=\"tab-panel-findings\"\\s+class=\"tab-panel\\s+active\"");

        String logsHtml = mockMvc.perform(get("/DaShBoArD").param("tab", "LOGS"))
                .andExpect(status().isOk())
                .andExpect(model().attribute("activeTab", "logs"))
                .andReturn().getResponse().getContentAsString();
        assertThat(logsHtml).containsPattern("id=\"tab-panel-logs\"\\s+class=\"tab-panel\\s+active\"");
        assertThat(logsHtml).doesNotContainPattern("id=\"tab-panel-tools\"\\s+class=\"tab-panel\\s+active\"");

        String toolsHtml = mockMvc.perform(get("/dashboard").param("tab", "tools"))
                .andExpect(status().isOk())
                .andExpect(model().attribute("activeTab", "tools"))
                .andReturn().getResponse().getContentAsString();
        assertThat(toolsHtml).containsPattern("id=\"tab-panel-tools\"\\s+class=\"tab-panel\\s+active\"");
        assertThat(toolsHtml).doesNotContainPattern("id=\"tab-panel-logs\"\\s+class=\"tab-panel\\s+active\"");

        // Verify numeric ID column (#<id>) renders as Column 1 in both Findings and Device Inventory tables
        mockMvc.perform(post("/api/scans/safe-audit")).andExpect(status().isOk());
        DeviceRecord router = repository.findAllDevices().stream()
                .filter(d -> "192.168.1.1".equals(d.currentIp()))
                .findFirst().orElseThrow();
        SecurityFinding finding = repository.findAllFindings().stream()
                .filter(f -> router.id() == (f.deviceId() != null ? f.deviceId() : -1L))
                .findFirst().orElseThrow();

        mockMvc.perform(get("/DaShBoArD"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("<th>ID</th>")))
                .andExpect(content().string(containsString("<td><code>#" + router.id() + "</code></td>")))
                .andExpect(content().string(containsString("<td><code>#" + finding.id() + "</code></td>")));

        mockMvc.perform(get("/DeViCeS/" + router.id()))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("<code>#" + router.id() + "</code>")))
                .andExpect(content().string(containsString("<td><code>#" + finding.id() + "</code></td>")));
    }

    @Test
    void syncsLinksysRouterDevicesViaLinuxKeyringAndVerifiesCaseInsensitiveRouterEndpoints() throws Exception {
        java.util.concurrent.atomic.AtomicReference<String> keyringSecret = new java.util.concurrent.atomic.AtomicReference<>();
        when(keyringStore.hasRouterPassword("192.168.1.1")).thenAnswer(inv -> keyringSecret.get() != null);
        when(keyringStore.retrieveRouterPassword("192.168.1.1")).thenAnswer(inv -> Optional.ofNullable(keyringSecret.get()));
        org.mockito.Mockito.doAnswer(inv -> {
            keyringSecret.set(inv.getArgument(1));
            return null;
        }).when(keyringStore).storeRouterPassword(org.mockito.ArgumentMatchers.eq("192.168.1.1"), any());
        org.mockito.Mockito.doAnswer(inv -> {
            keyringSecret.set(null);
            return null;
        }).when(keyringStore).deleteRouterPassword("192.168.1.1");

        when(jnapTransport.postAction(org.mockito.ArgumentMatchers.eq("192.168.1.1"), any(), any(), any()))
                .thenAnswer(inv -> {
                    String action = inv.getArgument(1);
                    String auth = inv.getArgument(2);
                    if (LinksysJnapService.ACTION_GET_DEVICE_INFO.equals(action)) {
                        return """
                                {"result":"OK","output":{"manufacturer":"Linksys","modelNumber":"MX56CF","description":"Linksys Velop 6SP","firmwareVersion":"1.0.2.216802"}}
                                """;
                    }
                    String expectedAuth = "Basic " + java.util.Base64.getEncoder()
                            .encodeToString("admin:good-router-pwd".getBytes(java.nio.charset.StandardCharsets.UTF_8));
                    if (!expectedAuth.equals(auth)) {
                        return "{\"result\":\"_ErrorUnauthorized\"}";
                    }
                    if (LinksysJnapService.ACTION_GET_DEVICES_3.equals(action)) {
                        return """
                                {
                                  "result": "OK",
                                  "output": {
                                    "devices": [
                                      {
                                        "deviceID": "master-1",
                                        "nodeType": "Master",
                                        "friendlyName": "Main Velop",
                                        "model": {"manufacturer": "Linksys", "deviceType": "Infrastructure"},
                                        "knownInterfaces": [{"macAddress": "80:69:1a:10:20:30", "interfaceType": "Wired"}],
                                        "connections": [{"macAddress": "80:69:1a:10:20:30", "ipAddress": "192.168.1.1"}]
                                      },
                                      {
                                        "deviceID": "dev-34",
                                        "friendlyName": "Network Device",
                                        "properties": [{"name": "userDeviceName", "value": "Kitchen Smart Speaker"}],
                                        "model": {"manufacturer": "Sonos", "deviceType": "Media"},
                                        "knownInterfaces": [{"macAddress": "54:2a:1b:aa:bb:cc", "interfaceType": "Wireless", "band": "5GHz"}],
                                        "connections": [{"macAddress": "54:2a:1b:aa:bb:cc", "ipAddress": "192.168.1.140", "parentDeviceID": "master-1"}]
                                      }
                                    ]
                                  }
                                }
                                """;
                    }
                    if (LinksysJnapService.ACTION_GET_UPNP.equals(action)) {
                        return "{\"result\":\"OK\",\"output\":{\"isUPnPEnabled\":true,\"canUsersConfigure\":true}}";
                    }
                    return "{\"result\":\"OK\",\"output\":{\"rules\":[]}}";
                });

        // 1. Check status (exact & mixed-case URLs)
        mockMvc.perform(get("/api/router/status"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.keyringAvailable").value(true))
                .andExpect(jsonPath("$.passwordStoredInKeyring").value(false));
        mockMvc.perform(get("/API/RoUtEr/StAtUs"))
                .andExpect(status().isOk());

        // 2. Wrong password returns 401 Unauthorized
        mockMvc.perform(post("/api/router/sync")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"routerIp\":\"192.168.1.1\",\"password\":\"wrong\",\"saveToKeyring\":false}"))
                .andExpect(status().isUnauthorized());

        // 3. Valid sync saving password to Linux Keyring (mixed-case URL)
        mockMvc.perform(post("/Api/Router/Sync")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"routerIp\":\"192.168.1.1\",\"password\":\"good-router-pwd\",\"saveToKeyring\":true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("COMPLETED"));

        assertThat(keyringSecret.get()).isEqualTo("good-router-pwd");

        // Verify synced device received its Linksys human-readable name & connection details
        DeviceRecord speaker = repository.findAllDevices().stream()
                .filter(d -> "192.168.1.140".equals(d.currentIp()))
                .findFirst().orElseThrow();
        assertThat(speaker.effectiveName()).isEqualTo("Kitchen Smart Speaker");
        assertThat(speaker.routerName()).isEqualTo("Kitchen Smart Speaker");
        assertThat(speaker.connectionInfo()).isEqualTo("Wireless 5GHz (via Main Velop)");

        // Verify UPnP enabled finding was raised on router
        mockMvc.perform(get("/api/findings"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[*].ruleId", hasItem("ROUTER_UPNP_ENABLED")));

        // 4. Subsequent sync WITHOUT password uses stored Linux Keyring secret (exact & HTML mixed-case)
        mockMvc.perform(post("/api/router/sync")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"routerIp\":\"192.168.1.1\",\"saveToKeyring\":false}"))
                .andExpect(status().isOk());
        mockMvc.perform(post("/RoUtEr/SyNc").param("routerIp", "192.168.1.1"))
                .andExpect(status().is3xxRedirection());
        mockMvc.perform(get("/DaShBoArD").param("tab", "ROUTER"))
                .andExpect(status().isOk())
                .andExpect(model().attribute("activeTab", "router"));

        // 5. Delete password from Linux Keyring (exact & mixed-case REST + HTML)
        mockMvc.perform(delete("/API/ROUTER/KEYRING").param("routerIp", "192.168.1.1"))
                .andExpect(status().isNoContent());
        assertThat(keyringSecret.get()).isNull();

        mockMvc.perform(post("/RoUtEr/KeYrInG/DeLeTe").param("routerIp", "192.168.1.1"))
                .andExpect(status().is3xxRedirection());
    }

    @Test
    void supportsAcknowledgementCommentsAndHidesAcknowledgedFindingsByDefault() throws Exception {
        mockMvc.perform(post("/api/scans/safe-audit")).andExpect(status().isOk());

        List<SecurityFinding> initialOpen = repository.findFindingsByStatus(FindingStatus.OPEN);
        assertThat(initialOpen).hasSizeGreaterThanOrEqualTo(2);
        SecurityFinding target = initialOpen.getFirst();

        // 1. Acknowledge with comment via mixed-case REST endpoint
        mockMvc.perform(post("/API/FINDINGS/" + target.id() + "/STATUS")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "status": "ACKNOWLEDGED",
                                  "comment": "Reviewed: behind NAT with zero WAN port forwards"
                                }
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ACKNOWLEDGED"))
                .andExpect(jsonPath("$.ackComment").value("Reviewed: behind NAT with zero WAN port forwards"))
                .andExpect(jsonPath("$.acknowledgedAt").isNotEmpty());

        // 2. Verify comment persists across subsequent scan runs
        mockMvc.perform(post("/api/scans/passive")).andExpect(status().isOk());
        SecurityFinding persisted = repository.findAllFindings().stream()
                .filter(f -> f.id() == target.id())
                .findFirst().orElseThrow();
        assertThat(persisted.status()).isEqualTo(FindingStatus.ACKNOWLEDGED);
        assertThat(persisted.ackComment()).isEqualTo("Reviewed: behind NAT with zero WAN port forwards");

        // 3. Dashboard defaults to showAcknowledged = false (acknowledged row rendered with display:none)
        String defaultHtml = mockMvc.perform(get("/dashboard"))
                .andExpect(status().isOk())
                .andExpect(model().attribute("showAcknowledged", false))
                .andExpect(model().attribute("acknowledgedFindingsCount", 1L))
                .andReturn().getResponse().getContentAsString();
        assertThat(defaultHtml).contains("id=\"toggle-show-acknowledged\"");
        assertThat(defaultHtml).contains("<tr style=\"display:none;\" class=\"finding-acknowledged\">");

        // 4. Enabling showAck=true on mixed-case URL checks the checkbox and un-hides acknowledged rows + comment
        String shownHtml = mockMvc.perform(get("/DaShBoArD").param("showAck", "true"))
                .andExpect(status().isOk())
                .andExpect(model().attribute("showAcknowledged", true))
                .andReturn().getResponse().getContentAsString();
        assertThat(shownHtml).contains("Reviewed: behind NAT with zero WAN port forwards");
        assertThat(shownHtml).doesNotContain("style=\"display:none;\"");

        // 5. HTML form POST also supports comments and reopening
        SecurityFinding second = repository.findFindingsByStatus(FindingStatus.OPEN).getFirst();
        mockMvc.perform(post("/FiNdInGs/" + second.id() + "/StAtUs")
                        .param("status", "ACKNOWLEDGED")
                        .param("comment", "Expected household device")
                        .param("showAck", "true"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/dashboard?tab=findings&showAck=true"));

        SecurityFinding secondSaved = repository.findAllFindings().stream()
                .filter(f -> f.id() == second.id())
                .findFirst().orElseThrow();
        assertThat(secondSaved.ackComment()).isEqualTo("Expected household device");
    }

    @Test
    void passiveScanAutoEnrichesFromLinksysKeyringClearsReassignedDhcpIpsAndRejectsIpv6UuidGhosts() throws Exception {
        // Pre-seed an older MAC that previously held 192.168.1.55, plus an IP-only egress placeholder for 192.168.1.90
        DeviceRecord olderHolder = repository.upsertDiscoveredDevice(
                new NetworkRepository.DiscoveredDeviceInput(
                        "aa:bb:cc:00:00:01", "192.168.1.55", "old-laptop", null, null, false, false, false),
                java.time.Instant.parse("2026-12-25T09:00:00Z")
        );
        repository.recordEgressBatch(List.of(
                new NetworkRepository.EgressObservationInput("192.168.1.90", "updates.example.com", "A", "ALLOWED", "PIHOLE", null, 3)
        ), java.time.Instant.parse("2026-12-25T10:00:00Z"));
        assertThat(repository.findByDeviceKey("IP:192.168.1.90")).isPresent();

        // Configure Linux Keyring with stored Linksys router password so Passive Discovery auto-enriches
        when(keyringStore.hasRouterPassword("192.168.1.1")).thenReturn(true);
        when(keyringStore.retrieveRouterPassword("192.168.1.1")).thenReturn(Optional.of("stored-secret"));
        when(jnapTransport.postAction(org.mockito.ArgumentMatchers.eq("192.168.1.1"), any(), any(), any()))
                .thenAnswer(inv -> {
                    String action = inv.getArgument(1);
                    if (LinksysJnapService.ACTION_GET_DEVICE_INFO.equals(action)) {
                        return "{\"result\":\"OK\",\"output\":{\"manufacturer\":\"Linksys\",\"modelNumber\":\"Velop\"}}";
                    }
                    if (LinksysJnapService.ACTION_GET_DEVICES_3.equals(action)) {
                        return """
                                {
                                  "result": "OK",
                                  "output": {
                                    "devices": [
                                      {
                                        "deviceID": "node-main",
                                        "nodeType": "Master",
                                        "friendlyName": "MainRouter",
                                        "knownInterfaces": [{"macAddress": "80:69:1a:10:20:30", "interfaceType": "Wired"}],
                                        "connections": [{"macAddress": "80:69:1a:10:20:30", "ipAddress": "192.168.1.1"}]
                                      },
                                      {
                                        "deviceID": "pc-new",
                                        "friendlyName": "GamingPC",
                                        "model": {"deviceType": "Computer"},
                                        "unit": {"operatingSystem": "Windows 10"},
                                        "knownInterfaces": [{"macAddress": "9c:c7:d3:10:20:30", "interfaceType": "Wireless", "band": "5GHz"}],
                                        "connections": [{"macAddress": "9c:c7:d3:10:20:30", "ipAddress": "192.168.1.55", "parentDeviceID": "node-main"}]
                                      },
                                      {
                                        "deviceID": "iot-90",
                                        "friendlyName": "Studio3DPrinter",
                                        "knownInterfaces": [{"macAddress": "a0:85:e3:10:20:30", "interfaceType": "Wireless", "band": "2.4GHz"}],
                                        "connections": [{"macAddress": "a0:85:e3:10:20:30", "ipAddress": "192.168.1.90", "parentDeviceID": "node-main"}]
                                      },
                                      {
                                        "deviceID": "ee3ed877-83e0-4f17-8d88-81163f4ac6a7",
                                        "friendlyName": "ee3ed877-83e0-4f17-8d88-81163f4ac6a7",
                                        "model": {"deviceType": "Phone", "manufacturer": "Apple Inc."},
                                        "knownInterfaces": [{"macAddress": "1e:98:f5:aa:bb:cc", "interfaceType": "Unknown"}],
                                        "connections": [{"macAddress": "1e:98:f5:aa:bb:cc", "ipv6Address": "2001:db8::99"}]
                                      }
                                    ]
                                  }
                                }
                                """;
                    }
                    return "{\"result\":\"OK\",\"output\":{\"rules\":[]}}";
                });

        // Run Passive Discovery via both exact and mixed-case URLs — WITHOUT manually calling /api/router/sync!
        mockMvc.perform(post("/API/SCANS/PASSIVE")).andExpect(status().isOk());
        mockMvc.perform(post("/api/scans/passive")).andExpect(status().isOk());

        // 1. Newly powered-on 192.168.1.55 immediately received Linksys friendly name + AzureWave OUI vendor
        DeviceRecord gamingPc = repository.findByDeviceKey("9C:C7:D3:10:20:30").orElseThrow();
        assertThat(gamingPc.effectiveName()).isEqualTo("GamingPC");
        assertThat(gamingPc.vendor()).isEqualTo("AzureWave Technology Inc.");
        assertThat(gamingPc.connectionInfo()).isEqualTo("Wireless 5GHz (via MainRouter)");
        assertThat(gamingPc.deviceTypeHint()).isEqualTo("Computer / Windows 10");

        // 2. Previous DHCP holder of 192.168.1.55 had its stale current_ip cleared while preserving IP history
        DeviceRecord refreshedOlder = repository.findById(olderHolder.id()).orElseThrow();
        assertThat(refreshedOlder.currentIp()).isNull();
        assertThat(refreshedOlder.online()).isFalse();
        assertThat(repository.findIpHistoryForDevice(olderHolder.id()))
                .extracting(IpHistoryEntry::ipAddress).contains("192.168.1.55");

        // 3. Earlier IP:192.168.1.90 egress placeholder merged cleanly into MAC-backed Studio3DPrinter
        assertThat(repository.findByDeviceKey("IP:192.168.1.90")).isEmpty();
        DeviceRecord printer3d = repository.findByDeviceKey("A0:85:E3:10:20:30").orElseThrow();
        assertThat(printer3d.effectiveName()).isEqualTo("Studio3DPrinter");
        assertThat(printer3d.vendor()).isEqualTo("Espressif Inc.");
        assertThat(repository.findEgressDomainsForDevice(printer3d.id(), 10))
                .extracting(DeviceEgressDomainRecord::domain).containsExactly("updates.example.com");

        // 4. Stale IPv6-only UUID router entry did NOT fabricate a ghost ONLINE device
        assertThat(repository.findByDeviceKey("1E:98:F5:AA:BB:CC")).isEmpty();

        // 5. Generated finding uses the enriched human-readable name ("GamingPC"), never the bare IP!
        assertThat(repository.findFindingsByStatus(FindingStatus.OPEN))
                .extracting(SecurityFinding::title)
                .contains("Unclassified device on network: GamingPC")
                .doesNotContain("Unclassified device on network: 192.168.1.55");
    }
}

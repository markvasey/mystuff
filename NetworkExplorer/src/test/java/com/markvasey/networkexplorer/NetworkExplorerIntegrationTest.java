package com.markvasey.networkexplorer;

import com.markvasey.networkexplorer.model.*;
import com.markvasey.networkexplorer.repository.NetworkRepository;
import com.markvasey.networkexplorer.service.CommandRunner;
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

    private final List<List<String>> executedCommands = new ArrayList<>();
    private String routerNmapXml;
    private String nucleiJsonlOutput;

    @BeforeEach
    void setUp() {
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
    }
}

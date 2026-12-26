package com.markvasey.networkexplorer.service;

import com.markvasey.networkexplorer.model.*;
import com.markvasey.networkexplorer.repository.NetworkRepository;
import com.markvasey.networkexplorer.repository.NetworkRepository.DiscoveredDeviceInput;
import com.markvasey.networkexplorer.repository.NetworkRepository.FindingInput;
import com.markvasey.networkexplorer.service.LinksysJnapParsers.JnapDeviceEntry;
import com.markvasey.networkexplorer.service.LinksysJnapParsers.JnapRouterInfo;
import com.markvasey.networkexplorer.service.LinksysJnapParsers.JnapUpnpInfo;
import org.springframework.stereotype.Service;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.stream.Collectors;

/**
 * Read-only Linksys Smart Wi-Fi / Velop JNAP client.
 * Retrieves the router admin password from the Linux Keyring (or one-time request input),
 * connects over HTTPS (falling back to local HTTP only if 443 is unavailable) strictly to
 * RFC1918 private LAN router IPs, and syncs MAC-to-IP-to-FriendlyName mappings + UPnP/port-forward posture.
 */
@Service
public class LinksysJnapService {

    public static final String ACTION_GET_DEVICE_INFO = "http://linksys.com/jnap/core/GetDeviceInfo";
    public static final String ACTION_GET_DEVICES_3 = "http://linksys.com/jnap/devicelist/GetDevices3";
    public static final String ACTION_GET_DEVICES_1 = "http://linksys.com/jnap/devicelist/GetDevices";
    public static final String ACTION_GET_UPNP = "http://linksys.com/jnap/routerupnp/GetUPnPSettings";
    public static final String ACTION_GET_SINGLE_FORWARDS = "http://linksys.com/jnap/firewall/GetSinglePortForwardingRules";
    public static final String ACTION_GET_RANGE_FORWARDS = "http://linksys.com/jnap/firewall/GetPortRangeForwardingRules";

    @FunctionalInterface
    public interface JnapTransport {
        String postAction(String routerIp, String actionUri, String basicAuthHeader, String jsonBody)
                throws IOException, InterruptedException;
    }

    private final NetworkRepository repository;
    private final KeyringCredentialStore keyringStore;
    private final ScanSafetyPolicy safetyPolicy;
    private final SecurityAuditRulesEngine rulesEngine;
    private final JnapTransport transport;

    public LinksysJnapService(
            NetworkRepository repository,
            KeyringCredentialStore keyringStore,
            ScanSafetyPolicy safetyPolicy,
            SecurityAuditRulesEngine rulesEngine,
            JnapTransport transport
    ) {
        this.repository = repository;
        this.keyringStore = keyringStore;
        this.safetyPolicy = safetyPolicy;
        this.rulesEngine = rulesEngine;
        this.transport = transport;
    }

    @org.springframework.stereotype.Component
    public static class DefaultLanJnapTransport implements JnapTransport {
        private final JnapTransport delegate = buildDefaultLanTlsTransport();

        @Override
        public String postAction(String routerIp, String actionUri, String basicAuthHeader, String jsonBody)
                throws IOException, InterruptedException {
            return delegate.postAction(routerIp, actionUri, basicAuthHeader, jsonBody);
        }
    }

    /**
     * Automatically enriches discovered LAN devices from Linksys JNAP during Passive Discovery
     * or Safe Gentle Audit whenever a router password is already stored in the Linux Keyring.
     * Never throws—if unconfigured or unreachable, local discovery continues seamlessly.
     */
    public synchronized Set<Long> autoEnrichDuringDiscoveryIfConfigured(Instant now) {
        try {
            String routerIp = repository.findLatestRouterAuditState()
                    .map(RouterAuditState::routerIp)
                    .orElse("192.168.1.1");
            if (!ScanSafetyPolicy.isPrivateLanIpv4(routerIp)
                    || !keyringStore.isAvailable()
                    || !keyringStore.hasRouterPassword(routerIp)) {
                return Set.of();
            }
            Optional<String> storedPwd = keyringStore.retrieveRouterPassword(routerIp);
            if (storedPwd.isEmpty() || storedPwd.get().isEmpty()) {
                return Set.of();
            }
            String authHeader = "Basic " + Base64.getEncoder()
                    .encodeToString(("admin:" + storedPwd.get()).getBytes(StandardCharsets.UTF_8));
            RouterPullOutcome outcome = pullAndPersistRouterState(routerIp, authHeader, now);
            return outcome.activeDeviceIds();
        } catch (Exception ignored) {
            return Set.of();
        }
    }

    public synchronized ScanRunRecord syncFromRouter(
            String rawRouterIp,
            String providedPassword,
            boolean saveToKeyring
    ) {
        String routerIp = (rawRouterIp == null || rawRouterIp.isBlank()) ? "192.168.1.1" : rawRouterIp.trim();
        if (!ScanSafetyPolicy.isPrivateLanIpv4(routerIp)) {
            throw new IllegalArgumentException("Router IP must be a valid private LAN IPv4 address");
        }

        String password = (providedPassword != null && !providedPassword.isEmpty())
                ? providedPassword
                : keyringStore.retrieveRouterPassword(routerIp)
                        .orElseThrow(() -> new IllegalStateException(
                                "No router password stored in Linux Keyring for " + routerIp
                                        + ". Enter your Linksys admin password to sync."));

        if (saveToKeyring && providedPassword != null && !providedPassword.isEmpty()) {
            keyringStore.storeRouterPassword(routerIp, providedPassword);
        }

        String authHeader = "Basic " + Base64.getEncoder()
                .encodeToString(("admin:" + password).getBytes(StandardCharsets.UTF_8));

        Instant started = Instant.now();
        long runId = repository.startScanRun("LINKSYS_JNAP_SYNC", "READ_ONLY_ROUTER_API", started);
        try {
            RouterPullOutcome outcome = pullAndPersistRouterState(routerIp, authHeader, Instant.now());
            repository.backfillMissingVendors(safetyPolicy::lookupVendorHint);
            int openFindings = evaluateAndSyncFindings(Instant.now());
            String runSummary = outcome.modelName() + " (" + routerIp + "): synced " + outcome.activeSynced()
                    + " active device(s) & human-readable names"
                    + (Boolean.TRUE.equals(outcome.upnpEnabled()) ? " [UPnP enabled]" : "")
                    + (!outcome.enabledForwards().isEmpty()
                            ? " [" + outcome.enabledForwards().size() + " WAN port-forward(s)]"
                            : "") + ".";
            repository.completeScanRun(runId, "COMPLETED", outcome.activeSynced(), openFindings, runSummary, Instant.now());
            return repository.findRecentScanRuns(1).getFirst();
        } catch (SecurityException e) {
            repository.completeScanRun(runId, "FAILED", 0, 0, e.getMessage(), Instant.now());
            throw e;
        } catch (Exception e) {
            String msg = "Linksys JNAP sync failed: " + e.getMessage();
            repository.completeScanRun(runId, "FAILED", 0, 0, msg, Instant.now());
            throw new IllegalStateException(msg, e);
        }
    }

    private RouterPullOutcome pullAndPersistRouterState(String routerIp, String authHeader, Instant now)
            throws IOException, InterruptedException {
        String infoJson = transport.postAction(routerIp, ACTION_GET_DEVICE_INFO, null, "{}");
        Optional<JnapRouterInfo> routerInfo = LinksysJnapParsers.parseDeviceInfo(infoJson);

        String devicesJson = transport.postAction(routerIp, ACTION_GET_DEVICES_3, authHeader, "{}");
        if (devicesJson != null && devicesJson.contains("_ErrorUnknownAction")) {
            devicesJson = transport.postAction(routerIp, ACTION_GET_DEVICES_1, authHeader, "{}");
        }
        List<JnapDeviceEntry> entries = LinksysJnapParsers.parseGetDevices(devicesJson);

        Set<Long> activeDeviceIds = new LinkedHashSet<>();
        int activeSynced = 0;
        int historicalEnriched = 0;

        for (JnapDeviceEntry entry : entries) {
            String effectiveVendor = entry.vendor() != null
                    ? entry.vendor()
                    : safetyPolicy.lookupVendorHint(entry.macAddress());

            if (entry.activeConnected() && (entry.macAddress() != null || entry.ipAddress() != null)) {
                boolean fragileHint = safetyPolicy.isFragileDeviceHint(
                        effectiveVendor, entry.hostname(), entry.routerFriendlyName(), List.of());
                boolean randMac = safetyPolicy.isRandomizedMac(entry.macAddress());

                // Check if this IP matches our local workstation so we enrich it rather than duplicating it
                boolean isLocalWorkstation = false;
                if (entry.ipAddress() != null) {
                    Optional<DeviceRecord> local = repository.findByDeviceKey("LOCAL:WORKSTATION");
                    if (local.isPresent() && entry.ipAddress().equals(local.get().currentIp())) {
                        isLocalWorkstation = true;
                    }
                }

                DeviceRecord saved = repository.upsertDiscoveredDevice(
                        new DiscoveredDeviceInput(
                                entry.macAddress(),
                                entry.ipAddress(),
                                entry.hostname(),
                                null,
                                entry.routerFriendlyName(),
                                effectiveVendor,
                                entry.connectionInfo(),
                                entry.deviceTypeHint(),
                                isLocalWorkstation,
                                fragileHint,
                                randMac
                        ),
                        now
                );
                activeDeviceIds.add(saved.id());
                activeSynced++;
            } else if (!entry.activeConnected() && entry.macAddress() != null) {
                if (repository.enrichExistingOfflineDeviceFromRouter(
                        entry.macAddress(),
                        entry.routerFriendlyName(),
                        entry.hostname(),
                        effectiveVendor,
                        entry.deviceTypeHint()
                )) {
                    historicalEnriched++;
                }
            }
        }

        Boolean upnpEnabled = null;
        Boolean upnpUserConfig = null;
        try {
            String upnpJson = transport.postAction(routerIp, ACTION_GET_UPNP, authHeader, "{}");
            Optional<JnapUpnpInfo> upnp = LinksysJnapParsers.parseUpnpSettings(upnpJson);
            if (upnp.isPresent()) {
                upnpEnabled = upnp.get().upnpEnabled();
                upnpUserConfig = upnp.get().allowUsersConfigure();
            }
        } catch (Exception ignored) {
        }

        List<String> enabledForwards = List.of();
        try {
            String singleJson = transport.postAction(routerIp, ACTION_GET_SINGLE_FORWARDS, authHeader, "{}");
            String rangeJson = transport.postAction(routerIp, ACTION_GET_RANGE_FORWARDS, authHeader, "{}");
            enabledForwards = LinksysJnapParsers.parseEnabledPortForwards(singleJson, rangeJson);
        } catch (Exception ignored) {
        }

        String forwardsSummary = enabledForwards.isEmpty() ? null : String.join("; ", enabledForwards);
        String modelName = routerInfo.map(JnapRouterInfo::modelSummary).orElse("Linksys Router");
        String fwVersion = routerInfo.map(JnapRouterInfo::firmwareVersion).orElse(null);

        String statusMsg = "OK — Synced " + activeSynced + " active device(s)"
                + (historicalEnriched > 0 ? " + enriched " + historicalEnriched + " offline record(s)" : "");
        repository.saveRouterAuditState(new RouterAuditState(
                routerIp, modelName, fwVersion, upnpEnabled, upnpUserConfig,
                forwardsSummary, activeSynced, now.toString(), statusMsg
        ));

        return new RouterPullOutcome(activeDeviceIds, activeSynced, modelName, upnpEnabled, enabledForwards);
    }

    private int evaluateAndSyncFindings(Instant now) {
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

    private record RouterPullOutcome(
            Set<Long> activeDeviceIds,
            int activeSynced,
            String modelName,
            Boolean upnpEnabled,
            List<String> enabledForwards
    ) {
    }

    private static JnapTransport buildDefaultLanTlsTransport() {
        HttpClient client;
        try {
            TrustManager[] localRouterTrust = new TrustManager[]{
                    new X509TrustManager() {
                        @Override
                        public void checkClientTrusted(X509Certificate[] chain, String authType) {
                        }

                        @Override
                        public void checkServerTrusted(X509Certificate[] chain, String authType) {
                            // Used exclusively for validated RFC1918 private LAN router IPs with self-signed certs
                        }

                        @Override
                        public X509Certificate[] getAcceptedIssuers() {
                            return new X509Certificate[0];
                        }
                    }
            };
            SSLContext sslContext = SSLContext.getInstance("TLS");
            sslContext.init(null, localRouterTrust, new SecureRandom());
            SSLParameters sslParams = new SSLParameters();
            sslParams.setEndpointIdentificationAlgorithm("");
            client = HttpClient.newBuilder()
                    .sslContext(sslContext)
                    .sslParameters(sslParams)
                    .connectTimeout(Duration.ofSeconds(5))
                    .build();
        } catch (Exception e) {
            throw new IllegalStateException("Failed to initialize local router HTTPS client", e);
        }

        return (routerIp, actionUri, basicAuthHeader, jsonBody) -> {
            if (!ScanSafetyPolicy.isPrivateLanIpv4(routerIp)) {
                throw new IllegalArgumentException("Refusing JNAP connection to non-private IP: " + routerIp);
            }
            // Prefer encrypted HTTPS on port 443; fall back to HTTP only if HTTPS fails to connect
            try {
                return sendSingleJnapPost(client, "https://" + routerIp + "/JNAP/", actionUri, basicAuthHeader, jsonBody);
            } catch (IOException httpsErr) {
                return sendSingleJnapPost(client, "http://" + routerIp + "/JNAP/", actionUri, basicAuthHeader, jsonBody);
            }
        };
    }

    private static String sendSingleJnapPost(
            HttpClient client,
            String url,
            String actionUri,
            String basicAuthHeader,
            String jsonBody
    ) throws IOException, InterruptedException {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json; charset=UTF-8")
                .header("Accept", "application/json")
                .header("X-JNAP-Action", actionUri)
                .POST(HttpRequest.BodyPublishers.ofString(jsonBody != null ? jsonBody : "{}"));
        if (basicAuthHeader != null && !basicAuthHeader.isBlank()) {
            builder.header("X-JNAP-Authorization", basicAuthHeader);
        }
        HttpResponse<String> resp = client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() >= 400) {
            throw new IOException("JNAP endpoint " + url + " returned HTTP " + resp.statusCode());
        }
        return resp.body();
    }
}

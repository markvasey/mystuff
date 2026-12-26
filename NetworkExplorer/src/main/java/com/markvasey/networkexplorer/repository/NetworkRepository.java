package com.markvasey.networkexplorer.repository;

import com.markvasey.networkexplorer.model.*;
import com.markvasey.networkexplorer.service.LinksysJnapParsers;
import com.markvasey.networkexplorer.service.ScanSafetyPolicy;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.*;

@Repository
public class NetworkRepository {

    public record DiscoveredDeviceInput(
            String macAddress,
            String ipAddress,
            String hostname,
            String mdnsName,
            String routerName,
            String vendor,
            String connectionInfo,
            String deviceTypeHint,
            boolean localHost,
            boolean fragileHint,
            boolean randomizedMac
    ) {
        public DiscoveredDeviceInput(
                String macAddress,
                String ipAddress,
                String hostname,
                String mdnsName,
                String vendor,
                boolean localHost,
                boolean fragileHint,
                boolean randomizedMac
        ) {
            this(macAddress, ipAddress, hostname, mdnsName, null, vendor, null, null,
                    localHost, fragileHint, randomizedMac);
        }
    }

    public record ObservedServiceInput(
            String source,
            String transport,
            int port,
            String serviceName,
            String detail,
            String bindScope
    ) {
    }

    public record FindingInput(
            Long deviceId,
            String findingKey,
            String category,
            String ruleId,
            FindingSeverity severity,
            String title,
            String description,
            String remediation
    ) {
    }

    public record EgressObservationInput(
            String clientIp,
            String domain,
            String queryType,
            String actionTaken,
            String sourceType,
            String riskTag,
            int count
    ) {
    }

    public record NucleiFindingInput(
            String templateId,
            String name,
            FindingSeverity severity,
            String matchedUrl,
            String description,
            String remediation
    ) {
    }

    private final JdbcClient jdbc;

    public NetworkRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional
    public DeviceRecord upsertDiscoveredDevice(DiscoveredDeviceInput input, Instant now) {
        String nowIso = now.toString();
        String normalizedMac = normalizeMac(input.macAddress());
        String deviceKey = input.localHost()
                ? "LOCAL:WORKSTATION"
                : (normalizedMac != null
                        ? normalizedMac
                        : "IP:" + Objects.requireNonNull(input.ipAddress(), "Either MAC or IP is required"));

        Optional<DeviceRecord> existing = findByDeviceKey(deviceKey);

        // If discovered via mDNS/DNS without MAC, reuse any existing MAC-backed device holding that current IP
        if (existing.isEmpty() && normalizedMac == null && !input.localHost() && input.ipAddress() != null) {
            existing = jdbc.sql("""
                    SELECT * FROM devices
                     WHERE current_ip = :ip AND mac_address IS NOT NULL
                     ORDER BY last_seen_at DESC LIMIT 1
                    """)
                    .param("ip", input.ipAddress().trim())
                    .query(this::mapDevice)
                    .optional();
        }

        // If we now know a MAC address, merge/promote any earlier IP-only placeholder for the same IP
        if (normalizedMac != null && input.ipAddress() != null) {
            Optional<DeviceRecord> ipPlaceholder = findByDeviceKey("IP:" + input.ipAddress().trim());
            if (ipPlaceholder.isPresent()) {
                if (existing.isEmpty()) {
                    jdbc.sql("UPDATE devices SET device_key = :newKey, mac_address = :mac, randomized_mac = :rand WHERE id = :id")
                            .param("newKey", deviceKey)
                            .param("mac", normalizedMac)
                            .param("rand", input.randomizedMac() ? 1 : 0)
                            .param("id", ipPlaceholder.get().id())
                            .update();
                    existing = findById(ipPlaceholder.get().id());
                } else if (ipPlaceholder.get().id() != existing.get().id()) {
                    // Re-parent services, IP history & egress from duplicate IP-only placeholder, then remove placeholder
                    long keepId = existing.get().id();
                    long dropId = ipPlaceholder.get().id();
                    mergeAndDropDuplicateDevice(keepId, dropId);
                    existing = findById(keepId);
                }
            }
        }

        long deviceId;
        if (existing.isEmpty()) {
            TrustState initialTrust = input.localHost() ? TrustState.TRUSTED : TrustState.NEW;
            ScanProfile initialProfile = input.fragileHint() ? ScanProfile.PASSIVE_ONLY : ScanProfile.SAFE_GENTLE;

            KeyHolder keyHolder = new GeneratedKeyHolder();
            jdbc.sql("""
                    INSERT INTO devices (
                        device_key, mac_address, current_ip, hostname, mdns_name, router_name,
                        vendor, connection_info, device_type_hint,
                        trust_state, scan_profile, fragile, nuclei_opt_in, randomized_mac, local_host,
                        online, first_seen_at, last_seen_at
                    ) VALUES (
                        :deviceKey, :mac, :ip, :hostname, :mdnsName, :routerName,
                        :vendor, :connectionInfo, :deviceTypeHint,
                        :trustState, :scanProfile, :fragile, 0, :randomizedMac, :localHost,
                        1, :now, :now
                    )
                    """)
                    .param("deviceKey", deviceKey)
                    .param("mac", normalizedMac)
                    .param("ip", blankToNull(input.ipAddress()))
                    .param("hostname", blankToNull(input.hostname()))
                    .param("mdnsName", blankToNull(input.mdnsName()))
                    .param("routerName", blankToNull(input.routerName()))
                    .param("vendor", blankToNull(input.vendor()))
                    .param("connectionInfo", blankToNull(input.connectionInfo()))
                    .param("deviceTypeHint", blankToNull(input.deviceTypeHint()))
                    .param("trustState", initialTrust.name())
                    .param("scanProfile", initialProfile.name())
                    .param("fragile", input.fragileHint() ? 1 : 0)
                    .param("randomizedMac", input.randomizedMac() ? 1 : 0)
                    .param("localHost", input.localHost() ? 1 : 0)
                    .param("now", nowIso)
                    .update(keyHolder);
            deviceId = Objects.requireNonNull(keyHolder.getKey()).longValue();
        } else {
            DeviceRecord prev = existing.get();
            deviceId = prev.id();
            boolean mergedFragile = prev.fragile() || input.fragileHint();
            ScanProfile safeProfile = prev.scanProfile();
            if (mergedFragile && safeProfile == ScanProfile.STANDARD_AUDIT) {
                safeProfile = ScanProfile.SAFE_GENTLE;
            }
            boolean safeNucleiOptIn = prev.nucleiOptIn() && !mergedFragile && safeProfile == ScanProfile.STANDARD_AUDIT;

            String cleanedInputRouterName = LinksysJnapParsers.isMeaningfulName(input.routerName())
                    ? blankToNull(input.routerName())
                    : null;
            String effectiveRouterName = cleanedInputRouterName != null
                    ? cleanedInputRouterName
                    : (LinksysJnapParsers.isMeaningfulName(prev.routerName()) ? prev.routerName() : null);

            jdbc.sql("""
                    UPDATE devices
                       SET mac_address = COALESCE(:mac, mac_address),
                           current_ip = COALESCE(:ip, current_ip),
                           hostname = COALESCE(:hostname, hostname),
                           mdns_name = COALESCE(:mdnsName, mdns_name),
                           router_name = :routerName,
                           vendor = COALESCE(:vendor, vendor),
                           connection_info = COALESCE(:connectionInfo, connection_info),
                           device_type_hint = COALESCE(:deviceTypeHint, device_type_hint),
                           fragile = :fragile,
                           nuclei_opt_in = :nucleiOptIn,
                           scan_profile = :scanProfile,
                           randomized_mac = CASE WHEN :randomizedMac = 1 THEN 1 ELSE randomized_mac END,
                           local_host = CASE WHEN :localHost = 1 THEN 1 ELSE local_host END,
                           online = 1,
                           last_seen_at = :now
                     WHERE id = :id
                    """)
                    .param("mac", normalizedMac)
                    .param("ip", blankToNull(input.ipAddress()))
                    .param("hostname", blankToNull(input.hostname()))
                    .param("mdnsName", blankToNull(input.mdnsName()))
                    .param("routerName", effectiveRouterName)
                    .param("vendor", blankToNull(input.vendor()))
                    .param("connectionInfo", blankToNull(input.connectionInfo()))
                    .param("deviceTypeHint", blankToNull(input.deviceTypeHint()))
                    .param("fragile", mergedFragile ? 1 : 0)
                    .param("nucleiOptIn", safeNucleiOptIn ? 1 : 0)
                    .param("scanProfile", safeProfile.name())
                    .param("randomizedMac", input.randomizedMac() ? 1 : 0)
                    .param("localHost", input.localHost() ? 1 : 0)
                    .param("now", nowIso)
                    .param("id", deviceId)
                    .update();
        }

        if (input.ipAddress() != null && !input.ipAddress().isBlank()) {
            String activeIp = input.ipAddress().trim();
            // Clear stale current_ip from any other non-localhost device whose old DHCP lease moved to this MAC
            if (!input.localHost()) {
                jdbc.sql("""
                        UPDATE devices
                           SET current_ip = NULL,
                               online = 0
                         WHERE current_ip = :ip
                           AND id != :deviceId
                           AND local_host = 0
                        """)
                        .param("ip", activeIp)
                        .param("deviceId", deviceId)
                        .update();
            }

            jdbc.sql("""
                    INSERT INTO device_ip_history (device_id, ip_address, first_seen_at, last_seen_at)
                    VALUES (:deviceId, :ip, :now, :now)
                    ON CONFLICT(device_id, ip_address)
                    DO UPDATE SET last_seen_at = excluded.last_seen_at
                    """)
                    .param("deviceId", deviceId)
                    .param("ip", activeIp)
                    .param("now", nowIso)
                    .update();
        }

        return findById(deviceId).orElseThrow();
    }

    private void mergeAndDropDuplicateDevice(long keepId, long dropId) {
        jdbc.sql("""
                INSERT INTO device_ip_history (device_id, ip_address, first_seen_at, last_seen_at)
                SELECT :keepId, ip_address, first_seen_at, last_seen_at
                  FROM device_ip_history WHERE device_id = :dropId
                ON CONFLICT(device_id, ip_address) DO UPDATE SET
                    first_seen_at = MIN(device_ip_history.first_seen_at, excluded.first_seen_at),
                    last_seen_at = MAX(device_ip_history.last_seen_at, excluded.last_seen_at)
                """)
                .param("keepId", keepId)
                .param("dropId", dropId)
                .update();

        jdbc.sql("""
                INSERT INTO device_services (
                    device_id, source, transport, port, service_name, detail, bind_scope,
                    baseline_approved, active, first_seen_at, last_seen_at
                )
                SELECT :keepId, source, transport, port, service_name, detail, bind_scope,
                       baseline_approved, active, first_seen_at, last_seen_at
                  FROM device_services WHERE device_id = :dropId
                ON CONFLICT(device_id, transport, port, service_name) DO UPDATE SET
                    active = MAX(device_services.active, excluded.active),
                    baseline_approved = MAX(device_services.baseline_approved, excluded.baseline_approved),
                    last_seen_at = MAX(device_services.last_seen_at, excluded.last_seen_at)
                """)
                .param("keepId", keepId)
                .param("dropId", dropId)
                .update();

        jdbc.sql("UPDATE device_egress_domains SET device_id = :keepId WHERE device_id = :dropId")
                .param("keepId", keepId)
                .param("dropId", dropId)
                .update();

        jdbc.sql("DELETE FROM security_findings WHERE device_id = :dropId")
                .param("dropId", dropId)
                .update();

        jdbc.sql("DELETE FROM devices WHERE id = :dropId")
                .param("dropId", dropId)
                .update();
    }

    @Transactional
    public int backfillMissingVendors(java.util.function.Function<String, String> vendorLookup) {
        if (vendorLookup == null) {
            return 0;
        }
        List<DeviceRecord> missing = jdbc.sql("""
                SELECT * FROM devices
                 WHERE (vendor IS NULL OR TRIM(vendor) = '')
                   AND mac_address IS NOT NULL
                """)
                .query(this::mapDevice)
                .list();
        int updated = 0;
        for (DeviceRecord d : missing) {
            String resolved = blankToNull(vendorLookup.apply(d.macAddress()));
            if (resolved != null) {
                jdbc.sql("UPDATE devices SET vendor = :vendor WHERE id = :id")
                        .param("vendor", resolved)
                        .param("id", d.id())
                        .update();
                updated++;
            }
        }
        return updated;
    }

    /**
     * Enriches an already-known offline device in SQLite with router-stored name/vendor/type
     * without falsely flipping its online status to true.
     */
    @Transactional
    public boolean enrichExistingOfflineDeviceFromRouter(
            String macAddress,
            String routerName,
            String hostname,
            String vendor,
            String deviceTypeHint
    ) {
        String normalizedMac = normalizeMac(macAddress);
        if (normalizedMac == null) {
            return false;
        }
        Optional<DeviceRecord> existing = findByDeviceKey(normalizedMac);
        if (existing.isEmpty()) {
            return false;
        }
        String cleanedRouterName = LinksysJnapParsers.isMeaningfulName(routerName)
                ? blankToNull(routerName)
                : null;
        String prevRouterName = existing.get().routerName();
        String effectiveRouterName = cleanedRouterName != null
                ? cleanedRouterName
                : (LinksysJnapParsers.isMeaningfulName(prevRouterName) ? prevRouterName : null);
        int updated = jdbc.sql("""
                UPDATE devices
                   SET router_name = :routerName,
                       hostname = COALESCE(:hostname, hostname),
                       vendor = COALESCE(:vendor, vendor),
                       device_type_hint = COALESCE(:deviceTypeHint, device_type_hint)
                 WHERE device_key = :mac
                """)
                .param("routerName", effectiveRouterName)
                .param("hostname", blankToNull(hostname))
                .param("vendor", blankToNull(vendor))
                .param("deviceTypeHint", blankToNull(deviceTypeHint))
                .param("mac", normalizedMac)
                .update();
        return updated > 0;
    }

    @Transactional
    public void saveRouterAuditState(RouterAuditState state) {
        jdbc.sql("""
                INSERT INTO router_audit_state (
                    router_ip, router_model, firmware_version, upnp_enabled,
                    upnp_allow_user_config, active_port_forwards_summary,
                    active_devices_synced, last_synced_at, last_status
                ) VALUES (
                    :ip, :model, :fw, :upnp, :upnpUser, :forwards, :synced, :syncedAt, :status
                )
                ON CONFLICT(router_ip) DO UPDATE SET
                    router_model = COALESCE(excluded.router_model, router_audit_state.router_model),
                    firmware_version = COALESCE(excluded.firmware_version, router_audit_state.firmware_version),
                    upnp_enabled = COALESCE(excluded.upnp_enabled, router_audit_state.upnp_enabled),
                    upnp_allow_user_config = COALESCE(excluded.upnp_allow_user_config, router_audit_state.upnp_allow_user_config),
                    active_port_forwards_summary = excluded.active_port_forwards_summary,
                    active_devices_synced = excluded.active_devices_synced,
                    last_synced_at = excluded.last_synced_at,
                    last_status = excluded.last_status
                """)
                .param("ip", state.routerIp())
                .param("model", blankToNull(state.routerModel()))
                .param("fw", blankToNull(state.firmwareVersion()))
                .param("upnp", state.upnpEnabled() == null ? null : (state.upnpEnabled() ? 1 : 0))
                .param("upnpUser", state.upnpAllowUserConfig() == null ? null : (state.upnpAllowUserConfig() ? 1 : 0))
                .param("forwards", blankToNull(state.activePortForwardsSummary()))
                .param("synced", state.activeDevicesSynced())
                .param("syncedAt", state.lastSyncedAt())
                .param("status", state.lastStatus())
                .update();
    }

    public Optional<RouterAuditState> findLatestRouterAuditState() {
        return jdbc.sql("SELECT * FROM router_audit_state ORDER BY last_synced_at DESC LIMIT 1")
                .query(this::mapRouterAuditState)
                .optional();
    }

    @Transactional
    public void markUnseenDevicesOffline(Set<Long> seenDeviceIds) {
        if (seenDeviceIds.isEmpty()) {
            return;
        }
        List<DeviceRecord> all = findAllDevices();
        for (DeviceRecord device : all) {
            if (!seenDeviceIds.contains(device.id()) && !device.localHost()) {
                jdbc.sql("UPDATE devices SET online = 0 WHERE id = :id")
                        .param("id", device.id())
                        .update();
            }
        }
    }

    @Transactional
    public void syncDeviceServices(long deviceId, String source, List<ObservedServiceInput> services, Instant now) {
        String nowIso = now.toString();
        jdbc.sql("UPDATE device_services SET active = 0 WHERE device_id = :deviceId AND source = :source")
                .param("deviceId", deviceId)
                .param("source", source)
                .update();

        for (ObservedServiceInput svc : services) {
            jdbc.sql("""
                    INSERT INTO device_services (
                        device_id, source, transport, port, service_name, detail, bind_scope,
                        baseline_approved, active, first_seen_at, last_seen_at
                    ) VALUES (
                        :deviceId, :source, :transport, :port, :serviceName, :detail, :bindScope,
                        0, 1, :now, :now
                    )
                    ON CONFLICT(device_id, transport, port, service_name)
                    DO UPDATE SET
                        source = excluded.source,
                        detail = COALESCE(excluded.detail, device_services.detail),
                        bind_scope = COALESCE(excluded.bind_scope, device_services.bind_scope),
                        active = 1,
                        last_seen_at = excluded.last_seen_at
                    """)
                    .param("deviceId", deviceId)
                    .param("source", svc.source())
                    .param("transport", svc.transport())
                    .param("port", svc.port())
                    .param("serviceName", svc.serviceName())
                    .param("detail", blankToNull(svc.detail()))
                    .param("bindScope", blankToNull(svc.bindScope()))
                    .param("now", nowIso)
                    .update();
        }
    }

    @Transactional
    public DeviceRecord updateDeviceGovernance(
            long deviceId,
            String displayName,
            TrustState trustState,
            ScanProfile requestedProfile,
            boolean fragile,
            boolean nucleiOptIn,
            String notes
    ) {
        DeviceRecord existing = findById(deviceId)
                .orElseThrow(() -> new NoSuchElementException("Device not found: " + deviceId));

        ScanProfile effectiveProfile = requestedProfile != null ? requestedProfile : existing.scanProfile();
        if (fragile && effectiveProfile == ScanProfile.STANDARD_AUDIT) {
            effectiveProfile = ScanProfile.SAFE_GENTLE;
        }
        boolean effectiveNucleiOptIn = nucleiOptIn && !fragile && effectiveProfile == ScanProfile.STANDARD_AUDIT;

        jdbc.sql("""
                UPDATE devices
                   SET display_name = :displayName,
                       trust_state = :trustState,
                       scan_profile = :scanProfile,
                       fragile = :fragile,
                       nuclei_opt_in = :nucleiOptIn,
                       notes = :notes
                 WHERE id = :id
                """)
                .param("displayName", blankToNull(displayName))
                .param("trustState", (trustState != null ? trustState : existing.trustState()).name())
                .param("scanProfile", effectiveProfile.name())
                .param("fragile", fragile ? 1 : 0)
                .param("nucleiOptIn", effectiveNucleiOptIn ? 1 : 0)
                .param("notes", blankToNull(notes))
                .param("id", deviceId)
                .update();

        return findById(deviceId).orElseThrow();
    }

    @Transactional
    public DeviceRecord approveDeviceBaseline(long deviceId, Instant now) {
        findById(deviceId).orElseThrow(() -> new NoSuchElementException("Device not found: " + deviceId));
        String nowIso = now.toString();

        jdbc.sql("UPDATE devices SET baseline_approved_at = :now WHERE id = :id")
                .param("now", nowIso)
                .param("id", deviceId)
                .update();

        jdbc.sql("""
                UPDATE device_services
                   SET baseline_approved = CASE WHEN active = 1 THEN 1 ELSE 0 END
                 WHERE device_id = :deviceId
                """)
                .param("deviceId", deviceId)
                .update();

        jdbc.sql("""
                UPDATE security_findings
                   SET status = 'RESOLVED', last_seen_at = :now
                 WHERE device_id = :deviceId
                   AND rule_id = 'BASELINE_DRIFT_PORT'
                   AND status = 'OPEN'
                """)
                .param("now", nowIso)
                .param("deviceId", deviceId)
                .update();

        return findById(deviceId).orElseThrow();
    }

    @Transactional
    public int recordEgressBatch(List<EgressObservationInput> observations, Instant now) {
        if (observations.isEmpty()) {
            return 0;
        }
        String nowIso = now.toString();
        Map<String, Long> ipToDeviceIdCache = new HashMap<>();
        int stored = 0;

        for (EgressObservationInput obs : observations) {
            if (obs.clientIp() == null || obs.domain() == null || obs.domain().isBlank()) {
                continue;
            }
            String ip = obs.clientIp().trim();
            Long deviceId = ipToDeviceIdCache.computeIfAbsent(ip, this::resolveOrRegisterDeviceForClientIp);

            jdbc.sql("""
                    INSERT INTO device_egress_domains (
                        device_id, client_ip, domain, query_type, action_taken,
                        source_type, risk_tag, hit_count, first_seen_at, last_seen_at
                    ) VALUES (
                        :deviceId, :clientIp, :domain, :queryType, :actionTaken,
                        :sourceType, :riskTag, :count, :now, :now
                    )
                    ON CONFLICT(client_ip, domain, action_taken)
                    DO UPDATE SET
                        device_id = COALESCE(excluded.device_id, device_egress_domains.device_id),
                        query_type = excluded.query_type,
                        source_type = excluded.source_type,
                        risk_tag = COALESCE(excluded.risk_tag, device_egress_domains.risk_tag),
                        hit_count = device_egress_domains.hit_count + excluded.hit_count,
                        last_seen_at = excluded.last_seen_at
                    """)
                    .param("deviceId", deviceId)
                    .param("clientIp", ip)
                    .param("domain", obs.domain().trim().toLowerCase(Locale.ROOT))
                    .param("queryType", obs.queryType() != null ? obs.queryType() : "A")
                    .param("actionTaken", obs.actionTaken() != null ? obs.actionTaken() : "ALLOWED")
                    .param("sourceType", obs.sourceType())
                    .param("riskTag", blankToNull(obs.riskTag()))
                    .param("count", Math.max(1, obs.count()))
                    .param("now", nowIso)
                    .update();
            stored++;
        }
        return stored;
    }

    private Long resolveOrRegisterDeviceForClientIp(String ip) {
        Optional<Long> currentMatch = jdbc.sql(
                        "SELECT id FROM devices WHERE current_ip = :ip ORDER BY last_seen_at DESC LIMIT 1")
                .param("ip", ip)
                .query(Long.class)
                .optional();
        if (currentMatch.isPresent()) {
            return currentMatch.get();
        }
        Optional<Long> historyMatch = jdbc.sql(
                        "SELECT device_id FROM device_ip_history WHERE ip_address = :ip ORDER BY last_seen_at DESC LIMIT 1")
                .param("ip", ip)
                .query(Long.class)
                .optional();
        if (historyMatch.isPresent()) {
            return historyMatch.get();
        }
        if (ScanSafetyPolicy.isPrivateLanIpv4(ip)) {
            boolean isLoopback = ip.startsWith("127.");
            DeviceRecord created = upsertDiscoveredDevice(
                    new DiscoveredDeviceInput(
                            null, ip, null, null,
                            isLoopback ? "Local Linux Workstation" : "Discovered via DNS/Router Log",
                            isLoopback, true, false
                    ),
                    Instant.now()
            );
            return created.id();
        }
        return null;
    }

    @Transactional
    public EgressSourceRecord saveEgressSource(
            String name,
            EgressSourceType sourceType,
            String endpointOrPath,
            String authToken
    ) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbc.sql("""
                INSERT INTO egress_sources (name, source_type, endpoint_or_path, auth_token, enabled)
                VALUES (:name, :sourceType, :endpoint, :authToken, 1)
                """)
                .param("name", name.trim())
                .param("sourceType", sourceType.name())
                .param("endpoint", endpointOrPath.trim())
                .param("authToken", blankToNull(authToken))
                .update(keyHolder);
        long id = Objects.requireNonNull(keyHolder.getKey()).longValue();
        return findEgressSourceById(id).orElseThrow();
    }

    @Transactional
    public void updateEgressSourceSyncStatus(long id, String status, Instant syncedAt) {
        jdbc.sql("UPDATE egress_sources SET last_synced_at = :syncedAt, last_status = :status WHERE id = :id")
                .param("syncedAt", syncedAt.toString())
                .param("status", status)
                .param("id", id)
                .update();
    }

    @Transactional
    public void deleteEgressSource(long id) {
        jdbc.sql("DELETE FROM egress_sources WHERE id = :id")
                .param("id", id)
                .update();
    }

    public List<EgressSourceRecord> findAllEgressSources() {
        return jdbc.sql("SELECT * FROM egress_sources ORDER BY id ASC")
                .query(this::mapEgressSource)
                .list();
    }

    public Optional<EgressSourceRecord> findEgressSourceById(long id) {
        return jdbc.sql("SELECT * FROM egress_sources WHERE id = :id")
                .param("id", id)
                .query(this::mapEgressSource)
                .optional();
    }

    public Optional<String> findEgressSourceAuthToken(long id) {
        return jdbc.sql("SELECT auth_token FROM egress_sources WHERE id = :id")
                .param("id", id)
                .query((rs, rowNum) -> rs.getString("auth_token"))
                .optional();
    }

    public List<DeviceEgressDomainRecord> findEgressDomainsForDevice(long deviceId, int limit) {
        return jdbc.sql("""
                SELECT * FROM device_egress_domains
                 WHERE device_id = :deviceId
                 ORDER BY CASE WHEN risk_tag IS NOT NULL THEN 0 ELSE 1 END, hit_count DESC, last_seen_at DESC
                 LIMIT :limit
                """)
                .param("deviceId", deviceId)
                .param("limit", limit)
                .query(this::mapEgressDomain)
                .list();
    }

    public List<DeviceEgressDomainRecord> findTopEgressDomains(int limit) {
        return jdbc.sql("""
                SELECT * FROM device_egress_domains
                 ORDER BY CASE WHEN risk_tag IS NOT NULL THEN 0 ELSE 1 END, hit_count DESC, last_seen_at DESC
                 LIMIT :limit
                """)
                .param("limit", limit)
                .query(this::mapEgressDomain)
                .list();
    }

    public List<DeviceEgressDomainRecord> findAllEgressDomains() {
        return jdbc.sql("SELECT * FROM device_egress_domains ORDER BY hit_count DESC")
                .query(this::mapEgressDomain)
                .list();
    }

    @Transactional
    public void replaceNucleiFindingsForDevice(long deviceId, List<NucleiFindingInput> findings, Instant scannedAt) {
        String nowIso = scannedAt.toString();
        jdbc.sql("DELETE FROM nuclei_findings WHERE device_id = :deviceId")
                .param("deviceId", deviceId)
                .update();

        for (NucleiFindingInput f : findings) {
            jdbc.sql("""
                    INSERT INTO nuclei_findings (
                        device_id, template_id, name, severity, matched_url,
                        description, remediation, scanned_at
                    ) VALUES (
                        :deviceId, :templateId, :name, :severity, :matchedUrl,
                        :description, :remediation, :scannedAt
                    )
                    ON CONFLICT(device_id, template_id, matched_url)
                    DO UPDATE SET
                        name = excluded.name,
                        severity = excluded.severity,
                        description = excluded.description,
                        remediation = excluded.remediation,
                        scanned_at = excluded.scanned_at
                    """)
                    .param("deviceId", deviceId)
                    .param("templateId", f.templateId())
                    .param("name", f.name())
                    .param("severity", f.severity().name())
                    .param("matchedUrl", f.matchedUrl())
                    .param("description", blankToNull(f.description()))
                    .param("remediation", blankToNull(f.remediation()))
                    .param("scannedAt", nowIso)
                    .update();
        }
    }

    public List<NucleiFindingRecord> findNucleiFindingsForDevice(long deviceId) {
        return jdbc.sql("SELECT * FROM nuclei_findings WHERE device_id = :deviceId ORDER BY id ASC")
                .param("deviceId", deviceId)
                .query(this::mapNucleiFinding)
                .list();
    }

    public List<NucleiFindingRecord> findAllNucleiFindings() {
        return jdbc.sql("SELECT * FROM nuclei_findings ORDER BY scanned_at DESC")
                .query(this::mapNucleiFinding)
                .list();
    }

    @Transactional
    public void syncFindings(Set<String> activeFindingKeys, List<FindingInput> findings, Instant now) {
        String nowIso = now.toString();
        for (FindingInput f : findings) {
            Optional<FindingStatus> existingStatus = jdbc.sql(
                            "SELECT status FROM security_findings WHERE finding_key = :key")
                    .param("key", f.findingKey())
                    .query((rs, rowNum) -> FindingStatus.valueOf(rs.getString("status")))
                    .optional();

            if (existingStatus.isEmpty()) {
                jdbc.sql("""
                        INSERT INTO security_findings (
                            device_id, finding_key, category, rule_id, severity,
                            title, description, remediation, status, first_seen_at, last_seen_at
                        ) VALUES (
                            :deviceId, :key, :category, :ruleId, :severity,
                            :title, :description, :remediation, 'OPEN', :now, :now
                        )
                        """)
                        .param("deviceId", f.deviceId())
                        .param("key", f.findingKey())
                        .param("category", f.category())
                        .param("ruleId", f.ruleId())
                        .param("severity", f.severity().name())
                        .param("title", f.title())
                        .param("description", f.description())
                        .param("remediation", f.remediation())
                        .param("now", nowIso)
                        .update();
            } else {
                FindingStatus nextStatus = existingStatus.get() == FindingStatus.ACKNOWLEDGED
                        ? FindingStatus.ACKNOWLEDGED
                        : FindingStatus.OPEN;
                jdbc.sql("""
                        UPDATE security_findings
                           SET severity = :severity,
                               title = :title,
                               description = :description,
                               remediation = :remediation,
                               status = :status,
                               last_seen_at = :now
                         WHERE finding_key = :key
                        """)
                        .param("severity", f.severity().name())
                        .param("title", f.title())
                        .param("description", f.description())
                        .param("remediation", f.remediation())
                        .param("status", nextStatus.name())
                        .param("now", nowIso)
                        .param("key", f.findingKey())
                        .update();
            }
        }

        List<SecurityFinding> openFindings = findFindingsByStatus(FindingStatus.OPEN);
        for (SecurityFinding open : openFindings) {
            if (!activeFindingKeys.contains(open.findingKey())) {
                jdbc.sql("UPDATE security_findings SET status = 'RESOLVED', last_seen_at = :now WHERE id = :id")
                        .param("now", nowIso)
                        .param("id", open.id())
                        .update();
            }
        }
    }

    @Transactional
    public SecurityFinding updateFindingStatus(long findingId, FindingStatus status, Instant now) {
        return updateFindingStatus(findingId, status, null, now);
    }

    @Transactional
    public SecurityFinding updateFindingStatus(
            long findingId,
            FindingStatus status,
            String ackComment,
            Instant now
    ) {
        String nowIso = now.toString();
        String cleanedComment = blankToNull(ackComment);
        int updated;
        if (status == FindingStatus.ACKNOWLEDGED) {
            updated = jdbc.sql("""
                    UPDATE security_findings
                       SET status = :status,
                           ack_comment = COALESCE(:comment, ack_comment),
                           acknowledged_at = :now,
                           last_seen_at = :now
                     WHERE id = :id
                    """)
                    .param("status", status.name())
                    .param("comment", cleanedComment)
                    .param("now", nowIso)
                    .param("id", findingId)
                    .update();
        } else {
            updated = jdbc.sql("""
                    UPDATE security_findings
                       SET status = :status,
                           ack_comment = :comment,
                           acknowledged_at = NULL,
                           last_seen_at = :now
                     WHERE id = :id
                    """)
                    .param("status", status.name())
                    .param("comment", cleanedComment)
                    .param("now", nowIso)
                    .param("id", findingId)
                    .update();
        }
        if (updated == 0) {
            throw new NoSuchElementException("Finding not found: " + findingId);
        }
        return jdbc.sql("SELECT * FROM security_findings WHERE id = :id")
                .param("id", findingId)
                .query(this::mapFinding)
                .single();
    }

    @Transactional
    public long startScanRun(String scanType, String safetyMode, Instant startedAt) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbc.sql("""
                INSERT INTO scan_runs (scan_type, safety_mode, started_at, status)
                VALUES (:scanType, :safetyMode, :startedAt, 'RUNNING')
                """)
                .param("scanType", scanType)
                .param("safetyMode", safetyMode)
                .param("startedAt", startedAt.toString())
                .update(keyHolder);
        return Objects.requireNonNull(keyHolder.getKey()).longValue();
    }

    @Transactional
    public void completeScanRun(long runId, String status, int devicesSeen, int openFindings, String summary, Instant finishedAt) {
        jdbc.sql("""
                UPDATE scan_runs
                   SET finished_at = :finishedAt,
                       status = :status,
                       devices_seen = :devicesSeen,
                       open_findings = :openFindings,
                       summary = :summary
                 WHERE id = :id
                """)
                .param("finishedAt", finishedAt.toString())
                .param("status", status)
                .param("devicesSeen", devicesSeen)
                .param("openFindings", openFindings)
                .param("summary", summary)
                .param("id", runId)
                .update();
    }

    public List<DeviceRecord> findAllDevices() {
        return jdbc.sql("SELECT * FROM devices ORDER BY online DESC, local_host DESC, last_seen_at DESC")
                .query(this::mapDevice)
                .list();
    }

    public Optional<DeviceRecord> findById(long id) {
        return jdbc.sql("SELECT * FROM devices WHERE id = :id")
                .param("id", id)
                .query(this::mapDevice)
                .optional();
    }

    public Optional<DeviceRecord> findByDeviceKey(String key) {
        return jdbc.sql("SELECT * FROM devices WHERE device_key = :key")
                .param("key", key)
                .query(this::mapDevice)
                .optional();
    }

    public List<DeviceServiceRecord> findServicesForDevice(long deviceId) {
        return jdbc.sql("""
                SELECT * FROM device_services
                 WHERE device_id = :deviceId
                 ORDER BY active DESC, port ASC, service_name ASC
                """)
                .param("deviceId", deviceId)
                .query(this::mapService)
                .list();
    }

    public List<DeviceServiceRecord> findAllActiveServices() {
        return jdbc.sql("SELECT * FROM device_services WHERE active = 1 ORDER BY device_id ASC, port ASC")
                .query(this::mapService)
                .list();
    }

    public List<IpHistoryEntry> findIpHistoryForDevice(long deviceId) {
        return jdbc.sql("SELECT * FROM device_ip_history WHERE device_id = :deviceId ORDER BY last_seen_at DESC")
                .param("deviceId", deviceId)
                .query((rs, rowNum) -> new IpHistoryEntry(
                        rs.getLong("id"),
                        rs.getLong("device_id"),
                        rs.getString("ip_address"),
                        rs.getString("first_seen_at"),
                        rs.getString("last_seen_at")
                ))
                .list();
    }

    public List<SecurityFinding> findAllFindings() {
        List<SecurityFinding> list = new ArrayList<>(
                jdbc.sql("SELECT * FROM security_findings ORDER BY last_seen_at DESC")
                        .query(this::mapFinding)
                        .list()
        );
        list.sort(Comparator
                .comparingInt((SecurityFinding f) -> f.status() == FindingStatus.OPEN ? 0 : (f.status() == FindingStatus.ACKNOWLEDGED ? 1 : 2))
                .thenComparingInt(f -> f.severity().getRank())
                .thenComparing(SecurityFinding::lastSeenAt, Comparator.reverseOrder()));
        return list;
    }

    public List<SecurityFinding> findFindingsByStatus(FindingStatus status) {
        List<SecurityFinding> list = new ArrayList<>(
                jdbc.sql("SELECT * FROM security_findings WHERE status = :status")
                        .param("status", status.name())
                        .query(this::mapFinding)
                        .list()
        );
        list.sort(Comparator.comparingInt((SecurityFinding f) -> f.severity().getRank())
                .thenComparing(SecurityFinding::id));
        return list;
    }

    public List<ScanRunRecord> findRecentScanRuns(int limit) {
        return jdbc.sql("SELECT * FROM scan_runs ORDER BY id DESC LIMIT :limit")
                .param("limit", limit)
                .query((rs, rowNum) -> new ScanRunRecord(
                        rs.getLong("id"),
                        rs.getString("scan_type"),
                        rs.getString("safety_mode"),
                        rs.getString("started_at"),
                        rs.getString("finished_at"),
                        rs.getString("status"),
                        rs.getInt("devices_seen"),
                        rs.getInt("open_findings"),
                        rs.getString("summary")
                ))
                .list();
    }

    public static String normalizeMac(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String cleaned = raw.trim().toUpperCase(Locale.ROOT).replace('-', ':');
        if (!cleaned.matches("^([0-9A-F]{2}:){5}[0-9A-F]{2}$")) {
            return null;
        }
        if ("00:00:00:00:00:00".equals(cleaned) || "FF:FF:FF:FF:FF:FF".equals(cleaned)) {
            return null;
        }
        return cleaned;
    }

    private static String blankToNull(String val) {
        return (val == null || val.isBlank()) ? null : val.trim();
    }

    private DeviceRecord mapDevice(ResultSet rs, int rowNum) throws SQLException {
        return new DeviceRecord(
                rs.getLong("id"),
                rs.getString("device_key"),
                rs.getString("mac_address"),
                rs.getString("current_ip"),
                rs.getString("hostname"),
                rs.getString("mdns_name"),
                rs.getString("router_name"),
                rs.getString("display_name"),
                rs.getString("vendor"),
                rs.getString("connection_info"),
                rs.getString("device_type_hint"),
                TrustState.valueOf(rs.getString("trust_state")),
                ScanProfile.valueOf(rs.getString("scan_profile")),
                rs.getInt("fragile") == 1,
                rs.getInt("nuclei_opt_in") == 1,
                rs.getInt("randomized_mac") == 1,
                rs.getInt("local_host") == 1,
                rs.getInt("online") == 1,
                rs.getString("baseline_approved_at"),
                rs.getString("first_seen_at"),
                rs.getString("last_seen_at"),
                rs.getString("notes")
        );
    }

    private DeviceServiceRecord mapService(ResultSet rs, int rowNum) throws SQLException {
        return new DeviceServiceRecord(
                rs.getLong("id"),
                rs.getLong("device_id"),
                rs.getString("source"),
                rs.getString("transport"),
                rs.getInt("port"),
                rs.getString("service_name"),
                rs.getString("detail"),
                rs.getString("bind_scope"),
                rs.getInt("baseline_approved") == 1,
                rs.getInt("active") == 1,
                rs.getString("first_seen_at"),
                rs.getString("last_seen_at")
        );
    }

    private SecurityFinding mapFinding(ResultSet rs, int rowNum) throws SQLException {
        long rawDeviceId = rs.getLong("device_id");
        Long deviceId = rs.wasNull() ? null : rawDeviceId;
        return new SecurityFinding(
                rs.getLong("id"),
                deviceId,
                rs.getString("finding_key"),
                rs.getString("category"),
                rs.getString("rule_id"),
                FindingSeverity.valueOf(rs.getString("severity")),
                rs.getString("title"),
                rs.getString("description"),
                rs.getString("remediation"),
                FindingStatus.valueOf(rs.getString("status")),
                rs.getString("ack_comment"),
                rs.getString("acknowledged_at"),
                rs.getString("first_seen_at"),
                rs.getString("last_seen_at")
        );
    }

    private EgressSourceRecord mapEgressSource(ResultSet rs, int rowNum) throws SQLException {
        String token = rs.getString("auth_token");
        return new EgressSourceRecord(
                rs.getLong("id"),
                rs.getString("name"),
                EgressSourceType.valueOf(rs.getString("source_type")),
                rs.getString("endpoint_or_path"),
                token != null && !token.isBlank(),
                rs.getInt("enabled") == 1,
                rs.getString("last_synced_at"),
                rs.getString("last_status")
        );
    }

    private DeviceEgressDomainRecord mapEgressDomain(ResultSet rs, int rowNum) throws SQLException {
        long rawDeviceId = rs.getLong("device_id");
        Long deviceId = rs.wasNull() ? null : rawDeviceId;
        return new DeviceEgressDomainRecord(
                rs.getLong("id"),
                deviceId,
                rs.getString("client_ip"),
                rs.getString("domain"),
                rs.getString("query_type"),
                rs.getString("action_taken"),
                rs.getString("source_type"),
                rs.getString("risk_tag"),
                rs.getInt("hit_count"),
                rs.getString("first_seen_at"),
                rs.getString("last_seen_at")
        );
    }

    private NucleiFindingRecord mapNucleiFinding(ResultSet rs, int rowNum) throws SQLException {
        return new NucleiFindingRecord(
                rs.getLong("id"),
                rs.getLong("device_id"),
                rs.getString("template_id"),
                rs.getString("name"),
                FindingSeverity.valueOf(rs.getString("severity")),
                rs.getString("matched_url"),
                rs.getString("description"),
                rs.getString("remediation"),
                rs.getString("scanned_at")
        );
    }

    private RouterAuditState mapRouterAuditState(ResultSet rs, int rowNum) throws SQLException {
        int rawUpnp = rs.getInt("upnp_enabled");
        Boolean upnp = rs.wasNull() ? null : (rawUpnp == 1);
        int rawUpnpUser = rs.getInt("upnp_allow_user_config");
        Boolean upnpUser = rs.wasNull() ? null : (rawUpnpUser == 1);
        return new RouterAuditState(
                rs.getString("router_ip"),
                rs.getString("router_model"),
                rs.getString("firmware_version"),
                upnp,
                upnpUser,
                rs.getString("active_port_forwards_summary"),
                rs.getInt("active_devices_synced"),
                rs.getString("last_synced_at"),
                rs.getString("last_status")
        );
    }
}

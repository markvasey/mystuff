package com.markvasey.networkexplorer.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.markvasey.networkexplorer.repository.NetworkRepository;

import java.util.*;
import java.util.regex.Pattern;

/**
 * Pure JSON parsers for Linksys Smart Wi-Fi / Velop JNAP responses:
 * GetDeviceInfo, GetDevices3 / GetDevices, GetUPnPSettings, and Firewall Port-Forwarding rules.
 */
public final class LinksysJnapParsers {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final Set<String> GENERIC_ROUTER_PLACEHOLDER_NAMES = Set.of(
            "network device", "unknown", "unknown device", "wireless device", "wired device"
    );

    private static final Pattern UUID_PLACEHOLDER_PATTERN = Pattern.compile(
            "^[0-9a-fA-F]{8}-([0-9a-fA-F]{4}-){3}[0-9a-fA-F]{12}$"
    );

    public record JnapRouterInfo(String modelSummary, String firmwareVersion) {
    }

    public record JnapDeviceEntry(
            String macAddress,
            String ipAddress,
            String routerFriendlyName,
            String hostname,
            String vendor,
            String connectionInfo,
            String deviceTypeHint,
            boolean activeConnected
    ) {
    }

    public record JnapUpnpInfo(boolean upnpEnabled, boolean allowUsersConfigure) {
    }

    private LinksysJnapParsers() {
    }

    public static void verifyJnapResultOk(String json) {
        if (json == null || json.isBlank()) {
            throw new IllegalStateException("Empty response from Linksys JNAP endpoint");
        }
        try {
            JsonNode root = MAPPER.readTree(json);
            String result = root.path("result").asText("");
            if ("_ErrorUnauthorized".equals(result) || "_ErrorInvalidCredentials".equals(result)) {
                throw new SecurityException("Linksys router rejected admin password (_ErrorUnauthorized)");
            }
            if (!"OK".equals(result)) {
                throw new IllegalStateException("Linksys JNAP returned result: " + result);
            }
        } catch (SecurityException | IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("Invalid JSON from Linksys JNAP endpoint", e);
        }
    }

    public static Optional<JnapRouterInfo> parseDeviceInfo(String json) {
        if (json == null || json.isBlank()) {
            return Optional.empty();
        }
        try {
            JsonNode root = MAPPER.readTree(json);
            if (!"OK".equals(root.path("result").asText())) {
                return Optional.empty();
            }
            JsonNode out = root.path("output");
            String manufacturer = textOrNull(out, "manufacturer");
            String modelNumber = textOrNull(out, "modelNumber");
            String description = textOrNull(out, "description");
            String firmware = textOrNull(out, "firmwareVersion");

            StringBuilder model = new StringBuilder();
            if (manufacturer != null) {
                model.append(manufacturer);
            }
            if (modelNumber != null) {
                if (!model.isEmpty()) model.append(' ');
                model.append(modelNumber);
            }
            if (description != null && !description.equalsIgnoreCase(model.toString())) {
                if (!model.isEmpty()) model.append(" (").append(description).append(')');
                else model.append(description);
            }
            return Optional.of(new JnapRouterInfo(
                    model.isEmpty() ? "Linksys Router" : model.toString(),
                    firmware
            ));
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    public static List<JnapDeviceEntry> parseGetDevices(String json) {
        verifyJnapResultOk(json);
        try {
            JsonNode root = MAPPER.readTree(json);
            JsonNode devicesNode = root.path("output").path("devices");
            if (!devicesNode.isArray()) {
                return List.of();
            }

            // Pass 1: build deviceID -> Mesh Node Name lookup so parentDeviceID resolves cleanly
            Map<String, String> nodeNamesById = new HashMap<>();
            for (JsonNode dev : devicesNode) {
                String deviceId = textOrNull(dev, "deviceID");
                if (deviceId == null) {
                    continue;
                }
                String nodeType = textOrNull(dev, "nodeType");
                boolean isAuthority = dev.path("isAuthority").asBoolean(false);
                String name = extractPreferredFriendlyName(dev);
                if (nodeType != null || isAuthority) {
                    String nodeLabel = name != null ? name : ("Master".equalsIgnoreCase(nodeType) ? "Main Router" : "Mesh Node");
                    nodeNamesById.put(deviceId, nodeLabel);
                } else if (name != null) {
                    nodeNamesById.putIfAbsent(deviceId, name);
                }
            }

            // Pass 2: extract active connected devices + historical MAC metadata
            List<JnapDeviceEntry> results = new ArrayList<>();
            for (JsonNode dev : devicesNode) {
                String friendly = extractPreferredFriendlyName(dev);
                JsonNode model = dev.path("model");
                JsonNode unit = dev.path("unit");

                String vendor = textOrNull(model, "manufacturer");
                String hostname = cleanHostname(textOrNull(unit, "hostName"));
                String deviceTypeHint = buildDeviceTypeHint(dev, model, unit);

                Map<String, InterfaceMeta> interfacesByMac = new LinkedHashMap<>();
                JsonNode knownIfaces = dev.path("knownInterfaces");
                if (knownIfaces.isArray()) {
                    for (JsonNode iface : knownIfaces) {
                        String mac = NetworkRepository.normalizeMac(textOrNull(iface, "macAddress"));
                        if (mac != null) {
                            interfacesByMac.put(mac, new InterfaceMeta(
                                    textOrNull(iface, "interfaceType"),
                                    textOrNull(iface, "band")
                            ));
                        }
                    }
                }

                JsonNode connections = dev.path("connections");
                boolean addedActiveConnection = false;
                if (connections.isArray() && !connections.isEmpty()) {
                    for (JsonNode conn : connections) {
                        String ip = textOrNull(conn, "ipAddress");
                        if (!ScanSafetyPolicy.isValidIpv4(ip)) {
                            // Stale IPv6-only cache entry without an active IPv4 lease: fall through as offline enrichment
                            continue;
                        }
                        String connMac = NetworkRepository.normalizeMac(textOrNull(conn, "macAddress"));
                        if (connMac == null && !interfacesByMac.isEmpty()) {
                            connMac = interfacesByMac.keySet().iterator().next();
                        }
                        InterfaceMeta ifaceMeta = connMac != null ? interfacesByMac.get(connMac) : null;
                        boolean isGuest = conn.path("isGuest").asBoolean(false);
                        String parentId = textOrNull(conn, "parentDeviceID");
                        String parentNode = parentId != null ? nodeNamesById.get(parentId) : null;
                        String connSummary = formatConnectionSummary(ifaceMeta, isGuest, parentNode, dev);

                        results.add(new JnapDeviceEntry(
                                connMac,
                                ip.trim(),
                                friendly,
                                hostname,
                                vendor,
                                connSummary,
                                deviceTypeHint,
                                true
                        ));
                        addedActiveConnection = true;
                    }
                }

                // Historical / offline entry: preserve MAC -> friendly name mapping for any already-tracked offline device
                if (!addedActiveConnection && !interfacesByMac.isEmpty()) {
                    for (String mac : interfacesByMac.keySet()) {
                        results.add(new JnapDeviceEntry(
                                mac, null, friendly, hostname, vendor, null, deviceTypeHint, false
                        ));
                    }
                }
            }
            return results;
        } catch (Exception e) {
            throw new IllegalStateException("Failed to parse Linksys GetDevices response: " + e.getMessage(), e);
        }
    }

    public static Optional<JnapUpnpInfo> parseUpnpSettings(String json) {
        if (json == null || json.isBlank()) {
            return Optional.empty();
        }
        try {
            JsonNode root = MAPPER.readTree(json);
            if (!"OK".equals(root.path("result").asText())) {
                return Optional.empty();
            }
            JsonNode out = root.path("output");
            return Optional.of(new JnapUpnpInfo(
                    out.path("isUPnPEnabled").asBoolean(false),
                    out.path("canUsersConfigure").asBoolean(false)
            ));
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    public static List<String> parseEnabledPortForwards(String singleRulesJson, String rangeRulesJson) {
        List<String> summaries = new ArrayList<>();
        extractRules(singleRulesJson, summaries, false);
        extractRules(rangeRulesJson, summaries, true);
        return summaries;
    }

    private static void extractRules(String json, List<String> out, boolean isRange) {
        if (json == null || json.isBlank()) {
            return;
        }
        try {
            JsonNode root = MAPPER.readTree(json);
            if (!"OK".equals(root.path("result").asText())) {
                return;
            }
            JsonNode rules = root.path("output").path("rules");
            if (!rules.isArray()) {
                return;
            }
            for (JsonNode r : rules) {
                if (!r.path("isEnabled").asBoolean(false)) {
                    continue;
                }
                String desc = Optional.ofNullable(textOrNull(r, "description")).orElse("Rule");
                String proto = Optional.ofNullable(textOrNull(r, "protocol")).orElse("BOTH");
                String internalIp = Optional.ofNullable(textOrNull(r, "internalServerIPAddress")).orElse("?");
                if (!isRange) {
                    int extPort = r.path("externalPort").asInt(0);
                    int intPort = r.path("internalPort").asInt(extPort);
                    out.add("WAN " + extPort + "/" + proto + " -> " + internalIp + ":" + intPort + " (" + desc + ")");
                } else {
                    int firstPort = r.path("firstExternalPort").asInt(0);
                    int lastPort = r.path("lastExternalPort").asInt(firstPort);
                    out.add("WAN " + firstPort + "-" + lastPort + "/" + proto + " -> " + internalIp + " (" + desc + ")");
                }
            }
        } catch (Exception ignored) {
        }
    }

    private static String extractPreferredFriendlyName(JsonNode dev) {
        String userDeviceName = findProperty(dev, "userDeviceName");
        if (isMeaningfulName(userDeviceName)) {
            return userDeviceName;
        }
        String friendly = textOrNull(dev, "friendlyName");
        if (isMeaningfulName(friendly)) {
            return friendly;
        }
        return null;
    }

    public static boolean isMeaningfulName(String candidate) {
        if (candidate == null || candidate.isBlank()) {
            return false;
        }
        String trimmed = candidate.trim();
        if (GENERIC_ROUTER_PLACEHOLDER_NAMES.contains(trimmed.toLowerCase(Locale.ROOT))) {
            return false;
        }
        if (UUID_PLACEHOLDER_PATTERN.matcher(trimmed).matches()) {
            return false;
        }
        if (NetworkRepository.normalizeMac(trimmed) != null || ScanSafetyPolicy.isValidIpv4(trimmed)) {
            return false;
        }
        return true;
    }

    private static String findProperty(JsonNode dev, String propName) {
        JsonNode props = dev.path("properties");
        if (!props.isArray()) {
            return null;
        }
        for (JsonNode p : props) {
            if (propName.equalsIgnoreCase(textOrNull(p, "name"))) {
                return textOrNull(p, "value");
            }
        }
        return null;
    }

    private static String buildDeviceTypeHint(JsonNode dev, JsonNode model, JsonNode unit) {
        String userType = findProperty(dev, "userDeviceType");
        String modelType = textOrNull(model, "deviceType");
        String modelNum = textOrNull(model, "modelNumber");
        String os = textOrNull(unit, "operatingSystem");

        List<String> parts = new ArrayList<>();
        if (userType != null) {
            parts.add(userType);
        } else if (modelType != null) {
            parts.add(modelType);
        }
        if (modelNum != null && !parts.contains(modelNum)) {
            parts.add(modelNum);
        }
        if (os != null && !parts.contains(os)) {
            parts.add(os);
        }
        return parts.isEmpty() ? null : String.join(" / ", parts);
    }

    private static String formatConnectionSummary(
            InterfaceMeta iface,
            boolean isGuest,
            String parentNode,
            JsonNode dev
    ) {
        String nodeType = textOrNull(dev, "nodeType");
        if ("Master".equalsIgnoreCase(nodeType)) {
            return "Primary Mesh Router";
        }
        List<String> bits = new ArrayList<>();
        if (isGuest) {
            bits.add("Guest");
        }
        if (iface != null && iface.interfaceType != null && !"Unknown".equalsIgnoreCase(iface.interfaceType)) {
            bits.add(iface.interfaceType);
        }
        if (iface != null && iface.band != null) {
            bits.add(iface.band);
        }
        String base = bits.isEmpty() ? "Connected" : String.join(" ", bits);
        if (parentNode != null && !parentNode.isBlank()) {
            return base + " (via " + parentNode + ")";
        }
        return base;
    }

    static String cleanHostname(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String h = raw.trim();
        if (!ScanSafetyPolicy.isValidIpv4(h)) {
            int dot = h.indexOf('.');
            if (dot > 0) {
                h = h.substring(0, dot);
            }
        }
        return isMeaningfulName(h) ? h : null;
    }

    private static String textOrNull(JsonNode node, String field) {
        if (node == null || !node.hasNonNull(field)) {
            return null;
        }
        String v = node.get(field).asText();
        return (v == null || v.isBlank()) ? null : v.trim();
    }

    private record InterfaceMeta(String interfaceType, String band) {
    }
}

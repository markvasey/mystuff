package com.markvasey.networkexplorer.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.markvasey.networkexplorer.repository.NetworkRepository.EgressObservationInput;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Parses DNS resolver and router logs (Pi-hole v5/v6 API, AdGuard Home querylog JSON,
 * dnsmasq / Pi-hole FTL logs, Unbound query logs, and Linux netfilter router syslog)
 * into per-device external domain observations with defensive risk tags.
 */
public final class EgressLogParsers {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    // Example: Dec 25 16:05:12 pihole dnsmasq[999]: query[A] api.tplinkra.com from 192.168.1.45
    private static final Pattern DNSMASQ_QUERY = Pattern.compile(
            "\\bquery\\[([A-Z0-9]+)]\\s+([A-Za-z0-9._-]+)\\s+from\\s+(\\d+\\.\\d+\\.\\d+\\.\\d+)\\b"
    );

    // Example: Dec 25 16:05:12 pihole dnsmasq[999]: gravity blocked ads.example.com is 0.0.0.0
    private static final Pattern DNSMASQ_BLOCKED = Pattern.compile(
            "\\b(?:gravity blocked|blacklisted|/etc/pihole/\\S+|config)\\s+([A-Za-z0-9._-]+)\\s+is\\s+(?:0\\.0\\.0\\.0|::|NODATA|NXDOMAIN)\\b"
    );

    // Example: Dec 25 16:05:12 router unbound: [123:0] info: 192.168.1.45 pool.ntp.org. A IN
    private static final Pattern UNBOUND_QUERY = Pattern.compile(
            "\\binfo:\\s+(\\d+\\.\\d+\\.\\d+\\.\\d+)\\s+([A-Za-z0-9._-]+?)\\.?\\s+([A-Z0-9]+)\\s+IN\\b"
    );

    // Example: SRC=192.168.1.45 DST=8.8.8.8 ... PROTO=TCP SPT=51234 DPT=853
    private static final Pattern NETFILTER_SRC = Pattern.compile("\\bSRC=(\\d+\\.\\d+\\.\\d+\\.\\d+)\\b");
    private static final Pattern NETFILTER_DST = Pattern.compile("\\bDST=(\\d+\\.\\d+\\.\\d+\\.\\d+)\\b");
    private static final Pattern NETFILTER_DPT = Pattern.compile("\\bDPT=(\\d+)\\b");

    private static final Set<String> DOH_DOT_BYPASS_DOMAINS = Set.of(
            "dns.google", "dns.google.com", "cloudflare-dns.com", "mozilla.cloudflare-dns.com",
            "one.one.one.one", "dns.quad9.net", "doh.opendns.com", "dns.adguard-dns.com",
            "dns.nextdns.io", "doh.cleanbrowsing.org"
    );

    private static final List<String> TUNNEL_OR_DDNS_SUFFIXES = List.of(
            ".ngrok.io", ".ngrok-free.app", ".ngrok.app", ".trycloudflare.com",
            ".duckdns.org", ".no-ip.com", ".no-ip.org", ".noip.com", ".dyndns.org",
            ".hopto.org", ".zapto.org", ".tailscale.com", ".zerotier.com", ".localtunnel.me"
    );

    private static final List<String> TELEMETRY_HINTS = List.of(
            "telemetry.", "metrics.", "analytics.", "crashlytics.", "app-measurement.com",
            "doubleclick.net", "google-analytics.com", "events.data.microsoft.com"
    );

    private static final Set<String> PIHOLE_V5_BLOCKED_CODES = Set.of(
            "1", "4", "5", "6", "7", "8", "9", "10", "11", "15", "16"
    );

    private EgressLogParsers() {
    }

    public static List<EgressObservationInput> parseAutoDetect(String raw, String defaultSourceLabel) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        String trimmed = raw.trim();
        if (trimmed.startsWith("{")) {
            List<EgressObservationInput> jsonParsed = parseJsonPayload(trimmed, defaultSourceLabel);
            if (!jsonParsed.isEmpty()) {
                return jsonParsed;
            }
        }
        return parseSyslogOrDnsmasq(raw, defaultSourceLabel != null ? defaultSourceLabel : "SYSLOG");
    }

    public static List<EgressObservationInput> parseJsonPayload(String json, String defaultSourceLabel) {
        Map<String, MutableObs> agg = new LinkedHashMap<>();
        try {
            JsonNode root = MAPPER.readTree(json);

            // 1. AdGuard Home /control/querylog -> {"data": [ { "client": "...", "question": {"name": "...", "type": "A"}, "reason": "..." } ]}
            if (root.has("data") && root.get("data").isArray() && !root.get("data").isEmpty()) {
                JsonNode first = root.get("data").get(0);
                if (first.isObject() && first.has("question")) {
                    for (JsonNode item : root.get("data")) {
                        String clientIp = textOrNull(item, "client");
                        JsonNode q = item.path("question");
                        String domain = normalizeDomain(textOrNull(q, "name"));
                        String qType = Optional.ofNullable(textOrNull(q, "type")).orElse("A");
                        String reason = Optional.ofNullable(textOrNull(item, "reason")).orElse("");
                        String action = reason.startsWith("Filtered") ? "BLOCKED" : "ALLOWED";
                        accumulate(agg, clientIp, domain, qType, action, "ADGUARD");
                    }
                    return finalizeAgg(agg);
                }

                // 2. Pi-hole v5 /admin/api.php?getAllQueries -> {"data": [ ["ts", "A", "domain", "clientIp", "status", ...] ]}
                if (first.isArray() && first.size() >= 5) {
                    for (JsonNode row : root.get("data")) {
                        if (row.size() < 5) {
                            continue;
                        }
                        String qType = row.get(1).asText("A");
                        String domain = normalizeDomain(row.get(2).asText(""));
                        String clientIp = row.get(3).asText("");
                        String statusCode = row.get(4).asText("2");
                        String action = PIHOLE_V5_BLOCKED_CODES.contains(statusCode) ? "BLOCKED" : "ALLOWED";
                        accumulate(agg, clientIp, domain, qType, action, "PIHOLE");
                    }
                    return finalizeAgg(agg);
                }
            }

            // 3. Pi-hole v6 /api/queries -> {"queries": [ { "domain": "...", "type": "A", "client": {"ip": "..."}, "status": "..." } ]}
            if (root.has("queries") && root.get("queries").isArray()) {
                for (JsonNode q : root.get("queries")) {
                    String domain = normalizeDomain(textOrNull(q, "domain"));
                    String qType = Optional.ofNullable(textOrNull(q, "type")).orElse("A");
                    String clientIp = q.path("client").isObject()
                            ? textOrNull(q.path("client"), "ip")
                            : textOrNull(q, "client");
                    String status = Optional.ofNullable(textOrNull(q, "status")).orElse("FORWARDED").toUpperCase(Locale.ROOT);
                    boolean blocked = status.contains("GRAVITY") || status.contains("BLACK")
                            || status.contains("DENY") || status.contains("REGEX") || status.contains("BLOCKED");
                    accumulate(agg, clientIp, domain, qType, blocked ? "BLOCKED" : "ALLOWED",
                            defaultSourceLabel != null ? defaultSourceLabel : "PIHOLE");
                }
                return finalizeAgg(agg);
            }
        } catch (Exception ignored) {
            // Fall through to NDJSON or line-by-line parsing
        }

        // Try NDJSON (AdGuard querylog.json file has one JSON object per line: {"IP":"192.168.1.20","QH":"example.com","QT":"A","Result":{"IsFiltered":true}})
        for (String rawLine : json.split("\\R")) {
            String line = rawLine.trim();
            if (!line.startsWith("{")) {
                continue;
            }
            try {
                JsonNode obj = MAPPER.readTree(line);
                String clientIp = Optional.ofNullable(textOrNull(obj, "IP")).orElseGet(() -> textOrNull(obj, "client"));
                String domain = normalizeDomain(Optional.ofNullable(textOrNull(obj, "QH"))
                        .orElseGet(() -> textOrNull(obj.path("question"), "name")));
                String qType = Optional.ofNullable(textOrNull(obj, "QT")).orElse("A");
                boolean filtered = obj.path("Result").path("IsFiltered").asBoolean(false)
                        || Optional.ofNullable(textOrNull(obj, "reason")).orElse("").startsWith("Filtered");
                accumulate(agg, clientIp, domain, qType, filtered ? "BLOCKED" : "ALLOWED", "ADGUARD");
            } catch (Exception ignored) {
            }
        }
        return finalizeAgg(agg);
    }

    public static List<EgressObservationInput> parseSyslogOrDnsmasq(String content, String sourceLabel) {
        if (content == null || content.isBlank()) {
            return List.of();
        }
        Map<String, MutableObs> agg = new LinkedHashMap<>();
        String lastQueriedDomain = null;
        String lastQueriedClientIp = null;
        String lastQueriedType = "A";

        for (String rawLine : content.split("\\R")) {
            String line = rawLine.trim();
            if (line.isEmpty()) {
                continue;
            }

            Matcher dm = DNSMASQ_QUERY.matcher(line);
            if (dm.find()) {
                String qType = dm.group(1);
                String domain = normalizeDomain(dm.group(2));
                String clientIp = dm.group(3);
                lastQueriedDomain = domain;
                lastQueriedClientIp = clientIp;
                lastQueriedType = qType;
                accumulate(agg, clientIp, domain, qType, "ALLOWED", sourceLabel);
                continue;
            }

            Matcher bm = DNSMASQ_BLOCKED.matcher(line);
            if (bm.find()) {
                String blockedDomain = normalizeDomain(bm.group(1));
                if (blockedDomain != null && blockedDomain.equals(lastQueriedDomain) && lastQueriedClientIp != null) {
                    // Convert the immediately preceding ALLOWED query hit into BLOCKED
                    downgradeAllowedAndRecordBlocked(agg, lastQueriedClientIp, blockedDomain, lastQueriedType, sourceLabel);
                }
                continue;
            }

            Matcher um = UNBOUND_QUERY.matcher(line);
            if (um.find()) {
                String clientIp = um.group(1);
                String domain = normalizeDomain(um.group(2));
                String qType = um.group(3);
                accumulate(agg, clientIp, domain, qType, "ALLOWED", sourceLabel);
                continue;
            }

            // Router Netfilter / iptables / UFW forward log line
            Matcher srcM = NETFILTER_SRC.matcher(line);
            Matcher dstM = NETFILTER_DST.matcher(line);
            if (srcM.find() && dstM.find()) {
                String srcIp = srcM.group(1);
                String dstIp = dstM.group(1);
                if (ScanSafetyPolicy.isPrivateLanIpv4(srcIp) && !ScanSafetyPolicy.isPrivateLanIpv4(dstIp)) {
                    Matcher dptM = NETFILTER_DPT.matcher(line);
                    int dpt = dptM.find() ? Integer.parseInt(dptM.group(1)) : 0;
                    boolean blocked = line.contains("BLOCK") || line.contains("DROP") || line.contains("REJECT");
                    if (dpt == 853) {
                        accumulateWithExplicitRisk(
                                agg, srcIp, "dot-bypass-" + dstIp, "DOT:853",
                                blocked ? "BLOCKED" : "ALLOWED", sourceLabel, "ENCRYPTED_DNS_BYPASS"
                        );
                    } else {
                        String label = dpt > 0 ? ("direct-ip-" + dstIp + "-port-" + dpt) : ("direct-ip-" + dstIp);
                        accumulate(agg, srcIp, label, "FLOW", blocked ? "BLOCKED" : "ALLOWED", sourceLabel);
                    }
                }
            }
        }
        return finalizeAgg(agg);
    }

    public static String classifyDomainRisk(String rawDomain) {
        if (rawDomain == null || rawDomain.isBlank()) {
            return null;
        }
        String d = rawDomain.toLowerCase(Locale.ROOT);
        if (d.startsWith("dot-bypass-") || DOH_DOT_BYPASS_DOMAINS.contains(d)) {
            return "ENCRYPTED_DNS_BYPASS";
        }
        for (String doh : DOH_DOT_BYPASS_DOMAINS) {
            if (d.endsWith("." + doh)) {
                return "ENCRYPTED_DNS_BYPASS";
            }
        }
        for (String suffix : TUNNEL_OR_DDNS_SUFFIXES) {
            if (d.endsWith(suffix) || d.equals(suffix.substring(1))) {
                return "CLOUD_TUNNEL_OR_DDNS";
            }
        }
        if (!d.endsWith(".arpa") && !d.startsWith("_") && hasSuspiciousHighEntropyLabel(d)) {
            return "SUSPICIOUS_HIGH_ENTROPY";
        }
        for (String th : TELEMETRY_HINTS) {
            if (d.contains(th)) {
                return "TELEMETRY_OR_TRACKER";
            }
        }
        return null;
    }

    static String normalizeDomain(String raw) {
        if (raw == null) {
            return null;
        }
        String d = raw.trim().toLowerCase(Locale.ROOT);
        while (d.endsWith(".")) {
            d = d.substring(0, d.length() - 1);
        }
        if (d.isEmpty() || d.endsWith(".local") || d.endsWith(".lan") || d.endsWith(".in-addr.arpa") || d.endsWith(".ip6.arpa")) {
            return null;
        }
        return d.contains(".") || d.startsWith("direct-ip-") || d.startsWith("dot-bypass-") ? d : null;
    }

    private static boolean hasSuspiciousHighEntropyLabel(String domain) {
        String[] labels = domain.split("\\.");
        for (String label : labels) {
            if (label.length() >= 30) {
                long distinctChars = label.chars().distinct().count();
                long digits = label.chars().filter(Character::isDigit).count();
                if (distinctChars >= 14 && digits >= 6) {
                    return true;
                }
            }
        }
        return false;
    }

    private static String textOrNull(JsonNode node, String field) {
        if (node == null || !node.hasNonNull(field)) {
            return null;
        }
        String v = node.get(field).asText();
        return (v == null || v.isBlank()) ? null : v.trim();
    }

    private static void accumulate(
            Map<String, MutableObs> agg,
            String clientIp,
            String domain,
            String queryType,
            String action,
            String source
    ) {
        if (!ScanSafetyPolicy.isValidIpv4(clientIp) || domain == null || domain.isBlank()) {
            return;
        }
        String risk = classifyDomainRisk(domain);
        accumulateWithExplicitRisk(agg, clientIp, domain, queryType, action, source, risk);
    }

    private static void accumulateWithExplicitRisk(
            Map<String, MutableObs> agg,
            String clientIp,
            String domain,
            String queryType,
            String action,
            String source,
            String riskTag
    ) {
        String key = clientIp + "|" + domain + "|" + action;
        MutableObs existing = agg.get(key);
        if (existing == null) {
            agg.put(key, new MutableObs(clientIp, domain, queryType, action, source, riskTag, 1));
        } else {
            existing.count++;
        }
    }

    private static void downgradeAllowedAndRecordBlocked(
            Map<String, MutableObs> agg,
            String clientIp,
            String domain,
            String queryType,
            String source
    ) {
        String allowedKey = clientIp + "|" + domain + "|ALLOWED";
        MutableObs allowed = agg.get(allowedKey);
        if (allowed != null) {
            allowed.count--;
            if (allowed.count <= 0) {
                agg.remove(allowedKey);
            }
        }
        accumulate(agg, clientIp, domain, queryType, "BLOCKED", source);
    }

    private static List<EgressObservationInput> finalizeAgg(Map<String, MutableObs> agg) {
        List<EgressObservationInput> out = new ArrayList<>(agg.size());
        for (MutableObs m : agg.values()) {
            if (m.count > 0) {
                out.add(new EgressObservationInput(
                        m.clientIp, m.domain, m.queryType, m.action, m.source, m.riskTag, m.count
                ));
            }
        }
        return out;
    }

    private static final class MutableObs {
        final String clientIp;
        final String domain;
        final String queryType;
        final String action;
        final String source;
        final String riskTag;
        int count;

        MutableObs(String clientIp, String domain, String queryType, String action, String source, String riskTag, int count) {
            this.clientIp = clientIp;
            this.domain = domain;
            this.queryType = queryType;
            this.action = action;
            this.source = source;
            this.riskTag = riskTag;
            this.count = count;
        }
    }
}

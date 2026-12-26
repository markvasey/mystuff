package com.markvasey.networkexplorer.service;

import com.markvasey.networkexplorer.repository.NetworkRepository;
import com.markvasey.networkexplorer.repository.NetworkRepository.ObservedServiceInput;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.StringReader;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure, side-effect-free parsers for standard Linux network discovery & audit outputs.
 */
public final class CliOutputParsers {

    public record ArpEntry(String ipAddress, String macAddress, String vendor) {
    }

    public record MdnsAdvertisement(
            String ipAddress,
            String hostname,
            String friendlyName,
            String serviceType,
            int port,
            String txtDetail
    ) {
    }

    public record LocalInterfaceAddress(String interfaceName, String ipAddress, int prefixLength) {
    }

    private static final Pattern IP_ADDR_LINE = Pattern.compile(
            "^\\d+:\\s+(\\S+)\\s+inet\\s+(\\d+\\.\\d+\\.\\d+\\.\\d+)/(\\d+)\\b.*"
    );

    private static final Pattern PROCESS_NAME_IN_SS = Pattern.compile("users:\\(\\(\"([^\"]+)\"");

    private CliOutputParsers() {
    }

    /**
     * Parses `ip -4 neigh show` lines, e.g.:
     * `192.168.1.1 dev wlan0 lladdr aa:bb:cc:dd:ee:ff REACHABLE`
     */
    public static List<ArpEntry> parseIpNeigh(String output) {
        if (output == null || output.isBlank()) {
            return List.of();
        }
        List<ArpEntry> results = new ArrayList<>();
        for (String rawLine : output.split("\\R")) {
            String line = rawLine.trim();
            if (line.isEmpty() || line.endsWith("FAILED") || line.endsWith("INCOMPLETE")) {
                continue;
            }
            String[] tokens = line.split("\\s+");
            if (tokens.length < 4 || !ScanSafetyPolicy.isValidIpv4(tokens[0])) {
                continue;
            }
            String ip = tokens[0];
            String mac = null;
            for (int i = 1; i < tokens.length - 1; i++) {
                if ("lladdr".equals(tokens[i])) {
                    mac = NetworkRepository.normalizeMac(tokens[i + 1]);
                    break;
                }
            }
            if (mac != null) {
                results.add(new ArpEntry(ip, mac, null));
            }
        }
        return results;
    }

    /**
     * Parses `arp-scan --localnet -q` or standard tab-separated `arp-scan` lines:
     * `192.168.1.25\t3c:2a:f4:11:22:33\tBrother Industries, LTD.`
     */
    public static List<ArpEntry> parseArpScan(String output) {
        if (output == null || output.isBlank()) {
            return List.of();
        }
        List<ArpEntry> results = new ArrayList<>();
        for (String rawLine : output.split("\\R")) {
            String line = rawLine.trim();
            if (line.isEmpty()) {
                continue;
            }
            String[] parts = line.split("\\t+");
            if (parts.length >= 2 && ScanSafetyPolicy.isValidIpv4(parts[0])) {
                String mac = NetworkRepository.normalizeMac(parts[1]);
                if (mac != null) {
                    String vendor = parts.length >= 3 ? parts[2].trim() : null;
                    if (vendor != null && vendor.startsWith("(Unknown")) {
                        vendor = null;
                    }
                    results.add(new ArpEntry(parts[0].trim(), mac, vendor));
                }
            }
        }
        return results;
    }

    /**
     * Parses `avahi-browse -artp` parsable resolved lines (`=...`), e.g.:
     * `=;wlan0;IPv4;Living\032Room\032TV;_googlecast._tcp;local;chromecast.local;192.168.1.40;8009;"fn=Living Room TV"`
     */
    public static List<MdnsAdvertisement> parseAvahiBrowse(String output) {
        if (output == null || output.isBlank()) {
            return List.of();
        }
        List<MdnsAdvertisement> results = new ArrayList<>();
        for (String rawLine : output.split("\\R")) {
            String line = rawLine.trim();
            if (!line.startsWith("=;")) {
                continue;
            }
            String[] cols = line.split(";", 10);
            if (cols.length < 9) {
                continue;
            }
            String address = cols[7].trim();
            if (!ScanSafetyPolicy.isValidIpv4(address)) {
                continue;
            }
            String friendlyName = decodeAvahiEscapes(cols[3]);
            String serviceType = cols[4].trim();
            String hostname = stripTrailingDotLocal(decodeAvahiEscapes(cols[6]));
            int port = 0;
            try {
                port = Integer.parseInt(cols[8].trim());
            } catch (NumberFormatException ignored) {
            }
            String txt = cols.length >= 10 ? cols[9].trim() : null;
            results.add(new MdnsAdvertisement(address, hostname, friendlyName, serviceType, port, txt));
        }
        return results;
    }

    /**
     * Parses `ip -4 -o addr show` lines to find active non-loopback IPv4 interfaces.
     */
    public static List<LocalInterfaceAddress> parseLocalIpv4Addresses(String output) {
        if (output == null || output.isBlank()) {
            return List.of();
        }
        List<LocalInterfaceAddress> list = new ArrayList<>();
        for (String rawLine : output.split("\\R")) {
            Matcher m = IP_ADDR_LINE.matcher(rawLine.trim());
            if (m.matches()) {
                String iface = m.group(1);
                String ip = m.group(2);
                int prefix = Integer.parseInt(m.group(3));
                if (!"lo".equals(iface) && !ip.startsWith("127.")) {
                    list.add(new LocalInterfaceAddress(iface, ip, prefix));
                }
            }
        }
        return list;
    }

    /**
     * Parses `ss -tulnpH` (or with header) to audit local workstation listening ports and bind scope.
     */
    public static List<ObservedServiceInput> parseSsListeners(String output) {
        if (output == null || output.isBlank()) {
            return List.of();
        }
        Map<String, ObservedServiceInput> dedup = new LinkedHashMap<>();
        for (String rawLine : output.split("\\R")) {
            String line = rawLine.trim();
            if (line.isEmpty() || line.startsWith("Netid")) {
                continue;
            }
            String[] cols = line.split("\\s+", 7);
            if (cols.length < 5) {
                continue;
            }
            String netid = cols[0].toUpperCase(Locale.ROOT);
            if (!netid.startsWith("TCP") && !netid.startsWith("UDP")) {
                continue;
            }
            String transport = netid.startsWith("TCP") ? "TCP" : "UDP";
            String state = cols[1];
            if ("TCP".equals(transport) && !"LISTEN".equalsIgnoreCase(state)) {
                continue;
            }

            String localAddrPort = cols[4];
            int colonIdx = localAddrPort.lastIndexOf(':');
            if (colonIdx <= 0 || colonIdx == localAddrPort.length() - 1) {
                continue;
            }
            String hostPart = localAddrPort.substring(0, colonIdx);
            int port;
            try {
                port = Integer.parseInt(localAddrPort.substring(colonIdx + 1));
            } catch (NumberFormatException e) {
                continue;
            }

            String bindScope = isLoopbackBind(hostPart) ? "LOOPBACK_ONLY" : "LAN_EXPOSED";
            String process = null;
            if (cols.length >= 7) {
                Matcher pm = PROCESS_NAME_IN_SS.matcher(cols[6]);
                if (pm.find()) {
                    process = pm.group(1);
                }
            }
            String serviceName = process != null ? process : ScanSafetyPolicy.wellKnownServiceName(port);
            String detail = "Bound to " + hostPart + (process != null ? " (" + process + ")" : "");
            String key = transport + ":" + port + ":" + serviceName;

            ObservedServiceInput existing = dedup.get(key);
            // If a port listens on both loopback and wildcard/LAN, preserve LAN_EXPOSED so it gets audited
            if (existing == null || ("LOOPBACK_ONLY".equals(existing.bindScope()) && "LAN_EXPOSED".equals(bindScope))) {
                dedup.put(key, new ObservedServiceInput("LOCAL_SS", transport, port, serviceName, detail, bindScope));
            }
        }
        return List.copyOf(dedup.values());
    }

    /**
     * Securely parses `nmap -oX -` XML output into observed open services.
     */
    public static List<ObservedServiceInput> parseNmapXml(String xml) {
        if (xml == null || xml.isBlank() || !xml.contains("<nmaprun")) {
            return List.of();
        }
        try {
            DocumentBuilderFactory dbf = DocumentBuilderFactory.newInstance();
            dbf.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            dbf.setFeature("http://apache.org/xml/features/disallow-doctype-decl", false);
            dbf.setFeature("http://xml.org/sax/features/external-general-entities", false);
            dbf.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            dbf.setXIncludeAware(false);
            dbf.setExpandEntityReferences(false);

            DocumentBuilder builder = dbf.newDocumentBuilder();
            builder.setEntityResolver((publicId, systemId) -> new InputSource(new StringReader("")));
            Document doc = builder.parse(new InputSource(new StringReader(xml)));

            List<ObservedServiceInput> services = new ArrayList<>();
            NodeList portNodes = doc.getElementsByTagName("port");
            for (int i = 0; i < portNodes.getLength(); i++) {
                Element portEl = (Element) portNodes.item(i);
                String protocol = portEl.getAttribute("protocol").toUpperCase(Locale.ROOT);
                int portId = Integer.parseInt(portEl.getAttribute("portid"));

                NodeList stateNodes = portEl.getElementsByTagName("state");
                if (stateNodes.getLength() == 0) {
                    continue;
                }
                String state = ((Element) stateNodes.item(0)).getAttribute("state");
                if (!"open".equalsIgnoreCase(state)) {
                    continue;
                }

                String serviceName = ScanSafetyPolicy.wellKnownServiceName(portId);
                List<String> details = new ArrayList<>();

                NodeList svcNodes = portEl.getElementsByTagName("service");
                if (svcNodes.getLength() > 0) {
                    Element svcEl = (Element) svcNodes.item(0);
                    String rawName = svcEl.getAttribute("name");
                    if (rawName != null && !rawName.isBlank()) {
                        serviceName = rawName;
                    }
                    String product = svcEl.getAttribute("product");
                    String version = svcEl.getAttribute("version");
                    String banner = ((product != null ? product : "") + " " + (version != null ? version : "")).trim();
                    if (!banner.isEmpty()) {
                        details.add(banner);
                    }
                }

                NodeList scriptNodes = portEl.getElementsByTagName("script");
                for (int s = 0; s < scriptNodes.getLength(); s++) {
                    Element scriptEl = (Element) scriptNodes.item(s);
                    String id = scriptEl.getAttribute("id");
                    String out = scriptEl.getAttribute("output");
                    if (out != null && !out.isBlank()) {
                        String compact = out.replaceAll("\\s+", " ").trim();
                        if (compact.length() > 120) {
                            compact = compact.substring(0, 117) + "...";
                        }
                        details.add(id + ": " + compact);
                    }
                }

                services.add(new ObservedServiceInput(
                        "PORT_SCAN",
                        protocol.isBlank() ? "TCP" : protocol,
                        portId,
                        serviceName,
                        details.isEmpty() ? null : String.join(" | ", details),
                        "LAN_EXPOSED"
                ));
            }
            return services;
        } catch (Exception e) {
            return List.of();
        }
    }

    static String decodeAvahiEscapes(String raw) {
        if (raw == null || raw.isEmpty()) {
            return raw;
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == '\\' && i + 3 < raw.length()
                    && Character.isDigit(raw.charAt(i + 1))
                    && Character.isDigit(raw.charAt(i + 2))
                    && Character.isDigit(raw.charAt(i + 3))) {
                int code = Integer.parseInt(raw.substring(i + 1, i + 4));
                sb.append((char) code);
                i += 3;
            } else {
                sb.append(c);
            }
        }
        return sb.toString().trim();
    }

    private static String stripTrailingDotLocal(String host) {
        if (host == null) {
            return null;
        }
        return host.endsWith(".") ? host.substring(0, host.length() - 1) : host;
    }

    /**
     * Parses `getent hosts <ip1> <ip2> ...` reverse-DNS PTR lines, e.g.:
     * `192.168.1.16    TapoBackGarden.example.isp` -> `192.168.1.16` -> `TapoBackGarden`
     */
    public static Map<String, String> parseGetentHosts(String output) {
        if (output == null || output.isBlank()) {
            return Map.of();
        }
        Map<String, String> map = new LinkedHashMap<>();
        for (String rawLine : output.split("\\R")) {
            String line = rawLine.trim();
            if (line.isEmpty()) {
                continue;
            }
            String[] parts = line.split("\\s+");
            if (parts.length >= 2 && ScanSafetyPolicy.isValidIpv4(parts[0])) {
                String fqdn = parts[1].trim();
                if (ScanSafetyPolicy.isValidIpv4(fqdn)) {
                    continue;
                }
                int dot = fqdn.indexOf('.');
                String shortHost = dot > 0 ? fqdn.substring(0, dot) : fqdn;
                if (!shortHost.isBlank() && !"localhost".equalsIgnoreCase(shortHost)) {
                    map.put(parts[0].trim(), shortHost);
                }
            }
        }
        return map;
    }

    private static boolean isLoopbackBind(String hostPart) {
        String h = hostPart.toLowerCase(Locale.ROOT);
        if (h.contains("%")) {
            h = h.substring(0, h.indexOf('%'));
        }
        return h.startsWith("127.")
                || h.startsWith("[::ffff:127.")
                || h.startsWith("::ffff:127.")
                || "[::1]".equals(h)
                || "::1".equals(h)
                || "localhost".equals(h);
    }
}

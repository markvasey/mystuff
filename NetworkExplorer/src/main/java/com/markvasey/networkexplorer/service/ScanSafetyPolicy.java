package com.markvasey.networkexplorer.service;

import com.markvasey.networkexplorer.model.DeviceRecord;
import com.markvasey.networkexplorer.model.ScanProfile;
import com.markvasey.networkexplorer.repository.NetworkRepository;
import org.springframework.stereotype.Component;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Enforces non-bypassable safety interlocks so scans never overwhelm or crash
 * older/fragile devices (vintage printers, embedded RTOS stacks, legacy IoT),
 * and ensures opt-in Nuclei misconfiguration checks remain non-destructive and LAN-only.
 */
@Component
public class ScanSafetyPolicy {

    private static final Pattern IPV4_LITERAL = Pattern.compile(
            "^(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)(\\.(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)){3}$"
    );

    /**
     * Ports notorious for crashing older network printers or causing garbage printouts
     * (9100 = HP JetDirect raw socket, 515 = LPD line printer daemon).
     */
    public static final Set<Integer> FORBIDDEN_CRASH_PORTS = Set.of(9100, 515);

    /**
     * Curated 20 high-signal security/management TCP ports for polite SAFE_GENTLE checks.
     */
    public static final List<Integer> SAFE_GENTLE_PORTS = List.of(
            21, 22, 23, 53, 80, 139, 443, 445, 554, 631,
            1883, 3389, 5000, 5001, 5900, 8000, 8080, 8443, 8883, 62078
    );

    public static final List<Integer> STANDARD_EXTRA_PORTS = List.of(
            25, 110, 111, 143, 389, 636, 993, 995, 1433, 2049,
            2375, 3000, 3306, 5432, 6379, 8081, 8082, 8123, 9000, 9090
    );

    public static final Set<Integer> WEB_ADMIN_PORTS = Set.of(
            80, 443, 3000, 5000, 5001, 8000, 8080, 8081, 8082, 8123, 8443, 9000, 9090
    );

    public static final Set<Integer> HTTPS_WEB_PORTS = Set.of(443, 5001, 8443);

    public static final String SAFE_STANDARD_NSE_SCRIPTS =
            "ssl-cert,http-title,smb-protocols,ssh2-enum-algos";

    public static final String SAFE_NUCLEI_INCLUDE_TAGS =
            "misconfig,exposure,panel,ssl,default-login";

    public static final String SAFE_NUCLEI_EXCLUDE_TAGS =
            "dos,fuzz,intrusive,brute,rce,sqli";

    private static final Set<String> FRAGILE_MDNS_SERVICES = Set.of(
            "_ipp._tcp", "_ipps._tcp", "_printer._tcp", "_pdl-datastream._tcp", "_scanner._tcp"
    );

    private static final List<String> FRAGILE_VENDOR_KEYWORDS = List.of(
            "hewlett", "hp ", "brother", "epson", "canon", "lexmark", "xerox", "kyocera", "ricoh", "konica", "zebra",
            "bambu", "octoprint", "prusa", "creality", "blackarmor"
    );

    private static final List<Path> SYSTEM_OUI_FILES = List.of(
            Path.of("/usr/share/arp-scan/ieee-oui.txt"),
            Path.of("/usr/share/nmap/nmap-mac-prefixes"),
            Path.of("/usr/share/ieee-data/oui.txt")
    );

    private static final Pattern COMPACT_OUI_LINE = Pattern.compile("^([0-9A-Fa-f]{6})\\s+(.+)$");
    private static final Pattern IEEE_HEX_OUI_LINE = Pattern.compile("^([0-9A-Fa-f]{2}-[0-9A-Fa-f]{2}-[0-9A-Fa-f]{2})\\s+\\(hex\\)\\s+(.+)$");

    private static final Map<String, String> COMMON_OUI_HINTS = Map.ofEntries(
            Map.entry("B8:27:EB", "Raspberry Pi Foundation"),
            Map.entry("DC:A6:32", "Raspberry Pi Trading"),
            Map.entry("E4:5F:01", "Raspberry Pi Trading"),
            Map.entry("00:17:88", "Philips Hue (Signify)"),
            Map.entry("EC:B5:FA", "Philips Hue (Signify)"),
            Map.entry("3C:84:6A", "TP-Link"),
            Map.entry("50:C7:BF", "TP-Link"),
            Map.entry("B0:BE:76", "TP-Link"),
            Map.entry("6C:5A:B0", "TP-Link"),
            Map.entry("EC:75:0C", "TP-Link Systems Inc."),
            Map.entry("80:69:1A", "Belkin / Linksys"),
            Map.entry("9C:C7:D3", "AzureWave Technology Inc."),
            Map.entry("A0:85:E3", "Espressif Inc."),
            Map.entry("E8:F4:08", "Intel Corporate"),
            Map.entry("24:41:8C", "Intel Corporate"),
            Map.entry("00:10:75", "Seagate Technology"),
            Map.entry("F0:9F:C2", "Ubiquiti"),
            Map.entry("74:83:C2", "Ubiquiti"),
            Map.entry("44:D9:E7", "Ubiquiti"),
            Map.entry("00:11:32", "Synology"),
            Map.entry("00:1D:AA", "DrayTek"),
            Map.entry("00:80:77", "Brother Industries"),
            Map.entry("30:05:5C", "Brother Industries"),
            Map.entry("3C:2A:F4", "Brother Industries"),
            Map.entry("00:1E:0B", "Hewlett Packard"),
            Map.entry("A0:B3:CC", "Hewlett Packard"),
            Map.entry("00:26:AB", "Seiko Epson")
    );

    private volatile Map<String, String> systemOuiCache;

    public List<Integer> allowedPortsFor(ScanProfile profile, boolean fragile) {
        if (profile == null || profile == ScanProfile.PASSIVE_ONLY) {
            return List.of();
        }
        ScanProfile effective = (fragile && profile == ScanProfile.STANDARD_AUDIT)
                ? ScanProfile.SAFE_GENTLE
                : profile;

        Set<Integer> ports = new LinkedHashSet<>(SAFE_GENTLE_PORTS);
        if (effective == ScanProfile.STANDARD_AUDIT) {
            ports.addAll(STANDARD_EXTRA_PORTS);
        }
        ports.removeAll(FORBIDDEN_CRASH_PORTS);
        return List.copyOf(ports);
    }

    public Optional<List<String>> buildSafeNmapCommand(
            String nmapBinary,
            String targetIp,
            ScanProfile profile,
            boolean fragile
    ) {
        if (nmapBinary == null || nmapBinary.isBlank() || !isValidIpv4(targetIp)) {
            return Optional.empty();
        }
        List<Integer> ports = allowedPortsFor(profile, fragile);
        if (ports.isEmpty()) {
            return Optional.empty();
        }

        String portSpec = ports.stream()
                .filter(p -> !FORBIDDEN_CRASH_PORTS.contains(p))
                .map(String::valueOf)
                .collect(Collectors.joining(","));

        ScanProfile effective = (fragile && profile == ScanProfile.STANDARD_AUDIT)
                ? ScanProfile.SAFE_GENTLE
                : profile;

        List<String> cmd = new ArrayList<>();
        cmd.add(nmapBinary);
        cmd.add("-n");
        cmd.add("-Pn");
        cmd.add("-sT");

        if (effective == ScanProfile.SAFE_GENTLE) {
            cmd.add("-T2");
            cmd.add("--max-rate");
            cmd.add("15");
            cmd.add("--max-parallelism");
            cmd.add("2");
            cmd.add("--max-retries");
            cmd.add("1");
            cmd.add("--host-timeout");
            cmd.add("15s");
        } else {
            cmd.add("-T3");
            cmd.add("--max-rate");
            cmd.add("40");
            cmd.add("--max-parallelism");
            cmd.add("6");
            cmd.add("--max-retries");
            cmd.add("1");
            cmd.add("--host-timeout");
            cmd.add("25s");
            cmd.add("-sV");
            cmd.add("--version-light");
            cmd.add("--script");
            cmd.add(SAFE_STANDARD_NSE_SCRIPTS);
        }

        cmd.add("-p");
        cmd.add(portSpec);
        cmd.add("-oX");
        cmd.add("-");
        cmd.add(targetIp.trim());
        return Optional.of(List.copyOf(cmd));
    }

    /**
     * Builds a strictly defensive, low-rate Nuclei web-admin misconfiguration command.
     * Requires explicit per-device opt-in, STANDARD_AUDIT profile, non-fragile flag,
     * and an RFC1918 private LAN IPv4 address.
     */
    public Optional<List<String>> buildSafeNucleiCommand(
            String nucleiBinary,
            DeviceRecord device,
            int webPort
    ) {
        if (nucleiBinary == null || nucleiBinary.isBlank() || device == null) {
            return Optional.empty();
        }
        if (!device.nucleiOptIn() || device.fragile() || device.scanProfile() != ScanProfile.STANDARD_AUDIT) {
            return Optional.empty();
        }
        String ip = device.currentIp();
        if (!isPrivateLanIpv4(ip) || !WEB_ADMIN_PORTS.contains(webPort) || FORBIDDEN_CRASH_PORTS.contains(webPort)) {
            return Optional.empty();
        }

        String scheme = HTTPS_WEB_PORTS.contains(webPort) ? "https" : "http";
        String targetUrl = scheme + "://" + ip.trim() + ":" + webPort;

        return Optional.of(List.of(
                nucleiBinary,
                "-u", targetUrl,
                "-tags", SAFE_NUCLEI_INCLUDE_TAGS,
                "-etags", SAFE_NUCLEI_EXCLUDE_TAGS,
                "-rl", "10",
                "-c", "2",
                "-timeout", "5",
                "-retries", "1",
                "-duc",
                "-nc",
                "-silent",
                "-jsonl"
        ));
    }

    public static boolean isValidIpv4(String ip) {
        return ip != null && IPV4_LITERAL.matcher(ip.trim()).matches();
    }

    /**
     * Allows only RFC1918 private LAN subnets (10/8, 172.16/12, 192.168/16) and loopback (127/8).
     */
    public static boolean isPrivateLanIpv4(String ip) {
        if (!isValidIpv4(ip)) {
            return false;
        }
        String[] parts = ip.trim().split("\\.");
        int o1 = Integer.parseInt(parts[0]);
        int o2 = Integer.parseInt(parts[1]);
        if (o1 == 10 || o1 == 127) {
            return true;
        }
        if (o1 == 192 && o2 == 168) {
            return true;
        }
        return o1 == 172 && o2 >= 16 && o2 <= 31;
    }

    public boolean isRandomizedMac(String mac) {
        String normalized = NetworkRepository.normalizeMac(mac);
        if (normalized == null) {
            return false;
        }
        int firstOctet = Integer.parseInt(normalized.substring(0, 2), 16);
        boolean locallyAdministered = (firstOctet & 0x02) != 0;
        boolean multicast = (firstOctet & 0x01) != 0;
        return locallyAdministered && !multicast;
    }

    public String lookupVendorHint(String mac) {
        String normalized = NetworkRepository.normalizeMac(mac);
        if (normalized == null) {
            return null;
        }
        String prefix = normalized.substring(0, 8);
        String curated = COMMON_OUI_HINTS.get(prefix);
        if (curated != null) {
            return curated;
        }
        return getSystemOuiMap().get(prefix);
    }

    private Map<String, String> getSystemOuiMap() {
        Map<String, String> cached = systemOuiCache;
        if (cached != null) {
            return cached;
        }
        synchronized (this) {
            if (systemOuiCache == null) {
                systemOuiCache = loadSystemOuiFiles(SYSTEM_OUI_FILES);
            }
            return systemOuiCache;
        }
    }

    static Map<String, String> loadSystemOuiFiles(List<Path> paths) {
        Map<String, String> map = new HashMap<>(40_000);
        for (Path path : paths) {
            if (path == null || !Files.isReadable(path)) {
                continue;
            }
            try (BufferedReader reader = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
                String line;
                while ((line = reader.readLine()) != null) {
                    parseOuiLine(line, map);
                }
            } catch (IOException ignored) {
            }
        }
        return Collections.unmodifiableMap(map);
    }

    static void parseOuiLine(String rawLine, Map<String, String> target) {
        if (rawLine == null || rawLine.isBlank()) {
            return;
        }
        String trimmed = rawLine.trim();
        if (trimmed.startsWith("#")) {
            return;
        }
        Matcher compact = COMPACT_OUI_LINE.matcher(trimmed);
        if (compact.matches()) {
            String hex = compact.group(1).toUpperCase(Locale.ROOT);
            String vendor = compact.group(2).trim();
            if (!vendor.isEmpty()) {
                String key = hex.substring(0, 2) + ":" + hex.substring(2, 4) + ":" + hex.substring(4, 6);
                target.putIfAbsent(key, vendor);
            }
            return;
        }
        Matcher ieee = IEEE_HEX_OUI_LINE.matcher(trimmed);
        if (ieee.matches()) {
            String key = ieee.group(1).toUpperCase(Locale.ROOT).replace('-', ':');
            String vendor = ieee.group(2).trim();
            if (!vendor.isEmpty()) {
                target.putIfAbsent(key, vendor);
            }
        }
    }

    public boolean isFragileDeviceHint(
            String vendor,
            String hostname,
            String mdnsName,
            Collection<String> mdnsServiceTypes
    ) {
        if (mdnsServiceTypes != null) {
            for (String svc : mdnsServiceTypes) {
                if (svc != null && FRAGILE_MDNS_SERVICES.contains(svc.toLowerCase(Locale.ROOT))) {
                    return true;
                }
            }
        }
        String combined = ((vendor != null ? vendor : "") + " "
                + (hostname != null ? hostname : "") + " "
                + (mdnsName != null ? mdnsName : "")).toLowerCase(Locale.ROOT);
        for (String kw : FRAGILE_VENDOR_KEYWORDS) {
            if (combined.contains(kw)) {
                return true;
            }
        }
        return false;
    }

    public static String wellKnownServiceName(int port) {
        return switch (port) {
            case 21 -> "ftp";
            case 22 -> "ssh";
            case 23 -> "telnet";
            case 25 -> "smtp";
            case 53 -> "dns";
            case 80 -> "http";
            case 110 -> "pop3";
            case 111 -> "rpcbind";
            case 139 -> "netbios-ssn";
            case 143 -> "imap";
            case 389 -> "ldap";
            case 443 -> "https";
            case 445 -> "microsoft-ds";
            case 554 -> "rtsp";
            case 631 -> "ipp";
            case 636 -> "ldaps";
            case 993 -> "imaps";
            case 995 -> "pop3s";
            case 1883 -> "mqtt";
            case 2049 -> "nfs";
            case 2375 -> "docker-api";
            case 3306 -> "mysql";
            case 3389 -> "rdp";
            case 5000 -> "upnp-http";
            case 5001 -> "https-admin";
            case 5432 -> "postgresql";
            case 5900 -> "vnc";
            case 6379 -> "redis";
            case 8000, 8080, 8081, 8082 -> "http-alt";
            case 8123 -> "home-assistant";
            case 8443 -> "https-alt";
            case 8883 -> "mqtts";
            case 62078 -> "iphone-sync";
            default -> "tcp-" + port;
        };
    }
}

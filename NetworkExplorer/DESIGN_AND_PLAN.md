# NetworkExplorer — Architecture, Device Safety & Security Hardening Plan

## 1. Goals & Philosophy
`NetworkExplorer` is a local-first Spring Boot 3.4.3 + SQLite application designed for two complementary purposes:
1. **LAN Transparency & Asset Audit:** Maintain a persistent, historical inventory of every device on the local network (keyed by MAC address where available, tracking DHCP IP changes, hostnames, mDNS/Bonjour advertisements, hardware vendors, and open ports over time).
2. **Actionable Network Control & Security Hardening:** Turn raw discovery data into concrete security posture improvements—flagging unknown devices, baseline port drift, cleartext/legacy protocols (Telnet, FTP, unencrypted MQTT/HTTP admin, SMB exposure, VNC/RDP), randomized MACs that bypass router MAC filters, and unexpected LAN-facing listeners on this workstation itself.

### Core Principle: "Do No Harm" to Fragile & Legacy Devices
Older printers, legacy routers, smart plugs, IP cameras, VoIP adapters, and embedded RTOS devices (lwIP/VxWorks) frequently freeze or drop offline when hit by invasive scanners (like default OpenVAS sweeps, `nmap -T4/-A`, OS fingerprinting `-O`, UDP floods, or banner fuzzing against JetDirect TCP `9100`).

`NetworkExplorer` enforces **hardcoded safety interlocks** in code:
- **Zero-Invasive Discovery First:** Discovery always starts with passive/Layer-2 sources (`ip neigh`, gentle `arp-scan`, `avahi-browse` mDNS, and local `ss` socket inspection).
- **Safe-by-Default Device Profile (`SAFE_GENTLE`):** Every newly discovered device defaults to `SAFE_GENTLE` (or `PASSIVE_ONLY` if flagged fragile).
- **Crash-Port Denylist:** Raw printer/spooler ports (`9100/tcp` JetDirect, `515/tcp` LPD) are **never** probed in `SAFE_GENTLE` or `STANDARD_AUDIT` profiles so printers never spew garbage pages or lock up.
- **No Malformed OS Packets or Floods by Default:** `-O` (malformed TCP/IP stack probes), UDP floods, `--version-all` fuzzing, and `vuln`/`dos`/`brute`/`exploit` NSE categories are blocked by the command builder.
- **Strict Rate & Parallelism Caps:** Active port checks are throttled (`-T2 --max-rate 15 --max-parallelism 2` in Nmap; sequential throttled handshakes in Java fallback).
- **Fragile Device Auto-Detection:** Devices matching printer mDNS services (`_ipp._tcp`, `_pdl-datastream._tcp`, `_printer._tcp`) or printer OUI vendors are automatically tagged as fragile.

---

## 2. Scan Safety Profiles

| Profile | Default For | Allowed Techniques | Explicitly Blocked |
| :--- | :--- | :--- | :--- |
| `PASSIVE_ONLY` | Vintage/fragile IoT, critical appliances, user-locked devices | Kernel ARP table (`ip neigh`), `arp-scan`, mDNS (`avahi-browse`), reverse DNS | **All** direct TCP/UDP port connections to the target |
| `SAFE_GENTLE` | **All newly discovered / unknown devices** | Passive sources + polite, rate-limited check of 20 curated security/admin TCP ports (`21, 22, 23, 53, 80, 139, 443, 445, 554, 631, 1883, 3389, 5000, 5001, 5900, 8000, 8080, 8443, 8883, 62078`) | Ports `9100` & `515`, `nmap -O`, `-sV` payload probes, UDP scans, NSE scripts, high concurrency |
| `STANDARD_AUDIT` | Explicit opt-in on trusted PCs, servers, NAS, main router | `SAFE_GENTLE` + top 100 TCP ports (still excluding `9100`/`515`), `--version-light`, safe read-only NSE (`ssl-cert`, `http-title`, `smb-protocols`, `ssh2-enum-algos`) | `nmap -O`, `vuln`/`exploit`/`brute`/`dos` scripts, raw printer ports |
| `LOCAL_HOST_AUDIT` | This Linux workstation (`localhost` / LAN interfaces) | Local kernel socket table via `/usr/bin/ss -tulnp` (zero network packets) | N/A (purely local OS inspection) |

---

## 3. SQLite Data Architecture (`data/network-explorer.db`)
Configured in **WAL mode** (`PRAGMA journal_mode=WAL; PRAGMA foreign_keys=ON;`) via `org.xerial:sqlite-jdbc` and Spring Boot's `JdbcClient`:

1. **`devices`**: Master device inventory
   - `id`, `device_key` (unique normalized MAC `AA:BB:CC:DD:EE:FF`, or `IP:<addr>` when Layer-2 MAC is unavailable)
   - `mac_address`, `current_ip`, `hostname`, `mdns_name`, `display_name`, `vendor`
   - `trust_state` (`NEW`, `TRUSTED`, `IOT_RESTRICTED`, `GUEST`, `UNAUTHORIZED`)
   - `scan_profile` (`PASSIVE_ONLY`, `SAFE_GENTLE`, `STANDARD_AUDIT`)
   - `fragile` (boolean), `randomized_mac` (boolean), `baseline_approved_at`
   - `first_seen_at`, `last_seen_at`, `online` (boolean), `notes`
2. **`device_ip_history`**: Tracks DHCP lease movement (`device_id`, `ip_address`, `first_seen_at`, `last_seen_at`)
3. **`device_services`**: Observed open TCP ports & multicast mDNS services
   - `device_id`, `source` (`PORT_SCAN`, `MDNS`, `LOCAL_SS`), `transport` (`TCP`, `UDP`), `port`, `service_name`, `detail`, `baseline_approved` (boolean), `active` (boolean), `first_seen_at`, `last_seen_at`
4. **`security_findings`**: Unified drift & hardening inbox
   - `id`, `device_id` (nullable for network-wide findings), `finding_key` (deduplication key), `category` (`ASSET_CONTROL`, `BASELINE_DRIFT`, `HARDENING`, `LOCAL_EXPOSURE`), `rule_id`, `severity` (`CRITICAL`, `HIGH`, `MEDIUM`, `LOW`, `INFO`), `title`, `description`, `remediation`, `status` (`OPEN`, `ACKNOWLEDGED`, `RESOLVED`), `first_seen_at`, `last_seen_at`
5. **`scan_runs`**: Full audit log of every discovery/audit execution (`id`, `scan_type`, `profile_used`, `started_at`, `finished_at`, `status`, `devices_seen`, `findings_raised`, `summary`)

---

## 4. Security Audit & Hardening Engine (How It Helps Secure Your LAN)

Each scan evaluates the inventory against deterministic security controls and generates step-by-step remediation guidance:

1. **Unclassified Device Detection (`UNKNOWN_DEVICE`)** — Alerts whenever an unapproved device (`trust_state = NEW`) appears so you can label/trust it, move it to an isolated IoT/Guest SSID, or block its MAC/switch port.
2. **Unauthorized / Blocked Device Online (`UNAUTHORIZED_ONLINE`)** — Immediate `CRITICAL` alert if a device marked `UNAUTHORIZED` reconnects to the LAN.
3. **Baseline Port Drift (`BASELINE_DRIFT_PORT`)** — Once you click **"Approve Baseline"** on a device, any newly opened port raises a `HIGH` alert (catching silent firmware backdoors, UPnP/service changes, or compromise).
4. **Cleartext Legacy Access (`CLEARTEXT_ACCESS`)** — Flags `23/tcp` (Telnet) and `21/tcp` (FTP) as `CRITICAL` with instructions to disable them and switch to SSH/SFTP.
5. **Exposed Remote Desktop (`REMOTE_DESKTOP_EXPOSED`)** — Flags `3389/tcp` (RDP) and `5900/tcp` (VNC) on the LAN (`HIGH`), recommending host firewall allowlists or SSH tunneling.
6. **Unencrypted IoT / Camera Streams (`IOT_CLEARTEXT_SERVICE`)** — Flags `1883/tcp` (cleartext MQTT) and `554/tcp` (RTSP camera streams), recommending IoT VLAN isolation and MQTTS (`8883`).
7. **SMB File Share Exposure (`SMB_EXPOSED`)** — Flags `139/tcp` and `445/tcp`, prompting verification that SMBv1 and anonymous guest shares are disabled (and flagging `CRITICAL` if SMB appears on an `IOT_RESTRICTED` or `GUEST` device).
8. **HTTP-Only Admin Interface (`HTTP_WITHOUT_HTTPS`)** — Flags devices exposing `80/tcp` or `8080/tcp` without `443/tcp` or `8443/tcp`.
9. **Private / Randomized MAC Notice (`RANDOMIZED_MAC`)** — Detects IEEE locally-administered MAC bits (`x2/x6/xA/xE`), advising you to disable "Private Wi-Fi Address" on trusted personal phones/laptops for your home SSID if you rely on static DHCP/firewall rules.
10. **This Workstation's LAN Exposure (`LOCAL_WILDCARD_LISTENER`)** — Parses `ss -tulnp` on this PC to highlight local services listening on `0.0.0.0` / `[::]` rather than `127.0.0.1`, helping you tighten `ufw` or bind local dev services to loopback.

---

## 5. Privilege & External Tool Integration Strategy
- **Never run the JVM as `root`.** `NetworkExplorer` runs as your standard user on port `8082`.
- **Works Out-of-the-Box Today:** Uses already-installed `/usr/sbin/ip`, `/usr/bin/ss`, `/usr/bin/avahi-browse`, and a gentle, rate-limited Java TCP checker.
- **Optional Drop-in Power Tools (Auto-Detected at Runtime):**
  ```bash
  sudo apt install nmap arp-scan
  # Optional: grant read-only raw packet capability so non-root ARP/SYN discovery works without sudo:
  sudo setcap cap_net_raw+eip /usr/sbin/arp-scan
  sudo setcap cap_net_raw,cap_net_admin,cap_net_bind_service+eip /usr/bin/nmap
  ```

---

## 6. Phased Delivery Roadmap

- **Phase 1 (Implemented Now):**
  - Spring Boot 3.4.3 + SQLite (`WAL` mode) persistence foundation & schema initialization.
  - Case-insensitive URL configuration (`WebConfig`) and lifecycle scripts (`scripts/`).
  - Tool readiness detector (`ip`, `ss`, `avahi-browse`, `nmap`, `arp-scan`).
  - Safe Discovery & Parsers (`ip neigh`, `arp-scan`, `avahi-browse -artp`, `nmap -oX -` XML parser, gentle throttled TCP safe-port scanner, and local `ss -tulnp` workstation exposure auditor).
  - Hardcoded Device Safety Interlocks (`PASSIVE_ONLY`, `SAFE_GENTLE`, `STANDARD_AUDIT`, printer/fragile auto-guard, crash-port denylist).
  - Baseline approval, drift detection, LAN security posture score (0–100), and 10-rule Hardening Engine.
  - Responsive Web Dashboard + full REST API + unit & integration test suite (including exact and case-insensitive URL tests).
- **Phase 2 (Next Iteration):**
  - Scheduled background discovery intervals (e.g., quiet passive ARP/mDNS check every 10 minutes) with desktop/webhook notifications on `NEW` or `UNAUTHORIZED` devices.
  - Passive UDP SSDP (`M-SEARCH`) & UPnP IGD router WAN port-forward auditor (detecting if any IoT device punched external router ports open).
  - TLS certificate expiry & SMBv1 protocol parser from `STANDARD_AUDIT` NSE XML output.
- **Phase 3 (Implemented Now — Advanced Hardening & Egress):**
  - Router / DNS resolver log integration (Pi-hole v5/v6 API & FTL log, AdGuard Home querylog API/NDJSON, Unbound/dnsmasq & Linux netfilter router syslog, plus browser paste/import) correlating external domains to each LAN device, auto-discovering undocumented DNS clients in `PASSIVE_ONLY` mode, and flagging DoH/DoT DNS bypasses, cloud tunnels/DDNS, and high-entropy beacon domains.
  - Optional on-demand `nuclei` web-admin misconfiguration checks guarded by a 4-layer safety interlock (explicit per-device opt-in + `STANDARD_AUDIT` + non-fragile + RFC1918 private LAN IP, rate-limited `-rl 10 -c 2` with `dos,fuzz,intrusive,brute,rce,sqli` excluded).

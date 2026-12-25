# NetworkExplorer

**NetworkExplorer** is a local-first **Spring Boot 3.4 + SQLite** LAN asset inventory, port-baseline drift tracker, DNS/router egress analyser, and security hardening console for Linux networks.

It is designed around two core principles:
1. **Transparency & Practical Hardening:** Combine proven open-source Linux networking utilities with a persistent SQLite database so you can track every device across DHCP changes, establish known-good port baselines, see which external domains devices contact, and work through prioritized security recommendations.
2. **"Do No Harm" to Fragile & Legacy Hardware:** Many older printers, embedded IoT devices, legacy NAS appliances, and VoIP/media boxes freeze or drop offline when hit by aggressive port scanners, malformed OS-fingerprinting packets, or raw-socket probes. NetworkExplorer enforces hardcoded safety interlocks in code so discovery starts passively and active checks remain polite, rate-limited, and non-destructive.

---

## Table of Contents
1. [Quick Start](#1-quick-start)
2. [How Discovery, Audit & Egress Tools Work](#2-how-discovery-audit--egress-tools-work)
3. [Device Safety Profiles & Fragile Hardware Protection](#3-device-safety-profiles--fragile-hardware-protection)
4. [How to Review & Understand Security Recommendations](#4-how-to-review--understand-security-recommendations)
5. [Reference Guide to Security & Drift Rules](#5-reference-guide-to-security--drift-rules)
6. [Configuration, SQLite Storage & REST API](#6-configuration-sqlite-storage--rest-api)

---

## 1. Quick Start

### Prerequisites
* **Linux** (uses standard `iproute2` utilities `ip` and `ss`; optional integration with `avahi-browse`, `arp-scan`, `nmap`, and `nuclei`).
* **Java 21+** (`JAVA_HOME` configured in your environment).

### Build, Test & Run
```bash
# Run unit and integration tests via the Maven Wrapper
./mvnw test

# Start the background server (binds to 127.0.0.1:8082 by default) and open the dashboard
./run.sh

# Or manage the background server directly
./scripts/start.sh
./scripts/status.sh
./scripts/stop.sh
```

Once running, open **`http://127.0.0.1:8082/dashboard`**.

> **Why `127.0.0.1` by default?**
> Binding the console to loopback ensures untrusted guest or IoT devices on the same Wi-Fi/LAN cannot browse your network inventory or trigger scans. You can override this with `BIND_ADDRESS=0.0.0.0` only if remote LAN access is explicitly desired and protected by host firewall rules.

---

## 2. How Discovery, Audit & Egress Tools Work

No single Linux utility sees every layer of a switched network. NetworkExplorer orchestrates several focused, reputable open-source tools—falling back gracefully when optional binaries are not installed—and correlates their output into a single SQLite asset registry.

### Layer A — Pre-Installed Local OS Inspection (Zero Network Traffic)

| Tool | Required? | What It Does & Why It Matters |
| :--- | :--- | :--- |
| **`ip`** (`iproute2`) | Built-in | Runs `ip -4 -o addr show` and `ip -4 neigh show` to read your machine's active subnet interfaces and the Linux kernel's Layer-2 ARP neighbor table. **Sends zero packets on the wire**, revealing devices that recently communicated with or broadcasted near your host. |
| **`ss`** (`iproute2`) | Built-in | Runs `ss -tulnpH` to inspect listening TCP and UDP sockets on **your own workstation**. Distinguishes services bound safely to loopback (`127.0.0.1` / `::1`) from services bound to wildcard/LAN interfaces (`0.0.0.0` / `*` / `[::]`) that other devices on your network can reach. |

### Layer B — Identity & Layer-2 LAN Discovery

| Tool | Required? | What It Does & Why It Matters |
| :--- | :--- | :--- |
| **`avahi-browse`** (`avahi-utils`) | Recommended | Queries multicast DNS (mDNS / Bonjour / Zeroconf) via `avahi-browse -artp`. Modern phones, smart TVs, printers, media streamers, and NAS appliances broadcast rich metadata over mDNS—including human-readable room/device names, model numbers, firmware strings, and service ports—even when traditional port scans show very little. |
| **`arp-scan`** | Optional (High value) | Sends standard Layer-2 ARP `who-has` requests across the local subnet (`arp-scan --localnet -q`). Because devices on an Ethernet/Wi-Fi subnet *must* answer ARP to communicate at IP level, `arp-scan` reliably discovers quiet or strictly firewalled hosts that ignore ICMP `ping` and drop all TCP probes, while also mapping MAC OUI prefixes to hardware manufacturers. |

#### Running `arp-scan` Without Running NetworkExplorer as `root`
Never run the NetworkExplorer Java process as `root`. Instead, install `arp-scan` and grant the binary read-only raw-packet capability (or leave it unprivileged if you only want passive `ip neigh` discovery):
```bash
sudo apt install avahi-utils arp-scan
sudo setcap cap_net_raw+eip /usr/sbin/arp-scan
```

### Layer C — Polite Active Port & Service Auditing

| Tool | Required? | What It Does & Why It Matters |
| :--- | :--- | :--- |
| **Built-in Gentle Java TCP Checker** | Built-in fallback | Used automatically when `nmap` is not installed. Checks a curated list of 20 security-relevant TCP ports **sequentially (concurrency = 1)** with a short pause between ports so small embedded TCP socket tables are never flooded. |
| **`nmap`** | Optional | When installed (`sudo apt install nmap`), NetworkExplorer invokes `nmap -oX -` using unprivileged full TCP connect handshakes (`-sT`) with strict rate limits (`-T2 --max-rate 15 --max-parallelism 2` in `SAFE_GENTLE` mode). In opt-in `STANDARD_AUDIT` mode on trusted servers, it enables `--version-light` and four safe, read-only NSE scripts (`ssl-cert`, `http-title`, `smb-protocols`, `ssh2-enum-algos`). |
| **`nuclei`** | Optional (Strict opt-in) | Template-based HTTP/TLS configuration scanner. Disabled globally by default; can only be triggered manually on a specific private-LAN server after enabling `STANDARD_AUDIT`, verifying `Fragile Hardware Guard` is off, and checking **Opt-In to On-Demand Nuclei Web-Admin Checks**. Runs throttled (`-rl 10 -c 2`) using defensive tags (`misconfig,exposure,panel,ssl,default-login`) while hard-excluding invasive tags (`dos,fuzz,intrusive,brute,rce,sqli`). |

### Layer D — DNS Resolver & Router Egress Logs

On a modern switched LAN or Wi-Fi network, running packet capture (`tcpdump` / `Wireshark`) on a regular workstation only sees that workstation's own unicast traffic plus broadcast/multicast chatter—it **cannot** see which external internet servers your smart TV or IoT devices contact.

To provide **egress visibility** without needing enterprise managed-switch port mirroring (SPAN), NetworkExplorer ingests logs or API feeds from your local DNS resolver or router firewall:
* **Pi-hole** (HTTP API v5 & v6, or local `dnsmasq` FTL log file)
* **AdGuard Home** (`/control/querylog` HTTP API or exported NDJSON)
* **`dnsmasq` / `Unbound` / OpenWrt / Linux Netfilter (`iptables` / `ufw`) Syslog** (via local file connector or direct browser copy-paste)

---

## 3. Device Safety Profiles & Fragile Hardware Protection

### Why Invasive Scanners Knock Older Devices Offline
1. **Tiny Embedded Socket Tables:** Legacy NAS units, smart plugs, thermostats, and embedded RTOS stacks (such as lwIP or older Linux 2.6 appliances) often allocate fewer than 16 concurrent TCP control blocks. High-speed parallel scans (`nmap -T4` or full vulnerability sweeps) exhaust the table and wedge the network stack until power-cycled.
2. **Raw Printer Ports (`9100/TCP` & `515/TCP`):** Connecting to HP JetDirect (`9100/TCP`) or LPD (`515/TCP`) and sending service-detection banner payloads frequently causes printers to print pages of garbage text or lock up their print spooler.
3. **Malformed OS Fingerprinting Packets (`nmap -O`):** Active TCP/IP stack fingerprinting intentionally transmits non-standard TCP flag combinations that can crash older firmware.

### Hardcoded Safety Interlocks in NetworkExplorer
* **Crash-Port Denylist:** Ports `9100/TCP` and `515/TCP` are blocked across all scan profiles (printers are identified safely via mDNS `_ipp._tcp` and IPP `631/TCP` instead).
* **Invasive Flag Denylist:** `-O`, `-A`, `-T4`, `-T5`, `-sU` (UDP floods), `--version-all`, and destructive NSE/Nuclei script categories are never generated.
* **Automatic Fragile Hardware Guard:** Devices matching printer mDNS advertisements (`_ipp._tcp`, `_pdl-datastream._tcp`, `_printer._tcp`, `_scanner._tcp`) or printer manufacturer names are automatically marked **Fragile** and placed in `PASSIVE_ONLY` mode on first discovery. While **Fragile Hardware Guard** is checked, code-level validation prevents selecting `STANDARD_AUDIT` or `Nuclei Opt-In`.

| Scan Profile | When to Use | Behaviour |
| :--- | :--- | :--- |
| **`PASSIVE_ONLY`** | Printers, vintage/EOL appliances, medical/critical IoT | Zero direct TCP/UDP port probes. Tracks presence and services exclusively via ARP, mDNS, and DNS/router logs. |
| **`SAFE_GENTLE`** *(Default)* | Newly discovered devices, TVs, phones, everyday LAN hosts | Polite, low-rate check of 20 high-signal TCP ports (`21, 22, 23, 53, 80, 139, 443, 445, 554, 631, 1883, 3389, 5000, 5001, 5900, 8000, 8080, 8443, 8883, 62078`). |
| **`STANDARD_AUDIT`** | Modern routers, Linux/Windows servers, actively supported NAS units | Expands to 40 common server/admin ports with light banner checks and safe read-only TLS/SMB/SSH metadata scripts. |

---

## 4. How to Review & Understand Security Recommendations

A freshly scanned home or lab network will almost always start with a **low initial LAN Hardening Score** and 15–35 open findings. **Do not panic—this is expected on Run #1.**

Most initial findings fall into two buckets:
1. **Governance & Baseline Gaps** ("NetworkExplorer doesn't know yet which devices and open ports *you* consider legitimate"), and
2. **Genuine Attack-Surface / Legacy Protocol Risks** ("An old protocol or wide-open listener really shouldn't be exposed").

Follow this five-step triage workflow to turn a noisy initial scan into a high-signal security monitor:

### Step 1 — Identify & Classify Every Device (`NEW` &rarr; Trust Tier)
Open the **LAN Device Inventory** tab and inspect each `NEW` device (using its mDNS service details, hostname, MAC vendor, and open ports as clues):
* **`TRUSTED`:** Your primary workstations, actively maintained router, personal phones/tablets, and patched core servers.
* **`IOT_RESTRICTED`:** Smart TVs, set-top boxes, media streamers, cameras, smart plugs, printers, and **End-of-Life (EOL) legacy NAS/appliances** that no longer receive security patches. *(Goal: place these on an isolated IoT VLAN/SSID or restrict their router firewall permissions.)*
* **`GUEST`:** Visitor devices that should only have internet access and zero access to internal LAN hosts.
* **`UNAUTHORIZED`:** Any unrecognized device that should not be on your network. Marking a device `UNAUTHORIZED` triggers an immediate `CRITICAL` alert whenever it is seen online while you block its MAC/rotate Wi-Fi credentials.

> *As soon as you classify a device out of `NEW` and save, its `UNKNOWN_DEVICE` finding automatically resolves.*

### Step 2 — Distinguish Expected Services from Real Hardening Fixes
Before approving a device's port baseline, look at its **Security Findings**:
* **Fix / Disable Genuine Weaknesses First:** If an appliance exposes **Telnet (`23/TCP`)**, **cleartext FTP (`21/TCP`)**, **unauthenticated Docker (`2375/TCP`)**, or unnecessary **RDP/VNC (`3389`/`5900`)**, log into that device and turn the legacy service off (e.g., use SFTP/SSH or SMBv3 instead of FTP/Telnet), then re-run **Audit This Device Safely** so the finding auto-resolves.
* **Verify Context for Expected Ports:** Some findings highlight protocols that are normal for a specific role—for example, **SMB (`445/TCP`)** on a dedicated NAS, or an internal **MQTT (`1883/TCP`)** port used by a mesh Wi-Fi router. For those:
  1. Verify the hardening basics listed in the finding (e.g., disable SMBv1, disable guest/anonymous shares, ensure router UPnP/WAN port-forwarding is **off**).
  2. Click **Acknowledge** on that finding so it leaves your active alert count while remaining documented in your audit trail.

### Step 3 — Audit Your Own Workstation (`LOCAL_EXPOSURE`)
Inspect the device marked **`This PC`**. NetworkExplorer uses `ss` to list every port your Linux machine exposes to the rest of the LAN (`0.0.0.0`, `*`, `[::]`):
* Local web tools and databases should almost always bind to **`127.0.0.1`** rather than `0.0.0.0`.
* Desktop sync apps often enable "LAN Sync" wildcard listeners by default; disable LAN broadcast features if you don't use peer-to-peer LAN syncing.
* Enable a host firewall (`sudo ufw default deny incoming && sudo ufw enable`) so accidental wildcard listeners are blocked by default, only allowing specific ports (such as SSH from trusted IPs) when genuinely required.

### Step 4 — Approve Port Baselines to Catch Future Drift
Once a device's open ports look right, click **Approve Current Services as Baseline** on its detail page:
* Every currently active port is recorded as `baseline_approved`.
* If a firmware update, misconfiguration, or compromise later opens a **new, unapproved port** on that device, NetworkExplorer immediately raises a `HIGH` severity **`BASELINE_DRIFT_PORT`** alert.

### Step 5 — Check External Egress & Router Boundary Controls
Even well-behaved LAN devices become high risk if accidentally exposed to the public internet or allowed unrestricted outbound command-and-control:
* **Disable UPnP IGD on your router:** Prevents smart TVs, games, and legacy NAS units from silently opening external WAN port forwards into your LAN.
* **Block WAN access for EOL hardware:** If you keep an older NAS or printer that no longer receives firmware updates, block its IP/MAC from outbound internet access in your router's parental-control/firewall settings so it works strictly on your local LAN.
* **Feed DNS/router logs into the External Domain Egress tab:** Spot devices bypassing your local DNS via hardcoded DoH/DoT or opening unexpected reverse cloud tunnels.

---

## 5. Reference Guide to Security & Drift Rules

| Rule ID | Severity | What Triggers It | How to Interpret & Act |
| :--- | :--- | :--- | :--- |
| `UNAUTHORIZED_ONLINE` | `CRITICAL` | A device classified as `UNAUTHORIZED` is observed online. | Block the MAC on your Wi-Fi AP/router, check physical switch ports, and rotate your Wi-Fi WPA2/WPA3 passphrase if unknown. |
| `CLEARTEXT_ACCESS` | `CRITICAL` (Telnet `23`) / `HIGH` (FTP `21`) | Port `23/TCP` or `21/TCP` is open. | Passwords and files travel unencrypted across the LAN. Disable Telnet/FTP in the appliance settings; migrate to SSH/SFTP (`22/TCP`) or encrypted SMBv3. |
| `DOCKER_TCP_EXPOSED` | `CRITICAL` | Port `2375/TCP` is open. | Unencrypted Docker daemon API grants root-equivalent host access to anyone on the LAN. Bind Docker to `unix:///var/run/docker.sock` or `127.0.0.1`. |
| `BASELINE_DRIFT_PORT` | `HIGH` | A baselined device opened a port that wasn't part of its approved baseline. | Investigate why the port appeared (firmware update vs. unexpected daemon). Close it if unwanted, or re-approve the baseline if intentional. |
| `REMOTE_DESKTOP_EXPOSED` | `HIGH` | RDP (`3389/TCP`) or VNC (`5900/TCP`) is open on the LAN. | High-value lateral movement target. Bind VNC to `127.0.0.1` and tunnel over SSH, restrict source IPs in the host firewall, and verify zero WAN port forwards exist. |
| `IOT_CLEARTEXT_SERVICE` | `HIGH` | Cleartext MQTT (`1883/TCP`) or RTSP (`554/TCP`) is open. | Common on cameras, smart-home hubs, and some mesh routers. Require authentication, prefer MQTTS (`8883/TCP`), isolate cameras/IoT on a restricted VLAN, or Acknowledge if verified internal-only. |
| `CLOUD_TUNNEL_OR_DDNS` | `HIGH` | DNS/router logs show allowed traffic to `*.ngrok*`, `*.trycloudflare.com`, `*.duckdns.org`, `*.no-ip.*`, etc. | Indicates inbound remote-access tunneling or Dynamic DNS. Confirm you intentionally run it; otherwise block the domain and inspect the host. |
| `SUSPICIOUS_HIGH_ENTROPY_DOMAIN` | `HIGH` | DNS logs show long, random-looking subdomain labels (`>= 30` chars with high character/digit entropy). | Can indicate DNS tunneling or automated beacon domains (occasionally triggered by anti-virus/CDN hashes—check which device made the query). |
| `SMB_EXPOSED` | `HIGH` (untrusted) / `MEDIUM` (trusted) | SMB (`139/TCP` or `445/TCP`) is open. | Expected on NAS servers, risky on untrusted/IoT hosts or EOL firmware. Ensure **SMBv1 is disabled** (enforce SMBv2/v3), disable guest shares, classify legitimate NAS units as `TRUSTED`, then Acknowledge. |
| `LOCAL_WILDCARD_LISTENER` | `MEDIUM` | Your Linux workstation is listening on a non-loopback address (`0.0.0.0`, `*`, `[::]`). | Check `ss -tulnp` to identify the owning process. Rebind local-only services to `127.0.0.1`, disable unused daemons, enforce `ufw`, or baseline ports you intentionally share on the LAN. |
| `ENCRYPTED_DNS_BYPASS` | `MEDIUM` | Device queries known DoH/DoT endpoints (`dns.google`, `cloudflare-dns.com`, or TCP/UDP `853`). | Smart TVs and streaming dongles often bypass local DNS filtering this way. Block outbound port `853` and block known DoH bootstrap domains in Pi-hole/AdGuard. |
| `UNKNOWN_DEVICE` | `MEDIUM` | Device is still in the default `NEW` state. | Identify the hardware owner, assign a friendly display name and trust tier, and save governance settings. |
| `HTTP_WITHOUT_HTTPS` | `LOW` | Device exposes HTTP (`80`/`8000`/`8080`) without HTTPS (`443`/`8443`). | Common on TVs, set-top boxes, and older local appliances. Enable HTTPS redirect if supported; never reuse sensitive passwords on cleartext local admin UIs; Acknowledge once reviewed. |
| `RANDOMIZED_MAC` | `LOW` | Device MAC has the IEEE locally-administered bit set (`x2`, `x6`, `xA`, `xE`). | Default "Private Wi-Fi Address" behaviour on modern iOS/Android/laptops. Benign, though disabling private MACs specifically for your trusted home Wi-Fi SSID keeps static DHCP leases and device history stable. |
| `NUCLEI_MISCONFIG` | Varies | Opt-in Nuclei scan matched a misconfiguration or exposed panel template. | Follow the template remediation shown on the device page and restrict admin interfaces to trusted management IPs. |

---

## 6. Configuration, SQLite Storage & REST API

### Key Properties (`src/main/resources/application.properties`)
* `server.address=${BIND_ADDRESS:127.0.0.1}` — Loopback-only bind address by default.
* `server.port=${PORT:8082}` — Web UI & REST API port.
* `networkexplorer.db.path=${NETWORK_EXPLORER_DB_PATH:./data/network-explorer.db}` — Local SQLite file (automatically initialized in `WAL` mode; ignored by Git).

### Principal REST Endpoints (Case-Insensitive Paths)
* `GET /api/summary` — LAN Hardening Score, posture metrics, tool readiness, and recent scan audit trail.
* `GET /api/devices` & `GET /api/devices/{id}` — Full asset inventory, open ports/mDNS services, IP history, egress domains, and findings.
* `POST /api/devices/{id}/governance` — Update label, trust tier, scan safety profile, fragile hardware guard, Nuclei opt-in, and notes.
* `POST /api/devices/{id}/baseline` — Approve active services as the device's port baseline.
* `POST /api/devices/{id}/audit` — Trigger a profile-governed safe audit on one device.
* `POST /api/devices/{id}/nuclei-audit` — Trigger an opt-in defensive Nuclei web-admin check (returns `409 Conflict` if safety interlocks are not satisfied).
* `POST /api/scans/passive` & `POST /api/scans/safe-audit` — Trigger network-wide passive discovery or fragile-safe audit.
* `GET /api/egress`, `GET|POST /api/egress/sources`, `POST /api/egress/sources/{id}/sync`, `POST /api/egress/ingest` — Manage and ingest DNS/router egress logs.
* `GET /api/findings` & `POST /api/findings/{id}/status` — List and acknowledge/reopen security findings.

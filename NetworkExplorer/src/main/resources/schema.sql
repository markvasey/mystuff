CREATE TABLE IF NOT EXISTS devices (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    device_key TEXT NOT NULL UNIQUE,
    mac_address TEXT,
    current_ip TEXT,
    hostname TEXT,
    mdns_name TEXT,
    router_name TEXT,
    display_name TEXT,
    vendor TEXT,
    connection_info TEXT,
    device_type_hint TEXT,
    trust_state TEXT NOT NULL DEFAULT 'NEW',
    scan_profile TEXT NOT NULL DEFAULT 'SAFE_GENTLE',
    fragile INTEGER NOT NULL DEFAULT 0,
    nuclei_opt_in INTEGER NOT NULL DEFAULT 0,
    randomized_mac INTEGER NOT NULL DEFAULT 0,
    local_host INTEGER NOT NULL DEFAULT 0,
    online INTEGER NOT NULL DEFAULT 1,
    baseline_approved_at TEXT,
    first_seen_at TEXT NOT NULL,
    last_seen_at TEXT NOT NULL,
    notes TEXT
);

CREATE INDEX IF NOT EXISTS idx_devices_trust_state ON devices(trust_state);
CREATE INDEX IF NOT EXISTS idx_devices_current_ip ON devices(current_ip);

CREATE TABLE IF NOT EXISTS device_ip_history (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    device_id INTEGER NOT NULL,
    ip_address TEXT NOT NULL,
    first_seen_at TEXT NOT NULL,
    last_seen_at TEXT NOT NULL,
    UNIQUE(device_id, ip_address),
    FOREIGN KEY(device_id) REFERENCES devices(id) ON DELETE CASCADE
);

CREATE TABLE IF NOT EXISTS device_services (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    device_id INTEGER NOT NULL,
    source TEXT NOT NULL,
    transport TEXT NOT NULL,
    port INTEGER NOT NULL,
    service_name TEXT NOT NULL,
    detail TEXT,
    bind_scope TEXT,
    baseline_approved INTEGER NOT NULL DEFAULT 0,
    active INTEGER NOT NULL DEFAULT 1,
    first_seen_at TEXT NOT NULL,
    last_seen_at TEXT NOT NULL,
    UNIQUE(device_id, transport, port, service_name),
    FOREIGN KEY(device_id) REFERENCES devices(id) ON DELETE CASCADE
);

CREATE INDEX IF NOT EXISTS idx_device_services_device ON device_services(device_id, active);

CREATE TABLE IF NOT EXISTS security_findings (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    device_id INTEGER,
    finding_key TEXT NOT NULL UNIQUE,
    category TEXT NOT NULL,
    rule_id TEXT NOT NULL,
    severity TEXT NOT NULL,
    title TEXT NOT NULL,
    description TEXT NOT NULL,
    remediation TEXT NOT NULL,
    status TEXT NOT NULL DEFAULT 'OPEN',
    ack_comment TEXT,
    acknowledged_at TEXT,
    first_seen_at TEXT NOT NULL,
    last_seen_at TEXT NOT NULL,
    FOREIGN KEY(device_id) REFERENCES devices(id) ON DELETE CASCADE
);

CREATE INDEX IF NOT EXISTS idx_findings_status_severity ON security_findings(status, severity);

CREATE TABLE IF NOT EXISTS scan_runs (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    scan_type TEXT NOT NULL,
    safety_mode TEXT NOT NULL,
    started_at TEXT NOT NULL,
    finished_at TEXT,
    status TEXT NOT NULL,
    devices_seen INTEGER NOT NULL DEFAULT 0,
    open_findings INTEGER NOT NULL DEFAULT 0,
    summary TEXT
);

CREATE TABLE IF NOT EXISTS egress_sources (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    name TEXT NOT NULL,
    source_type TEXT NOT NULL,
    endpoint_or_path TEXT NOT NULL,
    auth_token TEXT,
    enabled INTEGER NOT NULL DEFAULT 1,
    last_synced_at TEXT,
    last_status TEXT
);

CREATE TABLE IF NOT EXISTS device_egress_domains (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    device_id INTEGER,
    client_ip TEXT NOT NULL,
    domain TEXT NOT NULL,
    query_type TEXT NOT NULL DEFAULT 'A',
    action_taken TEXT NOT NULL DEFAULT 'ALLOWED',
    source_type TEXT NOT NULL,
    risk_tag TEXT,
    hit_count INTEGER NOT NULL DEFAULT 1,
    first_seen_at TEXT NOT NULL,
    last_seen_at TEXT NOT NULL,
    UNIQUE(client_ip, domain, action_taken),
    FOREIGN KEY(device_id) REFERENCES devices(id) ON DELETE SET NULL
);

CREATE INDEX IF NOT EXISTS idx_egress_device ON device_egress_domains(device_id, hit_count DESC);
CREATE INDEX IF NOT EXISTS idx_egress_risk ON device_egress_domains(risk_tag);

CREATE TABLE IF NOT EXISTS nuclei_findings (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    device_id INTEGER NOT NULL,
    template_id TEXT NOT NULL,
    name TEXT NOT NULL,
    severity TEXT NOT NULL,
    matched_url TEXT NOT NULL,
    description TEXT,
    remediation TEXT,
    scanned_at TEXT NOT NULL,
    UNIQUE(device_id, template_id, matched_url),
    FOREIGN KEY(device_id) REFERENCES devices(id) ON DELETE CASCADE
);

CREATE INDEX IF NOT EXISTS idx_nuclei_device ON nuclei_findings(device_id, scanned_at DESC);

CREATE TABLE IF NOT EXISTS router_audit_state (
    router_ip TEXT PRIMARY KEY,
    router_model TEXT,
    firmware_version TEXT,
    upnp_enabled INTEGER,
    upnp_allow_user_config INTEGER,
    active_port_forwards_summary TEXT,
    active_devices_synced INTEGER NOT NULL DEFAULT 0,
    last_synced_at TEXT,
    last_status TEXT
);

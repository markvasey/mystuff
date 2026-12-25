package com.markvasey.networkexplorer.model;

public enum EgressSourceType {
    PIHOLE_API("Pi-hole HTTP API (v5 or v6)"),
    PIHOLE_LOG("Pi-hole / dnsmasq Local Log File"),
    ADGUARD_API("AdGuard Home Query Log API"),
    SYSLOG_FILE("Router / Unbound / Firewall Syslog File");

    private final String label;

    EgressSourceType(String label) {
        this.label = label;
    }

    public String getLabel() {
        return label;
    }
}

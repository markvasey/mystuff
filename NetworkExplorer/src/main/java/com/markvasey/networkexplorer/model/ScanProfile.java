package com.markvasey.networkexplorer.model;

public enum ScanProfile {
    PASSIVE_ONLY("Passive Only (Zero Port Probes)"),
    SAFE_GENTLE("Safe Gentle (Default — Polite Curated Ports)"),
    STANDARD_AUDIT("Standard Audit (Opt-in — Top Ports + Safe Checks)");

    private final String label;

    ScanProfile(String label) {
        this.label = label;
    }

    public String getLabel() {
        return label;
    }
}

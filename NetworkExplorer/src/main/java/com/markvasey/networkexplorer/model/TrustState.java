package com.markvasey.networkexplorer.model;

public enum TrustState {
    NEW("New / Unclassified"),
    TRUSTED("Trusted Core"),
    IOT_RESTRICTED("IoT / Restricted"),
    GUEST("Guest"),
    UNAUTHORIZED("Unauthorized / Block");

    private final String label;

    TrustState(String label) {
        this.label = label;
    }

    public String getLabel() {
        return label;
    }
}

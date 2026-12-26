package com.markvasey.networkexplorer.model;

public record DeviceRecord(
        long id,
        String deviceKey,
        String macAddress,
        String currentIp,
        String hostname,
        String mdnsName,
        String routerName,
        String displayName,
        String vendor,
        String connectionInfo,
        String deviceTypeHint,
        TrustState trustState,
        ScanProfile scanProfile,
        boolean fragile,
        boolean nucleiOptIn,
        boolean randomizedMac,
        boolean localHost,
        boolean online,
        String baselineApprovedAt,
        String firstSeenAt,
        String lastSeenAt,
        String notes
) {
    public DeviceRecord(
            long id,
            String deviceKey,
            String macAddress,
            String currentIp,
            String hostname,
            String mdnsName,
            String displayName,
            String vendor,
            TrustState trustState,
            ScanProfile scanProfile,
            boolean fragile,
            boolean nucleiOptIn,
            boolean randomizedMac,
            boolean localHost,
            boolean online,
            String baselineApprovedAt,
            String firstSeenAt,
            String lastSeenAt,
            String notes
    ) {
        this(id, deviceKey, macAddress, currentIp, hostname, mdnsName, null, displayName, vendor,
                null, null, trustState, scanProfile, fragile, nucleiOptIn, randomizedMac,
                localHost, online, baselineApprovedAt, firstSeenAt, lastSeenAt, notes);
    }

    public String effectiveName() {
        if (displayName != null && !displayName.isBlank()) {
            return displayName;
        }
        if (routerName != null && !routerName.isBlank()) {
            return routerName;
        }
        if (mdnsName != null && !mdnsName.isBlank()) {
            return mdnsName;
        }
        if (hostname != null && !hostname.isBlank()) {
            return hostname;
        }
        if (localHost) {
            return "This Workstation";
        }
        if (vendor != null && !vendor.isBlank() && currentIp != null) {
            return vendor + " (" + currentIp + ")";
        }
        return currentIp != null ? currentIp : deviceKey;
    }

    public boolean isBaselined() {
        return baselineApprovedAt != null && !baselineApprovedAt.isBlank();
    }

    public boolean isEligibleForNuclei() {
        return nucleiOptIn && !fragile && scanProfile == ScanProfile.STANDARD_AUDIT && currentIp != null;
    }
}

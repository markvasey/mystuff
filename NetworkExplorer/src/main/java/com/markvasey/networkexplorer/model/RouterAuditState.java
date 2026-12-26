package com.markvasey.networkexplorer.model;

public record RouterAuditState(
        String routerIp,
        String routerModel,
        String firmwareVersion,
        Boolean upnpEnabled,
        Boolean upnpAllowUserConfig,
        String activePortForwardsSummary,
        int activeDevicesSynced,
        String lastSyncedAt,
        String lastStatus
) {
}

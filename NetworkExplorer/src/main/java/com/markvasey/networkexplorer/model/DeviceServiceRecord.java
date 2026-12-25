package com.markvasey.networkexplorer.model;

public record DeviceServiceRecord(
        long id,
        long deviceId,
        String source,
        String transport,
        int port,
        String serviceName,
        String detail,
        String bindScope,
        boolean baselineApproved,
        boolean active,
        String firstSeenAt,
        String lastSeenAt
) {
}

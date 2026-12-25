package com.markvasey.networkexplorer.model;

public record IpHistoryEntry(
        long id,
        long deviceId,
        String ipAddress,
        String firstSeenAt,
        String lastSeenAt
) {
}

package com.markvasey.networkexplorer.model;

public record EgressSourceRecord(
        long id,
        String name,
        EgressSourceType sourceType,
        String endpointOrPath,
        boolean hasAuthToken,
        boolean enabled,
        String lastSyncedAt,
        String lastStatus
) {
}

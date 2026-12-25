package com.markvasey.networkexplorer.model;

public record DeviceEgressDomainRecord(
        long id,
        Long deviceId,
        String clientIp,
        String domain,
        String queryType,
        String actionTaken,
        String sourceType,
        String riskTag,
        int hitCount,
        String firstSeenAt,
        String lastSeenAt
) {
}

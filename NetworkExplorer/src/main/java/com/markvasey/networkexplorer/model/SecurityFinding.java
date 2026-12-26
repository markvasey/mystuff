package com.markvasey.networkexplorer.model;

public record SecurityFinding(
        long id,
        Long deviceId,
        String findingKey,
        String category,
        String ruleId,
        FindingSeverity severity,
        String title,
        String description,
        String remediation,
        FindingStatus status,
        String ackComment,
        String acknowledgedAt,
        String firstSeenAt,
        String lastSeenAt
) {
    public SecurityFinding(
            long id,
            Long deviceId,
            String findingKey,
            String category,
            String ruleId,
            FindingSeverity severity,
            String title,
            String description,
            String remediation,
            FindingStatus status,
            String firstSeenAt,
            String lastSeenAt
    ) {
        this(id, deviceId, findingKey, category, ruleId, severity, title, description,
                remediation, status, null, null, firstSeenAt, lastSeenAt);
    }
}

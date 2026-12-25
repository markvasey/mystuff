package com.markvasey.networkexplorer.model;

public record NucleiFindingRecord(
        long id,
        long deviceId,
        String templateId,
        String name,
        FindingSeverity severity,
        String matchedUrl,
        String description,
        String remediation,
        String scannedAt
) {
}

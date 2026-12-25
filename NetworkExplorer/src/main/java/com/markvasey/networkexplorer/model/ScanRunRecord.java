package com.markvasey.networkexplorer.model;

public record ScanRunRecord(
        long id,
        String scanType,
        String safetyMode,
        String startedAt,
        String finishedAt,
        String status,
        int devicesSeen,
        int openFindings,
        String summary
) {
}

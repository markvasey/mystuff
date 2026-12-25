package com.markvasey.networkexplorer.model;

import java.util.List;

public record SecurityPostureSummary(
        int score,
        String grade,
        int totalDevices,
        int onlineDevices,
        int unclassifiedDevices,
        int baselinedDevices,
        int fragileProtectedDevices,
        int criticalFindings,
        int highFindings,
        int mediumFindings,
        int lowOrInfoFindings,
        List<String> recommendedActions
) {
}

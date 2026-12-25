package com.markvasey.networkexplorer.model;

public record ToolStatus(
        String name,
        boolean installed,
        String path,
        String role,
        String setupHint
) {
}

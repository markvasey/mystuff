package com.markvasey.networkexplorer.model;

public enum FindingSeverity {
    CRITICAL(1),
    HIGH(2),
    MEDIUM(3),
    LOW(4),
    INFO(5);

    private final int rank;

    FindingSeverity(int rank) {
        this.rank = rank;
    }

    public int getRank() {
        return rank;
    }
}

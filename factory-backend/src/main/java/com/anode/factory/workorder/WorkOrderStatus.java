package com.anode.factory.workorder;

public enum WorkOrderStatus {
    /** A step is executing (runs queued or running, an action in progress). */
    RUNNING,
    /** A gate waits for a human decision. */
    WAITING_FOR_HUMAN,
    /** Shown, never stored: RUNNING, but its next run is held back by a budget or the factory's pause. */
    PAUSED,
    DONE,
    BLOCKED,
    FAILED,
    CANCELLED,
    /** Its PR was merged. */
    MERGED,
    /** Its PR was closed without being merged. */
    CLOSED,
    /**
     * Was blocked, and a person took the work over: the factory no longer acts on it, it only follows its branch
     * until it is merged (MERGED) or deleted (CANCELLED).
     */
    HUMAN_TAKEOVER;

    /** Whether the factory moves it on (not ended, not taken over by a person). */
    public boolean factoryActs() {
        return !terminal() && this != HUMAN_TAKEOVER;
    }

    public boolean terminal() {
        return this == DONE || this == BLOCKED || this == FAILED || this == CANCELLED || this == MERGED
                || this == CLOSED;
    }
}

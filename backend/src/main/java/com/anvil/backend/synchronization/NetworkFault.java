package com.anvil.backend.synchronization;

/**
 * Controlled network-failure injection (no real network involved). When armed, the next
 * synchronization attempt(s) fail; optionally only the first {@code partialOps} operations of the
 * delta are delivered before the failure, to demonstrate that retrying transfers only the rest.
 */
public final class NetworkFault {
    private int failuresRemaining;
    private int partialOps = -1;

    public synchronized void arm(int failures, int deliverBeforeFailure) {
        this.failuresRemaining = Math.max(0, failures);
        this.partialOps = deliverBeforeFailure;
    }

    /** Returns true (and uses up one failure) if the current attempt must fail. */
    public synchronized boolean consume() {
        if (failuresRemaining > 0) {
            failuresRemaining--;
            return true;
        }
        return false;
    }

    public synchronized int partialOps() { return partialOps; }
    public synchronized int pending() { return failuresRemaining; }
}

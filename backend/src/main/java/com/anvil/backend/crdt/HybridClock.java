package com.anvil.backend.crdt;

import java.util.function.LongSupplier;

/**
 * Hybrid Logical Clock (Kulkarni et al.). Produces strictly increasing timestamps on one peer
 * and guarantees that after receiving a remote timestamp, every new local timestamp is greater.
 * The physical time source is injectable so simulations and tests are fully deterministic.
 */
public final class HybridClock {
    private final String nodeId;
    private final LongSupplier physicalTime;
    private long physical;
    private int logical;

    public HybridClock(String nodeId, LongSupplier physicalTime) {
        this.nodeId = nodeId;
        this.physicalTime = physicalTime;
    }

    /** Timestamp for a local event (a local write). */
    public synchronized Hlc tick() {
        long pt = physicalTime.getAsLong();
        if (pt > physical) {
            physical = pt;
            logical = 0;
        } else {
            logical++;
        }
        return new Hlc(physical, logical, nodeId);
    }

    /** Merge a timestamp seen on a received operation into this clock. */
    public synchronized Hlc update(Hlc remote) {
        long pt = physicalTime.getAsLong();
        long newPhysical = Math.max(Math.max(physical, remote.physical()), pt);
        if (newPhysical == physical && newPhysical == remote.physical()) {
            logical = Math.max(logical, remote.logical()) + 1;
        } else if (newPhysical == physical) {
            logical++;
        } else if (newPhysical == remote.physical()) {
            logical = remote.logical() + 1;
        } else {
            logical = 0;
        }
        physical = newPhysical;
        return new Hlc(physical, logical, nodeId);
    }

    public synchronized Hlc current() {
        return new Hlc(physical, logical, nodeId);
    }
}

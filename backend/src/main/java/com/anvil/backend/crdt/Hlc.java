package com.anvil.backend.crdt;

/**
 * Hybrid Logical Clock timestamp.
 *
 * <p>Ordering rule used everywhere in ANVIL:
 * <ol>
 *   <li>compare {@code physical} time,</li>
 *   <li>if equal compare the {@code logical} counter,</li>
 *   <li>if still equal compare {@code nodeId} (the Peer ID) as a deterministic tie-breaker.</li>
 * </ol>
 * Because the Peer ID is part of the ordering, two different peers can never produce
 * timestamps that compare as equal, so every pair of operations has one well-defined winner.
 */
public record Hlc(long physical, int logical, String nodeId) implements Comparable<Hlc> {

    @Override
    public int compareTo(Hlc o) {
        int c = Long.compare(physical, o.physical);
        if (c != 0) return c;
        c = Integer.compare(logical, o.logical);
        if (c != 0) return c;
        return nodeId.compareTo(o.nodeId);
    }

    /** True when physical time and logical counter match (only the Peer ID differs). */
    public boolean sameTimestamp(Hlc o) {
        return physical == o.physical && logical == o.logical;
    }

    /** The time part without the peer, e.g. "1005.0". */
    public String time() {
        return physical + "." + logical;
    }

    @Override
    public String toString() {
        return physical + "." + logical + "@" + nodeId;
    }
}

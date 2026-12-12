package com.anvil.agent;

/** HLC value used by the standalone agent until an engine adapter is designed. */
public record PersistentHlc(long physical, int logical, String nodeId) implements Comparable<PersistentHlc> {
    @Override
    public int compareTo(PersistentHlc other) {
        int result = Long.compare(physical, other.physical);
        if (result != 0) return result;
        result = Integer.compare(logical, other.logical);
        return result != 0 ? result : nodeId.compareTo(other.nodeId);
    }
}

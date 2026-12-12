package com.anvil.agent;

/** Durable identity and local logical-clock/sequence snapshot. */
public record PersistentPeerState(String peerId, long nextSequence, long hlcPhysical,
                                  int hlcLogical, long schemaEpoch) {
    public PersistentHlc currentHlc() {
        return new PersistentHlc(hlcPhysical, hlcLogical, peerId);
    }
}

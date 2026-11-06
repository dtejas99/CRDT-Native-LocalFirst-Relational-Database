package com.anvil.backend.simulation;

import com.anvil.backend.peer.Peer;
import com.anvil.backend.relational.TableSnapshot;
import com.anvil.backend.validation.StateHasher;
import java.util.List;

/** Display snapshot of one peer. */
public record PeerSummary(String id, boolean online, int operationCount, String hash, String shortHash,
                          boolean valid, List<TableSnapshot> tables) {

    public static PeerSummary of(Peer p) {
        String h = p.stateHash();
        return new PeerSummary(p.id(), p.online(), p.log().size(), h, StateHasher.shortHash(h), p.isValid(),
                TableSnapshot.of(p.replica().state()));
    }
}

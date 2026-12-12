package com.anvil.agent;

import java.util.Collections;
import java.util.Map;
import java.util.TreeMap;

/** Stable version-vector snapshot attached to a new local transaction. */
public record CausalContext(Map<String, Long> frontier) {
    public CausalContext {
        if (frontier == null) throw new IllegalArgumentException("causal frontier is required");
        TreeMap<String, Long> sorted = new TreeMap<>();
        frontier.forEach((peer, sequence) -> {
            if (peer == null || peer.isBlank() || sequence == null || sequence < 0)
                throw new IllegalArgumentException("causal frontier contains an invalid peer or sequence");
            sorted.put(peer, sequence);
        });
        frontier = Collections.unmodifiableMap(sorted);
    }

    public static CausalContext forTransaction(String localPeerId, long latestLocalSequence,
                                                Map<String, Long> remoteAppliedSequences) {
        if (localPeerId == null || localPeerId.isBlank() || latestLocalSequence < 0)
            throw new IllegalArgumentException("local peer and sequence are required");
        TreeMap<String, Long> result = new TreeMap<>();
        if (remoteAppliedSequences != null) {
            remoteAppliedSequences.forEach((peer, sequence) -> {
                if (peer == null || peer.isBlank() || sequence == null || sequence < 0)
                    throw new IllegalArgumentException("applied watermark contains an invalid peer or sequence");
                if (!peer.equals(localPeerId)) result.put(peer, sequence);
            });
        }
        result.put(localPeerId, latestLocalSequence);
        return new CausalContext(result);
    }
}

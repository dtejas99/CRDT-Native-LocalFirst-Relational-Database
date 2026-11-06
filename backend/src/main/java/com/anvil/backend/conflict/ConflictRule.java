package com.anvil.backend.conflict;

/** The deterministic rule that decided a conflict. */
public enum ConflictRule {
    HLC_GREATER("The operation with the greater HLC timestamp wins"),
    PEER_ID_TIEBREAK("HLC timestamps are equal, so the higher Peer ID wins (deterministic tie-breaker)"),
    UPDATE_NEVER_EVICTS("An UPDATE never evicts an existing row: the colliding UPDATE is rejected"),
    FK_CASCADE_DELETE_WINS("a parent delete always wins, whatever the HLC order, and dependent child rows are removed"),
    FK_RESTRICT_EARLIER_WINS("the operation with the smaller HLC is applied first and the later one, which would break the foreign key, is rejected"),
    FK_RESTRICT_BLOCKS_EVICTION("under FK policy RESTRICT, replacing the existing row would orphan child rows, so the existing row is kept");

    private final String description;

    ConflictRule(String description) {
        this.description = description;
    }

    public String description() {
        return description;
    }
}

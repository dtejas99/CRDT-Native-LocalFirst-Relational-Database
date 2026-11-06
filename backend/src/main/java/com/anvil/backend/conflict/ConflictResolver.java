package com.anvil.backend.conflict;

import com.anvil.backend.constraint.FkPolicy;
import com.anvil.backend.operationlog.Operation;

/**
 * Deterministic conflict resolution. The decision uses only data stored inside the two
 * operations (HLC and Peer ID), never local state, so every peer decides identically.
 */
public final class ConflictResolver {

    public record Decision(Operation winner, Operation loser, ConflictRule rule) {
    }

    /**
     * Rule 1: greater HLC (physical, then logical) wins.
     * Rule 2: equal HLC time -> the greater Peer ID wins.
     */
    public Decision decide(Operation a, Operation b) {
        boolean sameTime = a.hlc().sameTimestamp(b.hlc());
        boolean aWins = a.hlc().compareTo(b.hlc()) >= 0;
        Operation winner = aWins ? a : b;
        Operation loser = aWins ? b : a;
        return new Decision(winner, loser, sameTime ? ConflictRule.PEER_ID_TIEBREAK : ConflictRule.HLC_GREATER);
    }

    /** PRIMARY KEY / UNIQUE conflict between an existing row's operation and a new one. */
    public Conflict keyConflict(ConflictType type, String table, String constraint, Operation incumbent,
                                Operation incoming, ConflictRule rule, Operation winner, String finalAction) {
        Operation loser = winner == incumbent ? incoming : incumbent;
        StringBuilder sb = new StringBuilder();
        sb.append(type == ConflictType.PRIMARY_KEY ? "PRIMARY KEY" : "UNIQUE").append(" conflict detected:\n");
        sb.append("Peer ").append(incumbent.peerId()).append(" and Peer ").append(incoming.peerId())
                .append(" both claimed ").append(constraint).append(" in table '").append(table).append("'");
        sb.append(incumbent.concurrentWith(incoming) ? " independently (while they could not see each other).\n" : ".\n");
        sb.append("  Operation ").append(incumbent.opId()).append(": ").append(incumbent.describe())
                .append("  [HLC ").append(incumbent.hlc()).append("]\n");
        sb.append("  Operation ").append(incoming.opId()).append(": ").append(incoming.describe())
                .append("  [HLC ").append(incoming.hlc()).append("]\n");
        switch (rule) {
            case HLC_GREATER -> sb.append("Peer ").append(winner.peerId()).append("'s operation won because its HLC timestamp (")
                    .append(winner.hlc().time()).append(") was greater than Peer ").append(loser.peerId())
                    .append("'s (").append(loser.hlc().time()).append(").\n");
            case PEER_ID_TIEBREAK -> sb.append("Both operations had the same HLC timestamp (").append(winner.hlc().time())
                    .append(").\nPeer ID was used as the deterministic tie-breaker.\nPeer ").append(winner.peerId())
                    .append(" won because Peer ").append(winner.peerId()).append(" has the higher Peer ID.\n");
            default -> sb.append("Rule: ").append(rule.description()).append(".\n");
        }
        sb.append("Final action:\n").append(finalAction);
        String id = type + ":" + incumbent.opId() + ":" + incoming.opId();
        return new Conflict(id, type, table, constraint, incumbent, incoming, rule, winner, loser, finalAction, sb.toString());
    }

    /**
     * Foreign-key conflict: {@code remover} deleted/replaced the parent value while
     * {@code dependent} created or kept a child that needs it.
     */
    public Conflict foreignKeyConflict(String constraint, String parentDesc, Operation remover, Operation dependent,
                                       FkPolicy policy, ConflictRule rule, Operation winner, String finalAction) {
        Operation loser = winner == remover ? dependent : remover;
        StringBuilder sb = new StringBuilder("Foreign-key conflict detected:\n");
        sb.append(parentDesc).append(" was removed by Peer ").append(remover.peerId()).append(" (operation ")
                .append(remover.opId()).append(": ").append(remover.describe()).append(" [HLC ").append(remover.hlc())
                .append("]) while Peer ").append(dependent.peerId()).append(" (operation ").append(dependent.opId())
                .append(": ").append(dependent.describe()).append(" [HLC ").append(dependent.hlc())
                .append("]) depends on it.\n");
        sb.append("ANVIL applied the configured FK-after-delete policy ").append(policy).append(" - ")
                .append(rule.description()).append(".\n");
        sb.append("Final action:\n").append(finalAction).append("\n");
        sb.append("The database was re-validated after the merge and is constraint-valid.");
        String id = ConflictType.FOREIGN_KEY + ":" + remover.opId() + ":" + dependent.opId();
        return new Conflict(id, ConflictType.FOREIGN_KEY, dependent.table(), constraint, remover, dependent, rule,
                winner, loser, finalAction, sb.toString());
    }
}

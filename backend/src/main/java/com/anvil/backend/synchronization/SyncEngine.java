package com.anvil.backend.synchronization;

import com.anvil.backend.operationlog.Operation;
import com.anvil.backend.operationlog.OperationJson;
import com.anvil.backend.peer.MergeResult;
import com.anvil.backend.peer.Peer;
import java.util.List;

/**
 * Transfers operations between two peers.
 *
 * <p>DELTA mode (ANVIL): the receiver's version vector is the watermark; the sender ships only
 * operations above it. FULL mode (baseline for benchmarks): the sender ships its entire log.
 * Either way the receiver merges with a set union, so duplicates are harmless.
 */
public final class SyncEngine {
    public enum Mode { DELTA, FULL }

    public enum Status { OK, SKIPPED_OFFLINE, FAILED_NETWORK }

    /** One directional transfer. Never throws for offline peers or injected failures; see the status. */
    public SyncReport pull(Peer from, Peer to, Mode mode, NetworkFault fault) {
        if (!from.online() || !to.online()) {
            String who = !from.online() ? from.id() : to.id();
            return new SyncReport(from.id(), to.id(), mode, Status.SKIPPED_OFFLINE, "Peer " + who + " is offline",
                    to.log().size(), 0, 0, to.log().size(), 0, 0, 0, List.of(), to.stateHash(), to.isValid());
        }
        long t0 = System.nanoTime();
        int before = to.log().size();
        List<Operation> payload = mode == Mode.DELTA
                ? from.log().missingFor(to.log().versionVector())
                : from.log().allOps();
        int bytes = OperationJson.byteSize(OperationJson.toJson(payload));

        boolean fail = fault != null && fault.consume();
        List<Operation> delivered = payload;
        if (fail) {
            int k = fault.partialOps();
            delivered = payload.subList(0, k < 0 ? 0 : Math.min(k, payload.size()));
        }
        MergeResult mr = to.receive(delivered);
        long nanos = System.nanoTime() - t0;
        if (fail) {
            return new SyncReport(from.id(), to.id(), mode, Status.FAILED_NETWORK,
                    "Simulated network failure: " + delivered.size() + " of " + payload.size()
                            + " operations were delivered before the connection dropped",
                    before, delivered.size(), mr.received(), to.log().size(), bytes, nanos, mr.mergeNanos(),
                    mr.newConflicts(), to.stateHash(), mr.valid());
        }
        to.markSynced();
        return new SyncReport(from.id(), to.id(), mode, Status.OK, "OK", before, payload.size(), mr.received(),
                to.log().size(), bytes, nanos, mr.mergeNanos(), mr.newConflicts(), to.stateHash(), mr.valid());
    }
}

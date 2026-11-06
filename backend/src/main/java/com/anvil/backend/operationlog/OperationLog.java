package com.anvil.backend.operationlog;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * The operation log of one peer. It is a grow-only set (G-Set) CRDT of operations:
 * merging two logs is a set union, which is commutative, associative and idempotent.
 *
 * <p>Operations are stored per origin peer in sequence order. A peer always holds a
 * contiguous prefix 1..n of every origin's operations, so the whole "what do I have" state is
 * a version vector {@code {peerId -> highest seq}}. That vector is the synchronization
 * watermark: a sender ships only the operations above the receiver's vector (the delta).
 */
public final class OperationLog {
    private final Map<String, List<Operation>> byPeer = new TreeMap<>();
    private final Map<String, Operation> byId = new HashMap<>();
    private int size;

    /** Adds an operation. Returns false when it was already present (idempotent). */
    public boolean add(Operation op) {
        List<Operation> list = byPeer.computeIfAbsent(op.peerId(), k -> new ArrayList<>());
        if (op.seq() <= list.size()) {
            if (!list.get((int) op.seq() - 1).opId().equals(op.opId())) {
                throw new IllegalStateException("Different operation with the same sequence: " + op.opId());
            }
            return false;
        }
        if (op.seq() != list.size() + 1) {
            throw new IllegalStateException("Gap in operation sequence for peer " + op.peerId()
                    + ": have " + list.size() + ", got " + op.seq());
        }
        list.add(op);
        byId.put(op.opId(), op);
        size++;
        return true;
    }

    public int size() { return size; }
    public Operation find(String opId) { return byId.get(opId); }

    public long highestSeq(String peerId) {
        List<Operation> l = byPeer.get(peerId);
        return l == null ? 0 : l.size();
    }

    /** The watermark: highest sequence number held for every origin peer. */
    public Map<String, Long> versionVector() {
        Map<String, Long> vv = new TreeMap<>();
        byPeer.forEach((p, l) -> vv.put(p, (long) l.size()));
        return vv;
    }

    /** Delta: the operations a holder of {@code remote} does not have yet. */
    public List<Operation> missingFor(Map<String, Long> remote) {
        List<Operation> out = new ArrayList<>();
        byPeer.forEach((p, l) -> {
            long have = remote.getOrDefault(p, 0L);
            for (long i = have; i < l.size(); i++) out.add(l.get((int) i));
        });
        return out;
    }

    /** Every operation (origin by origin, in sequence order). */
    public List<Operation> allOps() {
        List<Operation> out = new ArrayList<>(size);
        byPeer.values().forEach(out::addAll);
        return out;
    }

    /** Every operation in the canonical replay order (HLC, then Peer ID). */
    public List<Operation> sorted() {
        List<Operation> all = allOps();
        all.sort(Operation.CANONICAL);
        return all;
    }

    /** G-Set merge: adds all given operations; returns the ones that were new. */
    public List<Operation> mergeAll(Collection<Operation> ops) {
        List<Operation> fresh = new ArrayList<>();
        for (Operation op : ops) if (add(op)) fresh.add(op);
        return fresh;
    }
}

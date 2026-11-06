package com.anvil.backend.operationlog;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.anvil.backend.crdt.Hlc;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;

class OperationLogTest {

    private static Operation op(String peer, long seq, long time) {
        return new Operation(peer + "-" + seq, peer, seq, new Hlc(time, 0, peer), OpType.DELETE, "t", seq,
                new TreeMap<>(), null, Map.of());
    }

    @Test
    void addIsIdempotentAndTracksVersionVector() {
        OperationLog log = new OperationLog();
        assertTrue(log.add(op("A", 1, 10)));
        assertFalse(log.add(op("A", 1, 10)));
        assertTrue(log.add(op("A", 2, 11)));
        assertEquals(2, log.size());
        assertEquals(Map.of("A", 2L), log.versionVector());
    }

    @Test
    void gapsInASequenceAreRejected() {
        OperationLog log = new OperationLog();
        assertThrows(IllegalStateException.class, () -> log.add(op("A", 2, 10)));
    }

    @Test
    void missingForReturnsOnlyTheDelta() {
        OperationLog log = new OperationLog();
        log.add(op("A", 1, 1));
        log.add(op("A", 2, 2));
        log.add(op("B", 1, 3));
        List<Operation> delta = log.missingFor(Map.of("A", 1L));
        assertEquals(2, delta.size());
        assertEquals("A-2", delta.get(0).opId());
        assertEquals("B-1", delta.get(1).opId());
        assertTrue(log.missingFor(log.versionVector()).isEmpty());
    }

    @Test
    void mergeIsASetUnion_commutativeAssociativeIdempotent() {
        List<Operation> x = List.of(op("A", 1, 1), op("A", 2, 2));
        List<Operation> y = List.of(op("B", 1, 3));
        List<Operation> z = List.of(op("C", 1, 4), op("C", 2, 5));
        OperationLog l1 = new OperationLog();
        l1.mergeAll(x); l1.mergeAll(y); l1.mergeAll(z);
        OperationLog l2 = new OperationLog();
        l2.mergeAll(z); l2.mergeAll(x); l2.mergeAll(y); l2.mergeAll(x);   // other order + duplicate
        assertEquals(l1.versionVector(), l2.versionVector());
        assertEquals(l1.sorted().stream().map(Operation::opId).toList(), l2.sorted().stream().map(Operation::opId).toList());
    }

    @Test
    void sortedUsesHlcThenPeerId() {
        OperationLog log = new OperationLog();
        log.add(op("B", 1, 5));
        log.add(op("A", 1, 5));
        log.add(op("C", 1, 1));
        assertEquals(List.of("C-1", "A-1", "B-1"), log.sorted().stream().map(Operation::opId).toList());
    }

    @Test
    void happenedBeforeUsesTheContextVector() {
        Operation a1 = op("A", 1, 1);
        Operation b1 = new Operation("B-1", "B", 1, new Hlc(2, 0, "B"), OpType.DELETE, "t", 1L, new TreeMap<>(), null, Map.of("A", 1L));
        Operation c1 = op("C", 1, 3);
        assertTrue(a1.happenedBefore(b1));
        assertFalse(b1.happenedBefore(a1));
        assertTrue(a1.concurrentWith(c1));
    }

    @Test
    void jsonPayloadHasAMeasurableSize() {
        String json = OperationJson.toJson(List.of(op("A", 1, 1)));
        assertTrue(json.startsWith("[{\"opId\":\"A-1\""));
        assertTrue(OperationJson.byteSize(json) > 20);
    }
}

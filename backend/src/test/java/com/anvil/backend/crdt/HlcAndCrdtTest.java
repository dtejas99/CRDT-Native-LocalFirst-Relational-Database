package com.anvil.backend.crdt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class HlcAndCrdtTest {

    @Test
    void hlcOrdersByPhysicalThenLogicalThenPeerId() {
        Hlc a = new Hlc(100, 0, "A");
        assertTrue(new Hlc(101, 0, "A").compareTo(a) > 0);
        assertTrue(new Hlc(100, 1, "A").compareTo(a) > 0);
        assertTrue(new Hlc(100, 0, "B").compareTo(a) > 0);   // tie-break by Peer ID
        assertEquals(0, new Hlc(100, 0, "A").compareTo(a));
    }

    @Test
    void sameTimestampIgnoresPeerId() {
        assertTrue(new Hlc(100, 2, "A").sameTimestamp(new Hlc(100, 2, "B")));
        assertFalse(new Hlc(100, 2, "A").sameTimestamp(new Hlc(100, 3, "A")));
    }

    @Test
    void clockIsStrictlyIncreasingEvenWhenPhysicalTimeStandsStill() {
        HybridClock clock = new HybridClock("A", () -> 500);
        Hlc h1 = clock.tick();
        Hlc h2 = clock.tick();
        Hlc h3 = clock.tick();
        assertTrue(h2.compareTo(h1) > 0);
        assertTrue(h3.compareTo(h2) > 0);
        assertEquals(2, h3.logical());
    }

    @Test
    void clockFollowsPhysicalTimeWhenItAdvances() {
        AtomicLong t = new AtomicLong(10);
        HybridClock clock = new HybridClock("A", t::get);
        clock.tick();
        t.set(20);
        Hlc h = clock.tick();
        assertEquals(20, h.physical());
        assertEquals(0, h.logical());
    }

    @Test
    void afterReceivingARemoteTimestampLocalTicksAreGreater() {
        HybridClock clock = new HybridClock("A", () -> 10);
        Hlc remote = new Hlc(9_999, 7, "B");
        clock.update(remote);
        assertTrue(clock.tick().compareTo(remote) > 0);
    }

    @Test
    void lwwRegisterKeepsTheGreaterTimestamp() {
        LwwRegister<String> older = new LwwRegister<>("old", new Hlc(1, 0, "A"), "A-1");
        LwwRegister<String> newer = new LwwRegister<>("new", new Hlc(2, 0, "B"), "B-1");
        assertSame(newer, older.merge(newer));
        assertSame(newer, newer.merge(older));      // commutative
        assertSame(newer, newer.merge(newer));      // idempotent
    }

    @Test
    void lwwRegisterBreaksExactTiesByPeerIdThenTag() {
        LwwRegister<String> a = new LwwRegister<>("fromA", new Hlc(5, 0, "A"), "A-1");
        LwwRegister<String> b = new LwwRegister<>("fromB", new Hlc(5, 0, "B"), "B-1");
        assertEquals("fromB", a.merge(b).value());
        assertEquals("fromB", b.merge(a).value());
    }

    @Test
    void assignIgnoresStaleWrites() {
        LwwRegister<Long> r = new LwwRegister<>(1L, new Hlc(10, 0, "A"), "A-1");
        assertEquals(1L, r.assign(2L, new Hlc(5, 0, "B"), "B-1").value());
        assertEquals(3L, r.assign(3L, new Hlc(11, 0, "B"), "B-2").value());
    }
}

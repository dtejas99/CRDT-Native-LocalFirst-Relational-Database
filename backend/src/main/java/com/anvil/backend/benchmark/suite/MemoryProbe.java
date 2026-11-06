package com.anvil.backend.benchmark.suite;

import com.anvil.backend.peer.Peer;
import java.lang.ref.Reference;
import java.util.ArrayList;
import java.util.List;

/**
 * Runs in a FRESH child JVM (started by {@link MemoryBenchmark}) so that a reading is not distorted by
 * whatever the long-running benchmark JVM has allocated or retained before. It prints
 * {@code baseBytes afterBytes afterBytesSecondReading logOperationsPerPeer}.
 */
public final class MemoryProbe {
    private MemoryProbe() {
    }

    public static void main(String[] args) {
        int size = Integer.parseInt(args[0]);
        int copies = Integer.parseInt(args[1]);
        long base = stableHeap();
        List<Peer> peers = new ArrayList<>();
        for (int i = 0; i < copies; i++) {
            Peer p = BenchSchema.newPeer("A");
            BenchSchema.load(p, size);
            peers.add(p);
        }
        long after1 = stableHeap();
        long after2 = stableHeap();
        int ops = peers.get(0).log().size();
        Reference.reachabilityFence(peers);
        System.out.println(base + " " + after1 + " " + after2 + " " + ops);
    }

    static long stableHeap() {
        Runtime r = Runtime.getRuntime();
        long last = Long.MAX_VALUE;
        for (int i = 0; i < 8; i++) {
            System.gc();
            long h = r.totalMemory() - r.freeMemory();
            if (Math.abs(h - last) < 64 * 1024) return h;
            last = h;
        }
        return last;
    }
}

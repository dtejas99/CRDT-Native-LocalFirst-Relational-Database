package com.anvil.backend.benchmark.suite;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Approximate retained heap of one peer (database state + operation log) after loading N rows.
 *
 * <p>Method: every reading runs in a fresh child JVM ({@link MemoryProbe}, serial GC, so heap numbers are
 * deterministic): heap in use after repeated {@code System.gc()} before and after building the peers, minus
 * each other. Several identical peers are loaded per reading (at least {@value #MIN_ROWS_PER_READING} rows)
 * so that the signal is far above measurement noise, and the result is divided per peer.
 * An earlier in-process version produced zero/negative deltas because objects of the previous repetition were
 * still reachable when the next baseline was read; measuring in a fresh JVM removes that class of error.
 */
public final class MemoryBenchmark {
    private MemoryBenchmark() {
    }

    /** Target total number of loaded rows per reading. */
    static final int MIN_ROWS_PER_READING = 20_000;

    public static ResultTable run(SuiteConfig cfg, java.util.function.Consumer<String> log) {
        ResultTable t = new ResultTable("memory", "dataset_rows", "peers_loaded_per_reading", "repetitions", "operations_in_log_per_peer",
                "heap_mb_per_peer_median", "heap_mb_per_peer_min", "heap_mb_per_peer_max", "bytes_per_row", "bytes_per_logged_operation",
                "gc_noise_pct_max");
        for (int size : cfg.memorySizes()) {
            int copies = Math.max(1, (int) Math.ceil(MIN_ROWS_PER_READING / (double) size));
            log.accept("  memory: " + SuiteConfig.label(size) + " rows x " + copies + " peer(s) per reading, " + cfg.memoryReps() + " fresh JVMs");
            List<Double> mbPerPeer = new ArrayList<>();
            double noise = 0;
            int ops = 0;
            for (int rep = 0; rep < cfg.memoryReps(); rep++) {
                long[] r = probe(size, copies);
                long delta = r[1] - r[0];
                if (delta <= 0) throw new IllegalStateException("memory measurement failed: non-positive heap delta for " + size + " rows");
                noise = Math.max(noise, Math.abs(r[2] - r[1]) * 100.0 / delta);
                ops = (int) r[3];
                mbPerPeer.add(delta / (1024.0 * 1024.0) / copies);
            }
            double[] arr = mbPerPeer.stream().mapToDouble(Double::doubleValue).toArray();
            double med = Stats.median(arr);
            t.add(size, copies, cfg.memoryReps(), ops, med, Stats.min(arr), Stats.max(arr), med * 1024 * 1024 / size,
                    med * 1024 * 1024 / ops, noise);
        }
        return t;
    }

    private static long[] probe(int size, int copies) {
        String java = System.getProperty("java.home") + File.separator + "bin" + File.separator + "java";
        ProcessBuilder pb = new ProcessBuilder(java, "-XX:+UseSerialGC", "-Xms256m", "-Xmx1500m", "-cp",
                System.getProperty("java.class.path"), MemoryProbe.class.getName(), String.valueOf(size), String.valueOf(copies));
        pb.redirectErrorStream(true);
        try {
            Process p = pb.start();
            String line;
            String last = "";
            try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                while ((line = br.readLine()) != null) last = line;
            }
            if (!p.waitFor(120, TimeUnit.SECONDS) || p.exitValue() != 0) {
                throw new IllegalStateException("memory probe JVM failed: " + last);
            }
            String[] f = last.trim().split(" ");
            return new long[] {Long.parseLong(f[0]), Long.parseLong(f[1]), Long.parseLong(f[2]), Long.parseLong(f[3])};
        } catch (IOException | InterruptedException | RuntimeException e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            throw new IllegalStateException("could not run the memory probe JVM (needs 'java' from java.home and a classpath): " + e.getMessage(), e);
        }
    }
}

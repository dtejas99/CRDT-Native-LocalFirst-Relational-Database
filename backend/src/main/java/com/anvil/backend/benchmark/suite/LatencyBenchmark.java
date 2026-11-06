package com.anvil.backend.benchmark.suite;

import com.anvil.backend.peer.Peer;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * Single-peer statement latency and throughput for INSERT / UPDATE / DELETE / SELECT.
 *
 * <p>What is timed: {@code Peer.execute(sql)} end to end - parsing, planning, constraint checks,
 * the operation-log append, and (for SELECT) building the result. SQL strings are built before the
 * clock starts. Throughput is {@code samples / total time} for sequential single-threaded execution.
 */
public final class LatencyBenchmark {
    private LatencyBenchmark() {
    }

    static final String[] OPS = {"SELECT_PK", "SELECT_FILTER", "UPDATE_PK", "INSERT", "DELETE_PK"};

    /** Raw nanosecond samples of one repetition, by operation. */
    record Run(int rowsAtStart, long[][] nanos) {
    }

    public static ResultTable run(SuiteConfig cfg, java.util.function.Consumer<String> log) {
        ResultTable t = new ResultTable("latency", "operation", "dataset_rows", "repetitions", "samples", "mean_us", "median_us",
                "p95_us", "min_us", "max_us", "stddev_us", "throughput_ops_per_s", "run_median_spread_pct");
        for (int size : cfg.latencySizes()) {
            int samples = cfg.samplesFor(size);
            log.accept("  latency: dataset " + SuiteConfig.label(size) + " rows, " + samples + " samples x " + cfg.latencyReps() + " reps");
            measureRun(size, samples, cfg.seed() - 1);                    // discarded warm repetition for this size
            List<Run> runs = new ArrayList<>();
            for (int rep = 0; rep < cfg.latencyReps(); rep++) {
                System.gc();
                runs.add(measureRun(size, samples, cfg.seed() + rep));
            }
            for (int o = 0; o < OPS.length; o++) {
                int ops = o;
                double[] pooled = runs.stream().flatMapToDouble(r -> java.util.Arrays.stream(r.nanos()[ops]).asDoubleStream()).toArray();
                Stats.Summary s = Stats.summarize(pooled);
                double totalSeconds = java.util.Arrays.stream(pooled).sum() / 1e9;
                double[] runMedians = runs.stream().mapToDouble(r -> Stats.summarize(r.nanos()[ops]).median()).toArray();
                double spread = (Stats.max(runMedians) - Stats.min(runMedians)) / Stats.median(runMedians) * 100.0;
                t.add(OPS[o], size, cfg.latencyReps(), s.n(), s.mean() / 1e3, s.median() / 1e3,
                        s.p95() == null ? null : s.p95() / 1e3, s.min() / 1e3, s.max() / 1e3, s.stdDev() / 1e3,
                        s.n() / totalSeconds, spread);
            }
        }
        return t;
    }

    /** One repetition on a fresh peer: returns the nanosecond samples of every operation. */
    static Run measureRun(int size, int samples, long seed) {
        Peer p = BenchSchema.newPeer("A");
        BenchSchema.load(p, size);
        Random r = new Random(seed);
        int d = BenchSchema.departments(size);
        long[][] nanos = new long[OPS.length][];

        List<String> sql = new ArrayList<>();
        for (int i = 0; i < samples; i++) sql.add("SELECT * FROM student WHERE id = " + (1 + r.nextInt(size)));
        nanos[0] = time(p, sql);

        sql.clear();
        for (int i = 0; i < samples; i++) sql.add("SELECT * FROM student WHERE department_id = " + (1 + r.nextInt(d)));
        nanos[1] = time(p, sql);

        sql.clear();
        for (int i = 0; i < samples; i++) sql.add("UPDATE student SET name = 'upd" + i + "' WHERE id = " + (1 + r.nextInt(size)));
        nanos[2] = time(p, sql);

        sql.clear();
        for (int i = 0; i < samples; i++) {
            long id = size + 1L + i;
            sql.add("INSERT INTO student VALUES (" + id + ", 'new" + id + "', 'new" + id + "@school.edu', " + (1 + r.nextInt(d)) + ")");
        }
        nanos[3] = time(p, sql);

        // delete distinct existing rows (partial Fisher-Yates shuffle of the original ids)
        int[] ids = new int[size];
        for (int i = 0; i < size; i++) ids[i] = i + 1;
        sql.clear();
        for (int i = 0; i < samples; i++) {
            int j = i + r.nextInt(size - i);
            int tmp = ids[i];
            ids[i] = ids[j];
            ids[j] = tmp;
            sql.add("DELETE FROM student WHERE id = " + ids[i]);
        }
        nanos[4] = time(p, sql);
        return new Run(size, nanos);
    }

    private static long[] time(Peer p, List<String> statements) {
        long[] t = new long[statements.size()];
        for (int i = 0; i < t.length; i++) {
            String s = statements.get(i);
            long t0 = System.nanoTime();
            p.execute(s);
            t[i] = System.nanoTime() - t0;
        }
        return t;
    }
}

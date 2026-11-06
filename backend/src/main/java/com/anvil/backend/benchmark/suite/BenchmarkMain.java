package com.anvil.backend.benchmark.suite;

import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * Command line entry point of the Phase 2 benchmark suite.
 *
 * <pre>
 *   --profile quick|standard   (default standard)
 *   --seed N                   (default 42)
 *   --out DIR                  (default benchmark-results/phase2)
 *   --only latency,merge,sync,orders,memory   (default: all)
 * </pre>
 * Exit code 0 only if every correctness check performed during the benchmark passed.
 */
public final class BenchmarkMain {
    private BenchmarkMain() {
    }

    public static void main(String[] args) throws Exception {
        String profile = "standard";
        Long seed = null;
        Path out = Path.of("benchmark-results", "phase2");
        Set<String> only = new LinkedHashSet<>(BenchmarkSuite.SECTIONS);
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--profile" -> profile = args[++i];
                case "--seed" -> seed = Long.parseLong(args[++i]);
                case "--out" -> out = Path.of(args[++i]);
                case "--only" -> {
                    only.clear();
                    for (String s : args[++i].split(",")) {
                        if (!BenchmarkSuite.SECTIONS.contains(s.trim())) throw new IllegalArgumentException("unknown section " + s);
                        only.add(s.trim());
                    }
                }
                default -> throw new IllegalArgumentException("unknown argument " + args[i]);
            }
        }
        SuiteConfig cfg = SuiteConfig.byName(profile);
        if (seed != null) cfg = cfg.withSeed(seed);
        BenchmarkSuite.Results results = BenchmarkSuite.run(cfg, only, System.out::println);
        BenchmarkSuite.writeAll(results, out, System.out::println);
        if (!results.validation().allPassed()) {
            System.err.println("VALIDATION FAILED - results are not trustworthy:");
            results.validation().checks().stream().filter(c -> !c.passed()).forEach(c -> System.err.println("  " + c.name() + ": " + c.detail()));
            System.exit(1);
        }
    }
}

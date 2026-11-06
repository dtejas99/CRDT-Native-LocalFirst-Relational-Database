package com.anvil.backend.benchmark.suite;

import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Facts about the machine and JVM, recorded with every result set so numbers are never context-free. */
public final class Environment {
    private Environment() {
    }

    public static Map<String, Object> capture(String profile, long seed) {
        Runtime rt = Runtime.getRuntime();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("capturedAt", Instant.now().toString());
        m.put("profile", profile);
        m.put("randomSeed", seed);
        m.put("javaVersion", System.getProperty("java.version"));
        m.put("javaVendor", System.getProperty("java.vendor"));
        m.put("jvmName", System.getProperty("java.vm.name"));
        m.put("osName", System.getProperty("os.name"));
        m.put("osVersion", System.getProperty("os.version"));
        m.put("osArch", System.getProperty("os.arch"));
        m.put("availableProcessors", rt.availableProcessors());
        m.put("maxHeapMB", rt.maxMemory() / (1024 * 1024));
        List<String> gcs = new ArrayList<>();
        for (GarbageCollectorMXBean gc : ManagementFactory.getGarbageCollectorMXBeans()) gcs.add(gc.getName());
        m.put("garbageCollectors", gcs);
        m.put("jvmArguments", ManagementFactory.getRuntimeMXBean().getInputArguments());
        m.put("timeSource", "System.nanoTime (monotonic, wall clock of the benchmark thread)");
        return m;
    }
}

package com.anvil.backend.benchmark;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.anvil.backend.benchmark.BenchmarkRunner.Config;
import com.anvil.backend.benchmark.BenchmarkRunner.Measurement;
import com.anvil.backend.benchmark.BenchmarkRunner.Report;
import com.anvil.backend.synchronization.SyncEngine.Mode;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;

class BenchmarkRunnerTest {
    private static final Config TINY = new Config(List.of(10, 20), List.of(2, 3), List.of(0, 4), 20, 1);

    @Test
    void measurementsAreRealConvergedAndDeltaIsSmallerThanFull() {
        Report r = BenchmarkRunner.run(TINY);
        assertTrue(r.measurements().size() >= 8);
        for (Measurement m : r.measurements()) {
            assertTrue(m.converged() && m.valid());
            assertTrue(m.syncMs() > 0);
            assertTrue(m.payloadBytes() > 0);
        }
        Measurement delta = r.measurements().stream().filter(m -> m.series().equals("ops") && m.mode().equals("DELTA")).findFirst().get();
        Measurement full = r.measurements().stream().filter(m -> m.series().equals("ops") && m.mode().equals("FULL")
                && m.newOps() == delta.newOps()).findFirst().get();
        assertTrue(delta.payloadBytes() < full.payloadBytes());
        assertTrue(delta.opsShipped() < full.opsShipped());
    }

    @Test
    void conflictsInjectedAreDetected() {
        Measurement none = BenchmarkRunner.measureOnce(3, 10, 10, 0, Mode.DELTA);
        Measurement some = BenchmarkRunner.measureOnce(3, 10, 10, 5, Mode.DELTA);
        assertEquals(0, none.conflicts());
        assertTrue(some.conflicts() > 0);
    }

    @Test
    void fourGraphsAreGeneratedAndExported() throws IOException {
        Report r = BenchmarkRunner.run(TINY);
        assertEquals(4, r.graphs().size());
        r.graphs().values().forEach(svg -> assertTrue(svg.startsWith("<svg") && svg.endsWith("</svg>") && svg.contains("<polyline")));
        Path dir = Files.createTempDirectory("anvil-bench");
        BenchmarkRunner.export(r, dir);
        assertTrue(Files.exists(dir.resolve("measurements.csv")));
        assertTrue(Files.exists(dir.resolve("operations_vs_sync_time.svg")));
        assertTrue(Files.readString(dir.resolve("measurements.csv")).startsWith("series,mode,peers"));
    }
}

package com.anvil.backend.benchmark.suite;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** Plain unit tests of the statistics helpers (fast, run with the ordinary test suite). */
class StatsTest {

    private static double[] oneToN(int n) {
        double[] v = new double[n];
        for (int i = 0; i < n; i++) v[i] = i + 1;
        return v;
    }

    @Test
    void medianOfOddAndEvenCounts() {
        assertEquals(3.0, Stats.median(new double[] {5, 1, 3, 2, 4}));
        assertEquals(2.5, Stats.median(new double[] {4, 1, 3, 2}));
    }

    @Test
    void p95UsesNearestRank() {
        Stats.Summary s = Stats.summarize(oneToN(100));
        assertEquals(95.0, s.p95());
        assertEquals(50.5, s.median());
        assertEquals(50.5, s.mean());
        assertEquals(1.0, s.min());
        assertEquals(100.0, s.max());
        assertEquals(100, s.n());
    }

    @Test
    void p95IsNotReportedWithTooFewSamples() {
        assertNull(Stats.summarize(oneToN(Stats.MIN_SAMPLES_FOR_P95 - 1)).p95());
        assertNotNull(Stats.summarize(oneToN(Stats.MIN_SAMPLES_FOR_P95)).p95());
    }

    @Test
    void standardDeviationIsTheSampleDeviation() {
        Stats.Summary s = Stats.summarize(new double[] {2, 4, 4, 4, 5, 5, 7, 9});
        assertEquals(5.0, s.mean());
        assertTrue(Math.abs(s.stdDev() - 2.138089935) < 1e-6);
    }

    @Test
    void summarizeDoesNotModifyItsInputAndAcceptsLongs() {
        double[] in = {3, 1, 2};
        Stats.summarize(in);
        assertEquals(3.0, in[0]);
        assertEquals(2.0, Stats.summarize(new long[] {1, 2, 3}).median());
    }

    @Test
    void emptyInputIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> Stats.summarize(new double[0]));
    }
}

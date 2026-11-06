package com.anvil.backend.benchmark.suite;

import java.util.Arrays;

/** Descriptive statistics used by every benchmark. */
public final class Stats {
    private Stats() {
    }

    /** P95 is only reported when at least this many samples exist (otherwise it is meaningless). */
    public static final int MIN_SAMPLES_FOR_P95 = 100;

    /**
     * @param p95 null when fewer than {@link #MIN_SAMPLES_FOR_P95} samples were collected
     */
    public record Summary(int n, double mean, double median, Double p95, double min, double max, double stdDev) {
    }

    public static Summary summarize(double[] values) {
        if (values.length == 0) throw new IllegalArgumentException("no samples");
        double[] sorted = values.clone();
        Arrays.sort(sorted);
        double sum = 0;
        for (double v : sorted) sum += v;
        double mean = sum / sorted.length;
        double sq = 0;
        for (double v : sorted) sq += (v - mean) * (v - mean);
        double sd = sorted.length > 1 ? Math.sqrt(sq / (sorted.length - 1)) : 0;
        Double p95 = sorted.length >= MIN_SAMPLES_FOR_P95 ? percentileSorted(sorted, 95) : null;
        return new Summary(sorted.length, mean, percentileSorted(sorted, 50), p95, sorted[0], sorted[sorted.length - 1], sd);
    }

    public static Summary summarize(long[] values) {
        double[] d = new double[values.length];
        for (int i = 0; i < values.length; i++) d[i] = values[i];
        return summarize(d);
    }

    /**
     * Percentile by the nearest-rank method on already sorted data.
     * The median (p = 50) of an even count is the mean of the two middle values.
     */
    public static double percentileSorted(double[] sorted, double p) {
        int n = sorted.length;
        if (p == 50) {
            return n % 2 == 1 ? sorted[n / 2] : (sorted[n / 2 - 1] + sorted[n / 2]) / 2.0;
        }
        int rank = (int) Math.ceil(p / 100.0 * n);
        return sorted[Math.max(1, Math.min(n, rank)) - 1];
    }

    public static double median(double[] values) {
        double[] s = values.clone();
        Arrays.sort(s);
        return percentileSorted(s, 50);
    }

    public static double min(double[] v) {
        return Arrays.stream(v).min().orElse(Double.NaN);
    }

    public static double max(double[] v) {
        return Arrays.stream(v).max().orElse(Double.NaN);
    }
}

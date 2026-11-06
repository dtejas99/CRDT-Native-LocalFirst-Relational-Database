package com.anvil.backend.simulation;

import java.util.function.LongSupplier;

/**
 * Controllable physical clock shared by all simulated peers. Every read returns the current value
 * and then advances it by {@code step}. With step 0 time is frozen, which lets a demo create two
 * operations with the SAME timestamp to show the Peer-ID tie-breaker.
 */
public final class SimulatedTime implements LongSupplier {
    private long now;
    private long step = 1;

    public SimulatedTime(long start) {
        this.now = start;
    }

    @Override
    public synchronized long getAsLong() {
        long v = now;
        now += step;
        return v;
    }

    public synchronized void set(long value) { this.now = value; }
    public synchronized void setStep(long step) { this.step = step; }
    public synchronized long peek() { return now; }
}

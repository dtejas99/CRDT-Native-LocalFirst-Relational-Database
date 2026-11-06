package com.anvil.backend.benchmark.suite;

import java.util.ArrayList;
import java.util.List;

/** Collects the correctness checks performed while benchmarking; a failed check invalidates the run. */
public final class Validation {
    public record Check(String name, boolean passed, String detail) {
    }

    private final List<Check> checks = new ArrayList<>();

    public void add(String name, boolean passed, String detail) {
        checks.add(new Check(name, passed, detail));
    }

    public List<Check> checks() { return checks; }

    public boolean allPassed() {
        return checks.stream().allMatch(Check::passed);
    }

    public ResultTable toTable() {
        ResultTable t = new ResultTable("validation", "check", "passed", "detail");
        for (Check c : checks) t.add(c.name(), c.passed(), c.detail());
        return t;
    }
}

package com.anvil.backend.simulation;

import com.anvil.backend.benchmark.BenchmarkRunner;
import com.anvil.backend.conflict.Conflict;
import com.anvil.backend.simulation.ConvergenceHarness.Report;
import com.anvil.backend.synchronization.SyncReport;
import java.util.List;

/** Everything a demo produced, ready to be shown by the dashboard. */
public record DemoResult(int id, String title, boolean success, List<String> steps, List<Group> groups,
                         List<Conflict> conflicts, List<SyncReport> syncReports, Report convergence,
                         BenchmarkRunner.Report benchmark, String finalMessage) {

    /** A labelled set of peers (a demo may run several clusters, e.g. one per FK policy). */
    public record Group(String label, List<PeerSummary> peers) {
    }
}

package com.anvil.backend.peer;

import com.anvil.backend.conflict.Conflict;
import java.util.List;

/**
 * Outcome of merging received operations into a peer.
 *
 * @param received      operations that were new to this peer
 * @param newConflicts  conflicts discovered by this merge
 * @param mergeNanos    time spent merging + materializing + re-validating
 * @param valid         true if the full constraint audit after the merge found nothing
 * @param rebuilt       true if the state had to be rebuilt by replaying the whole log
 */
public record MergeResult(int received, List<Conflict> newConflicts, long mergeNanos, boolean valid,
                          List<String> violations, boolean rebuilt) {
}

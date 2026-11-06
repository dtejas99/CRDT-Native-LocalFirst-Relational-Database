package com.anvil.backend.synchronization;

import com.anvil.backend.conflict.Conflict;
import java.util.List;

/**
 * What one directional transfer ({@code from -> to}) did.
 *
 * @param opsBefore   operations the receiver held before
 * @param opsShipped  operations put on the wire (the delta in DELTA mode, the whole log in FULL mode)
 * @param opsNew      shipped operations that were actually new to the receiver
 * @param opsAfter    operations the receiver holds afterwards
 * @param payloadBytes size of the shipped JSON payload
 */
public record SyncReport(String from, String to, SyncEngine.Mode mode, SyncEngine.Status status, String message,
                         int opsBefore, int opsShipped, int opsNew, int opsAfter, int payloadBytes,
                         long syncNanos, long mergeNanos, List<Conflict> newConflicts, String hashAfter,
                         boolean valid) {
}

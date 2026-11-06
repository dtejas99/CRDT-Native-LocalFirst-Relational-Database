package com.anvil.backend.conflict;

import com.anvil.backend.operationlog.Operation;

/**
 * A detected conflict with everything needed to explain it.
 *
 * @param opA        the operation that was already applied (the "incumbent")
 * @param opB        the operation that clashed with it
 * @param constraint e.g. "UNIQUE (email)" or "FOREIGN KEY (department_id) -> department(id)"
 * @param explanation human-readable multi-line explanation shown by the dashboard
 */
public record Conflict(String id, ConflictType type, String table, String constraint,
                       Operation opA, Operation opB, ConflictRule rule,
                       Operation winner, Operation loser, String finalAction, String explanation) {
}

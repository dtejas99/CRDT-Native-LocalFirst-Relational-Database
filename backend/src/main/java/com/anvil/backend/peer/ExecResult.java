package com.anvil.backend.peer;

import com.anvil.backend.operationlog.Operation;
import java.util.List;

/** Result of executing one SQL statement on a peer. */
public record ExecResult(String statementType, String message, int rowsAffected, List<String> columns,
                         List<List<Object>> rows, List<Operation> operations) {
}

package com.anvil.backend.operationlog;

/** What happened to an operation when this peer materialized it. */
public enum OpStatus {
    APPLIED,   // took effect
    REJECTED,  // violated a constraint / lost a conflict, had no effect
    SKIPPED,   // target row no longer exists (deleted / evicted earlier in canonical order)
    EVICTED,   // was applied, later removed because a conflicting operation won
    CASCADED   // was applied, later removed by an FK cascade
}

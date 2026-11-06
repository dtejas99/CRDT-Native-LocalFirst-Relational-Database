package com.anvil.backend.operationlog;

/** Kinds of row-level operations that are recorded in the log and replicated. */
public enum OpType {
    CREATE_TABLE, INSERT, UPDATE, DELETE
}

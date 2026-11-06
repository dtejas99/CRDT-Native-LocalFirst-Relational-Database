package com.anvil.backend.operationlog;

/** Status of an operation on one peer, with a short human-readable reason. */
public record StatusEntry(OpStatus status, String detail) {
}

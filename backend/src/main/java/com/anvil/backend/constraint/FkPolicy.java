package com.anvil.backend.constraint;

/**
 * Deterministic policy for the "parent deleted while a child references it" situation.
 * It must be identical on every peer of a cluster.
 */
public enum FkPolicy {
    /**
     * A parent DELETE always wins: child rows that would be orphaned are removed
     * (or, if the child arrives after the delete in canonical order, rejected).
     * The final state does not depend on which operation has the larger HLC.
     */
    CASCADE_DELETE,

    /**
     * Whichever of the two operations has the smaller HLC is applied first; the later one,
     * which would break the foreign key, is rejected.
     */
    RESTRICT
}

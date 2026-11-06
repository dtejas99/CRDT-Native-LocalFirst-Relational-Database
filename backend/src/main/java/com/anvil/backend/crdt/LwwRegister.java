package com.anvil.backend.crdt;

/**
 * Last-Writer-Wins Register: a CRDT holding one value. Merging two registers keeps the one with
 * the greater HLC; {@code tag} (the id of the operation that wrote it) breaks exact ties.
 * {@link #merge} is commutative, associative and idempotent, which is what makes it a CRDT.
 * Every cell of every ANVIL row is one LWW register, so concurrent updates to different
 * columns of the same row both survive and updates to the same column resolve by HLC.
 */
public record LwwRegister<T>(T value, Hlc hlc, String tag) {

    public LwwRegister<T> merge(LwwRegister<T> other) {
        int c = other.hlc.compareTo(hlc);
        if (c == 0) {
            c = String.valueOf(other.tag).compareTo(String.valueOf(tag));
        }
        return c > 0 ? other : this;
    }

    /** Write a new value; takes effect only if its HLC is greater than the current one. */
    public LwwRegister<T> assign(T newValue, Hlc newHlc, String newTag) {
        return merge(new LwwRegister<>(newValue, newHlc, newTag));
    }
}

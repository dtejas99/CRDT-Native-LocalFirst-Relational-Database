package com.anvil.agent;

public record TransactionReceipt(String transactionId, String peerId, long firstSequence, int eventCount,
                                 long hlcPhysical, int hlcLogical, boolean alreadyCommitted, String requestHash) {
    public long lastSequence() {
        return firstSequence + eventCount - 1L;
    }
}

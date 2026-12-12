package com.anvil.backend.sync;

import java.util.List;
import java.util.Map;

/** Wire contracts for the durable relay; these are separate from simulator Operation JSON. */
public final class RelayDtos {
    private RelayDtos() {}

    public record RegisterPeerRequest(String peerId) {}
    public record RegisterPeerResponse(String peerId, String token) {}
    public record RotatePeerTokenResponse(String peerId, String token) {}
    public record RelayEvent(String eventId, long peerSequence, int transactionOrdinal,
                             int transactionEventCount, int payloadVersion, String payloadJson) {}
    public record TransactionBundle(String transactionId, String peerId, long firstSequence, int eventCount,
                                    long hlcPhysical, int hlcLogical, List<RelayEvent> events) {}
    public record UploadRequest(List<TransactionBundle> transactions) {}
    public record UploadResponse(String peerId, int acceptedTransactions, int duplicateTransactions,
                                 long acceptedThroughSequence) {}
    public record DownloadRequest(Map<String, Long> afterSequences) {}
    public record DownloadResponse(List<TransactionBundle> transactions, Map<String, Long> nextSequences,
                                   boolean hasMore) {}
}

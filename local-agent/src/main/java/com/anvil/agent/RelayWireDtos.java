package com.anvil.agent;

import java.util.List;
import java.util.Map;

/** Exact JSON field names used by backend RelayDtos; payloadJson intentionally stays a JSON string. */
final class RelayWireDtos {
    private RelayWireDtos() {}

    record Event(String eventId, long peerSequence, int transactionOrdinal,
                 int transactionEventCount, int payloadVersion, String payloadJson) {}
    record Transaction(String transactionId, String peerId, long firstSequence, int eventCount,
                       long hlcPhysical, int hlcLogical, List<Event> events) {}
    record UploadRequest(List<Transaction> transactions) {}
    record UploadResponse(String peerId, int acceptedTransactions, int duplicateTransactions,
                          long acceptedThroughSequence) {}
    record DownloadRequest(Map<String, Long> afterSequences) {}
    record DownloadResponse(List<Transaction> transactions, Map<String, Long> nextSequences,
                            boolean hasMore) {}
}

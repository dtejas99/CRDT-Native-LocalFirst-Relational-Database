package com.anvil.agent;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;

/** Phase 3B transport and durable staging only; it never applies received business row images. */
@Service
public class LocalSyncService {
    private final LocalSyncRepository repository;
    private final PeerMetadataRepository peerMetadata;
    private final RelayHttpClient relay;

    public LocalSyncService(LocalSyncRepository repository, PeerMetadataRepository peerMetadata, RelayHttpClient relay) {
        this.repository = repository;
        this.peerMetadata = peerMetadata;
        this.relay = relay;
    }

    public synchronized Map<String, Object> push() {
        try {
            requireConfigured();
            String peerId = peerMetadata.read().peerId();
            List<RelayWireDtos.Transaction> pending = repository.pendingTransactions();
            if (pending.isEmpty()) {
                return Map.of("status", "UP_TO_DATE", "uploadedTransactions", 0,
                        "uploadedThroughSequence", repository.uploadedThroughSequence());
            }
            RelayWireDtos.UploadResponse response = relay.upload(new RelayWireDtos.UploadRequest(pending));
            long expectedThrough = pending.get(pending.size() - 1).firstSequence()
                    + pending.get(pending.size() - 1).eventCount() - 1L;
            if (response == null || !peerId.equals(response.peerId())
                    || response.acceptedTransactions() < 0 || response.duplicateTransactions() < 0
                    || response.acceptedTransactions() + response.duplicateTransactions() != pending.size()
                    || response.acceptedThroughSequence() != expectedThrough)
                throw new LocalSyncRepository.LocalSyncException("Relay acknowledgement does not cover the uploaded complete transactions");
            repository.acknowledgeUpload(peerId, response.acceptedThroughSequence(), expectedThrough);
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("status", "OK");
            result.put("acceptedTransactions", response.acceptedTransactions());
            result.put("duplicateTransactions", response.duplicateTransactions());
            result.put("uploadedThroughSequence", response.acceptedThroughSequence());
            result.put("morePending", repository.pendingTransactionCount() > 0);
            return result;
        } catch (RuntimeException e) {
            String safe = safeMessage(e);
            recordFailure("push", safe);
            throw new SyncOperationException("Push failed: " + safe, e);
        }
    }

    public synchronized Map<String, Object> pull() {
        try {
            requireConfigured();
            Map<String, Long> watermarks = repository.downloadWatermarks();
            RelayWireDtos.DownloadResponse response = relay.download(new RelayWireDtos.DownloadRequest(watermarks));
            int staged = repository.stageDownload(peerMetadata.read().peerId(), response);
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("status", "OK");
            result.put("stagedTransactions", staged);
            result.put("nextSequences", response.nextSequences());
            result.put("hasMore", response.hasMore());
            result.put("appliedTransactions", 0);
            return result;
        } catch (RuntimeException e) {
            String safe = safeMessage(e);
            recordFailure("pull", safe);
            throw new SyncOperationException("Pull failed: " + safe, e);
        }
    }

    public Map<String, Object> status() {
        try { return repository.status(relay.configured()); }
        catch (org.springframework.dao.DataAccessException e) {
            return Map.of("relayConfigured", relay.configured(), "status", "LOCAL_DATABASE_UNAVAILABLE",
                    "error", "Local MySQL sync metadata is unavailable; persisted sync status could not be read");
        }
    }

    private void requireConfigured() {
        if (!relay.configured()) throw new LocalSyncRepository.LocalSyncException(
                "Relay URL and peer token are not configured, or the relay URL is invalid/insecure");
    }

    private void recordFailure(String direction, String safe) {
        try { repository.recordFailure(direction, safe); }
        catch (RuntimeException ignored) { /* Preserve the primary sync error; status may be unavailable with MySQL. */ }
    }

    private static String safeMessage(RuntimeException e) {
        if (e instanceof SyncOperationException sync) return sync.getMessage();
        if (e instanceof RelayHttpClient.RelayTransportException transport) return transport.getMessage();
        if (e instanceof LocalSyncRepository.LocalSyncException local) return local.getMessage();
        return "Local synchronization failed; inspect local agent logs";
    }

    public static final class SyncOperationException extends RuntimeException {
        public SyncOperationException(String message, Throwable cause) { super(message, cause); }
    }
}

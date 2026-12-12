package com.anvil.agent;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class BaselineManifestTest {
    private static final String HASH = "a".repeat(64);
    private static final String PEER = UUID.randomUUID().toString();
    private static final BaselineManifest.HlcCheckpoint HLC = new BaselineManifest.HlcCheckpoint(1, 0, PEER);

    @Test
    void rejectsNullFrontierWithoutThrowing() {
        BaselineManifest manifest = manifest(null);
        assertFalse(manifest.hasValidId());
    }

    @Test
    void rejectsMissingLocalPeerEntryAndMalformedEntries() {
        BaselineManifest missing = manifest(Map.of(UUID.randomUUID().toString(), 0L));
        assertFalse(missing.hasValidId());

        BaselineManifest nullSequence = manifest(java.util.Collections.singletonMap(PEER, null));
        assertFalse(nullSequence.hasValidId());

        BaselineManifest nullPeer = manifest(java.util.Collections.singletonMap(null, 0L));
        assertFalse(nullPeer.hasValidId());
    }

    @Test
    void rejectsNegativeSequenceAndAcceptsValidFrontiers() {
        BaselineManifest negative = manifest(Map.of(PEER, -1L));
        assertFalse(negative.hasValidId());

        BaselineManifest valid = BaselineManifest.create(List.of("demo"), HASH, HASH, Map.of(PEER, 0L), HLC);
        assertTrue(valid.hasValidId());
        assertThrows(IllegalArgumentException.class, () -> BaselineManifest.create(List.of("demo"), HASH,
                HASH, null, HLC));
    }

    private static BaselineManifest manifest(Map<String, Long> frontier) {
        return new BaselineManifest(BaselineManifest.CURRENT_VERSION, HASH, List.of("demo"), HASH, HASH,
                frontier, HLC, 0, 0);
    }
}

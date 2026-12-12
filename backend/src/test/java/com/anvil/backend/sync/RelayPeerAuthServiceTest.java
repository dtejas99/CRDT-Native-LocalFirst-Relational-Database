package com.anvil.backend.sync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.UUID;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

class RelayPeerAuthServiceTest {
    private JdbcTemplate jdbc;
    private RelayPeerAuthService auth;

    @BeforeEach
    void setUp() {
        JdbcDataSource source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:relay_auth_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        jdbc = new JdbcTemplate(source);
        RelaySchemaInitializer.ensure(jdbc);
        auth = new RelayPeerAuthService(jdbc, "registration-admin-token");
    }

    @Test
    void registrationIssuesDistinctPeerTokensAndPersistsOnlyTheirHashes() {
        String peerA = UUID.randomUUID().toString();
        String peerB = UUID.randomUUID().toString();
        String tokenA = auth.register("registration-admin-token", peerA);
        String tokenB = auth.register("registration-admin-token", peerB);

        assertNotEquals(tokenA, tokenB);
        assertEquals(peerA, auth.authenticate("Bearer " + tokenA));
        assertEquals(peerB, auth.authenticate("Bearer " + tokenB));
        assertEquals(RelayPeerAuthService.sha256(tokenA), jdbc.queryForObject(
                "SELECT token_hash FROM relay_peer WHERE peer_id = ?", String.class, peerA));
        assertTrue(!tokenA.equals(jdbc.queryForObject("SELECT token_hash FROM relay_peer WHERE peer_id = ?", String.class, peerA)));
    }

    @Test
    void rejectsBadAdminTokenUnknownPeerTokenAndDuplicateRegistration() {
        assertThrows(ResponseStatusException.class, () -> auth.register("wrong", UUID.randomUUID().toString()));
        String peer = UUID.randomUUID().toString();
        auth.register("registration-admin-token", peer);
        assertThrows(ResponseStatusException.class, () -> auth.register("registration-admin-token", peer));
        assertThrows(ResponseStatusException.class, () -> auth.authenticate("Bearer not-a-peer-token"));
        assertThrows(ResponseStatusException.class, () -> auth.authenticate(null));
    }

    @Test
    void rotationInvalidatesOldTokenStoresOnlyHashAndPreservesPeerSequence() {
        String peer = UUID.randomUUID().toString();
        String oldToken = auth.register("registration-admin-token", peer);
        jdbc.update("UPDATE relay_peer SET last_sequence = 27 WHERE peer_id = ?", peer);

        String newToken = auth.rotateToken("registration-admin-token", peer);

        assertNotEquals(oldToken, newToken);
        ResponseStatusException oldRejected = assertThrows(ResponseStatusException.class,
                () -> auth.authenticate("Bearer " + oldToken));
        assertEquals(HttpStatus.UNAUTHORIZED, oldRejected.getStatusCode());
        assertEquals(peer, auth.authenticate("Bearer " + newToken));
        assertEquals(RelayPeerAuthService.sha256(newToken), jdbc.queryForObject(
                "SELECT token_hash FROM relay_peer WHERE peer_id = ?", String.class, peer));
        assertEquals(27L, jdbc.queryForObject("SELECT last_sequence FROM relay_peer WHERE peer_id = ?", Long.class, peer));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM relay_peer WHERE peer_id = ?", Integer.class, peer));
    }

    @Test
    void rotationRejectsInvalidAdminTokenAndUnknownPeerId() {
        String peer = UUID.randomUUID().toString();
        ResponseStatusException badAdmin = assertThrows(ResponseStatusException.class,
                () -> auth.rotateToken("wrong", peer));
        assertEquals(HttpStatus.UNAUTHORIZED, badAdmin.getStatusCode());

        ResponseStatusException missing = assertThrows(ResponseStatusException.class,
                () -> auth.rotateToken("registration-admin-token", peer));
        assertEquals(HttpStatus.NOT_FOUND, missing.getStatusCode());
    }
}

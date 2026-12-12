package com.anvil.backend.sync;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/** Admin-gated peer enrollment and bearer-token verification for relay APIs. */
@Service
public class RelayPeerAuthService {
    private static final SecureRandom RANDOM = new SecureRandom();
    private final JdbcTemplate jdbc;
    private final String adminToken;

    public RelayPeerAuthService(JdbcTemplate jdbc,
                                @Value("${anvil.relay.admin-token:}") String adminToken) {
        this.jdbc = jdbc;
        this.adminToken = adminToken == null ? "" : adminToken;
    }

    public String register(String suppliedAdminToken, String peerId) {
        requireAdmin(suppliedAdminToken, "Peer registration");
        validatePeerId(peerId);
        String token = newToken();
        try {
            jdbc.update("INSERT INTO relay_peer (peer_id, token_hash, last_sequence) VALUES (?, ?, 0)", peerId, sha256(token));
        } catch (DuplicateKeyException e) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "peerId is already registered");
        }
        return token;
    }

    /** Replaces only the peer's token hash; sequence and relay event data remain untouched. */
    public String rotateToken(String suppliedAdminToken, String peerId) {
        requireAdmin(suppliedAdminToken, "Peer token rotation");
        validatePeerId(peerId);
        String token = newToken();
        int changed = jdbc.update("UPDATE relay_peer SET token_hash = ? WHERE peer_id = ?", sha256(token), peerId);
        if (changed == 0) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "peerId is not registered");
        return token;
    }

    public String authenticate(String authorization) {
        if (authorization == null || !authorization.startsWith("Bearer ") || authorization.length() <= 7)
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "A peer bearer token is required");
        String token = authorization.substring(7).trim();
        if (token.isEmpty()) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "A peer bearer token is required");
        try {
            return jdbc.queryForObject("SELECT peer_id FROM relay_peer WHERE token_hash = ?", String.class, sha256(token));
        } catch (org.springframework.dao.EmptyResultDataAccessException e) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Invalid peer bearer token");
        }
    }

    private static String newToken() {
        byte[] token = new byte[32];
        RANDOM.nextBytes(token);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(token);
    }

    private void requireAdmin(String suppliedAdminToken, String action) {
        if (adminToken.isBlank()) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                action + " is disabled until ANVIL_RELAY_ADMIN_TOKEN is configured");
        if (!constantTimeEquals(adminToken, suppliedAdminToken))
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Invalid relay administrator token");
    }

    private static void validatePeerId(String peerId) {
        if (peerId == null || peerId.length() != 36) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "peerId must be a UUID");
        try {
            if (!UUID.fromString(peerId).toString().equals(peerId)) throw new IllegalArgumentException();
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "peerId must be a UUID");
        }
    }

    private static boolean constantTimeEquals(String expected, String supplied) {
        if (supplied == null) supplied = "";
        return MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8), supplied.getBytes(StandardCharsets.UTF_8));
    }

    static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }
}

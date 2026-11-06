package com.anvil.backend.dto;

import java.time.Instant;

/**
 * JSON shape returned by GET /api/health.
 */
public record HealthResponse(String application, String status, String version, Instant timestamp) {
}

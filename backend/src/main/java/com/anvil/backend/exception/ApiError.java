package com.anvil.backend.exception;

import java.time.Instant;

/**
 * The one JSON shape used for every error response.
 */
public record ApiError(Instant timestamp, int status, String error, String message, String path) {
}

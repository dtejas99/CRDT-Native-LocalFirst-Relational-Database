package com.anvil.backend.exception;

import org.springframework.http.HttpStatus;

/**
 * Base class for all ANVIL-specific errors. Later phases will create
 * subclasses (SQL errors, constraint violations, sync errors, ...).
 * Each one carries the HTTP status that should be sent to the client.
 */
public class AnvilException extends RuntimeException {

    private final HttpStatus status;

    public AnvilException(String message, HttpStatus status) {
        super(message);
        this.status = status;
    }

    public HttpStatus getStatus() {
        return status;
    }
}

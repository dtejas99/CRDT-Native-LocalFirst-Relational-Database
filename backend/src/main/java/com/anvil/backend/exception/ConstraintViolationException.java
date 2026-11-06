package com.anvil.backend.exception;

import org.springframework.http.HttpStatus;

/** A local write was refused because it would break a PK / UNIQUE / FK / NOT NULL constraint. */
public class ConstraintViolationException extends AnvilException {
    public ConstraintViolationException(String message) {
        super(message, HttpStatus.CONFLICT);
    }
}

package com.anvil.backend.exception;

import org.springframework.http.HttpStatus;

/** A request parameter has an invalid value. */
public class BadRequestException extends AnvilException {
    public BadRequestException(String message) {
        super(message, HttpStatus.BAD_REQUEST);
    }
}

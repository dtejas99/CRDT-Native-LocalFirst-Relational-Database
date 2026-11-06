package com.anvil.backend.exception;

import org.springframework.http.HttpStatus;

/** An unknown peer / demo / resource was requested. */
public class ResourceNotFoundException extends AnvilException {
    public ResourceNotFoundException(String message) {
        super(message, HttpStatus.NOT_FOUND);
    }
}

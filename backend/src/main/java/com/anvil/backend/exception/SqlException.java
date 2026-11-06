package com.anvil.backend.exception;

import org.springframework.http.HttpStatus;

/** The SQL text is invalid or refers to something that does not exist. */
public class SqlException extends AnvilException {
    public SqlException(String message) {
        super(message, HttpStatus.BAD_REQUEST);
    }
}

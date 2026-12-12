package com.anvil.agent;

/** Safe diagnostic for metadata bootstrap failures; avoids returning JDBC details to HTTP clients. */
public class MetadataInitializationException extends RuntimeException {
    public MetadataInitializationException(String message, Throwable cause) {
        super(message, cause);
    }
}

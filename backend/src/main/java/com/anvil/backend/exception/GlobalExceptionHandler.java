package com.anvil.backend.exception;

import java.time.Instant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

/**
 * Catches exceptions thrown anywhere in the controllers/services and turns
 * them into a consistent JSON error (ApiError).
 *
 * It extends Spring's ResponseEntityExceptionHandler, which already knows how to
 * handle standard web errors (404 not found, 405 wrong method, 400 bad JSON...).
 */
@RestControllerAdvice
public class GlobalExceptionHandler extends ResponseEntityExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    /** Our own errors: use the status the exception asks for. */
    @ExceptionHandler(AnvilException.class)
    public ResponseEntity<ApiError> handleAnvilException(AnvilException ex, WebRequest request) {
        log.warn("ANVIL error: {}", ex.getMessage());
        return build(ex.getStatus(), ex.getMessage(), request);
    }

    /** Anything unexpected: log the details, but show the client a safe message. */
    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiError> handleUnexpected(Exception ex, WebRequest request) {
        log.error("Unexpected error", ex);
        return build(HttpStatus.INTERNAL_SERVER_ERROR, "An unexpected error occurred", request);
    }

    /** Makes Spring's built-in web errors use the same ApiError shape. */
    @Override
    protected ResponseEntity<Object> handleExceptionInternal(
            Exception ex, Object body, HttpHeaders headers, HttpStatusCode statusCode, WebRequest request) {
        log.warn("Request error ({}): {}", statusCode.value(), ex.getMessage());
        ApiError error = new ApiError(
                Instant.now(), statusCode.value(), reason(statusCode), ex.getMessage(), path(request));
        return new ResponseEntity<>(error, headers, statusCode);
    }

    private ResponseEntity<ApiError> build(HttpStatus status, String message, WebRequest request) {
        ApiError error = new ApiError(Instant.now(), status.value(), status.getReasonPhrase(), message, path(request));
        return ResponseEntity.status(status).body(error);
    }

    private String reason(HttpStatusCode code) {
        HttpStatus status = HttpStatus.resolve(code.value());
        return status != null ? status.getReasonPhrase() : "Error";
    }

    private String path(WebRequest request) {
        // getDescription(false) looks like "uri=/api/health"
        return request.getDescription(false).replaceFirst("^uri=", "");
    }
}

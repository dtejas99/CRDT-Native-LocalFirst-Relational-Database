package com.anvil.agent;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/** Local-only, read-only baseline inspection. There is deliberately no baseline installation route. */
@RestController
@RequestMapping("/local/api/baseline")
public class BaselineController {
    private final BaselineVerifier verifier;

    public BaselineController(BaselineVerifier verifier) { this.verifier = verifier; }

    @GetMapping("/manifest")
    public BaselineManifest manifest() {
        try { return verifier.manifest(); }
        catch (BaselineVerifier.BaselineException e) { throw response(e); }
    }

    /** POST is used to supply the source manifest and explicit operator approval; this performs reads only. */
    @PostMapping("/verify")
    public BaselineVerifier.VerificationResult verify(@RequestBody BaselineVerifier.VerificationRequest request) {
        try { return verifier.verify(request); }
        catch (BaselineVerifier.BaselineException e) { throw response(e); }
    }

    private static ResponseStatusException response(BaselineVerifier.BaselineException e) {
        HttpStatus status = switch (e.code()) {
            case "ALLOWLIST_REQUIRED", "ALLOWLIST_TABLE_INVALID", "INVALID_MANIFEST", "UNSUPPORTED_PRIMARY_KEY",
                    "UNSUPPORTED_UNIQUE_KEY", "UNSUPPORTED_FOREIGN_KEY", "UNSUPPORTED_COLUMN_TYPE",
                    "UNSUPPORTED_STORAGE_ENGINE", "UNSUPPORTED_DATABASE", "UNSUPPORTED_PARTITIONING",
                    "UNSUPPORTED_COLUMN_FEATURE", "UNSUPPORTED_INDEX", "UNSUPPORTED_INDEX_TYPE" -> HttpStatus.BAD_REQUEST;
            case "BASELINE_MISMATCH", "LOCAL_HISTORY_OUTSIDE_BASELINE", "LOCAL_FRONTIER_IDENTITY_MISMATCH",
                    "LOCAL_FRONTIER_AHEAD_OF_BASELINE",
                    "STAGED_TRANSACTIONS_PRESENT", "OPERATOR_APPROVAL_REQUIRED" -> HttpStatus.CONFLICT;
            default -> HttpStatus.SERVICE_UNAVAILABLE;
        };
        return new ResponseStatusException(status, e.code() + ": " + e.getMessage());
    }
}

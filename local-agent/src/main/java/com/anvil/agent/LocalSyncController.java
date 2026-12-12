package com.anvil.agent;

import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/** Manual push/pull controls and status for the Local Agent's Phase 3B transport. */
@RestController
@RequestMapping("/local/api/sync")
public class LocalSyncController {
    private final LocalSyncService sync;

    public LocalSyncController(LocalSyncService sync) { this.sync = sync; }

    @GetMapping("/status")
    public Map<String, Object> status() { return sync.status(); }

    @PostMapping("/push")
    public Map<String, Object> push() { return run(sync::push, "push"); }

    @PostMapping("/pull")
    public Map<String, Object> pull() { return run(sync::pull, "pull"); }

    private static Map<String, Object> run(java.util.function.Supplier<Map<String, Object>> operation, String name) {
        try { return operation.get(); }
        catch (LocalSyncService.SyncOperationException e) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    name + " failed; GET /local/api/sync/status reports the last safe error", e);
        }
    }
}

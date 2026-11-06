package com.anvil.backend.service;

import com.anvil.backend.config.AnvilProperties;
import com.anvil.backend.dto.HealthResponse;
import java.time.Instant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Business logic for the health check. Later phases can add real checks here
 * (for example: is the storage engine ready?).
 */
@Service
public class HealthService {

    private static final Logger log = LoggerFactory.getLogger(HealthService.class);

    private final AnvilProperties properties;

    public HealthService(AnvilProperties properties) {
        this.properties = properties;
    }

    public HealthResponse getHealth() {
        log.debug("Health check requested");
        return new HealthResponse(properties.name(), "UP", properties.version(), Instant.now());
    }
}

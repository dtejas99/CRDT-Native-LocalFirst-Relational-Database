package com.anvil.backend.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Typed access to the "anvil.*" settings in application.properties.
 */
@ConfigurationProperties(prefix = "anvil")
public record AnvilProperties(String name, String version) {
}

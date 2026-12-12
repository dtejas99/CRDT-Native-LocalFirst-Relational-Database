package com.anvil.agent;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;

class RelayHttpClientConfigurationTest {
    @Test
    void acceptsRemoteRelayOnlyWhenConfiguredWithHttps() {
        assertTrue(new RelayHttpClient(RestClient.builder(), "https://relay.example.test:8080", "peer-token").configured());
        assertFalse(new RelayHttpClient(RestClient.builder(), "http://relay.example.test:8080", "peer-token").configured());
        assertTrue(new RelayHttpClient(RestClient.builder(), "http://127.0.0.1:8080", "peer-token").configured());
        assertFalse(new RelayHttpClient(RestClient.builder(), "https://relay.example.test:8080", "").configured());
    }
}

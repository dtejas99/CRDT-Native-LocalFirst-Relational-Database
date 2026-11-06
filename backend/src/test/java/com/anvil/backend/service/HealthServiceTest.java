package com.anvil.backend.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.anvil.backend.config.AnvilProperties;
import com.anvil.backend.dto.HealthResponse;
import org.junit.jupiter.api.Test;

/** Plain unit test: no Spring involved, so it runs very fast. */
class HealthServiceTest {

    @Test
    void getHealthReturnsUpWithConfiguredName() {
        HealthService service = new HealthService(new AnvilProperties("ANVIL", "test"));

        HealthResponse response = service.getHealth();

        assertThat(response.application()).isEqualTo("ANVIL");
        assertThat(response.status()).isEqualTo("UP");
        assertThat(response.version()).isEqualTo("test");
        assertThat(response.timestamp()).isNotNull();
    }
}

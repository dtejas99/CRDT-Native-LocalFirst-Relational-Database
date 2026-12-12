package com.anvil.agent;

import static org.junit.jupiter.api.Assertions.assertNotNull;

import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

class OutboxServiceContextTest {
    @Test
    void springContextCreatesOutboxServiceWithItsInjectedDependencies() {
        try (ConfigurableApplicationContext context = new SpringApplicationBuilder(LocalAgentApplication.class)
                .web(WebApplicationType.NONE)
                .properties("spring.datasource.url=jdbc:h2:mem:context_test;MODE=MySQL;DB_CLOSE_DELAY=-1",
                        "spring.datasource.driver-class-name=org.h2.Driver",
                        "spring.datasource.username=sa", "spring.datasource.password=")
                .run()) {
            assertNotNull(context.getBean(OutboxTransactionService.class));
            assertNotNull(context.getBean(LocalSyncRepository.class));
            assertNotNull(context.getBean(LocalSyncService.class));
            assertNotNull(context.getBean(LocalSyncController.class));
        }
    }
}

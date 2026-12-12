package com.anvil.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

class OutboxServiceContextTest {
    @Test
    void springContextCreatesOutboxServiceWithItsInjectedDependencies() {
        try (ConfigurableApplicationContext context = new SpringApplicationBuilder(LocalAgentApplication.class)
                .web(WebApplicationType.NONE)
                .properties("logging.level.root=ERROR",
                        "ANVIL_MYSQL_USER=peer-b-agent-user", "ANVIL_MYSQL_PASSWORD=peer-b-db-secret",
                        "ANVIL_RELAY_URL=https://relay.example.test:8080",
                        "ANVIL_RELAY_PEER_TOKEN=peer-b-relay-token")
                .run("--spring.datasource.url=jdbc:h2:mem:context_test;MODE=MySQL;DB_CLOSE_DELAY=-1",
                        "--spring.datasource.driver-class-name=org.h2.Driver")) {
            assertNotNull(context.getBean(OutboxTransactionService.class));
            assertNotNull(context.getBean(LocalSyncRepository.class));
            assertNotNull(context.getBean(LocalSyncService.class));
            assertNotNull(context.getBean(LocalSyncController.class));
            assertEquals("peer-b-agent-user", ((HikariDataSource) context.getBean(javax.sql.DataSource.class)).getUsername());
            assertEquals("peer-b-db-secret", ((HikariDataSource) context.getBean(javax.sql.DataSource.class)).getPassword());
            assertTrue(context.getBean(RelayHttpClient.class).configured());
            var status = context.getBean(LocalSyncService.class).status();
            assertTrue(Boolean.TRUE.equals(status.get("relayConfigured")));
            assertFalse(status.toString().contains("peer-b-db-secret"));
            assertFalse(status.toString().contains("peer-b-relay-token"));
        }
    }
}

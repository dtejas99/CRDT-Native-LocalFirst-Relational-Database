package com.anvil.agent;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.UUID;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.client.RestClient;

class LocalSyncControllerTest {
    @Test
    void exposesStatusAndSafePushFailureEndpoints() throws Exception {
        JdbcDataSource source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:sync_controller_" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        JdbcTemplate jdbc = new JdbcTemplate(source);
        PeerMetadataRepository peerMetadata = new PeerMetadataRepository(jdbc);
        var manager = new DataSourceTransactionManager(source);
        LocalSyncRepository repository = new LocalSyncRepository(jdbc, peerMetadata, new ObjectMapper(), manager);
        LocalSyncService service = new LocalSyncService(repository, peerMetadata,
                new RelayHttpClient(RestClient.builder(), "", ""));
        MockMvc mvc = MockMvcBuilders.standaloneSetup(new LocalSyncController(service)).build();

        mvc.perform(get("/local/api/sync/status"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.relayConfigured").value(false))
                .andExpect(jsonPath("$.uploadedThroughSequence").value(0))
                .andExpect(jsonPath("$.peerToken").doesNotExist());

        mvc.perform(post("/local/api/sync/push"))
                .andExpect(status().isServiceUnavailable());

        mvc.perform(get("/local/api/sync/status"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.lastPushStatus").value("ERROR"))
                .andExpect(jsonPath("$.lastPushError").value(org.hamcrest.Matchers.containsString("not configured")));
    }
}

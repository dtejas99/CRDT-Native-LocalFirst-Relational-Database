package com.anvil.backend.sync;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.anvil.backend.sync.RelayDtos.RelayEvent;
import com.anvil.backend.sync.RelayDtos.TransactionBundle;
import com.anvil.backend.sync.RelayDtos.UploadRequest;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import java.util.UUID;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class RelayControllerTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private MockMvc mvc;
    private JdbcTemplate jdbc;

    @BeforeEach
    void setUp() {
        JdbcDataSource source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:relay_http_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        jdbc = new JdbcTemplate(source);
        RelaySchemaInitializer.ensure(jdbc);
        var auth = new RelayPeerAuthService(jdbc, "one-time-admin-secret");
        var relay = new DurableRelayService(jdbc, new DataSourceTransactionManager(source), mapper);
        mvc = MockMvcBuilders.standaloneSetup(new RelayController(auth, relay))
                .addFilters(new RelayHttpsEnforcementFilter()).build();
    }

    @Test
    void registrationUploadAndDownloadContractsAuthenticatePeers() throws Exception {
        String sender = UUID.randomUUID().toString();
        String receiver = UUID.randomUUID().toString();
        String senderToken = register(sender);
        String receiverToken = register(receiver);
        TransactionBundle transaction = transaction(sender);

        mvc.perform(post("/sync/v1/upload").header("Authorization", "Bearer " + senderToken)
                        .contentType("application/json").content(mapper.writeValueAsString(new UploadRequest(List.of(transaction)))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.acceptedTransactions").value(1))
                .andExpect(jsonPath("$.acceptedThroughSequence").value(1));

        mvc.perform(post("/sync/v1/upload").header("Authorization", "Bearer invalid")
                        .contentType("application/json").content(mapper.writeValueAsString(new UploadRequest(List.of(transaction)))))
                .andExpect(status().isUnauthorized());

        mvc.perform(post("/sync/v1/download").header("Authorization", "Bearer " + receiverToken)
                        .contentType("application/json").content("{\"afterSequences\":{}}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.transactions.length()").value(1))
                .andExpect(jsonPath("$.transactions[0].events.length()").value(1));

        mvc.perform(post("/sync/v1/upload").with(request -> { request.setRemoteAddr("192.168.1.20"); return request; })
                        .header("Authorization", "Bearer " + senderToken).contentType("application/json")
                        .content(mapper.writeValueAsString(new UploadRequest(List.of()))))
                .andExpect(status().is(426));

        mvc.perform(post("/sync/v1/upload").with(request -> {
                            request.setRemoteAddr("192.168.1.20");
                            request.setSecure(true);
                            return request;
                        }).header("Authorization", "Bearer " + senderToken).contentType("application/json")
                        .content(mapper.writeValueAsString(new UploadRequest(List.of()))))
                .andExpect(status().isOk());
    }

    @Test
    void adminCanRotatePeerTokenAndOnlyTheNewTokenAuthenticates() throws Exception {
        String peer = UUID.randomUUID().toString();
        String oldToken = register(peer);
        TransactionBundle existing = transaction(peer);
        mvc.perform(post("/sync/v1/upload").header("Authorization", "Bearer " + oldToken)
                        .contentType("application/json").content(mapper.writeValueAsString(new UploadRequest(List.of(existing)))))
                .andExpect(status().isOk());
        String response = mvc.perform(post("/sync/v1/peers/" + peer + "/token/rotate")
                        .header("X-ANVIL-RELAY-ADMIN", "one-time-admin-secret"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.peerId").value(peer))
                .andExpect(jsonPath("$.token").isString())
                .andReturn().getResponse().getContentAsString();
        String newToken = mapper.readTree(response).get("token").asText();

        mvc.perform(post("/sync/v1/upload").header("Authorization", "Bearer " + oldToken)
                        .contentType("application/json").content("{\"transactions\":[]}"))
                .andExpect(status().isUnauthorized());
        mvc.perform(post("/sync/v1/upload").header("Authorization", "Bearer " + newToken)
                        .contentType("application/json").content("{\"transactions\":[]}"))
                .andExpect(status().isOk());
        org.junit.jupiter.api.Assertions.assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM relay_txn", Integer.class));
        org.junit.jupiter.api.Assertions.assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM relay_event", Integer.class));
        mvc.perform(post("/sync/v1/peers/" + UUID.randomUUID() + "/token/rotate")
                        .header("X-ANVIL-RELAY-ADMIN", "one-time-admin-secret"))
                .andExpect(status().isNotFound());
        mvc.perform(post("/sync/v1/peers/" + peer + "/token/rotate")
                        .header("X-ANVIL-RELAY-ADMIN", "wrong-admin-secret"))
                .andExpect(status().isUnauthorized());
    }

    private String register(String peerId) throws Exception {
        String response = mvc.perform(post("/sync/v1/peers/register").header("X-ANVIL-RELAY-ADMIN", "one-time-admin-secret")
                        .contentType("application/json").content(mapper.writeValueAsString(new RelayDtos.RegisterPeerRequest(peerId))))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        return mapper.readTree(response).get("token").asText();
    }

    private TransactionBundle transaction(String peer) throws Exception {
        String txId = UUID.randomUUID().toString();
        String eventId = UUID.randomUUID().toString();
        ObjectNode body = mapper.createObjectNode();
        body.put("eventId", eventId); body.put("peerId", peer); body.put("peerSequence", 1);
        body.put("transactionId", txId); body.put("transactionOrdinal", 0); body.put("transactionEventCount", 1);
        body.put("transactionHlcPhysical", 10); body.put("transactionHlcLogical", 0);
        body.put("operation", "INSERT"); body.put("table", "demo"); body.put("schemaVersion", "test-v1");
        body.put("origin", "LOCAL_AGENT_SQL"); body.putNull("before");
        body.putObject("after").put("id", 1);
        body.putObject("primaryKey").putArray("columns").add("id");
        ((ObjectNode) body.get("primaryKey")).putArray("values").add(1);
        RelayEvent event = new RelayEvent(eventId, 1, 0, 1, 1, mapper.writeValueAsString(body));
        return new TransactionBundle(txId, peer, 1, 1, 10, 0, List.of(event));
    }
}

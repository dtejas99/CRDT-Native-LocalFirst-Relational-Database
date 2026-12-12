package com.anvil.backend.sync;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.anvil.backend.AnvilApplication;
import com.anvil.backend.sync.RelayDtos.RelayEvent;
import com.anvil.backend.sync.RelayDtos.TransactionBundle;
import com.anvil.backend.sync.RelayDtos.UploadRequest;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

/** Restarts the actual Spring backend context around one durable file-backed relay database. */
class RelayServerRestartTest {
    @Test
    void uploadedEventsAndPeerTokensSurviveBackendContextRestart(@TempDir Path directory) throws Exception {
        String url = "jdbc:h2:file:" + directory.resolve("backend-relay").toAbsolutePath().toString().replace('\\', '/')
                + ";DB_CLOSE_ON_EXIT=FALSE";
        String peer = UUID.randomUUID().toString();
        String receiver = UUID.randomUUID().toString();
        String token;
        TransactionBundle transaction = transaction(peer);

        try (ConfigurableApplicationContext first = start(url)) {
            RelayPeerAuthService auth = first.getBean(RelayPeerAuthService.class);
            DurableRelayService relay = first.getBean(DurableRelayService.class);
            token = auth.register("restart-admin", peer);
            auth.register("restart-admin", receiver);
            relay.upload(peer, new UploadRequest(List.of(transaction)));
        }

        try (ConfigurableApplicationContext restarted = start(url)) {
            RelayPeerAuthService auth = restarted.getBean(RelayPeerAuthService.class);
            DurableRelayService relay = restarted.getBean(DurableRelayService.class);
            assertEquals(peer, auth.authenticate("Bearer " + token));
            var replay = relay.upload(peer, new UploadRequest(List.of(transaction)));
            var download = relay.download(receiver, new RelayDtos.DownloadRequest(Map.of()));
            assertEquals(1, replay.duplicateTransactions());
            assertEquals(0, replay.acceptedTransactions());
            assertEquals(1, download.transactions().size());
            assertEquals(1, download.transactions().get(0).events().size());
        }
    }

    private static ConfigurableApplicationContext start(String jdbcUrl) {
        return new SpringApplicationBuilder(AnvilApplication.class).web(WebApplicationType.NONE)
                .properties("spring.datasource.url=" + jdbcUrl,
                        "anvil.relay.admin-token=restart-admin",
                        "logging.level.root=ERROR")
                .run();
    }

    private static TransactionBundle transaction(String peer) throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        String txId = UUID.randomUUID().toString();
        String eventId = UUID.randomUUID().toString();
        ObjectNode body = mapper.createObjectNode();
        body.put("eventId", eventId); body.put("peerId", peer); body.put("peerSequence", 1);
        body.put("transactionId", txId); body.put("transactionOrdinal", 0); body.put("transactionEventCount", 1);
        body.put("transactionHlcPhysical", 10); body.put("transactionHlcLogical", 0);
        body.put("operation", "INSERT"); body.put("table", "demo"); body.put("schemaVersion", "restart-test-v1");
        body.put("origin", "LOCAL_AGENT_SQL"); body.putNull("before"); body.putObject("after").put("id", 1);
        ObjectNode key = body.putObject("primaryKey"); key.putArray("columns").add("id"); key.putArray("values").add(1);
        return new TransactionBundle(txId, peer, 1, 1, 10, 0,
                List.of(new RelayEvent(eventId, 1, 0, 1, 1, mapper.writeValueAsString(body))));
    }
}

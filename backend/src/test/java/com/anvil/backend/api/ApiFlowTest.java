package com.anvil.backend.api;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

/** End-to-end REST test: SQL on peers, synchronization, conflicts, errors, demos. */
@SpringBootTest
@AutoConfigureMockMvc
class ApiFlowTest {

    @Autowired
    private MockMvc mvc;

    @BeforeEach
    void resetCluster() throws Exception {
        mvc.perform(post("/api/cluster/reset").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"peers\":3,\"policy\":\"CASCADE_DELETE\",\"bootstrap\":true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.peers.length()").value(3));
    }

    private void sql(String peer, String sql) throws Exception {
        mvc.perform(post("/api/peers/" + peer + "/sql").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"sql\":\"" + sql + "\"}"))
                .andExpect(status().isOk());
    }

    @Test
    void offlineWriteThenSyncAllConverges() throws Exception {
        sql("A", "INSERT INTO student VALUES (3, 'Neha', 'neha@x.com', 10)");
        mvc.perform(post("/api/sync/all").contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.overview.converged").value(true))
                .andExpect(jsonPath("$.overview.allValid").value(true));
        mvc.perform(post("/api/peers/C/sql").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"sql\":\"SELECT * FROM student\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.rows.length()").value(3));
    }

    @Test
    void uniqueConflictIsExplained() throws Exception {
        sql("A", "INSERT INTO student (id, name, email) VALUES (3, 'Rahul', 'rahul@gmail.com')");
        sql("B", "INSERT INTO student (id, name, email) VALUES (3, 'Tejas', 'rahul@gmail.com')");
        mvc.perform(post("/api/sync/all").contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isOk());
        mvc.perform(get("/api/peers/A/conflicts"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].rule").value("HLC_GREATER"))
                .andExpect(jsonPath("$[0].winnerPeer").value("B"));
    }

    @Test
    void localConstraintViolationReturns409() throws Exception {
        mvc.perform(post("/api/peers/A/sql").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"sql\":\"INSERT INTO student VALUES (1, 'Dup', 'dup@x.com', 10)\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.status").value(409));
    }

    @Test
    void invalidSqlReturns400() throws Exception {
        mvc.perform(post("/api/peers/A/sql").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"sql\":\"SELEKT nothing\"}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void unknownPeerReturns404() throws Exception {
        mvc.perform(get("/api/peers/Z")).andExpect(status().isNotFound());
    }

    @Test
    void offlinePeerCannotSyncButCanWork() throws Exception {
        mvc.perform(post("/api/peers/C/offline")).andExpect(status().isOk()).andExpect(jsonPath("$.online").value(false));
        sql("C", "INSERT INTO student VALUES (9, 'Offline', 'off@x.com', 10)");
        mvc.perform(post("/api/peers/C/sync")).andExpect(status().isConflict());
        mvc.perform(post("/api/peers/C/online")).andExpect(status().isOk());
        mvc.perform(post("/api/sync/all").contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(jsonPath("$.overview.converged").value(true));
    }

    @Test
    void convergenceEndpointProvesOrderIndependence() throws Exception {
        sql("A", "INSERT INTO student (id, name, email) VALUES (3, 'Rahul', 'same@x.com')");
        sql("B", "INSERT INTO student (id, name, email) VALUES (4, 'Tejas', 'same@x.com')");
        mvc.perform(post("/api/convergence").contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.identicalAcrossOrders").value(true))
                .andExpect(jsonPath("$.allValid").value(true));
    }

    @Test
    void demosAreListedAndRunnable() throws Exception {
        mvc.perform(get("/api/demos")).andExpect(status().isOk()).andExpect(jsonPath("$.demos.length()").value(8));
        mvc.perform(post("/api/demos/2/run")).andExpect(status().isOk()).andExpect(jsonPath("$.success").value(true));
    }

    @Test
    void invalidClusterSizeReturns400() throws Exception {
        mvc.perform(post("/api/cluster/reset").contentType(MediaType.APPLICATION_JSON).content("{\"peers\":1}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void resizingClusterPreservesRetainedPeersAndInitializesNewPeer() throws Exception {
        sql("A", "INSERT INTO student VALUES (3, 'Neha', 'neha@x.com', 10)");
        mvc.perform(post("/api/cluster/resize").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"peers\":4}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.peers.length()").value(4))
                .andExpect(jsonPath("$.peers[3].id").value("D"));
        mvc.perform(get("/api/peers/D"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.tables.length()").value(2));
        mvc.perform(get("/api/peers/A"))
                .andExpect(jsonPath("$.operationCount").value(8));
        mvc.perform(post("/api/cluster/resize").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"peers\":3}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.peers.length()").value(3));
        mvc.perform(get("/api/peers/D")).andExpect(status().isNotFound());
    }

    @Test
    void resizingAcceptsPeerCountPayload() throws Exception {
        mvc.perform(post("/api/cluster/resize").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"peerCount\":4}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.peers.length()").value(4));
    }
}

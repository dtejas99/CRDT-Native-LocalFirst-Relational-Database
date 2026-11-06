package com.anvil.backend.simulation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.anvil.backend.exception.ResourceNotFoundException;
import org.junit.jupiter.api.Test;

class DemoRunnerTest {

    @Test
    void catalogListsEightDemos() {
        assertEquals(8, DemoRunner.catalog().size());
    }

    @Test
    void everyDemoRunsAndSucceeds() {
        for (int id = 1; id <= 8; id++) {
            DemoResult r = DemoRunner.run(id);
            assertTrue(r.success(), "demo " + id + " failed: " + r.finalMessage());
            assertFalse(r.steps().isEmpty() && r.benchmark() == null);
        }
    }

    @Test
    void convergenceDemoReportsIdenticalHashesForAllOrders() {
        DemoResult r = DemoRunner.run(7);
        assertEquals(6, r.convergence().results().size());
        assertTrue(r.convergence().identicalAcrossOrders());
        assertEquals(DemoRunner.ANVIL_MESSAGE, r.finalMessage());
    }

    @Test
    void uniqueDemoShowsBothTheHlcRuleAndTheTieBreaker() {
        DemoResult r = DemoRunner.run(2);
        assertEquals(2, r.conflicts().size());
        assertEquals("HLC_GREATER", r.conflicts().get(0).rule().name());
        assertEquals("PEER_ID_TIEBREAK", r.conflicts().get(1).rule().name());
    }

    @Test
    void unknownDemoIsRejected() {
        assertThrows(ResourceNotFoundException.class, () -> DemoRunner.run(99));
    }
}

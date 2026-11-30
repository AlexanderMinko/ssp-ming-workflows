package com.ming.workflows.loadrun;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;
import org.junit.jupiter.api.Test;

class RunStateTest {

    private final FakeAws aws = new FakeAws();

    private RunState read() {
        return RunState.read(aws.context(Map.of("WORKFLOW_NAME", "load-run-x7k2p")).state());
    }

    @Test
    void readsEveryNameAndTheLastLineWins() {
        aws.state("instanceId", "i-1", "baseUrl", "http://d.elb", "gitRef", "main", "startUtc", "2026-11-30T09:50:00Z",
                "commandId", "c-1", "endUtc", "2026-11-30T09:55:00Z", "runFolder", "r1", "runFolder", "r2");

        assertEquals(new RunState("i-1", "http://d.elb", "main", "2026-11-30T09:50:00Z", "c-1",
                "2026-11-30T09:55:00Z", "r2"), read());
    }

    @Test
    void unsetNamesReadEmpty() {
        aws.state("instanceId", "i-1");

        RunState run = read();

        assertEquals("", run.startUtc());
        assertFalse(run.started());
        assertFalse(run.ended());
    }

    @Test
    void startedButNotEnded() {
        aws.state("startUtc", "2026-11-30T09:50:00Z");

        RunState run = read();

        assertTrue(run.started());
        assertFalse(run.ended());
    }
}

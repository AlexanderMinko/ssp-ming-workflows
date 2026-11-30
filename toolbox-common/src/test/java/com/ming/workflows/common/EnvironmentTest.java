package com.ming.workflows.common;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.Map;
import org.junit.jupiter.api.Test;

class EnvironmentTest {

    @Test
    void requiredReturnsTheValue() {
        Environment environment = new Environment(Map.of("RPS", "5"));

        assertEquals("5", environment.required("RPS"));
    }

    @Test
    void requiredFailsWhenMissing() {
        Environment environment = new Environment(Map.of());

        StepFailure failure = assertThrows(StepFailure.class, () -> environment.required("RPS"));
        assertEquals("RPS is required", failure.getMessage());
    }

    @Test
    void requiredFailsWhenEmpty() {
        Environment environment = new Environment(Map.of("RPS", ""));

        StepFailure failure = assertThrows(StepFailure.class, () -> environment.required("RPS"));
        assertEquals("RPS is required", failure.getMessage());
    }

    @Test
    void optionalIsEmptyWhenMissing() {
        Environment environment = new Environment(Map.of());

        assertEquals("", environment.optional("SEED"));
    }
}

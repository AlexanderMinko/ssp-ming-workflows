package com.ming.workflows.common;

import java.util.Map;

/**
 * The step's environment variables, the only way form values reach a step.
 */
public final class Environment {

    private final Map<String, String> variables;

    public Environment(Map<String, String> variables) {
        this.variables = Map.copyOf(variables);
    }

    /** The value of {@code name}; fails the step when it is unset or empty. */
    public String required(String name) {
        String value = optional(name);
        if (value.isEmpty()) {
            throw new StepFailure(name + " is required");
        }
        return value;
    }

    /** The value of {@code name}, or "" when it is unset. */
    public String optional(String name) {
        return variables.getOrDefault(name, "");
    }
}

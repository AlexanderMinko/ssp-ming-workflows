package com.ming.workflows.common;

/**
 * One step of a workflow, run as {@code java -jar toolbox.jar <workflow> <step>}.
 * Throw {@link StepFailure} for a planned failure; any other exception is a bug.
 */
@FunctionalInterface
public interface Step {

    void run() throws Exception;
}

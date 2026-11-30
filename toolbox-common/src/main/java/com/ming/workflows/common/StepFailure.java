package com.ming.workflows.common;

/**
 * A planned failure: the step knows what went wrong. The dispatcher prints the message as is and exits 1.
 */
public class StepFailure extends RuntimeException {

    public StepFailure(String message) {
        super(message);
    }

    public StepFailure(String message, Throwable cause) {
        super(message, cause);
    }
}

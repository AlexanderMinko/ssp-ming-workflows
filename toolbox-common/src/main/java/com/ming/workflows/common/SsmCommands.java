package com.ming.workflows.common;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.services.ssm.SsmClient;
import software.amazon.awssdk.services.ssm.model.CancelCommandRequest;
import software.amazon.awssdk.services.ssm.model.GetCommandInvocationRequest;
import software.amazon.awssdk.services.ssm.model.GetCommandInvocationResponse;
import software.amazon.awssdk.services.ssm.model.SendCommandRequest;

/**
 * Runs shell scripts on an instance through SSM Run Command ({@code AWS-RunShellScript}) and waits for them, like
 * {@code send_script} and {@code wait_command} in the bash.
 */
public final class SsmCommands {

    /** Pauses between polls. Tests pass one that records the duration and returns at once. */
    public interface Sleeper {
        void sleep(Duration duration) throws InterruptedException;
    }

    /** The final status of a command invocation and its standard output ("" when there is none). */
    public record CommandResult(String status, String output) {

        public boolean succeeded() {
            return SUCCESS.equals(status);
        }
    }

    public static final String SUCCESS = "Success";

    /** What the AWS CLI prints for a missing value; the steps print it the same way. */
    public static final String NO_STATUS = "None";

    static final Set<String> FINAL_STATUSES =
            Set.of(SUCCESS, "Failed", "Cancelled", "TimedOut", "Undeliverable", "Terminated");
    static final int MAX_FAILED_CALLS = 20;

    private static final String PENDING = "Pending";
    private static final String UNKNOWN = "Unknown";

    private final SsmClient ssm;
    private final Sleeper sleeper;

    public SsmCommands(SsmClient ssm, Sleeper sleeper) {
        this.ssm = ssm;
        this.sleeper = sleeper;
    }

    /** Sends {@code script} to {@code instanceId}; returns the command id. */
    public String send(String instanceId, String script, long timeoutSeconds, String comment) {
        SendCommandRequest request = SendCommandRequest.builder()
                .instanceIds(instanceId)
                .documentName("AWS-RunShellScript")
                .comment(comment)
                .parameters(Map.of(
                        "commands", List.of(script),
                        "executionTimeout", List.of(Long.toString(timeoutSeconds))))
                .build();
        return ssm.sendCommand(request).command().commandId();
    }

    /**
     * Polls until the invocation reaches a final status. Every failed call, a missing invocation right after
     * {@code send} included, counts as {@code Pending} and toward a cap of {@value #MAX_FAILED_CALLS} failed calls in a
     * row. Only a successful call resets the count, as in the bash. A null status also counts as {@code Pending}.
     */
    public CommandResult waitFor(String commandId, String instanceId, Duration pollInterval) {
        int failedCalls = 0;
        while (true) {
            String status = PENDING;
            try {
                GetCommandInvocationResponse invocation = invocation(commandId, instanceId);
                failedCalls = 0;
                String reported = invocation.statusAsString();
                if (reported != null) {
                    status = reported;
                }
                if (FINAL_STATUSES.contains(status)) {
                    String output = invocation.standardOutputContent();
                    return new CommandResult(status, output == null ? "" : output);
                }
            } catch (SdkException failure) {
                failedCalls++;
                if (failedCalls >= MAX_FAILED_CALLS) {
                    throw new StepFailure("get-command-invocation failed " + MAX_FAILED_CALLS + " times in a row: "
                            + failure.getMessage(), failure);
                }
            }
            pause(pollInterval, commandId, status);
        }
    }

    /** The invocation's current status, or {@code Unknown} on any SDK error. */
    public String status(String commandId, String instanceId) {
        try {
            return invocation(commandId, instanceId).statusAsString();
        } catch (SdkException failure) {
            return UNKNOWN;
        }
    }

    public void cancel(String commandId, String instanceId) {
        ssm.cancelCommand(CancelCommandRequest.builder().commandId(commandId).instanceIds(instanceId).build());
    }

    private GetCommandInvocationResponse invocation(String commandId, String instanceId) {
        return ssm.getCommandInvocation(
                GetCommandInvocationRequest.builder().commandId(commandId).instanceId(instanceId).build());
    }

    private void pause(Duration pollInterval, String commandId, String status) {
        try {
            sleeper.sleep(pollInterval);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new StepFailure("interrupted while waiting for command " + commandId + " (last status "
                    + status + ")", interrupted);
        }
    }
}

package com.ming.workflows.common;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.ming.workflows.common.SsmCommands.CommandResult;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.stubbing.OngoingStubbing;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.services.ssm.SsmClient;
import software.amazon.awssdk.services.ssm.model.Command;
import software.amazon.awssdk.services.ssm.model.GetCommandInvocationRequest;
import software.amazon.awssdk.services.ssm.model.GetCommandInvocationResponse;
import software.amazon.awssdk.services.ssm.model.InvocationDoesNotExistException;
import software.amazon.awssdk.services.ssm.model.SendCommandRequest;
import software.amazon.awssdk.services.ssm.model.SendCommandResponse;

class SsmCommandsTest {

    private static final Duration POLL = Duration.ofSeconds(3);

    private final SsmClient ssm = mock(SsmClient.class);
    private final List<Duration> sleeps = new ArrayList<>();
    private final SsmCommands commands = new SsmCommands(ssm, sleeps::add);

    private static GetCommandInvocationResponse invocation(String status, String output) {
        return GetCommandInvocationResponse.builder().status(status)
                .standardOutputContent(output).build();
    }

    private static SdkException sdkFailure() {
        return SdkException.builder().message("throttled").build();
    }

    private static InvocationDoesNotExistException missingInvocation() {
        return InvocationDoesNotExistException.builder().message("not yet").build();
    }

    private OngoingStubbing<GetCommandInvocationResponse> stubInvocation() {
        return when(ssm.getCommandInvocation(any(GetCommandInvocationRequest.class)));
    }

    private static OngoingStubbing<GetCommandInvocationResponse> failTimes(
            OngoingStubbing<GetCommandInvocationResponse> stubbing, int times) {
        OngoingStubbing<GetCommandInvocationResponse> result = stubbing;
        for (int attempt = 0; attempt < times; attempt++) {
            result = result.thenThrow(sdkFailure());
        }
        return result;
    }

    @Test
    void sendUsesRunShellScriptWithTimeoutAndComment() {
        when(ssm.sendCommand(any(SendCommandRequest.class))).thenReturn(
                SendCommandResponse.builder().command(Command.builder().commandId("cmd-1").build()).build());

        String commandId = commands.send("i-1", "echo hi", 600, "load-run ab");

        assertEquals("cmd-1", commandId);
        ArgumentCaptor<SendCommandRequest> captor = ArgumentCaptor.forClass(SendCommandRequest.class);
        verify(ssm).sendCommand(captor.capture());
        SendCommandRequest request = captor.getValue();
        assertEquals("AWS-RunShellScript", request.documentName());
        assertEquals(List.of("i-1"), request.instanceIds());
        assertEquals("load-run ab", request.comment());
        assertEquals(Map.of("commands", List.of("echo hi"), "executionTimeout", List.of("600")),
                request.parameters());
    }

    @Test
    void waitReturnsFinalStatusAndOutput() {
        stubInvocation().thenReturn(invocation("InProgress", null), invocation("InProgress", null),
                invocation("Success", "out"));

        CommandResult result = commands.waitFor("cmd-1", "i-1", POLL);

        assertEquals(new CommandResult("Success", "out"), result);
        assertEquals(List.of(POLL, POLL), sleeps);
    }

    @Test
    void waitTreatsMissingInvocationAsPending() {
        stubInvocation().thenThrow(missingInvocation())
                .thenReturn(invocation("Success", null));

        CommandResult result = commands.waitFor("cmd-1", "i-1", POLL);

        assertEquals(new CommandResult("Success", ""), result);
        assertEquals(List.of(POLL), sleeps);
    }

    @Test
    void waitFailsAfterTwentyFailedCallsInARow() {
        failTimes(stubInvocation().thenThrow(sdkFailure()), 19).thenReturn(invocation("Success", "late"));

        StepFailure failure = assertThrows(StepFailure.class, () -> commands.waitFor("cmd-1", "i-1", POLL));

        assertTrue(failure.getMessage().contains("failed 20 times in a row"), failure.getMessage());
        verify(ssm, times(20)).getCommandInvocation(any(GetCommandInvocationRequest.class));
    }

    @Test
    void waitFailsAfterTwentyMissingInvocations() {
        OngoingStubbing<GetCommandInvocationResponse> stubbing = stubInvocation().thenThrow(missingInvocation());
        for (int attempt = 1; attempt < 20; attempt++) {
            stubbing = stubbing.thenThrow(missingInvocation());
        }
        stubbing.thenReturn(invocation("Success", "late"));

        StepFailure failure = assertThrows(StepFailure.class, () -> commands.waitFor("cmd-1", "i-1", POLL));

        assertTrue(failure.getMessage().contains("failed 20 times in a row"), failure.getMessage());
        verify(ssm, times(20)).getCommandInvocation(any(GetCommandInvocationRequest.class));
    }

    @Test
    void waitTreatsNullStatusAsPending() {
        stubInvocation().thenReturn(GetCommandInvocationResponse.builder().build(), invocation("Success", "ok"));

        CommandResult result = commands.waitFor("cmd-1", "i-1", POLL);

        assertEquals(new CommandResult("Success", "ok"), result);
        assertEquals(List.of(POLL), sleeps);
    }

    @Test
    void waitResetsFailureCountAfterSuccess() {
        OngoingStubbing<GetCommandInvocationResponse> stubbing = failTimes(stubInvocation().thenThrow(sdkFailure()), 18)
                .thenReturn(invocation("InProgress", null));
        failTimes(stubbing, 19).thenReturn(invocation("Success", "done"));

        CommandResult result = commands.waitFor("cmd-1", "i-1", POLL);

        assertEquals(new CommandResult("Success", "done"), result);
    }

    @Test
    void statusIsUnknownOnError() {
        stubInvocation().thenThrow(sdkFailure());

        assertEquals("Unknown", commands.status("cmd-1", "i-1"));
    }
}

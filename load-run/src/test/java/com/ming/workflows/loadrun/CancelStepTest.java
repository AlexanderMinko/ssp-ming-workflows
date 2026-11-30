package com.ming.workflows.loadrun;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import software.amazon.awssdk.services.ssm.model.CancelCommandRequest;
import software.amazon.awssdk.services.ssm.model.Command;
import software.amazon.awssdk.services.ssm.model.GetCommandInvocationRequest;
import software.amazon.awssdk.services.ssm.model.GetCommandInvocationResponse;
import software.amazon.awssdk.services.ssm.model.SendCommandRequest;
import software.amazon.awssdk.services.ssm.model.SendCommandResponse;

class CancelStepTest {

    private static final String START = "2026-11-30T09:50:00Z";

    private final FakeAws aws = new FakeAws();

    @BeforeEach
    void killScriptAnswers() {
        when(aws.ssm.sendCommand(any(SendCommandRequest.class))).thenReturn(
                SendCommandResponse.builder().command(Command.builder().commandId("c-kill").build()).build());
    }

    /** The run command's status, then the kill script's result. */
    private void statuses(String runStatus) {
        when(aws.ssm.getCommandInvocation(any(GetCommandInvocationRequest.class))).thenAnswer(invocation -> {
            GetCommandInvocationRequest request = invocation.getArgument(0);
            if (request.commandId().equals("c-kill")) {
                return GetCommandInvocationResponse.builder().status("Success")
                        .standardOutputContent("nothing left\n").build();
            }
            return GetCommandInvocationResponse.builder().status(runStatus).build();
        });
    }

    private void run() throws Exception {
        new CancelStep(aws.context(Map.of("WORKFLOW_NAME", "load-run-x7k2p"))).run();
    }

    private void verifyKillScriptSent() {
        ArgumentCaptor<SendCommandRequest> captor = ArgumentCaptor.forClass(SendCommandRequest.class);
        verify(aws.ssm).sendCommand(captor.capture());
        SendCommandRequest request = captor.getValue();
        assertEquals("load-run load-run-x7k2p: stop leftovers", request.comment());
        assertEquals(List.of("i-1"), request.instanceIds());
        assertEquals(Map.of("commands", List.of(RemoteScripts.killLeftovers()), "executionTimeout", List.of("120")),
                request.parameters());
        assertTrue(aws.out().endsWith("load-run: leftover check (Success): nothing left\n"), aws.out());
    }

    @Test
    void nothingWithoutStart() throws Exception {
        aws.state("instanceId", "i-1");

        run();

        verifyNoInteractions(aws.ssm);
        assertEquals("load-run: no run was started; nothing to cancel\n", aws.out());
    }

    @Test
    void nothingWhenEnded() throws Exception {
        aws.state("instanceId", "i-1", "startUtc", START, "commandId", "c-1", "endUtc", "2026-11-30T09:55:00Z");

        run();

        verifyNoInteractions(aws.ssm);
        assertEquals("load-run: the run ended at 2026-11-30T09:55:00Z; nothing to cancel\n", aws.out());
    }

    @Test
    void cancelsRunningCommandThenKillsLeftovers() throws Exception {
        aws.state("instanceId", "i-1", "startUtc", START, "commandId", "c-1");
        statuses("InProgress");

        run();

        InOrder order = inOrder(aws.ssm);
        order.verify(aws.ssm).cancelCommand(
                CancelCommandRequest.builder().commandId("c-1").instanceIds("i-1").build());
        order.verify(aws.ssm).sendCommand(any(SendCommandRequest.class));
        verifyKillScriptSent();
        assertTrue(aws.out().contains("load-run: cancelling SSM command c-1 (status InProgress)\n"), aws.out());
    }

    @Test
    void killsByNameWithoutCommandId() throws Exception {
        aws.state("instanceId", "i-1", "startUtc", START);
        statuses("InProgress");

        run();

        verify(aws.ssm, never()).cancelCommand(any(CancelCommandRequest.class));
        verifyKillScriptSent();
        assertTrue(aws.out().contains("load-run: the run started but its command id was never saved; "
                + "killing by process name only\n"), aws.out());
    }

    @Test
    void doesNotCancelFinishedCommand() throws Exception {
        aws.state("instanceId", "i-1", "startUtc", START, "commandId", "c-1");
        statuses("Success");

        run();

        verify(aws.ssm, never()).cancelCommand(any(CancelCommandRequest.class));
        verifyKillScriptSent();
        assertTrue(aws.out().contains("load-run: SSM command c-1 is Success\n"), aws.out());
    }

    @Test
    void nullStatusPrintsNone() throws Exception {
        aws.state("instanceId", "i-1", "startUtc", START, "commandId", "c-1");
        statuses(null);

        run();

        verify(aws.ssm, never()).cancelCommand(any(CancelCommandRequest.class));
        verifyKillScriptSent();
        assertTrue(aws.out().contains("load-run: SSM command c-1 is None\n"), aws.out());
    }

    @Test
    void pollsTheKillScriptEveryThreeSeconds() throws Exception {
        aws.state("instanceId", "i-1", "startUtc", START);
        when(aws.ssm.getCommandInvocation(any(GetCommandInvocationRequest.class))).thenReturn(
                GetCommandInvocationResponse.builder().status("InProgress").build(),
                GetCommandInvocationResponse.builder().status("Success").standardOutputContent("nothing left\n")
                        .build());

        run();

        assertEquals(List.of(Duration.ofSeconds(3)), aws.sleeps);
    }
}

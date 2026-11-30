package com.ming.workflows.loadrun;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.ming.workflows.common.Environment;
import com.ming.workflows.common.StepFailure;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.ssm.model.Command;
import software.amazon.awssdk.services.ssm.model.GetCommandInvocationRequest;
import software.amazon.awssdk.services.ssm.model.GetCommandInvocationResponse;
import software.amazon.awssdk.services.ssm.model.SendCommandRequest;
import software.amazon.awssdk.services.ssm.model.SendCommandResponse;

class RunStepTest {

    private static final String BASE_URL = "http://d.elb";
    private static final String FOLDER = "exchangeloadsimulation-1";

    private final FakeAws aws = new FakeAws();

    @BeforeEach
    void preflightDone() {
        aws.state("instanceId", "i-1", "baseUrl", BASE_URL, "gitRef", "main");
        when(aws.ssm.sendCommand(any(SendCommandRequest.class))).thenReturn(
                SendCommandResponse.builder().command(Command.builder().commandId("c-1").build()).build());
        finished("Success", "sbt output\nREMOTE_RUN_FOLDER=" + FOLDER + "\nREMOTE_RUN_EXIT=0\n");
    }

    private void finished(String status, String output) {
        when(aws.ssm.getCommandInvocation(any(GetCommandInvocationRequest.class))).thenReturn(
                GetCommandInvocationResponse.builder().status("InProgress").build(),
                GetCommandInvocationResponse.builder().status(status).standardOutputContent(output).build());
    }

    private void run() throws Exception {
        new RunStep(aws.context(FakeAws.form())).run();
    }

    @Test
    void dropsOldKeysThenWritesStartCommandEndAndFolder() throws Exception {
        aws.state("instanceId", "i-1", "baseUrl", BASE_URL, "gitRef", "main", "commandId", "c-old",
                "endUtc", "2026-11-29T09:00:00Z", "runFolder", "exchangeloadsimulation-0");

        run();

        assertEquals("instanceId=i-1\nbaseUrl=" + BASE_URL + "\ngitRef=main\nstartUtc=2026-11-30T10:00:00Z\n"
                + "commandId=c-1\nendUtc=2026-11-30T10:00:00Z\nrunFolder=" + FOLDER + "\n", aws.stateBody());
        assertEquals(List.of(Duration.ofSeconds(30)), aws.sleeps);
        String out = aws.out();
        assertTrue(out.contains("load-run: started SSM command c-1 on i-1; the full log is "
                + "~ec2-user/load-run/logs/load-run-x7k2p.log there\n"), out);
        assertTrue(out.contains("load-run: SSM status Success, remote-run.sh exit 0, report folder '"
                + FOLDER + "'\n"), out);
    }

    @Test
    void writesCommandIdBeforeWaiting() throws Exception {
        aws.state("instanceId", "i-1", "baseUrl", BASE_URL, "gitRef", "main");
        List<String> stateAtFirstPoll = new ArrayList<>();
        when(aws.ssm.getCommandInvocation(any(GetCommandInvocationRequest.class))).thenAnswer(invocation -> {
            if (stateAtFirstPoll.isEmpty()) {
                stateAtFirstPoll.add(aws.stateBody());
            }
            return GetCommandInvocationResponse.builder().status("Success")
                    .standardOutputContent("REMOTE_RUN_FOLDER=" + FOLDER + "\nREMOTE_RUN_EXIT=0\n").build();
        });

        run();

        InOrder order = inOrder(aws.ssm, aws.s3);
        order.verify(aws.ssm).sendCommand(any(SendCommandRequest.class));
        order.verify(aws.s3).putObject(any(PutObjectRequest.class), any(RequestBody.class));
        order.verify(aws.ssm, atLeastOnce()).getCommandInvocation(any(GetCommandInvocationRequest.class));
        assertTrue(stateAtFirstPoll.getFirst().endsWith("commandId=c-1\n"), stateAtFirstPoll.getFirst());
    }

    @Test
    void sendsExecutionTimeoutAndComment() throws Exception {
        run();

        ArgumentCaptor<SendCommandRequest> captor = ArgumentCaptor.forClass(SendCommandRequest.class);
        verify(aws.ssm).sendCommand(captor.capture());
        SendCommandRequest request = captor.getValue();
        assertEquals("load-run load-run-x7k2p", request.comment());
        assertEquals("AWS-RunShellScript", request.documentName());
        assertEquals(List.of("i-1"), request.instanceIds());
        LoadRunForm form = LoadRunForm.from(new Environment(FakeAws.form()));
        assertEquals(Map.of("commands", List.of(RemoteScripts.run(form, BASE_URL, "load-run-x7k2p")),
                "executionTimeout", List.of("2580")), request.parameters());
    }

    @Test
    void runFailsWhenRemoteExitNonZero() {
        finished("Success", "REMOTE_RUN_FOLDER=" + FOLDER + "\nREMOTE_RUN_EXIT=1\n");

        StepFailure failure = assertThrows(StepFailure.class, this::run);

        assertEquals("the run did not succeed; the exit handler still collects its window", failure.getMessage());
        assertEquals("2026-11-30T10:00:00Z", aws.stateValues().get("endUtc"));
        assertEquals(FOLDER, aws.stateValues().get("runFolder"));
    }

    @Test
    void runFailsWhenMarkersMissing() {
        finished("Failed", "[error] sbt crashed\n");

        StepFailure failure = assertThrows(StepFailure.class, this::run);

        assertEquals("the run did not succeed; the exit handler still collects its window", failure.getMessage());
        assertEquals("2026-11-30T10:00:00Z", aws.stateValues().get("endUtc"));
        assertEquals("", aws.stateValues().get("runFolder"));
        assertTrue(aws.stateBody().contains("\nrunFolder=\n"), aws.stateBody());
        assertTrue(aws.out().contains("load-run: SSM status Failed, remote-run.sh exit unknown, report folder ''\n"),
                aws.out());
    }

    @Test
    void usesTheLastMarkerLines() throws Exception {
        finished("Success", "REMOTE_RUN_FOLDER=exchangeloadsimulation-0\nREMOTE_RUN_EXIT=1\n"
                + "REMOTE_RUN_FOLDER=" + FOLDER + "\nREMOTE_RUN_EXIT=0\n");

        run();

        assertEquals(FOLDER, aws.stateValues().get("runFolder"));
    }

    @Test
    void printsTheLastTwentyOutputLines() throws Exception {
        StringBuilder output = new StringBuilder();
        for (int lineNumber = 1; lineNumber <= 25; lineNumber++) {
            output.append("line ").append(lineNumber).append('\n');
        }
        output.append("REMOTE_RUN_FOLDER=").append(FOLDER).append("\nREMOTE_RUN_EXIT=0\n");
        finished("Success", output.toString());

        run();

        String out = aws.out();
        assertFalse(out.contains("load-run: line 7\n"), out);
        assertTrue(out.contains("load-run: line 8\n"), out);
        assertTrue(out.endsWith("load-run: REMOTE_RUN_EXIT=0\n"), out);
    }

    @Test
    void failsWhenPreflightLeftNoInstance() {
        aws.state();

        StepFailure failure = assertThrows(StepFailure.class, this::run);

        assertTrue(failure.getMessage().contains("preflight left no instance id"), failure.getMessage());
        verifyNoInteractions(aws.ssm);
    }

    @Test
    void failsWhenStoredBaseUrlIsNotPlain() {
        aws.state("instanceId", "i-1", "baseUrl", "http://d.elb'; id; '");

        StepFailure failure = assertThrows(StepFailure.class, this::run);

        assertEquals("preflight left no instance id or base URL in the state file", failure.getMessage());
        verifyNoInteractions(aws.ssm);
    }
}

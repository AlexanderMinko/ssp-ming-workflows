package com.ming.workflows.loadrun;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

import com.ming.workflows.common.AwsClients;
import com.ming.workflows.common.Console;
import com.ming.workflows.common.Environment;
import com.ming.workflows.common.SsmCommands;
import com.ming.workflows.common.StateStore;
import com.ming.workflows.common.StepFailure;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.cloudwatch.model.GetMetricDataRequest;
import software.amazon.awssdk.services.cloudwatch.model.GetMetricDataResponse;
import software.amazon.awssdk.services.ec2.model.DescribeInstancesRequest;
import software.amazon.awssdk.services.ec2.model.DescribeInstancesResponse;
import software.amazon.awssdk.services.ec2.model.Instance;
import software.amazon.awssdk.services.ec2.model.Reservation;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.DescribeLoadBalancersRequest;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.DescribeLoadBalancersResponse;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.LoadBalancer;
import software.amazon.awssdk.services.ssm.model.Command;
import software.amazon.awssdk.services.ssm.model.DescribeInstanceInformationRequest;
import software.amazon.awssdk.services.ssm.model.DescribeInstanceInformationResponse;
import software.amazon.awssdk.services.ssm.model.GetCommandInvocationRequest;
import software.amazon.awssdk.services.ssm.model.GetCommandInvocationResponse;
import software.amazon.awssdk.services.ssm.model.InstanceInformation;
import software.amazon.awssdk.services.ssm.model.SendCommandRequest;
import software.amazon.awssdk.services.ssm.model.SendCommandResponse;
import software.amazon.awssdk.services.sts.model.GetCallerIdentityRequest;
import software.amazon.awssdk.services.sts.model.GetCallerIdentityResponse;

/**
 * Characterization: every AWS call each step makes, in order, for its main paths. The state store is wired as
 * {@link LoadRunContext#create} wires it (bucket from STS, key from {@code WORKFLOW_NAME}, both on first use), so the
 * STS calls show. A refactor that adds, drops or reorders a call turns these red.
 */
class AwsCallsTest {

    private static final String BUCKET = "eks-dev-load-reports-123";
    private static final String STATE = "GetObjectRequest(Bucket=" + BUCKET + ", Key=" + FakeAws.STATE_KEY + ")";
    private static final String GET_STATE = "S3Client.getObjectAsBytes(" + STATE + ")";
    private static final String PUT_STATE = "S3Client.putObject(PutObjectRequest(Bucket=" + BUCKET
            + ", ContentType=text/plain, Key=" + FakeAws.STATE_KEY + "))";
    private static final String STS = "StsClient.getCallerIdentity(GetCallerIdentityRequest())";
    private static final String ALBS = "ElasticLoadBalancingV2Client.describeLoadBalancers("
            + "DescribeLoadBalancersRequest())";

    private final FakeAws aws = new FakeAws();
    private FakeVictoriaMetrics victoriaMetrics;

    @BeforeEach
    void wire() throws IOException {
        victoriaMetrics = new FakeVictoriaMetrics();
        when(aws.sts.getCallerIdentity(any(GetCallerIdentityRequest.class))).thenReturn(GetCallerIdentityResponse
                .builder().account("123").arn("arn:aws:sts::123:assumed-role/load-run/pod").build());
        when(aws.elb.describeLoadBalancers(any(DescribeLoadBalancersRequest.class))).thenReturn(
                DescribeLoadBalancersResponse.builder().loadBalancers(LoadBalancer.builder()
                        .loadBalancerName("k8s-edge-shared-x").dnsName("d.elb")
                        .loadBalancerArn("arn:aws:elasticloadbalancing:eu-central-1:123:loadbalancer/app/k8s-edge-shared-x/abc")
                        .build()).build());
    }

    @AfterEach
    void stop() {
        victoriaMetrics.close();
    }

    /** {@link LoadRunContext#create}'s wiring, on the fake clients. */
    private LoadRunContext context(Map<String, String> variables) {
        Environment environment = new Environment(variables);
        AwsClients clients = new AwsClients(aws.ssm, aws.ec2, aws.s3, aws.elb, aws.cloudWatch, aws.sts);
        ReportsBucket reports = new ReportsBucket(clients.sts());
        StateStore state = new StateStore(clients.s3(), reports::name,
                () -> ReportsBucket.stateKey(environment.required("WORKFLOW_NAME")));
        Console console = new Console("load-run", new PrintStream(aws.out, true, StandardCharsets.UTF_8),
                new PrintStream(aws.err, true, StandardCharsets.UTF_8));
        return new LoadRunContext(environment, clients, reports, state,
                new SsmCommands(clients.ssm(), aws.sleeps::add), console, Clock.fixed(FakeAws.NOW, ZoneOffset.UTC));
    }

    private List<String> calls() {
        return CallLedger.of(aws.sts, aws.ec2, aws.ssm, aws.elb, aws.cloudWatch, aws.s3);
    }

    private void commands(String commandId, GetCommandInvocationResponse... answers) {
        when(aws.ssm.sendCommand(any(SendCommandRequest.class))).thenReturn(
                SendCommandResponse.builder().command(Command.builder().commandId(commandId).build()).build());
        when(aws.ssm.getCommandInvocation(any(GetCommandInvocationRequest.class)))
                .thenReturn(answers[0], Arrays.copyOfRange(answers, 1, answers.length));
    }

    private static GetCommandInvocationResponse invocation(String status, String output) {
        return GetCommandInvocationResponse.builder().status(status).standardOutputContent(output).build();
    }

    @Test
    void preflight() throws Exception {
        when(aws.ec2.describeInstances(any(DescribeInstancesRequest.class))).thenReturn(DescribeInstancesResponse
                .builder().reservations(Reservation.builder().instances(Instance.builder().instanceId("i-1").build())
                        .build()).build());
        when(aws.ssm.describeInstanceInformation(any(DescribeInstanceInformationRequest.class))).thenReturn(
                DescribeInstanceInformationResponse.builder().instanceInformationList(
                        InstanceInformation.builder().instanceId("i-1").pingStatus("Online").build()).build());
        commands("c-busy", invocation("Success", ""));

        new PreflightStep(context(FakeAws.form())).run();

        assertEquals(List.of(
                STS,
                "Ec2Client.describeInstances(DescribeInstancesRequest(Filters=[Filter(Name=tag:Name, "
                        + "Values=[eks-dev-load-generator]), Filter(Name=instance-state-name, Values=[running])]))",
                "SsmClient.describeInstanceInformation(DescribeInstanceInformationRequest(Filters="
                        + "[InstanceInformationStringFilter(Key=InstanceIds, Values=[i-1])]))",
                "SsmClient.sendCommand(SendCommandRequest(Comment=load-run preflight: busy check, InstanceIds=[i-1], "
                        + "executionTimeout=[60]))",
                "SsmClient.getCommandInvocation(GetCommandInvocationRequest(CommandId=c-busy, InstanceId=i-1))",
                ALBS,
                STS, GET_STATE, PUT_STATE,
                GET_STATE, PUT_STATE,
                GET_STATE, PUT_STATE), calls());
    }

    @Test
    void run() throws Exception {
        aws.state("instanceId", "i-1", "baseUrl", "http://d.elb", "gitRef", "main");
        commands("c-1", invocation("InProgress", null),
                invocation("Success", "REMOTE_RUN_FOLDER=exchangeloadsimulation-1\nREMOTE_RUN_EXIT=0\n"));

        new RunStep(context(FakeAws.form())).run();

        String poll = "SsmClient.getCommandInvocation(GetCommandInvocationRequest(CommandId=c-1, InstanceId=i-1))";
        assertEquals(List.of(
                STS, GET_STATE,
                GET_STATE,
                GET_STATE, PUT_STATE,
                GET_STATE, PUT_STATE,
                "SsmClient.sendCommand(SendCommandRequest(Comment=load-run load-run-x7k2p, InstanceIds=[i-1], "
                        + "executionTimeout=[2580]))",
                GET_STATE, PUT_STATE,
                poll, poll,
                GET_STATE, PUT_STATE,
                GET_STATE, PUT_STATE), calls());
    }

    @Test
    void cancelWithNothingStarted() throws Exception {
        aws.state("instanceId", "i-1");

        new CancelStep(context(Map.of("WORKFLOW_NAME", "load-run-x7k2p"))).run();

        assertEquals(List.of(STS, GET_STATE, GET_STATE, GET_STATE, GET_STATE), calls());
    }

    @Test
    void cancelAStartedRun() throws Exception {
        aws.state("instanceId", "i-1", "startUtc", "2026-11-30T09:50:00Z", "commandId", "c-1");
        when(aws.ssm.sendCommand(any(SendCommandRequest.class))).thenReturn(
                SendCommandResponse.builder().command(Command.builder().commandId("c-kill").build()).build());
        when(aws.ssm.getCommandInvocation(any(GetCommandInvocationRequest.class))).thenReturn(
                invocation("InProgress", null), invocation("Success", "nothing left\n"));

        new CancelStep(context(Map.of("WORKFLOW_NAME", "load-run-x7k2p"))).run();

        assertEquals(List.of(
                STS, GET_STATE, GET_STATE, GET_STATE, GET_STATE,
                "SsmClient.getCommandInvocation(GetCommandInvocationRequest(CommandId=c-1, InstanceId=i-1))",
                "SsmClient.cancelCommand(CancelCommandRequest(CommandId=c-1, InstanceIds=[i-1]))",
                "SsmClient.sendCommand(SendCommandRequest(Comment=load-run load-run-x7k2p: stop leftovers, "
                        + "InstanceIds=[i-1], executionTimeout=[120]))",
                "SsmClient.getCommandInvocation(GetCommandInvocationRequest(CommandId=c-kill, InstanceId=i-1))"),
                calls());
    }

    @Test
    void collectWithNothingStarted() throws Exception {
        aws.state("instanceId", "i-1");

        collect();

        assertEquals(List.of(STS, GET_STATE), calls());
    }

    @Test
    void collectAFinishedRun() throws Exception {
        aws.state("instanceId", "i-1", "startUtc", "2026-11-30T09:50:20Z", "endUtc", "2026-11-30T09:55:10Z",
                "runFolder", "r1");
        aws.object("reports/r1/profile.txt", "rps 5\n");
        when(aws.cloudWatch.getMetricData(any(GetMetricDataRequest.class))).thenReturn(
                GetMetricDataResponse.builder().build());

        collect();

        String upload = "S3Client.putObject(PutObjectRequest(Bucket=" + BUCKET + ", ContentType=";
        String analysis = ", Key=reports/r1/analysis/";
        assertEquals(List.of(
                STS, GET_STATE,
                GET_STATE,
                GET_STATE,
                STS,
                "S3Client.getObjectAsBytes(GetObjectRequest(Bucket=" + BUCKET + ", Key=reports/r1/profile.txt))",
                ALBS,
                "CloudWatchClient.getMetricData(GetMetricDataRequest(StartTime=2026-11-30T09:50:00Z, "
                        + "EndTime=2026-11-30T09:56:00Z, NextToken=null, ids=[req, tgt2xx, elb5xx, tgt5xx, connerr, "
                        + "avg, p99, p999, max, newconn]))",
                upload + "text/plain" + analysis + "alb.txt))",
                upload + "text/csv" + analysis + "hpa.csv))",
                upload + "text/csv" + analysis + "jvm.csv))",
                upload + "text/plain" + analysis + "placement.txt))",
                upload + "text/csv" + analysis + "pods.csv))",
                upload + "text/csv" + analysis + "status-split.csv))",
                upload + "text/plain" + analysis + "summary.md))",
                upload + "text/plain" + analysis + "terminations.txt))"), calls());
    }

    @Test
    void runRejectsABadFormBeforeAnyCall() {
        assertThrows(StepFailure.class,
                () -> new RunStep(context(FakeAws.form("RPS", "five"))).run());

        assertEquals(List.of(), calls());
    }

    private void collect() throws Exception {
        CollectStep step = new CollectStep(context(Map.of("WORKFLOW_NAME", "load-run-x7k2p",
                "WORKFLOW_STATUS", "Succeeded")), victoriaMetrics::client, new AlbMetrics(aws.elb, aws.cloudWatch));
        step.run();
    }
}

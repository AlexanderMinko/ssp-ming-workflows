package com.ming.workflows.loadrun;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.ming.workflows.common.StepFailure;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import software.amazon.awssdk.services.ec2.model.DescribeInstancesRequest;
import software.amazon.awssdk.services.ec2.model.DescribeInstancesResponse;
import software.amazon.awssdk.services.ec2.model.Filter;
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

class PreflightStepTest {

    private static final String BASE_URL = "http://exchange.example:8080";

    private final FakeAws aws = new FakeAws();

    @BeforeEach
    void healthyInstance() {
        when(aws.sts.getCallerIdentity(any(GetCallerIdentityRequest.class))).thenReturn(
                GetCallerIdentityResponse.builder().arn("arn:aws:sts::123:assumed-role/load-run/pod").build());
        instances("i-1");
        pingStatus("Online");
        when(aws.ssm.sendCommand(any(SendCommandRequest.class))).thenReturn(
                SendCommandResponse.builder().command(Command.builder().commandId("c-busy").build()).build());
        busyOutput("Success", "");
    }

    private void instances(String... instanceIds) {
        List<Instance> instances = Arrays.stream(instanceIds)
                .map(instanceId -> Instance.builder().instanceId(instanceId).build()).toList();
        when(aws.ec2.describeInstances(any(DescribeInstancesRequest.class))).thenReturn(
                DescribeInstancesResponse.builder()
                        .reservations(Reservation.builder().instances(instances).build()).build());
    }

    private void pingStatus(String status) {
        when(aws.ssm.describeInstanceInformation(any(DescribeInstanceInformationRequest.class))).thenReturn(
                DescribeInstanceInformationResponse.builder().instanceInformationList(
                        InstanceInformation.builder().instanceId("i-1").pingStatus(status).build()).build());
    }

    private void busyOutput(String status, String output) {
        when(aws.ssm.getCommandInvocation(any(GetCommandInvocationRequest.class))).thenReturn(
                GetCommandInvocationResponse.builder().status(status).standardOutputContent(output).build());
    }

    private void loadBalancers(LoadBalancer... loadBalancers) {
        when(aws.elb.describeLoadBalancers(any(DescribeLoadBalancersRequest.class))).thenReturn(
                DescribeLoadBalancersResponse.builder().loadBalancers(loadBalancers).build());
    }

    private void run(Map<String, String> variables) throws Exception {
        new PreflightStep(aws.context(variables)).run();
    }

    private StepFailure failure(Map<String, String> variables) {
        return assertThrows(StepFailure.class, () -> run(variables));
    }

    @Test
    void writesInstanceBaseUrlAndGitRef() throws Exception {
        run(FakeAws.form("BASE_URL", BASE_URL));

        assertEquals(Map.of("instanceId", "i-1", "baseUrl", BASE_URL, "gitRef", "main"), aws.stateValues());
        ArgumentCaptor<DescribeInstancesRequest> instancesRequest =
                ArgumentCaptor.forClass(DescribeInstancesRequest.class);
        verify(aws.ec2).describeInstances(instancesRequest.capture());
        assertEquals(List.of(
                        Filter.builder().name("tag:Name").values("eks-dev-load-generator").build(),
                        Filter.builder().name("instance-state-name").values("running").build()),
                instancesRequest.getValue().filters());
        ArgumentCaptor<SendCommandRequest> sendRequest = ArgumentCaptor.forClass(SendCommandRequest.class);
        verify(aws.ssm).sendCommand(sendRequest.capture());
        assertEquals("load-run preflight: busy check", sendRequest.getValue().comment());
        assertEquals(Map.of("commands", List.of(RemoteScripts.busyCheck()), "executionTimeout", List.of("60")),
                sendRequest.getValue().parameters());
        String out = aws.out();
        assertTrue(out.contains("load-run: AWS identity: arn:aws:sts::123:assumed-role/load-run/pod\n"), out);
        assertTrue(out.contains("load-run: load generator i-1 is Online\n"), out);
        assertTrue(out.contains("load-run: base URL: " + BASE_URL + "\n"), out);
    }

    @Test
    void pollsTheBusyCheckEveryThreeSeconds() throws Exception {
        when(aws.ssm.getCommandInvocation(any(GetCommandInvocationRequest.class))).thenReturn(
                GetCommandInvocationResponse.builder().status("InProgress").build(),
                GetCommandInvocationResponse.builder().status("Success").standardOutputContent("").build());

        run(FakeAws.form("BASE_URL", BASE_URL));

        assertEquals(List.of(Duration.ofSeconds(3)), aws.sleeps);
    }

    @Test
    void resolvesEmptyBaseUrlFromAlb() throws Exception {
        loadBalancers(
                LoadBalancer.builder().loadBalancerName("other").dnsName("other.elb").build(),
                LoadBalancer.builder().loadBalancerName("k8s-edge-shared-1").dnsName("d.elb").build());

        run(FakeAws.form());

        assertEquals("http://d.elb", aws.stateValues().get("baseUrl"));
    }

    @Test
    void failsWithoutInstance() {
        instances();

        StepFailure failure = failure(FakeAws.form("BASE_URL", BASE_URL));

        assertEquals("no running instance tagged Name=eks-dev-load-generator. Create or start it: "
                + "terraform apply in ssp-ming-exchange-terraform/load/", failure.getMessage());
        assertTrue(failure.getMessage().contains("terraform apply in ssp-ming-exchange-terraform/load/"));
    }

    @Test
    void failsWithTwoInstances() {
        instances("i-1", "i-2");

        StepFailure failure = failure(FakeAws.form("BASE_URL", BASE_URL));

        assertTrue(failure.getMessage().contains("more than one running instance"), failure.getMessage());
        assertEquals("more than one running instance tagged Name=eks-dev-load-generator: i-1 i-2",
                failure.getMessage());
    }

    @Test
    void failsWhenNotOnline() {
        pingStatus("ConnectionLost");

        StepFailure failure = failure(FakeAws.form("BASE_URL", BASE_URL));

        assertEquals("SSM sees i-1 as 'ConnectionLost', not Online. Is its SSM Agent running?",
                failure.getMessage());
        assertTrue(failure.getMessage().contains("not Online"));
    }

    @Test
    void failsWhenBusy() {
        busyOutput("Success", "123 java gatling\n");

        StepFailure failure = failure(FakeAws.form("BASE_URL", BASE_URL));

        assertTrue(failure.getMessage().contains("already runs"), failure.getMessage());
        assertEquals("a Gatling or sbt process already runs on i-1 (a manual run?): 123 java gatling ",
                failure.getMessage());
    }

    @Test
    void failsWhenBusyCheckDoesNotSucceed() {
        busyOutput("TimedOut", "");

        StepFailure failure = failure(FakeAws.form("BASE_URL", BASE_URL));

        assertEquals("the busy check on i-1 ended with TimedOut", failure.getMessage());
    }

    @Test
    void failsWithoutAlbWhenBaseUrlEmpty() {
        loadBalancers(LoadBalancer.builder().loadBalancerName("other").dnsName("other.elb").build());

        StepFailure failure = failure(FakeAws.form());

        assertEquals("baseUrl is empty and no ALB named k8s-edge-shared* exists. Is the cluster up?",
                failure.getMessage());
        assertTrue(aws.stateValues().isEmpty());
    }

    @Test
    void invalidFormFailsBeforeAnyAwsCall() {
        StepFailure failure = failure(FakeAws.form("RPS", "five"));

        assertEquals("RPS 'five' is not a whole number without leading zeros", failure.getMessage());
        verifyNoInteractions(aws.ec2, aws.ssm, aws.sts, aws.s3, aws.elb);
    }
}

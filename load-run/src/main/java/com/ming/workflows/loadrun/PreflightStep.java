package com.ming.workflows.loadrun;

import com.ming.workflows.common.SsmCommands.CommandResult;
import com.ming.workflows.common.Step;
import com.ming.workflows.common.StepFailure;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import software.amazon.awssdk.services.ec2.model.DescribeInstancesRequest;
import software.amazon.awssdk.services.ec2.model.DescribeInstancesResponse;
import software.amazon.awssdk.services.ec2.model.Filter;
import software.amazon.awssdk.services.ec2.model.Instance;
import software.amazon.awssdk.services.ec2.model.Reservation;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.DescribeLoadBalancersRequest;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.DescribeLoadBalancersResponse;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.LoadBalancer;
import software.amazon.awssdk.services.ssm.model.DescribeInstanceInformationRequest;
import software.amazon.awssdk.services.ssm.model.InstanceInformation;
import software.amazon.awssdk.services.ssm.model.InstanceInformationStringFilter;
import software.amazon.awssdk.services.sts.model.GetCallerIdentityRequest;

/**
 * Preflight: the form, the AWS identity, the instance, a manual run already going, the base URL. Writes
 * {@code instanceId}, {@code baseUrl} and {@code gitRef} to the state file.
 */
public final class PreflightStep implements Step {

    public static final String INSTANCE_NAME = "eks-dev-load-generator";
    public static final String ALB_PREFIX = "k8s-edge-shared";

    private static final long BUSY_CHECK_TIMEOUT_SECONDS = 60;
    private static final Duration BUSY_CHECK_POLL = Duration.ofSeconds(3);
    private static final int BUSY_LINES_SHOWN = 3;

    private final LoadRunContext context;

    public PreflightStep(LoadRunContext context) {
        this.context = context;
    }

    @Override
    public void run() {
        LoadRunForm form = LoadRunForm.from(context.environment());
        String arn = context.clients().sts().getCallerIdentity(GetCallerIdentityRequest.builder().build()).arn();
        context.console().say("AWS identity: " + arn);

        String instanceId = findInstance();
        String pingStatus = pingStatus(instanceId);
        if (!"Online".equals(pingStatus)) {
            throw new StepFailure("SSM sees " + instanceId + " as '" + pingStatus
                    + "', not Online. Is its SSM Agent running?");
        }
        context.console().say("load generator " + instanceId + " is Online");

        // The cluster-side mutex can't see a manual run in tmux on the instance: look for one.
        String commandId = context.commands().send(instanceId, RemoteScripts.busyCheck(), BUSY_CHECK_TIMEOUT_SECONDS,
                "load-run preflight: busy check");
        CommandResult busyCheck = context.commands().waitFor(commandId, instanceId, BUSY_CHECK_POLL);
        if (!"Success".equals(busyCheck.status())) {
            throw new StepFailure("the busy check on " + instanceId + " ended with " + busyCheck.status());
        }
        if (!busyCheck.output().isBlank()) {
            throw new StepFailure("a Gatling or sbt process already runs on " + instanceId + " (a manual run?): "
                    + firstLinesOnOneLine(busyCheck.output()));
        }

        String baseUrl = form.baseUrl();
        if (baseUrl.isEmpty()) {
            String dnsName = albDnsName();
            if (dnsName.isEmpty()) {
                throw new StepFailure("baseUrl is empty and no ALB named " + ALB_PREFIX
                        + "* exists. Is the cluster up?");
            }
            baseUrl = "http://" + dnsName;
        }
        context.console().say("base URL: " + baseUrl);

        context.state().put("instanceId", instanceId);
        context.state().put("baseUrl", baseUrl);
        context.state().put("gitRef", form.gitRef());
    }

    /** The one running instance tagged {@code Name=INSTANCE_NAME}. */
    private String findInstance() {
        List<String> instanceIds = new ArrayList<>();
        String nextToken = null;
        do {
            DescribeInstancesResponse response = context.clients().ec2().describeInstances(
                    DescribeInstancesRequest.builder()
                            .filters(Filter.builder().name("tag:Name").values(INSTANCE_NAME).build(),
                                    Filter.builder().name("instance-state-name").values("running").build())
                            .nextToken(nextToken)
                            .build());
            for (Reservation reservation : response.reservations()) {
                for (Instance instance : reservation.instances()) {
                    instanceIds.add(instance.instanceId());
                }
            }
            nextToken = response.nextToken();
        } while (nextToken != null && !nextToken.isEmpty());

        if (instanceIds.isEmpty()) {
            throw new StepFailure("no running instance tagged Name=" + INSTANCE_NAME
                    + ". Create or start it: terraform apply in ssp-ming-exchange-terraform/load/");
        }
        if (instanceIds.size() > 1) {
            throw new StepFailure("more than one running instance tagged Name=" + INSTANCE_NAME + ": "
                    + String.join(" ", instanceIds));
        }
        return instanceIds.getFirst();
    }

    /** SSM's PingStatus for the instance; {@code None} when SSM doesn't know it, as the AWS CLI prints. */
    private String pingStatus(String instanceId) {
        List<InstanceInformation> information = context.clients().ssm().describeInstanceInformation(
                DescribeInstanceInformationRequest.builder()
                        .filters(InstanceInformationStringFilter.builder().key("InstanceIds").values(instanceId)
                                .build())
                        .build())
                .instanceInformationList();
        if (information.isEmpty() || information.getFirst().pingStatusAsString() == null) {
            return "None";
        }
        return information.getFirst().pingStatusAsString();
    }

    /** The DNS name of the first ALB whose name starts with {@code ALB_PREFIX}, or "". */
    private String albDnsName() {
        String marker = null;
        do {
            DescribeLoadBalancersResponse response = context.clients().elb().describeLoadBalancers(
                    DescribeLoadBalancersRequest.builder().marker(marker).build());
            for (LoadBalancer loadBalancer : response.loadBalancers()) {
                String name = loadBalancer.loadBalancerName();
                if (name != null && name.startsWith(ALB_PREFIX)) {
                    return loadBalancer.dnsName() == null ? "" : loadBalancer.dnsName();
                }
            }
            marker = response.nextMarker();
        } while (marker != null && !marker.isEmpty());
        return "";
    }

    /** {@code head -n 3 | tr '\n' ' '}: the first three lines, each newline turned into a space. */
    private static String firstLinesOnOneLine(String output) {
        StringBuilder text = new StringBuilder();
        int newlines = 0;
        for (char character : output.toCharArray()) {
            if (character == '\n') {
                text.append(' ');
                newlines++;
                if (newlines == BUSY_LINES_SHOWN) {
                    break;
                }
            } else {
                text.append(character);
            }
        }
        return text.toString();
    }
}

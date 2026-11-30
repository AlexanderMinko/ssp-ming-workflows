package com.ming.workflows.loadrun;

import com.ming.workflows.common.SsmCommands;
import com.ming.workflows.common.SsmCommands.CommandResult;
import com.ming.workflows.common.Step;
import com.ming.workflows.common.StepFailure;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import software.amazon.awssdk.services.ec2.model.DescribeInstancesRequest;
import software.amazon.awssdk.services.ec2.model.DescribeInstancesResponse;
import software.amazon.awssdk.services.ec2.model.Filter;
import software.amazon.awssdk.services.ec2.model.Instance;
import software.amazon.awssdk.services.ec2.model.Reservation;
import software.amazon.awssdk.services.ssm.model.DescribeInstanceInformationRequest;
import software.amazon.awssdk.services.ssm.model.InstanceInformation;
import software.amazon.awssdk.services.ssm.model.InstanceInformationStringFilter;

/**
 * Preflight: the form, the AWS identity, the instance, a manual run already going, the base URL. Writes
 * {@code instanceId}, {@code baseUrl} and {@code gitRef} to the state file.
 */
public final class PreflightStep implements Step {

    public static final String INSTANCE_NAME = "eks-dev-load-generator";

    /** SSM's PingStatus of an instance whose agent answers. */
    private static final String ONLINE = "Online";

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
        context.console().say("AWS identity: " + context.identity().arn());

        String instanceId = findInstance();
        requireOnline(instanceId);
        requireIdle(instanceId);
        String baseUrl = form.baseUrl().isEmpty() ? sharedAlbUrl() : form.baseUrl();
        context.console().say("base URL: " + baseUrl);

        Map<String, String> values = new LinkedHashMap<>();
        values.put(RunState.INSTANCE_ID, instanceId);
        values.put(RunState.BASE_URL, baseUrl);
        values.put(RunState.GIT_REF, form.gitRef());
        context.state().putAll(values);
    }

    /** SSM must see the instance's agent, or no command reaches it. */
    private void requireOnline(String instanceId) {
        String pingStatus = pingStatus(instanceId);
        if (!ONLINE.equals(pingStatus)) {
            throw new StepFailure("SSM sees " + instanceId + " as '" + pingStatus
                    + "', not Online. Is its SSM Agent running?");
        }
        context.console().say("load generator " + instanceId + " is Online");
    }

    /** The cluster-side mutex can't see a manual run in tmux on the instance: look for one. */
    private void requireIdle(String instanceId) {
        String commandId = context.commands().send(instanceId, RemoteScripts.busyCheck(), BUSY_CHECK_TIMEOUT_SECONDS,
                "load-run preflight: busy check");
        CommandResult busyCheck = context.commands().waitFor(commandId, instanceId, BUSY_CHECK_POLL);
        if (!busyCheck.succeeded()) {
            throw new StepFailure("the busy check on " + instanceId + " ended with " + busyCheck.status());
        }
        if (!busyCheck.output().isBlank()) {
            throw new StepFailure("a Gatling or sbt process already runs on " + instanceId + " (a manual run?): "
                    + firstLinesOnOneLine(busyCheck.output()));
        }
    }

    /** The default base URL when the form gives none: the shared ALB over plain HTTP. */
    private String sharedAlbUrl() {
        String dnsName = new SharedAlb(context.clients().elb()).find().map(SharedAlb::dnsName).orElse("");
        if (dnsName.isEmpty()) {
            throw new StepFailure("baseUrl is empty and no ALB named " + SharedAlb.NAME_PREFIX
                    + "* exists. Is the cluster up?");
        }
        return "http://" + dnsName;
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
            return SsmCommands.NO_STATUS;
        }
        return information.getFirst().pingStatusAsString();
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

package com.ming.workflows.loadrun;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import org.mockito.Mockito;
import org.mockito.invocation.Invocation;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.cloudwatch.model.GetMetricDataRequest;
import software.amazon.awssdk.services.cloudwatch.model.MetricDataQuery;
import software.amazon.awssdk.services.ssm.model.SendCommandRequest;

/**
 * Every call made on the given mocks, in the order they happened, one line each: {@code SsmClient.sendCommand(...)}.
 * It reads Mockito's own record of the calls, so the code under test needs no change. Stubbing calls aren't recorded.
 * The request is printed as the SDK prints it, except where that is long or unstable: a send-command shows its comment,
 * instances and timeout (the script has its own golden test), a metric-data request its window and query ids, and a
 * request body is left out (the tests check the bodies through the fake S3).
 */
final class CallLedger {

    private CallLedger() {
    }

    static List<String> of(Object... mocks) {
        List<Invocation> invocations = new ArrayList<>();
        for (Object mock : mocks) {
            invocations.addAll(Mockito.mockingDetails(mock).getInvocations());
        }
        invocations.sort(Comparator.comparingInt(Invocation::getSequenceNumber));
        List<String> lines = new ArrayList<>();
        for (Invocation invocation : invocations) {
            lines.add(line(invocation));
        }
        return lines;
    }

    private static String line(Invocation invocation) {
        String client = Mockito.mockingDetails(invocation.getMock()).getMockCreationSettings().getTypeToMock()
                .getSimpleName();
        List<String> arguments = new ArrayList<>();
        for (Object argument : invocation.getArguments()) {
            if (!(argument instanceof RequestBody)) {
                arguments.add(argument(argument));
            }
        }
        return client + "." + invocation.getMethod().getName() + "(" + String.join(", ", arguments) + ")";
    }

    private static String argument(Object argument) {
        if (argument instanceof SendCommandRequest request) {
            return "SendCommandRequest(Comment=" + request.comment() + ", InstanceIds=" + request.instanceIds()
                    + ", executionTimeout=" + request.parameters().get("executionTimeout") + ")";
        }
        if (argument instanceof GetMetricDataRequest request) {
            List<String> ids = new ArrayList<>();
            for (MetricDataQuery query : request.metricDataQueries()) {
                ids.add(query.id());
            }
            return "GetMetricDataRequest(StartTime=" + request.startTime() + ", EndTime=" + request.endTime()
                    + ", NextToken=" + request.nextToken() + ", ids=" + ids + ")";
        }
        return String.valueOf(argument);
    }
}

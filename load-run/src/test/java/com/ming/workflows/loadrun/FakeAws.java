package com.ming.workflows.loadrun;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.ming.workflows.common.AwsClients;
import com.ming.workflows.common.CallerIdentity;
import com.ming.workflows.common.Console;
import com.ming.workflows.common.Environment;
import com.ming.workflows.common.SsmCommands;
import com.ming.workflows.common.StateStore;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import software.amazon.awssdk.core.ResponseBytes;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.cloudwatch.CloudWatchClient;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.elasticloadbalancingv2.ElasticLoadBalancingV2Client;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Response;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectResponse;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.model.S3Object;
import software.amazon.awssdk.services.ssm.SsmClient;
import software.amazon.awssdk.services.sts.StsClient;

/**
 * Test wiring for the load-run steps: mocked AWS clients, an S3 mock that keeps every object's body by key, a
 * sleeper that only records, a console on byte arrays and a clock fixed at 2026-11-30T10:00:00Z.
 */
final class FakeAws {

    static final Instant NOW = Instant.parse("2026-11-30T10:00:00Z");

    final SsmClient ssm = mock(SsmClient.class);
    final Ec2Client ec2 = mock(Ec2Client.class);
    final S3Client s3 = mock(S3Client.class);
    final ElasticLoadBalancingV2Client elb = mock(ElasticLoadBalancingV2Client.class);
    final CloudWatchClient cloudWatch = mock(CloudWatchClient.class);
    final StsClient sts = mock(StsClient.class);
    final List<Duration> sleeps = new ArrayList<>();
    final ByteArrayOutputStream out = new ByteArrayOutputStream();
    final ByteArrayOutputStream err = new ByteArrayOutputStream();

    static final String STATE_KEY = "reports/load-run-state/load-run-x7k2p.env";

    /** Every S3 object's body by key, in the order of their first write. */
    private final Map<String, String> objects = new LinkedHashMap<>();
    /** The content type each key was last written with. */
    private final Map<String, String> contentTypes = new LinkedHashMap<>();
    /** When set, a GET of a missing key answers 403, as S3 does under the workflow role's listing condition. */
    private boolean missingReadsDenied;

    FakeAws() {
        when(s3.getObjectAsBytes(any(GetObjectRequest.class))).thenAnswer(invocation -> {
            GetObjectRequest request = invocation.getArgument(0);
            String body = objects.get(request.key());
            if (body == null && missingReadsDenied) {
                throw S3Exception.builder().statusCode(403).message("Access Denied").build();
            }
            if (body == null) {
                throw NoSuchKeyException.builder().message("missing").build();
            }
            return ResponseBytes.fromByteArray(GetObjectResponse.builder().build(),
                    body.getBytes(StandardCharsets.UTF_8));
        });
        when(s3.putObject(any(PutObjectRequest.class), any(RequestBody.class))).thenAnswer(invocation -> {
            PutObjectRequest request = invocation.getArgument(0);
            RequestBody requestBody = invocation.getArgument(1);
            try (InputStream stream = requestBody.contentStreamProvider().newStream()) {
                objects.put(request.key(), new String(stream.readAllBytes(), StandardCharsets.UTF_8));
            }
            contentTypes.put(request.key(), request.contentType());
            return PutObjectResponse.builder().build();
        });
        when(s3.listObjectsV2(any(ListObjectsV2Request.class))).thenAnswer(invocation -> {
            ListObjectsV2Request request = invocation.getArgument(0);
            List<S3Object> contents = new ArrayList<>();
            for (String key : objects.keySet().stream().sorted().toList()) {
                if (key.startsWith(request.prefix()) && contents.size() < request.maxKeys()) {
                    contents.add(S3Object.builder().key(key).build());
                }
            }
            return ListObjectsV2Response.builder().contents(contents).build();
        });
    }

    /** From now on a GET of a missing key answers 403 Access Denied, as the real workflow role sees it. */
    void denyMissingReads() {
        missingReadsDenied = true;
    }

    /** Seeds any S3 object (the state file has {@link #state}). */
    void object(String key, String body) {
        objects.put(key, body);
    }

    /** The body of {@code key}, {@code null} when it was never written or seeded. */
    String object(String key) {
        return objects.get(key);
    }

    /** Every key, in the order of their first write. */
    List<String> keys() {
        return List.copyOf(objects.keySet());
    }

    /** The content type {@code key} was last written with. */
    String contentType(String key) {
        return contentTypes.get(key);
    }

    /** Seeds the state file, {@code name=value} pairs in order. */
    void state(String... namesAndValues) {
        StringBuilder body = new StringBuilder();
        for (int index = 0; index < namesAndValues.length; index += 2) {
            body.append(namesAndValues[index]).append('=').append(namesAndValues[index + 1]).append('\n');
        }
        objects.put(STATE_KEY, body.toString());
    }

    /** The state file as written, {@code null} when it was never written or seeded. */
    String stateBody() {
        return objects.get(STATE_KEY);
    }

    /** The state file's values, the last line of a name winning. */
    Map<String, String> stateValues() {
        Map<String, String> values = new LinkedHashMap<>();
        String body = objects.get(STATE_KEY);
        if (body == null) {
            return values;
        }
        for (String line : body.split("\n")) {
            int separator = line.indexOf('=');
            if (separator > 0) {
                values.put(line.substring(0, separator), line.substring(separator + 1));
            }
        }
        return values;
    }

    LoadRunContext context(Map<String, String> variables) {
        AwsClients clients = new AwsClients(ssm, ec2, s3, elb, cloudWatch, sts);
        StateStore state = new StateStore(s3, "eks-dev-load-reports-123", STATE_KEY);
        SsmCommands commands = new SsmCommands(ssm, sleeps::add);
        Console console = new Console("load-run", new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8));
        CallerIdentity identity = new CallerIdentity(sts);
        return new LoadRunContext(new Environment(variables), clients, identity, new ReportsBucket(identity), state,
                commands, console, Clock.fixed(NOW, ZoneOffset.UTC));
    }

    /** A valid form for workflow {@code load-run-x7k2p}, plus {@code extra} on top. */
    static Map<String, String> form(String... extraNamesAndValues) {
        Map<String, String> variables = new LinkedHashMap<>();
        variables.put("WORKFLOW_NAME", "load-run-x7k2p");
        variables.put("RPS", "5");
        variables.put("RAMP_SECONDS", "180");
        variables.put("STEADY_SECONDS", "600");
        variables.put("GIT_REF", "main");
        for (int index = 0; index < extraNamesAndValues.length; index += 2) {
            variables.put(extraNamesAndValues[index], extraNamesAndValues[index + 1]);
        }
        return variables;
    }

    String out() {
        return out.toString(StandardCharsets.UTF_8);
    }
}

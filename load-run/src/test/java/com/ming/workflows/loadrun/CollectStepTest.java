package com.ming.workflows.loadrun;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.ming.workflows.common.StepFailure;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.sts.model.GetCallerIdentityRequest;
import software.amazon.awssdk.services.sts.model.GetCallerIdentityResponse;

class CollectStepTest {

    private static final String START = "2026-11-30T09:50:20Z";
    private static final String END = "2026-11-30T09:55:10Z";
    private static final String DIMENSION = "app/k8s-edge-shared-x/abc";
    private static final List<String> VM_FILES = List.of("hpa.csv", "jvm.csv", "placement.txt", "pods.csv",
            "status-split.csv", "summary.md", "terminations.txt");

    private final FakeAws aws = new FakeAws();
    private final AlbMetrics albMetrics = mock(AlbMetrics.class);
    private final List<TimeWindow> metricsWindows = new ArrayList<>();
    private FakeVictoriaMetrics server;

    @BeforeEach
    void wire() throws IOException {
        server = new FakeVictoriaMetrics();
        when(aws.sts.getCallerIdentity(any(GetCallerIdentityRequest.class))).thenReturn(
                GetCallerIdentityResponse.builder().account("123").build());
        when(albMetrics.dimension()).thenReturn(DIMENSION);
        when(albMetrics.table(any(String.class), any(TimeWindow.class))).thenReturn("ALB table\n");
    }

    @AfterEach
    void stop() {
        server.close();
    }

    private void run(VictoriaMetrics.Factory factory) throws Exception {
        new CollectStep(aws.context(Map.of("WORKFLOW_NAME", "load-run-x7k2p", "WORKFLOW_STATUS", "Failed")), factory,
                albMetrics).run();
    }

    private void run() throws Exception {
        run(window -> {
            metricsWindows.add(window);
            return server.client(window);
        });
    }

    private static List<String> keys(String prefix, List<String> names) {
        List<String> keys = new ArrayList<>();
        for (String name : names) {
            keys.add("reports/" + prefix + "/analysis/" + name);
        }
        return keys;
    }

    /** The uploaded keys, without the state file. */
    private List<String> uploads() {
        List<String> uploads = new ArrayList<>(aws.keys());
        uploads.remove(FakeAws.STATE_KEY);
        uploads.remove("reports/r1/profile.txt");
        return uploads;
    }

    private static VictoriaMetrics closedPort(TimeWindow window) {
        int port;
        try (ServerSocket socket = new ServerSocket()) {
            socket.bind(new InetSocketAddress("127.0.0.1", 0));
            port = socket.getLocalPort();
        } catch (IOException exception) {
            throw new IllegalStateException(exception);
        }
        return new VictoriaMetrics(URI.create("http://127.0.0.1:" + port), HttpClient.newHttpClient(), window);
    }

    @Test
    void skipsWithoutStart() throws Exception {
        aws.state("instanceId", "i-1");

        run();

        assertEquals("load-run: the run never started (workflow status Failed); nothing to collect\n", aws.out());
        verifyNoInteractions(albMetrics);
        assertTrue(metricsWindows.isEmpty());
        assertEquals(List.of(), uploads());
    }

    @Test
    void stoppedRunUsesNowAndNoReportPrefix() throws Exception {
        aws.state("startUtc", START);

        run();

        TimeWindow given = new TimeWindow(Instant.parse(START), FakeAws.NOW);
        assertEquals(List.of(given.padded()), metricsWindows);
        verify(albMetrics).table(DIMENSION, given.padded());
        List<String> uploads = uploads();
        assertTrue(uploads.contains("reports/no-report-load-run-x7k2p/analysis/summary.md"), uploads.toString());
        assertTrue(aws.object("reports/no-report-load-run-x7k2p/analysis/summary.md")
                .contains("- Window as given: 2026-11-30T09:50:20Z → 2026-11-30T10:00:00Z\n"));
        assertTrue(aws.out().endsWith("load-run: analysis: s3://eks-dev-load-reports-123/reports/"
                + "no-report-load-run-x7k2p/analysis/ (window 2026-11-30T09:50:20Z → 2026-11-30T10:00:00Z, workflow"
                + " status Failed)\n"), aws.out());
    }

    @Test
    void uploadsAllFilesUnderRunFolder() throws Exception {
        aws.state("startUtc", START, "endUtc", END, "runFolder", "r1");
        aws.object("reports/r1/profile.txt", "rps=5\n");

        run();

        List<String> expected = new ArrayList<>(keys("r1", List.of("alb.txt")));
        expected.addAll(keys("r1", VM_FILES));
        assertEquals(expected, uploads());
        assertEquals("ALB table\n", aws.object("reports/r1/analysis/alb.txt"));
        String summary = aws.object("reports/r1/analysis/summary.md");
        assertTrue(summary.contains("- Run folder: r1\n"), summary);
        assertTrue(summary.contains("\n    rps=5\n"), summary);
        assertTrue(summary.contains("- VictoriaMetrics: " + server.url() + "\n"), summary);
        assertEquals("text/plain", aws.contentType("reports/r1/analysis/alb.txt"));
        assertEquals("text/plain", aws.contentType("reports/r1/analysis/summary.md"));
        assertEquals("text/csv", aws.contentType("reports/r1/analysis/pods.csv"));
        assertEquals(List.of(new TimeWindow(Instant.parse(START), Instant.parse(END)).padded()), metricsWindows);
        assertTrue(aws.out().endsWith("load-run: analysis: s3://eks-dev-load-reports-123/reports/r1/analysis/"
                + " (window 2026-11-30T09:50:20Z → 2026-11-30T09:55:10Z, workflow status Failed)\n"), aws.out());
    }

    @Test
    void missingProfileWritesNone() throws Exception {
        aws.state("startUtc", START, "endUtc", END, "runFolder", "r1");

        run();

        assertTrue(aws.object("reports/r1/analysis/summary.md").contains("No profile.txt"));
    }

    @Test
    void accessDeniedOnMissingProfileWritesNoneWithoutError() throws Exception {
        aws.denyMissingReads();
        aws.state("startUtc", START, "endUtc", END, "runFolder", "r1");

        run();

        assertTrue(aws.object("reports/r1/analysis/summary.md").contains("No profile.txt"));
        assertEquals("", aws.err.toString(StandardCharsets.UTF_8));
    }

    @Test
    void albFailureStillUploadsThenFails() throws Exception {
        aws.state("startUtc", START, "endUtc", END, "runFolder", "r1");
        when(albMetrics.dimension()).thenThrow(
                new StepFailure("no ALB named k8s-edge-shared* exists. Is the cluster up?"));

        StepFailure failure = assertThrows(StepFailure.class, this::run);

        assertEquals("ALB metrics failed: no ALB named k8s-edge-shared* exists. Is the cluster up?\n",
                aws.object("reports/r1/analysis/alb.txt"));
        List<String> expected = new ArrayList<>(keys("r1", List.of("alb.txt")));
        expected.addAll(keys("r1", VM_FILES));
        assertEquals(expected, uploads());
        assertTrue(failure.getMessage().contains("ALB metrics"), failure.getMessage());
        assertTrue(aws.out().contains("load-run: analysis: s3://"), aws.out());
    }

    @Test
    void unreachableVictoriaMetricsUploadsAlbThenFails() throws Exception {
        aws.state("startUtc", START, "endUtc", END, "runFolder", "r1");

        StepFailure failure = assertThrows(StepFailure.class, () -> run(CollectStepTest::closedPort));

        assertEquals(keys("r1", List.of("alb.txt")), uploads());
        String err = aws.err.toString(StandardCharsets.UTF_8);
        assertTrue(err.contains("load-run: ERROR: VictoriaMetrics at http://127.0.0.1:"), err);
        assertTrue(err.contains(" unreachable\n"), err);
        assertTrue(failure.getMessage().contains("VictoriaMetrics"), failure.getMessage());
        assertTrue(aws.out().contains("load-run: analysis: s3://"), aws.out());
    }

    @Test
    void failedQueriesArePrintedButDoNotFail() throws Exception {
        aws.state("startUtc", START, "endUtc", END, "runFolder", "r1");
        server.fail("max by (pod, node) (kube_pod_info{namespace=\"production\"})", 422);

        run();

        String err = aws.err.toString(StandardCharsets.UTF_8);
        assertEquals("load-run: ERROR: query failed: max by (pod, node) (kube_pod_info{namespace=\"production\"})\n",
                err);
        assertTrue(aws.object("reports/r1/analysis/summary.md").contains("## Failed queries"));
    }
}

package com.ming.workflows.loadrun;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Each file against {@code collect.sh}'s exact text, from canned VictoriaMetrics responses. The queries are copied
 * from {@code collect.sh} (namespace {@code production}), so a changed query string fails here too.
 */
class AnalysisFilesTest {

    private static final TimeWindow GIVEN = new TimeWindow(Instant.parse("2026-11-30T10:00:20Z"),
            Instant.parse("2026-11-30T10:03:10Z"));
    private static final TimeWindow QUERIED = GIVEN.padded();
    private static final long MINUTE_ZERO = 1796032800L;
    private static final long MINUTE_ONE = 1796032860L;

    private static final String SELECTOR = "namespace=\"production\", container!=\"\", container!=\"POD\"";
    private static final String STATUS_SPLIT = "sum by (status) (increase(http_server_requests_seconds_count"
            + "{job=\"exchange\", uri!~\"/actuator.*\"}[1m]))";
    private static final String CPU = "sum by (pod) (rate(container_cpu_usage_seconds_total{" + SELECTOR + "}[1m]))";
    private static final String THROTTLED = "sum by (pod) (rate(container_cpu_cfs_throttled_periods_total{" + SELECTOR
            + "}[1m])) / sum by (pod) (rate(container_cpu_cfs_periods_total{" + SELECTOR + "}[1m]))";
    private static final String WORKING_SET = "max by (pod) (container_memory_working_set_bytes{" + SELECTOR
            + "}) / 1048576";
    private static final String MEMORY_LIMIT = "max by (pod) (kube_pod_container_resource_limits"
            + "{namespace=\"production\", resource=\"memory\"}) / 1048576";
    private static final String RESTARTS = "max by (pod) (kube_pod_container_status_restarts_total"
            + "{namespace=\"production\"})";
    private static final String RESTARTED = "increase(kube_pod_container_status_restarts_total"
            + "{namespace=\"production\"}[240s]) > 0";
    private static final String REASONS = "max by (pod, container, reason) "
            + "(kube_pod_container_status_last_terminated_reason{namespace=\"production\"}) == 1";
    private static final String PLACEMENT = "max by (pod, node) (kube_pod_info{namespace=\"production\"})";
    private static final String NODE_CPU = "1 - avg by (instance) (rate(node_cpu_seconds_total{mode=\"idle\"}[1m]))";
    private static final String HEAP_USED = "sum by (pod) (jvm_memory_used_bytes{namespace=\"production\", "
            + "area=\"heap\"}) / 1048576";

    private final FakeVictoriaMetrics server;

    @TempDir
    Path directory;

    AnalysisFilesTest() throws IOException {
        server = new FakeVictoriaMetrics();
    }

    @AfterEach
    void stop() {
        server.close();
    }

    /** {@code {"data":{"result":[<series>...]}}}. */
    private static String result(String... series) {
        return "{\"status\":\"success\",\"data\":{\"result\":[" + String.join(",", series) + "]}}";
    }

    /** A matrix series: labels as JSON object text, points as epoch → value pairs. */
    private static String matrixSeries(String labels, Object... epochsAndValues) {
        StringBuilder values = new StringBuilder();
        for (int index = 0; index < epochsAndValues.length; index += 2) {
            if (index > 0) {
                values.append(',');
            }
            values.append('[').append(epochsAndValues[index]).append(",\"").append(epochsAndValues[index + 1])
                    .append("\"]");
        }
        return "{\"metric\":" + labels + ",\"values\":[" + values + "]}";
    }

    private static String vectorSeries(String labels, String value) {
        return "{\"metric\":" + labels + ",\"value\":[" + 1796032980L + ",\"" + value + "\"]}";
    }

    private VictoriaMetrics metrics() {
        return server.client(QUERIED);
    }

    private void write(String runFolder, String profile) throws IOException {
        write(metrics(), runFolder, profile);
    }

    private void write(VictoriaMetrics metrics, String runFolder, String profile) throws IOException {
        new AnalysisFiles(metrics, GIVEN, QUERIED, "http://vm:8428", runFolder, profile).writeTo(directory);
    }

    private String file(String name) throws IOException {
        return Files.readString(directory.resolve(name), StandardCharsets.UTF_8);
    }

    @Test
    void writesTheSevenFiles() throws IOException {
        write("", "");

        try (Stream<Path> files = Files.list(directory)) {
            assertEquals(List.of("hpa.csv", "jvm.csv", "placement.txt", "pods.csv", "status-split.csv", "summary.md",
                    "terminations.txt"), files.map(path -> path.getFileName().toString()).sorted().toList());
        }
        assertEquals("minute_utc,hpa,metric,value\n", file("hpa.csv"));
        assertEquals("minute_utc,pod,metric,value\n", file("jvm.csv"));
    }

    @Test
    void statusSplitRows() throws IOException {
        server.respond(STATUS_SPLIT, result(matrixSeries("{\"status\":\"200\"}", MINUTE_ZERO, "118", MINUTE_ONE,
                "120.5")));

        write("", "");

        assertEquals("minute_utc,status,requests\n"
                + "\"2026-11-30T10:00:00Z\",\"200\",\"118\"\n"
                + "\"2026-11-30T10:01:00Z\",\"200\",\"120.5\"\n", file("status-split.csv"));
    }

    @Test
    void matrixRowsSkipAbsentPoints() throws IOException {
        server.respond(STATUS_SPLIT, result(
                matrixSeries("{\"status\":\"200\"}", MINUTE_ZERO, "10", MINUTE_ONE, "11"),
                matrixSeries("{\"status\":\"204\"}", MINUTE_ONE, "7")));

        write("", "");

        assertEquals("minute_utc,status,requests\n"
                + "\"2026-11-30T10:00:00Z\",\"200\",\"10\"\n"
                + "\"2026-11-30T10:01:00Z\",\"200\",\"11\"\n"
                + "\"2026-11-30T10:01:00Z\",\"204\",\"7\"\n", file("status-split.csv"));
    }

    @Test
    void floorsFractionalTimestampsAndFillsAbsentLabels() throws IOException {
        server.respond(STATUS_SPLIT, result(matrixSeries("{}", "1796032859.9", "3")));

        write("", "");

        assertEquals("minute_utc,status,requests\n\"2026-11-30T10:00:59Z\",\"\",\"3\"\n", file("status-split.csv"));
    }

    @Test
    void podsUsesFiveMetricsInOrder() throws IOException {
        String pod = "{\"pod\":\"exchange-1\"}";
        server.respond(CPU, result(matrixSeries(pod, MINUTE_ZERO, "0.5")));
        server.respond(THROTTLED, result(matrixSeries(pod, MINUTE_ZERO, "0.01")));
        server.respond(WORKING_SET, result(matrixSeries(pod, MINUTE_ZERO, "512")));
        server.respond(MEMORY_LIMIT, result(matrixSeries(pod, MINUTE_ZERO, "1024")));
        server.respond(RESTARTS, result(matrixSeries(pod, MINUTE_ZERO, "0")));

        write("", "");

        assertEquals("minute_utc,pod,metric,value\n"
                + "\"2026-11-30T10:00:00Z\",\"exchange-1\",\"cpu_cores\",\"0.5\"\n"
                + "\"2026-11-30T10:00:00Z\",\"exchange-1\",\"cpu_throttled_share\",\"0.01\"\n"
                + "\"2026-11-30T10:00:00Z\",\"exchange-1\",\"working_set_mib\",\"512\"\n"
                + "\"2026-11-30T10:00:00Z\",\"exchange-1\",\"memory_limit_mib\",\"1024\"\n"
                + "\"2026-11-30T10:00:00Z\",\"exchange-1\",\"restarts\",\"0\"\n", file("pods.csv"));
    }

    @Test
    void jvmUsesHeapQuery() throws IOException {
        server.respond(HEAP_USED, result(matrixSeries("{\"pod\":\"bidders-1\"}", MINUTE_ZERO, "100.25")));

        write("", "");

        assertEquals("minute_utc,pod,metric,value\n"
                + "\"2026-11-30T10:00:00Z\",\"bidders-1\",\"heap_used_mib\",\"100.25\"\n", file("jvm.csv"));
    }

    @Test
    void quotesInnerQuotes() throws IOException {
        server.respond(STATUS_SPLIT, result(matrixSeries("{\"status\":\"a\\\"b\"}", MINUTE_ZERO, "1")));

        write("", "");

        assertTrue(file("status-split.csv").endsWith("\"2026-11-30T10:00:00Z\",\"a\"\"b\",\"1\"\n"),
                file("status-split.csv"));
    }

    @Test
    void terminationsText() throws IOException {
        server.respond(RESTARTED, result(vectorSeries("{\"pod\":\"exchange-1\",\"container\":\"exchange\"}", "2.0"),
                vectorSeries("{\"pod\":\"bidders-2\",\"container\":\"bidders\"}", "0.6")));
        server.respond(REASONS, result(matrixSeries(
                "{\"pod\":\"exchange-1\",\"container\":\"exchange\",\"reason\":\"OOMKilled\"}",
                MINUTE_ZERO, "1", MINUTE_ONE, "1")));

        write("", "");

        assertEquals("Containers in production that restarted between 2026-11-30T10:00:00Z and 2026-11-30T10:04:00Z:\n"
                + "  exchange-1 / exchange: 2 restart(s)\n"
                + "  bidders-2 / bidders: 1 restart(s)\n"
                + "\n"
                + "Last termination reason per container, as seen during the window (kube-state-metrics keeps it until"
                + " the next one):\n"
                + "  exchange-1 / exchange: OOMKilled, first seen 2026-11-30T10:00:00Z\n", file("terminations.txt"));
    }

    @Test
    void terminationsWithoutRestarts() throws IOException {
        write("", "");

        assertEquals("Containers in production that restarted between 2026-11-30T10:00:00Z and 2026-11-30T10:04:00Z:\n"
                + "\n"
                + "Last termination reason per container, as seen during the window (kube-state-metrics keeps it until"
                + " the next one):\n", file("terminations.txt"));
    }

    @Test
    void placementSortsUniquePods() throws IOException {
        server.respond(PLACEMENT, result(
                matrixSeries("{\"pod\":\"exchange-2\",\"node\":\"ip-10-0-2-1\"}", MINUTE_ZERO, "1"),
                matrixSeries("{\"pod\":\"bidders-1\",\"node\":\"ip-10-0-1-1\"}", MINUTE_ZERO, "1"),
                matrixSeries("{\"pod\":\"exchange-2\",\"node\":\"ip-10-0-2-1\"}", MINUTE_ONE, "1")));
        server.respond(NODE_CPU, result(matrixSeries("{\"instance\":\"10.0.1.1:9100\"}", MINUTE_ZERO, "0.42")));

        write("", "");

        assertEquals("Pods in production and their nodes during the window:\n"
                + "  bidders-1 → ip-10-0-1-1\n"
                + "  exchange-2 → ip-10-0-2-1\n"
                + "\n"
                + "Node CPU busy share per minute (CSV):\n"
                + "minute_utc,node,busy_share\n"
                + "\"2026-11-30T10:00:00Z\",\"10.0.1.1:9100\",\"0.42\"\n", file("placement.txt"));
    }

    @Test
    void summaryListsFilesProfileAndFailedQueries() throws IOException {
        server.respond(STATUS_SPLIT, result(matrixSeries("{\"status\":\"200\"}", MINUTE_ZERO, "1", MINUTE_ONE, "2")));
        server.fail(CPU, 422);
        server.fail(NODE_CPU, 500);

        write("load-run-20261130-100000", "rps=5\nramp=180\n\nseed=7\n");

        assertEquals("# Load-run analysis data\n"
                + "\n"
                + "- Run folder: load-run-20261130-100000\n"
                + "- Window as given: 2026-11-30T10:00:20Z → 2026-11-30T10:03:10Z\n"
                + "- Window as queried: 2026-11-30T10:00:00Z → 2026-11-30T10:04:00Z (240 s, step 60 s)\n"
                + "- VictoriaMetrics: http://vm:8428\n"
                + "\n"
                + "## Profile\n"
                + "\n"
                + "    rps=5\n"
                + "    ramp=180\n"
                + "    \n"
                + "    seed=7\n"
                + "\n"
                + "## Files\n"
                + "\n"
                + "- `status-split.csv`: 3 lines\n"
                + "- `pods.csv`: 1 lines\n"
                + "- `terminations.txt`: 3 lines\n"
                + "- `hpa.csv`: 1 lines\n"
                + "- `placement.txt`: 4 lines\n"
                + "- `jvm.csv`: 1 lines\n"
                + "\n"
                + "## Failed queries\n"
                + "\n"
                + "These returned an error, so their rows are missing from the files above:\n"
                + "\n"
                + "- `" + CPU + "`\n"
                + "- `" + NODE_CPU + "`\n"
                + "\n"
                + "ALB data (checklist step 2) is in `alb.txt` when the workflow wrote it, else run"
                + " scripts/alb-metrics.sh.\n", file("summary.md"));
    }

    @Test
    void summaryWithoutProfile() throws IOException {
        write("", "");

        String summary = file("summary.md");
        assertTrue(summary.contains("- Run folder: none (no Gatling report)\n"), summary);
        assertTrue(summary.contains("## Profile\n\nNo profile.txt (the run wrote no report, or none was given).\n\n"
                + "## Files\n"), summary);
        assertFalse(summary.contains("## Failed queries"), summary);
        assertTrue(summary.endsWith("- `jvm.csv`: 1 lines\n\nALB data (checklist step 2) is in `alb.txt` when the"
                + " workflow wrote it, else run scripts/alb-metrics.sh.\n"), summary);
    }

    @Test
    void profileWithoutTrailingNewlineKeepsItsLastLine() throws IOException {
        write("r1", "rps=5\nseed=7");

        assertTrue(file("summary.md").contains("## Profile\n\n    rps=5\n    seed=7\n## Files\n"), file("summary.md"));
    }

    @Test
    void queriesInCollectShOrder() throws IOException {
        write("", "");

        List<String> queries = server.requests().stream()
                .map(request -> request.parameters().get("query")).toList();
        assertEquals(List.of(STATUS_SPLIT, CPU, THROTTLED, WORKING_SET, MEMORY_LIMIT, RESTARTS, RESTARTED, REASONS),
                queries.subList(0, 8));
        assertEquals(Map.of("query", RESTARTED, "time", "1796033040"), server.requests().get(6).parameters());
        assertEquals(15, queries.size());
    }
}

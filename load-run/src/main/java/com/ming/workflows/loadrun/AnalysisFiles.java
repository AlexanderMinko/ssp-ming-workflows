package com.ming.workflows.loadrun;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.SortedSet;
import java.util.TreeSet;

/**
 * The cluster's view of a load run, per minute, from VictoriaMetrics: the port of {@code collect.sh}. Writes the same
 * seven files with the same names, headers, queries and row format, byte for byte, except {@code summary.md}'s
 * "VictoriaMetrics:" line, which shows the URL given here. CSV is in long form: one row per minute and series, every
 * field quoted as {@code jq @csv} writes it.
 */
public final class AnalysisFiles {

    private static final String NAMESPACE = "production";
    private static final String CONTAINER_SELECTOR =
            "namespace=\"" + NAMESPACE + "\", container!=\"\", container!=\"POD\"";
    private static final List<String> LISTED_FILES = List.of("status-split.csv", "pods.csv", "terminations.txt",
            "hpa.csv", "placement.txt", "jvm.csv");

    private final VictoriaMetrics metrics;
    private final TimeWindow given;
    private final TimeWindow queried;
    private final String vmUrl;
    private final String runFolder;
    private final String profileText;

    /**
     * @param metrics     the client, over {@code queried}
     * @param given       the run's window as the state file has it
     * @param queried     {@code given.padded()}
     * @param runFolder   the Gatling report folder, "" when the run wrote none
     * @param profileText the run's {@code profile.txt}, "" when there is none
     */
    public AnalysisFiles(VictoriaMetrics metrics, TimeWindow given, TimeWindow queried, String vmUrl,
                         String runFolder, String profileText) {
        this.metrics = metrics;
        this.given = given;
        this.queried = queried;
        this.vmUrl = vmUrl;
        this.runFolder = runFolder;
        this.profileText = profileText;
    }

    /** Writes the seven files into {@code directory}, in {@code collect.sh}'s order (the order of its queries). */
    public void writeTo(Path directory) throws IOException {
        write(directory, "status-split.csv", statusSplit());
        write(directory, "pods.csv", pods());
        write(directory, "terminations.txt", terminations());
        write(directory, "hpa.csv", hpa());
        write(directory, "placement.txt", placement());
        write(directory, "jvm.csv", jvm());
        write(directory, "summary.md", summary(directory));
    }

    private String statusSplit() {
        StringBuilder text = new StringBuilder("minute_utc,status,requests\n");
        matrixRows(text, metrics.range("sum by (status) (increase(http_server_requests_seconds_count"
                + "{job=\"exchange\", uri!~\"/actuator.*\"}[1m]))"), "", "status");
        return text.toString();
    }

    private String pods() {
        String selector = CONTAINER_SELECTOR;  // collect.sh's local `selector`
        StringBuilder text = new StringBuilder("minute_utc,pod,metric,value\n");
        matrixRows(text, metrics.range("sum by (pod) (rate(container_cpu_usage_seconds_total{" + selector
                + "}[1m]))"), "cpu_cores", "pod");
        matrixRows(text, metrics.range("sum by (pod) (rate(container_cpu_cfs_throttled_periods_total{" + selector
                + "}[1m])) / sum by (pod) (rate(container_cpu_cfs_periods_total{" + selector + "}[1m]))"),
                "cpu_throttled_share", "pod");
        matrixRows(text, metrics.range("max by (pod) (container_memory_working_set_bytes{" + selector
                + "}) / 1048576"), "working_set_mib", "pod");
        matrixRows(text, metrics.range("max by (pod) (kube_pod_container_resource_limits{namespace=\"" + NAMESPACE
                + "\", resource=\"memory\"}) / 1048576"), "memory_limit_mib", "pod");
        matrixRows(text, metrics.range("max by (pod) (kube_pod_container_status_restarts_total{namespace=\""
                + NAMESPACE + "\"})"), "restarts", "pod");
        return text.toString();
    }

    private String terminations() {
        StringBuilder text = new StringBuilder();
        text.append("Containers in ").append(NAMESPACE).append(" that restarted between ")
                .append(TimeWindow.format(queried.start())).append(" and ").append(TimeWindow.format(queried.end()))
                .append(":\n");
        JsonNode restarted = metrics.atEnd("increase(kube_pod_container_status_restarts_total{namespace=\""
                + NAMESPACE + "\"}[" + queried.seconds() + "s]) > 0");
        for (JsonNode series : restarted.path("data").path("result")) {
            JsonNode labels = series.path("metric");
            text.append("  ").append(interpolated(labels.path("pod"))).append(" / ")
                    .append(interpolated(labels.path("container"))).append(": ")
                    .append(rounded(series.path("value").path(1))).append(" restart(s)\n");
        }
        text.append('\n');
        text.append("Last termination reason per container, as seen during the window (kube-state-metrics keeps it"
                + " until the next one):\n");
        JsonNode reasons = metrics.range("max by (pod, container, reason) (kube_pod_container_status_last_terminated"
                + "_reason{namespace=\"" + NAMESPACE + "\"}) == 1");
        for (JsonNode series : reasons.path("data").path("result")) {
            JsonNode firstPoint = series.path("values").path(0);
            if (firstPoint.isMissingNode()) {
                continue;
            }
            JsonNode labels = series.path("metric");
            text.append("  ").append(interpolated(labels.path("pod"))).append(" / ")
                    .append(interpolated(labels.path("container"))).append(": ")
                    .append(interpolated(labels.path("reason"))).append(", first seen ")
                    .append(minute(firstPoint.path(0))).append('\n');
        }
        return text.toString();
    }

    private String hpa() {
        StringBuilder text = new StringBuilder("minute_utc,hpa,metric,value\n");
        matrixRows(text, metrics.range("max by (horizontalpodautoscaler) (kube_horizontalpodautoscaler_status_current"
                + "_replicas{namespace=\"" + NAMESPACE + "\"})"), "current_replicas", "horizontalpodautoscaler");
        matrixRows(text, metrics.range("max by (horizontalpodautoscaler) (kube_horizontalpodautoscaler_status_desired"
                + "_replicas{namespace=\"" + NAMESPACE + "\"})"), "desired_replicas", "horizontalpodautoscaler");
        return text.toString();
    }

    private String placement() {
        StringBuilder text = new StringBuilder();
        text.append("Pods in ").append(NAMESPACE).append(" and their nodes during the window:\n");
        JsonNode pods = metrics.range("max by (pod, node) (kube_pod_info{namespace=\"" + NAMESPACE + "\"})");
        SortedSet<String> lines = new TreeSet<>();
        for (JsonNode series : pods.path("data").path("result")) {
            JsonNode labels = series.path("metric");
            lines.add("  " + interpolated(labels.path("pod")) + " → " + interpolated(labels.path("node")));
        }
        for (String line : lines) {
            text.append(line).append('\n');
        }
        text.append('\n');
        text.append("Node CPU busy share per minute (CSV):\n");
        text.append("minute_utc,node,busy_share\n");
        matrixRows(text, metrics.range("1 - avg by (instance) (rate(node_cpu_seconds_total{mode=\"idle\"}[1m]))"),
                "", "instance");
        return text.toString();
    }

    private String jvm() {
        StringBuilder text = new StringBuilder("minute_utc,pod,metric,value\n");
        matrixRows(text, metrics.range("sum by (pod) (jvm_memory_used_bytes{namespace=\"" + NAMESPACE
                + "\", area=\"heap\"}) / 1048576"), "heap_used_mib", "pod");
        matrixRows(text, metrics.range("sum by (pod) (jvm_memory_max_bytes{namespace=\"" + NAMESPACE
                + "\", area=\"heap\"} > 0) / 1048576"), "heap_max_mib", "pod");
        matrixRows(text, metrics.range("sum by (pod) (increase(jvm_gc_pause_seconds_sum{namespace=\"" + NAMESPACE
                + "\"}[1m]))"), "gc_pause_seconds", "pod");
        return text.toString();
    }

    /** Written last: it counts the other files' lines and lists the queries that failed while writing them. */
    private String summary(Path directory) throws IOException {
        StringBuilder text = new StringBuilder();
        text.append("# Load-run analysis data\n");
        text.append('\n');
        text.append("- Run folder: ").append(runFolder.isEmpty() ? "none (no Gatling report)" : runFolder).append('\n');
        text.append("- Window as given: ").append(TimeWindow.format(given.start())).append(" → ")
                .append(TimeWindow.format(given.end())).append('\n');
        text.append("- Window as queried: ").append(TimeWindow.format(queried.start())).append(" → ")
                .append(TimeWindow.format(queried.end())).append(" (").append(queried.seconds())
                .append(" s, step 60 s)\n");
        text.append("- VictoriaMetrics: ").append(vmUrl).append('\n');
        text.append('\n');
        text.append("## Profile\n");
        text.append('\n');
        if (profileText.isEmpty()) {
            text.append("No profile.txt (the run wrote no report, or none was given).\n");
        } else {
            text.append(indented(profileText));
        }
        text.append('\n');
        text.append("## Files\n");
        text.append('\n');
        for (String name : LISTED_FILES) {
            text.append("- `").append(name).append("`: ").append(lineCount(directory.resolve(name)))
                    .append(" lines\n");
        }
        text.append('\n');
        List<String> failedQueries = metrics.failedQueries();
        if (!failedQueries.isEmpty()) {
            text.append("## Failed queries\n");
            text.append('\n');
            text.append("These returned an error, so their rows are missing from the files above:\n");
            text.append('\n');
            for (String query : failedQueries) {
                text.append("- `").append(query).append("`\n");
            }
            text.append('\n');
        }
        text.append("ALB data (checklist step 2) is in `alb.txt` when the workflow wrote it, else run"
                + " scripts/alb-metrics.sh.\n");
        return text.toString();
    }

    /**
     * {@code collect.sh}'s {@code matrix_rows}: per series, per point, {@code minute_utc}, the given labels ({@code ""}
     * when absent), the metric name unless it is empty, the value as returned. A point a series lacks gives no row.
     */
    private static void matrixRows(StringBuilder text, JsonNode result, String metricName, String... labelNames) {
        for (JsonNode series : result.path("data").path("result")) {
            JsonNode labels = series.path("metric");
            for (JsonNode point : series.path("values")) {
                StringBuilder row = new StringBuilder();
                row.append(quoted(minute(point.path(0))));
                for (String labelName : labelNames) {
                    JsonNode label = labels.path(labelName);
                    row.append(',').append(quoted(label.isTextual() ? label.asText() : ""));
                }
                if (!metricName.isEmpty()) {
                    row.append(',').append(quoted(metricName));
                }
                row.append(',').append(csvField(point.path(1)));
                text.append(row).append('\n');
            }
        }
    }

    /** jq {@code floor | todateiso8601}. */
    private static String minute(JsonNode epoch) {
        return TimeWindow.format(Instant.ofEpochSecond((long) Math.floor(epoch.asDouble())));
    }

    /** jq {@code @csv}: a string quoted with inner quotes doubled, a number as is, null as an empty field. */
    private static String csvField(JsonNode value) {
        if (value.isTextual()) {
            return quoted(value.asText());
        }
        if (value.isNull() || value.isMissingNode()) {
            return "";
        }
        return value.asText();
    }

    private static String quoted(String value) {
        return "\"" + value.replace("\"", "\"\"") + "\"";
    }

    /** jq string interpolation {@code \(...)}: a string as is, an absent label as {@code null}. */
    private static String interpolated(JsonNode value) {
        if (value.isMissingNode() || value.isNull()) {
            return "null";
        }
        return value.asText();
    }

    /** jq {@code tonumber | round}: half away from zero. A value that isn't a number stays as returned. */
    private static String rounded(JsonNode value) {
        String text = value.asText();
        try {
            return new BigDecimal(text).setScale(0, RoundingMode.HALF_UP).toPlainString();
        } catch (NumberFormatException notANumber) {
            return text;
        }
    }

    /** {@code sed 's/^/    /'}: four spaces before every line, a missing final newline kept missing. */
    private static String indented(String text) {
        boolean endsWithNewline = text.endsWith("\n");
        String body = endsWithNewline ? text.substring(0, text.length() - 1) : text;
        StringBuilder indented = new StringBuilder();
        for (String line : body.split("\n", -1)) {
            if (!indented.isEmpty()) {
                indented.append('\n');
            }
            indented.append("    ").append(line);
        }
        if (endsWithNewline) {
            indented.append('\n');
        }
        return indented.toString();
    }

    /** {@code wc -l}: the number of newline characters. */
    private static long lineCount(Path file) throws IOException {
        String text = Files.readString(file, StandardCharsets.UTF_8);
        return text.chars().filter(character -> character == '\n').count();
    }

    private static void write(Path directory, String name, String text) throws IOException {
        Files.writeString(directory.resolve(name), text, StandardCharsets.UTF_8);
    }
}

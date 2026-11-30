package com.ming.workflows.loadrun;

import com.ming.workflows.common.StepFailure;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.SortedSet;
import java.util.TreeMap;
import java.util.TreeSet;
import software.amazon.awssdk.services.cloudwatch.CloudWatchClient;
import software.amazon.awssdk.services.cloudwatch.model.Dimension;
import software.amazon.awssdk.services.cloudwatch.model.GetMetricDataRequest;
import software.amazon.awssdk.services.cloudwatch.model.GetMetricDataResponse;
import software.amazon.awssdk.services.cloudwatch.model.Metric;
import software.amazon.awssdk.services.cloudwatch.model.MetricDataQuery;
import software.amazon.awssdk.services.cloudwatch.model.MetricDataResult;
import software.amazon.awssdk.services.cloudwatch.model.MetricStat;
import software.amazon.awssdk.services.elasticloadbalancingv2.ElasticLoadBalancingV2Client;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.DescribeLoadBalancersRequest;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.DescribeLoadBalancersResponse;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.LoadBalancer;

/**
 * The shared ALB's view of a load run, per minute, from CloudWatch: the port of {@code alb-metrics.sh} that writes
 * {@code alb.txt}. TargetResponseTime is the pod's latency as the client sees it, so its max here can be compared with
 * Gatling's and the app's own.
 */
public final class AlbMetrics {

    private static final String NAMESPACE = "AWS/ApplicationELB";
    private static final int PERIOD_SECONDS = 60;
    private static final String ARN_MARKER = "loadbalancer/";
    private static final String MISSING = "-";
    private static final String NOT_SUMMED = ".";
    private static final BigDecimal MILLIS_PER_SECOND = BigDecimal.valueOf(1000);
    private static final DateTimeFormatter MINUTE = DateTimeFormatter.ofPattern("HH:mm").withZone(ZoneOffset.UTC);

    /** One CloudWatch query and the table column it fills. */
    private enum Column {
        REQ("req", "req", "RequestCount", "Sum", false),
        TGT_2XX("tgt2xx", "2xx", "HTTPCode_Target_2XX_Count", "Sum", false),
        ELB_5XX("elb5xx", "elb5xx", "HTTPCode_ELB_5XX_Count", "Sum", false),
        TGT_5XX("tgt5xx", "tgt5xx", "HTTPCode_Target_5XX_Count", "Sum", false),
        CONN_ERR("connerr", "connErr", "TargetConnectionErrorCount", "Sum", false),
        AVG("avg", "avg", "TargetResponseTime", "Average", true),
        P99("p99", "p99", "TargetResponseTime", "p99", true),
        P999("p999", "p99.9", "TargetResponseTime", "p99.9", true),
        MAX("max", "max", "TargetResponseTime", "Maximum", true),
        NEW_CONN("newconn", "newConn", "NewConnectionCount", "Sum", false);

        private final String id;
        private final String header;
        private final String metricName;
        private final String statistic;
        private final boolean seconds;

        Column(String id, String header, String metricName, String statistic, boolean seconds) {
            this.id = id;
            this.header = header;
            this.metricName = metricName;
            this.statistic = statistic;
            this.seconds = seconds;
        }
    }

    private final ElasticLoadBalancingV2Client elb;
    private final CloudWatchClient cloudWatch;

    public AlbMetrics(ElasticLoadBalancingV2Client elb, CloudWatchClient cloudWatch) {
        this.elb = elb;
        this.cloudWatch = cloudWatch;
    }

    /** The CloudWatch dimension of the first ALB named {@code ALB_PREFIX*}: its ARN after {@code loadbalancer/}. */
    public String dimension() {
        String marker = null;
        do {
            DescribeLoadBalancersResponse response = elb.describeLoadBalancers(
                    DescribeLoadBalancersRequest.builder().marker(marker).build());
            for (LoadBalancer loadBalancer : response.loadBalancers()) {
                String name = loadBalancer.loadBalancerName();
                if (name != null && name.startsWith(PreflightStep.ALB_PREFIX)) {
                    String arn = loadBalancer.loadBalancerArn();
                    int markerIndex = arn.indexOf(ARN_MARKER);
                    return markerIndex < 0 ? arn : arn.substring(markerIndex + ARN_MARKER.length());
                }
            }
            marker = response.nextMarker();
        } while (marker != null && !marker.isEmpty());
        throw new StepFailure("no ALB named " + PreflightStep.ALB_PREFIX + "* exists. Is the cluster up?");
    }

    /** The per-minute table over exactly {@code window}, with its title line and a {@code total} row. */
    public String table(String dimension, TimeWindow window) {
        Map<String, Map<Instant, Double>> series = fetch(dimension, window);
        SortedSet<Instant> minutes = new TreeSet<>();
        for (Map<Instant, Double> points : series.values()) {
            minutes.addAll(points.keySet());
        }

        List<List<String>> rows = new ArrayList<>();
        List<String> header = new ArrayList<>();
        header.add("UTC");
        for (Column column : Column.values()) {
            header.add(column.header);
        }
        rows.add(header);
        for (Instant minute : minutes) {
            List<String> row = new ArrayList<>();
            row.add(MINUTE.format(minute));
            for (Column column : Column.values()) {
                row.add(cell(series.get(column.id).get(minute), column.seconds));
            }
            rows.add(row);
        }
        rows.add(totalRow(series));

        return "ALB " + dimension + ", " + TimeWindow.format(window.start()) + " → " + TimeWindow.format(window.end())
                + " (UTC, per minute; response times in ms)\n" + aligned(rows);
    }

    /** Every series by id, each point by timestamp, merged over all pages. Ids CloudWatch omits stay empty. */
    private Map<String, Map<Instant, Double>> fetch(String dimension, TimeWindow window) {
        List<MetricDataQuery> queries = new ArrayList<>();
        Map<String, Map<Instant, Double>> series = new HashMap<>();
        for (Column column : Column.values()) {
            queries.add(query(column, dimension));
            series.put(column.id, new TreeMap<>());
        }
        String nextToken = null;
        do {
            GetMetricDataResponse response = cloudWatch.getMetricData(GetMetricDataRequest.builder()
                    .startTime(window.start())
                    .endTime(window.end())
                    .metricDataQueries(queries)
                    .nextToken(nextToken)
                    .build());
            for (MetricDataResult result : response.metricDataResults()) {
                Map<Instant, Double> points = series.computeIfAbsent(result.id(), id -> new TreeMap<>());
                List<Instant> timestamps = result.timestamps();
                List<Double> values = result.values();
                for (int index = 0; index < Math.min(timestamps.size(), values.size()); index++) {
                    points.put(timestamps.get(index), values.get(index));
                }
            }
            nextToken = response.nextToken();
        } while (nextToken != null && !nextToken.isEmpty());
        return series;
    }

    private static MetricDataQuery query(Column column, String dimension) {
        return MetricDataQuery.builder()
                .id(column.id)
                .metricStat(MetricStat.builder()
                        .metric(Metric.builder()
                                .namespace(NAMESPACE)
                                .metricName(column.metricName)
                                .dimensions(Dimension.builder().name("LoadBalancer").value(dimension).build())
                                .build())
                        .period(PERIOD_SECONDS)
                        .stat(column.statistic)
                        .build())
                .build();
    }

    /** Sums for the counts, {@code .} for avg and the percentiles, the window's largest max. */
    private static List<String> totalRow(Map<String, Map<Instant, Double>> series) {
        List<String> row = new ArrayList<>();
        row.add("total");
        for (Column column : Column.values()) {
            Map<Instant, Double> points = series.get(column.id);
            if (column == Column.MAX) {
                Double largest = null;
                for (Double value : points.values()) {
                    if (largest == null || value > largest) {
                        largest = value;
                    }
                }
                row.add(cell(largest, true));
            } else if (column.seconds) {
                row.add(NOT_SUMMED);
            } else {
                BigDecimal sum = BigDecimal.ZERO;
                for (Double value : points.values()) {
                    sum = sum.add(BigDecimal.valueOf(value));
                }
                row.add(sum.setScale(0, RoundingMode.HALF_UP).toPlainString());
            }
        }
        return row;
    }

    /** A count rounded half up, or seconds as milliseconds rounded half up; {@code -} when missing. */
    private static String cell(Double value, boolean seconds) {
        if (value == null) {
            return MISSING;
        }
        BigDecimal amount = BigDecimal.valueOf(value);
        if (seconds) {
            amount = amount.multiply(MILLIS_PER_SECOND);
        }
        return amount.setScale(0, RoundingMode.HALF_UP).toPlainString();
    }

    /** Left-aligned columns, each as wide as its widest cell, two spaces apart, no trailing spaces. */
    private static String aligned(List<List<String>> rows) {
        int[] widths = new int[rows.getFirst().size()];
        for (List<String> row : rows) {
            for (int index = 0; index < row.size(); index++) {
                widths[index] = Math.max(widths[index], row.get(index).length());
            }
        }
        StringBuilder text = new StringBuilder();
        for (List<String> row : rows) {
            StringBuilder line = new StringBuilder();
            for (int index = 0; index < row.size(); index++) {
                if (index > 0) {
                    line.append("  ");
                }
                line.append(row.get(index));
                line.append(" ".repeat(widths[index] - row.get(index).length()));
            }
            text.append(line.toString().stripTrailing()).append('\n');
        }
        return text.toString();
    }
}

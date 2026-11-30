package com.ming.workflows.loadrun;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.ming.workflows.common.StepFailure;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import software.amazon.awssdk.services.cloudwatch.CloudWatchClient;
import software.amazon.awssdk.services.cloudwatch.model.Dimension;
import software.amazon.awssdk.services.cloudwatch.model.GetMetricDataRequest;
import software.amazon.awssdk.services.cloudwatch.model.GetMetricDataResponse;
import software.amazon.awssdk.services.cloudwatch.model.MetricDataQuery;
import software.amazon.awssdk.services.cloudwatch.model.MetricDataResult;
import software.amazon.awssdk.services.elasticloadbalancingv2.ElasticLoadBalancingV2Client;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.DescribeLoadBalancersRequest;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.DescribeLoadBalancersResponse;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.LoadBalancer;

class AlbMetricsTest {

    private static final String DIMENSION = "app/k8s-edge-shared-x/abc";
    private static final Instant MINUTE_ONE = Instant.parse("2026-11-23T22:50:00Z");
    private static final Instant MINUTE_TWO = Instant.parse("2026-11-23T22:51:00Z");
    private static final TimeWindow WINDOW = new TimeWindow(MINUTE_ONE, Instant.parse("2026-11-23T22:52:00Z"));
    private static final String TITLE =
            "ALB app/k8s-edge-shared-x/abc, 2026-11-23T22:50:00Z → 2026-11-23T22:52:00Z"
                    + " (UTC, per minute; response times in ms)\n";

    private final ElasticLoadBalancingV2Client elb = mock(ElasticLoadBalancingV2Client.class);
    private final CloudWatchClient cloudWatch = mock(CloudWatchClient.class);
    private final AlbMetrics metrics = new AlbMetrics(elb, cloudWatch);

    private static MetricDataResult series(String id, Map<Instant, Double> points) {
        return MetricDataResult.builder().id(id)
                .timestamps(new ArrayList<>(points.keySet()))
                .values(new ArrayList<>(points.values()))
                .build();
    }

    private static Map<Instant, Double> twoMinutes(double first, double second) {
        Map<Instant, Double> points = new LinkedHashMap<>();
        // CloudWatch returns newest first by default.
        points.put(MINUTE_TWO, second);
        points.put(MINUTE_ONE, first);
        return points;
    }

    private static List<MetricDataResult> everySeriesFilled() {
        return List.of(
                series("req", twoMinutes(29871.0, 30012.0)),
                series("tgt2xx", twoMinutes(29870.0, 30012.0)),
                series("elb5xx", twoMinutes(0.0, 0.0)),
                series("tgt5xx", twoMinutes(1.0, 0.0)),
                series("connerr", twoMinutes(0.0, 0.0)),
                series("avg", twoMinutes(0.0042, 0.0045)),
                series("p99", twoMinutes(0.0301, 0.0287)),
                series("p999", twoMinutes(0.1204, 0.0956)),
                series("max", twoMinutes(0.3519, 1.3694)),
                series("newconn", twoMinutes(12.0, 3.0)));
    }

    private void respond(List<MetricDataResult> results) {
        when(cloudWatch.getMetricData(any(GetMetricDataRequest.class))).thenReturn(
                GetMetricDataResponse.builder().metricDataResults(results).build());
    }

    private static String cell(String table, String minute, int column) {
        for (String line : table.split("\n")) {
            if (line.startsWith(minute)) {
                return line.trim().split(" +")[column];
            }
        }
        throw new AssertionError("no row " + minute + " in\n" + table);
    }

    @Test
    void dimensionIsTheArnTail() {
        when(elb.describeLoadBalancers(any(DescribeLoadBalancersRequest.class))).thenReturn(
                DescribeLoadBalancersResponse.builder().loadBalancers(
                        LoadBalancer.builder().loadBalancerName("other")
                                .loadBalancerArn("arn:aws:elasticloadbalancing:eu-central-1:1:loadbalancer/app/other/1")
                                .build(),
                        LoadBalancer.builder().loadBalancerName("k8s-edge-shared-x")
                                .loadBalancerArn(
                                        "arn:aws:elasticloadbalancing:eu-central-1:1:loadbalancer/app/k8s-edge-shared-x/abc")
                                .build())
                        .build());

        assertEquals(DIMENSION, metrics.dimension());
    }

    @Test
    void failsWithoutAlb() {
        when(elb.describeLoadBalancers(any(DescribeLoadBalancersRequest.class))).thenReturn(
                DescribeLoadBalancersResponse.builder().loadBalancers(
                        LoadBalancer.builder().loadBalancerName("other").build()).build());

        StepFailure failure = assertThrows(StepFailure.class, metrics::dimension);

        assertTrue(failure.getMessage().contains("no ALB named k8s-edge-shared"), failure.getMessage());
    }

    @Test
    void buildsTheTable() {
        respond(everySeriesFilled());

        String expected = TITLE
                + "UTC    req    2xx    elb5xx  tgt5xx  connErr  avg  p99  p99.9  max   newConn\n"
                + "22:50  29871  29870  0       1       0        4    30   120    352   12\n"
                + "22:51  30012  30012  0       0       0        5    29   96     1369  3\n"
                + "total  59883  59882  0       1       0        .    .    .      1369  15\n";
        assertEquals(expected, metrics.table(DIMENSION, WINDOW));
    }

    @Test
    void writesMissingMinuteAsDash() {
        List<MetricDataResult> results = new ArrayList<>(everySeriesFilled());
        results.set(6, series("p99", Map.of(MINUTE_ONE, 0.0301)));
        respond(results);

        String table = metrics.table(DIMENSION, WINDOW);

        assertEquals("-", cell(table, "22:51", 7));
        assertEquals("30", cell(table, "22:50", 7));
        assertEquals("5", cell(table, "22:51", 6));
        assertEquals("96", cell(table, "22:51", 8));
    }

    @Test
    void convertsSecondsToMilliseconds() {
        List<MetricDataResult> results = new ArrayList<>(everySeriesFilled());
        results.set(5, series("avg", twoMinutes(0.0125, 0.0045)));
        respond(results);

        String table = metrics.table(DIMENSION, WINDOW);

        assertEquals("13", cell(table, "22:50", 6));
        assertEquals("1369", cell(table, "22:51", 9));
    }

    @Test
    void requestsAllTenQueries() {
        respond(everySeriesFilled());
        TimeWindow padded = new TimeWindow(Instant.parse("2026-11-23T22:50:10Z"),
                Instant.parse("2026-11-23T23:09:05Z")).padded();

        metrics.table(DIMENSION, padded);

        ArgumentCaptor<GetMetricDataRequest> captor = ArgumentCaptor.forClass(GetMetricDataRequest.class);
        verify(cloudWatch).getMetricData(captor.capture());
        GetMetricDataRequest request = captor.getValue();
        assertEquals(Instant.parse("2026-11-23T22:50:00Z"), request.startTime());
        assertEquals(Instant.parse("2026-11-23T23:10:00Z"), request.endTime());
        List<String> described = new ArrayList<>();
        for (MetricDataQuery query : request.metricDataQueries()) {
            assertEquals(60, query.metricStat().period());
            assertEquals("AWS/ApplicationELB", query.metricStat().metric().namespace());
            assertEquals(List.of(Dimension.builder().name("LoadBalancer").value(DIMENSION).build()),
                    query.metricStat().metric().dimensions());
            described.add(query.id() + " " + query.metricStat().metric().metricName() + " "
                    + query.metricStat().stat());
        }
        assertEquals(List.of(
                "req RequestCount Sum",
                "tgt2xx HTTPCode_Target_2XX_Count Sum",
                "elb5xx HTTPCode_ELB_5XX_Count Sum",
                "tgt5xx HTTPCode_Target_5XX_Count Sum",
                "connerr TargetConnectionErrorCount Sum",
                "avg TargetResponseTime Average",
                "p99 TargetResponseTime p99",
                "p999 TargetResponseTime p99.9",
                "max TargetResponseTime Maximum",
                "newconn NewConnectionCount Sum"), described);
    }

    @Test
    void followsNextToken() {
        List<MetricDataResult> firstPage = new ArrayList<>();
        List<MetricDataResult> secondPage = new ArrayList<>();
        for (MetricDataResult result : everySeriesFilled()) {
            firstPage.add(series(result.id(), Map.of(MINUTE_TWO, result.values().get(0))));
            secondPage.add(series(result.id(), Map.of(MINUTE_ONE, result.values().get(1))));
        }
        when(cloudWatch.getMetricData(any(GetMetricDataRequest.class))).thenReturn(
                GetMetricDataResponse.builder().metricDataResults(firstPage).nextToken("page-2").build(),
                GetMetricDataResponse.builder().metricDataResults(secondPage).build());
        String expected = new AlbMetrics(elb, mockedWith(everySeriesFilled())).table(DIMENSION, WINDOW);

        String table = metrics.table(DIMENSION, WINDOW);

        assertEquals(expected, table);
        ArgumentCaptor<GetMetricDataRequest> captor = ArgumentCaptor.forClass(GetMetricDataRequest.class);
        verify(cloudWatch, times(2)).getMetricData(captor.capture());
        assertEquals(null, captor.getAllValues().get(0).nextToken());
        assertEquals("page-2", captor.getAllValues().get(1).nextToken());
    }

    private static CloudWatchClient mockedWith(List<MetricDataResult> results) {
        CloudWatchClient client = mock(CloudWatchClient.class);
        when(client.getMetricData(any(GetMetricDataRequest.class))).thenReturn(
                GetMetricDataResponse.builder().metricDataResults(results).build());
        return client;
    }
}

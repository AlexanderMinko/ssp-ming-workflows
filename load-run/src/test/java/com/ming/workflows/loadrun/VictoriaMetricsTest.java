package com.ming.workflows.loadrun;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class VictoriaMetricsTest {

    private static final TimeWindow WINDOW = new TimeWindow(Instant.parse("2026-11-30T10:00:00Z"),
            Instant.parse("2026-11-30T10:04:00Z"));
    private static final String QUERY = "sum by (status) (increase(http_server_requests_seconds_count[1m]))";

    private final FakeVictoriaMetrics server;

    VictoriaMetricsTest() throws IOException {
        server = new FakeVictoriaMetrics();
    }

    @AfterEach
    void stop() {
        server.close();
    }

    @Test
    void rangeSendsWindowAndStep() {
        server.respond(QUERY,
                "{\"data\":{\"result\":[{\"metric\":{\"status\":\"200\"},\"values\":[[1796032800,\"1\"]]}]}}");

        JsonNode result = server.client(WINDOW).range(QUERY);

        FakeVictoriaMetrics.Request request = server.requests().getLast();
        assertEquals("/api/v1/query_range", request.path());
        assertEquals(Map.of("query", QUERY, "start", "1796032800", "end", "1796033040", "step", "60"),
                request.parameters());
        assertEquals("200", result.path("data").path("result").get(0).path("metric").path("status").asText());
    }

    @Test
    void atEndAsksAtTheWindowEnd() {
        server.client(WINDOW).atEnd(QUERY);

        FakeVictoriaMetrics.Request request = server.requests().getLast();
        assertEquals("/api/v1/query", request.path());
        assertEquals(Map.of("query", QUERY, "time", "1796033040"), request.parameters());
    }

    @Test
    void failedQueryReturnsEmptyAndIsRecorded() {
        server.fail(QUERY, 422);
        VictoriaMetrics metrics = server.client(WINDOW);

        JsonNode result = metrics.range(QUERY);

        assertTrue(result.path("data").path("result").isArray());
        assertTrue(result.path("data").path("result").isEmpty());
        assertEquals(List.of(QUERY), metrics.failedQueries());
    }

    @Test
    void reachableAsksForOne() {
        assertTrue(server.client(WINDOW).reachable());
        assertEquals(Map.of("query", "1"), server.requests().getLast().parameters());
    }

    @Test
    void unreachableIsFalse() throws IOException {
        int port;
        try (ServerSocket socket = new ServerSocket()) {
            socket.bind(new InetSocketAddress("127.0.0.1", 0));
            port = socket.getLocalPort();
        }
        VictoriaMetrics metrics = new VictoriaMetrics(URI.create("http://127.0.0.1:" + port),
                HttpClient.newHttpClient(), WINDOW);

        assertFalse(metrics.reachable());
        assertTrue(metrics.atEnd(QUERY).path("data").path("result").isEmpty());
        assertEquals(List.of(QUERY), metrics.failedQueries());
    }

    @Test
    void keepsTheBaseUrlAsGiven() {
        assertEquals(server.url(), server.client(WINDOW).baseUrl());
    }
}

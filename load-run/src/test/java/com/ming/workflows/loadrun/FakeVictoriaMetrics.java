package com.ming.workflows.loadrun;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * A local VictoriaMetrics stand-in: answers {@code /api/v1/query} and {@code /api/v1/query_range} with the canned body
 * of the request's {@code query} parameter, or an empty result. Records every request's path and decoded parameters.
 */
final class FakeVictoriaMetrics implements AutoCloseable {

    static final String EMPTY = "{\"status\":\"success\",\"data\":{\"resultType\":\"matrix\",\"result\":[]}}";

    /** One request as the server saw it. */
    record Request(String path, Map<String, String> parameters) {
    }

    private final HttpServer server;
    private final Map<String, String> bodies = new ConcurrentHashMap<>();
    private final Map<String, Integer> statuses = new ConcurrentHashMap<>();
    private final List<Request> requests = Collections.synchronizedList(new ArrayList<>());

    FakeVictoriaMetrics() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::answer);
        server.start();
    }

    URI url() {
        return URI.create("http://127.0.0.1:" + server.getAddress().getPort());
    }

    /** A {@link VictoriaMetrics} for this server over {@code window}. */
    VictoriaMetrics client(TimeWindow window) {
        return new VictoriaMetrics(url(), HttpClient.newHttpClient(), window);
    }

    /** Answers {@code query} with {@code body} (HTTP 200). */
    void respond(String query, String body) {
        bodies.put(query, body);
    }

    /** Answers {@code query} with an empty body and {@code status}. */
    void fail(String query, int status) {
        statuses.put(query, status);
    }

    /** Every request so far, in order. */
    List<Request> requests() {
        return List.copyOf(requests);
    }

    private void answer(HttpExchange exchange) throws IOException {
        Map<String, String> parameters = parameters(exchange.getRequestURI().getRawQuery());
        requests.add(new Request(exchange.getRequestURI().getPath(), parameters));
        String query = parameters.getOrDefault("query", "");
        int status = statuses.getOrDefault(query, 200);
        byte[] body = status == 200
                ? bodies.getOrDefault(query, EMPTY).getBytes(StandardCharsets.UTF_8)
                : "{\"status\":\"error\"}".getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, body.length);
        try (OutputStream stream = exchange.getResponseBody()) {
            stream.write(body);
        }
    }

    private static Map<String, String> parameters(String rawQuery) {
        Map<String, String> parameters = new LinkedHashMap<>();
        if (rawQuery == null) {
            return parameters;
        }
        for (String pair : rawQuery.split("&")) {
            int separator = pair.indexOf('=');
            String name = separator < 0 ? pair : pair.substring(0, separator);
            String value = separator < 0 ? "" : pair.substring(separator + 1);
            parameters.put(URLDecoder.decode(name, StandardCharsets.UTF_8),
                    URLDecoder.decode(value, StandardCharsets.UTF_8));
        }
        return parameters;
    }

    @Override
    public void close() {
        server.stop(0);
    }
}

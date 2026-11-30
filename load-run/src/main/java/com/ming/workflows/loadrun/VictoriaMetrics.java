package com.ming.workflows.loadrun;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * VictoriaMetrics' HTTP API over one time window, as {@code collect.sh} calls it with curl. A failed query (timeout,
 * HTTP error such as 422 for a bad expression, a body that isn't JSON) doesn't stop the caller: it returns the empty
 * result {@code {"data":{"result":[]}}} and is remembered for {@code summary.md}.
 */
public final class VictoriaMetrics {

    /** Builds the client for a window; tests point it at a local server. */
    @FunctionalInterface
    public interface Factory {

        VictoriaMetrics create(TimeWindow window);
    }

    private static final String EMPTY_RESULT = "{\"data\":{\"result\":[]}}";
    private static final Duration REACHABLE_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration QUERY_TIMEOUT = Duration.ofSeconds(30);
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);
    private static final String STEP_SECONDS = "60";
    private static final ObjectMapper JSON = new ObjectMapper();

    private final URI baseUrl;
    private final HttpClient http;
    private final TimeWindow window;
    private final List<String> failedQueries = new ArrayList<>();

    public VictoriaMetrics(URI baseUrl, HttpClient http, TimeWindow window) {
        this.baseUrl = baseUrl;
        this.http = http;
        this.window = window;
    }

    /** The production factory: one JDK HTTP client with a short connect timeout. */
    public static Factory factory(URI baseUrl) {
        HttpClient http = HttpClient.newBuilder().connectTimeout(CONNECT_TIMEOUT).build();
        return window -> new VictoriaMetrics(baseUrl, http, window);
    }

    public URI baseUrl() {
        return baseUrl;
    }

    /** {@code query=1} answers with a 2xx within 10 s. */
    public boolean reachable() {
        Map<String, String> parameters = new LinkedHashMap<>();
        parameters.put("query", "1");
        try {
            return get("/api/v1/query", parameters, REACHABLE_TIMEOUT) != null;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** A range query over the window, one point per 60 s. */
    public JsonNode range(String query) {
        Map<String, String> parameters = new LinkedHashMap<>();
        parameters.put("query", query);
        parameters.put("start", Long.toString(window.start().getEpochSecond()));
        parameters.put("end", Long.toString(window.end().getEpochSecond()));
        parameters.put("step", STEP_SECONDS);
        return query("/api/v1/query_range", parameters);
    }

    /** An instant query evaluated at the end of the window. */
    public JsonNode atEnd(String query) {
        Map<String, String> parameters = new LinkedHashMap<>();
        parameters.put("query", query);
        parameters.put("time", Long.toString(window.end().getEpochSecond()));
        return query("/api/v1/query", parameters);
    }

    /** The queries that failed so far, in the order they ran. */
    public List<String> failedQueries() {
        return List.copyOf(failedQueries);
    }

    private JsonNode query(String path, Map<String, String> parameters) {
        String body;
        try {
            body = get(path, parameters, QUERY_TIMEOUT);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            body = null;
        }
        if (body != null) {
            try {
                return JSON.readTree(body);
            } catch (IOException notJson) {
                // treated like a failed curl: empty result, query listed
            }
        }
        failedQueries.add(parameters.get("query"));
        return emptyResult();
    }

    /** The body of a 2xx answer, or {@code null} for any other status or an I/O failure (curl -sf). */
    private String get(String path, Map<String, String> parameters, Duration timeout) throws InterruptedException {
        StringBuilder url = new StringBuilder(baseUrl.toString()).append(path);
        char separator = '?';
        for (Map.Entry<String, String> parameter : parameters.entrySet()) {
            url.append(separator).append(parameter.getKey()).append('=')
                    .append(URLEncoder.encode(parameter.getValue(), StandardCharsets.UTF_8));
            separator = '&';
        }
        HttpRequest request = HttpRequest.newBuilder(URI.create(url.toString())).timeout(timeout).GET().build();
        try {
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() / 100 != 2) {
                return null;
            }
            return response.body();
        } catch (IOException failure) {
            return null;
        }
    }

    private static JsonNode emptyResult() {
        try {
            return JSON.readTree(EMPTY_RESULT);
        } catch (IOException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}

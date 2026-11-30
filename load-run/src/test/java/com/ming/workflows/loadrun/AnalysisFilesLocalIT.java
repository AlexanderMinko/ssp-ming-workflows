package com.ming.workflows.loadrun;

import java.net.URI;
import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

/**
 * Writes the seven files from a real VictoriaMetrics, for a {@code diff -r} against {@code collect.sh}'s output for
 * the same window. Runs only with the {@code local-vm} profile, which {@code -Dlocal.vm.url} activates:
 * <pre>
 * ./mvnw -q verify -Dlocal.vm.url=http://localhost:8428 \
 *     -Dlocal.window.start=2026-11-30T10:00:00Z -Dlocal.window.end=2026-11-30T10:10:00Z
 * </pre>
 * Output: {@code load-run/target/local-collect/}. Run folder and profile stay empty, as {@code collect.sh} without
 * {@code RUN_FOLDER} and {@code PROFILE_FILE}.
 */
@EnabledIfSystemProperty(named = "local.vm.url", matches = ".+")
class AnalysisFilesLocalIT {

    @Test
    void writesTheSevenFiles() throws Exception {
        String vmUrl = System.getProperty("local.vm.url");
        TimeWindow given = new TimeWindow(TimeWindow.parseUtc(System.getProperty("local.window.start")),
                TimeWindow.parseUtc(System.getProperty("local.window.end")));
        TimeWindow queried = given.padded();
        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        VictoriaMetrics metrics = new VictoriaMetrics(URI.create(vmUrl), http, queried);
        if (!metrics.reachable()) {
            throw new AssertionError("VictoriaMetrics at " + vmUrl + " unreachable");
        }
        Path directory = Path.of("target", "local-collect");
        Files.createDirectories(directory);
        new AnalysisFiles(metrics, given, queried, vmUrl, "", "").writeTo(directory);
    }
}

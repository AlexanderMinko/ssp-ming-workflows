package com.ming.workflows.loadrun;

import com.ming.workflows.common.StateStore;
import com.ming.workflows.common.Step;
import com.ming.workflows.common.StepFailure;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;

/**
 * Exit handler, second: the ALB's and the cluster's view of the run's window into the reports bucket, next to the
 * Gatling report. A part that fails doesn't stop the others: everything that exists is uploaded, then the step fails.
 */
public final class CollectStep implements Step {

    /** VictoriaMetrics' base URL, set in workflow.yaml. */
    private static final String VM_URL = "VM_URL";

    /** Argo's {@code {{workflow.status}}}: only printed, so the log says why the exit handler ran. */
    private static final String WORKFLOW_STATUS = "WORKFLOW_STATUS";

    private final LoadRunContext context;
    private final VictoriaMetrics.Factory metricsFactory;
    private final AlbMetrics albMetrics;

    public CollectStep(LoadRunContext context, VictoriaMetrics.Factory metricsFactory, AlbMetrics albMetrics) {
        this.context = context;
        this.metricsFactory = metricsFactory;
        this.albMetrics = albMetrics;
    }

    /** The real wiring: VictoriaMetrics at {@code VM_URL}, the ALB through the context's clients. */
    public static CollectStep create(LoadRunContext context) {
        return new CollectStep(context, VictoriaMetrics.factory(URI.create(context.environment().required(VM_URL))),
                new AlbMetrics(context.clients().elb(), context.clients().cloudWatch()));
    }

    @Override
    public void run() throws IOException {
        String workflowStatus = context.environment().optional(WORKFLOW_STATUS);
        RunState run = RunState.read(context.state());
        if (!run.started()) {
            context.console().say("the run never started (workflow status " + workflowStatus
                    + "); nothing to collect");
            return;
        }
        String startUtc = run.startUtc();
        // Stopped mid-run: the window ends now.
        String endUtc = run.ended() ? run.endUtc() : TimeWindow.format(context.clock().instant());
        String runFolder = run.runFolder();
        TimeWindow given = new TimeWindow(TimeWindow.parseUtc(startUtc), TimeWindow.parseUtc(endUtc));
        TimeWindow queried = given.padded();
        String bucket = context.reports().name();

        List<String> failedParts = new ArrayList<>();
        Path directory = Files.createTempDirectory("load-run-analysis");
        try {
            String profileText = runFolder.isEmpty() ? "" : profile(bucket, runFolder);
            writeAlb(directory, queried, failedParts);
            writeVictoriaMetrics(directory, given, queried, runFolder, profileText, failedParts);

            String folder = runFolder.isEmpty() ? "no-report-" + context.workflowName() : runFolder;
            String analysisPrefix = ReportsBucket.analysisPrefix(folder);
            upload(directory, bucket, analysisPrefix);
            context.console().say("analysis: s3://" + bucket + "/" + analysisPrefix + " (window " + startUtc
                    + " → " + endUtc + ", workflow status " + workflowStatus + ")");
        } finally {
            delete(directory);
        }
        if (!failedParts.isEmpty()) {
            throw new StepFailure("the analysis is incomplete: " + String.join(" and ", failedParts)
                    + " failed (see the messages above); uploaded what exists");
        }
    }

    /**
     * {@code reports/<runFolder>/profile.txt}, or "" when it is missing or unreadable (the bash ignored both). Missing
     * includes the 403 that S3 answers under the workflow's role ({@link StateStore#readIfPresent}), without an ERROR.
     */
    private String profile(String bucket, String runFolder) {
        String key = ReportsBucket.profileKey(runFolder);
        try {
            return StateStore.readIfPresent(context.clients().s3(), bucket, key).orElse("");
        } catch (SdkException failure) {
            context.console().error("could not read s3://" + bucket + "/" + key + ": " + failure.getMessage());
            return "";
        }
    }

    private void writeAlb(Path directory, TimeWindow queried, List<String> failedParts) throws IOException {
        String text;
        try {
            text = albMetrics.table(albMetrics.dimension(), queried);
        } catch (RuntimeException failure) {
            String message = failure.getMessage() == null ? failure.toString() : failure.getMessage();
            text = "ALB metrics failed: " + message + "\n";
            context.console().error("ALB metrics failed: " + message + " (also in alb.txt)");
            failedParts.add("ALB metrics");
        }
        Files.writeString(directory.resolve("alb.txt"), text, StandardCharsets.UTF_8);
    }

    private void writeVictoriaMetrics(Path directory, TimeWindow given, TimeWindow queried, String runFolder,
                                      String profileText, List<String> failedParts) {
        VictoriaMetrics metrics = metricsFactory.create(queried);
        String vmUrl = metrics.baseUrl().toString();
        if (!metrics.reachable()) {
            context.console().error("VictoriaMetrics at " + vmUrl + " unreachable");
            failedParts.add("VictoriaMetrics");
            return;
        }
        try {
            new AnalysisFiles(metrics, given, queried, vmUrl, runFolder, profileText).writeTo(directory);
        } catch (IOException failure) {
            context.console().error("writing the VictoriaMetrics files failed: " + failure.getMessage());
            failedParts.add("VictoriaMetrics");
        }
        for (String query : metrics.failedQueries()) {
            context.console().error("query failed: " + query);
        }
    }

    /** Every file of the directory, by name, as {@code aws s3 cp --recursive} would. */
    private void upload(Path directory, String bucket, String keyPrefix) throws IOException {
        List<Path> files;
        try (Stream<Path> listing = Files.list(directory)) {
            files = listing.sorted().toList();
        }
        for (Path file : files) {
            String name = file.getFileName().toString();
            String contentType = name.endsWith(".csv") ? "text/csv" : "text/plain";
            context.clients().s3().putObject(
                    PutObjectRequest.builder().bucket(bucket).key(keyPrefix + name).contentType(contentType).build(),
                    RequestBody.fromFile(file));
        }
    }

    private static void delete(Path directory) throws IOException {
        try (Stream<Path> tree = Files.walk(directory)) {
            for (Path path : tree.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            }
        }
    }
}

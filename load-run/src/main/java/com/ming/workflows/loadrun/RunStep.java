package com.ming.workflows.loadrun;

import com.ming.workflows.common.SsmCommands.CommandResult;
import com.ming.workflows.common.StateStore;
import com.ming.workflows.common.Step;
import com.ming.workflows.common.StepFailure;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Run: {@code scripts/remote-run.sh} on the instance through SSM, as ec2-user, in the workflow's own clone. Writes
 * {@code startUtc}, {@code commandId}, {@code endUtc} and {@code runFolder} to the state file as each is known.
 */
public final class RunStep implements Step {

    private static final Duration POLL = Duration.ofSeconds(30);
    private static final int OUTPUT_LINES_SHOWN = 20;
    private static final String FOLDER_MARKER = "REMOTE_RUN_FOLDER=";
    private static final String EXIT_MARKER = "REMOTE_RUN_EXIT=";
    private static final String REMOTE_RUN_SUCCESS = "0";

    private final LoadRunContext context;

    public RunStep(LoadRunContext context) {
        this.context = context;
    }

    @Override
    public void run() {
        LoadRunForm form = LoadRunForm.from(context.environment());  // cheap, and these values reach a shell
        String workflowName = context.workflowName();
        StateStore state = context.state();
        RunState preflight = RunState.read(state);
        String instanceId = preflight.instanceId();
        String baseUrl = preflight.baseUrl();
        if (instanceId.isEmpty() || !LoadRunForm.URL_PATTERN.matcher(baseUrl).matches()) {
            throw new StepFailure("preflight left no instance id or base URL in the state file");
        }

        // Every value in the script passed LoadRunForm.from or comes from the state file and was checked above.
        String remoteScript = RemoteScripts.run(form, baseUrl, workflowName);

        // Argo's Retry reuses the workflow name, so the state file too: forget the last attempt's end.
        state.drop(RunState.COMMAND_ID, RunState.END_UTC, RunState.RUN_FOLDER);
        state.put(RunState.START_UTC, TimeWindow.format(context.clock().instant()));
        String commandId = context.commands().send(instanceId, remoteScript,
                RemoteScripts.executionTimeoutSeconds(form), "load-run " + workflowName);
        state.put(RunState.COMMAND_ID, commandId);
        context.console().say("started SSM command " + commandId + " on " + instanceId
                + "; the full log is ~ec2-user/load-run/logs/" + workflowName + ".log there");

        CommandResult result = context.commands().waitFor(commandId, instanceId, POLL);
        String endUtc = TimeWindow.format(context.clock().instant());

        List<String> lines = result.output().isEmpty() ? List.of() : List.of(result.output().split("\n"));
        String runFolder = lastMarkerValue(lines, FOLDER_MARKER);
        String runExit = lastMarkerValue(lines, EXIT_MARKER);
        Map<String, String> ended = new LinkedHashMap<>();
        ended.put(RunState.END_UTC, endUtc);
        ended.put(RunState.RUN_FOLDER, runFolder);
        state.putAll(ended);
        context.console().say("SSM status " + result.status() + ", remote-run.sh exit "
                + (runExit.isEmpty() ? "unknown" : runExit) + ", report folder '" + runFolder + "'");
        for (String line : lines.subList(Math.max(0, lines.size() - OUTPUT_LINES_SHOWN), lines.size())) {
            context.console().say(line);
        }

        if (!result.succeeded() || !REMOTE_RUN_SUCCESS.equals(runExit)) {
            throw new StepFailure("the run did not succeed; the exit handler still collects its window");
        }
    }

    /** {@code sed -n 's/^MARKER//p' | tail -n 1}: the value on the last line starting with the marker, or "". */
    private static String lastMarkerValue(List<String> lines, String marker) {
        String value = "";
        for (String line : lines) {
            if (line.startsWith(marker)) {
                value = line.substring(marker.length());
            }
        }
        return value;
    }
}

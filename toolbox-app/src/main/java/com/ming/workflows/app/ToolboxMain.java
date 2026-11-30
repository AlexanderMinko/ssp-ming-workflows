package com.ming.workflows.app;

import com.ming.workflows.common.Console;
import com.ming.workflows.common.Environment;
import com.ming.workflows.common.Step;
import com.ming.workflows.common.StepFailure;
import com.ming.workflows.loadrun.LoadRunSteps;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Entry point of {@code toolbox.jar}: {@code java -jar toolbox.jar <workflow> <step>}.
 * Exit 0 on success, 1 on any failure, 2 on an unknown workflow or step.
 */
public final class ToolboxMain {

    static final int SUCCESS = 0;
    static final int FAILURE = 1;
    static final int USAGE = 2;

    private static final String LOAD_RUN = "load-run";

    private static final String USAGE_LINE = "usage: toolbox <workflow> <step>";

    /** The container's cgroup v2 folder: {@code memory.peak} and {@code memory.max} in bytes. */
    private static final Path CGROUP = Path.of("/sys/fs/cgroup");
    private static final long MEBIBYTE = 1024 * 1024;

    private ToolboxMain() {
    }

    public static void main(String[] arguments) {
        System.exit(run(Arrays.asList(arguments), registry(), System.out, System.err));
    }

    /**
     * Workflow name → step name → step. A new workflow adds one line. Steps read the process environment and print
     * through a console prefixed with their workflow's name.
     */
    static Map<String, Map<String, Supplier<Step>>> registry() {
        Environment environment = new Environment(System.getenv());
        return Map.of(LOAD_RUN, LoadRunSteps.steps(environment, new Console(LOAD_RUN, System.out, System.err)));
    }

    public static int run(List<String> arguments, Map<String, Map<String, Supplier<Step>>> registry,
                          PrintStream out, PrintStream err) {
        return run(arguments, registry, out, err, CGROUP);
    }

    /** As {@link #run(List, Map, PrintStream, PrintStream)}, reading the step's peak memory from {@code cgroup}. */
    static int run(List<String> arguments, Map<String, Map<String, Supplier<Step>>> registry,
                   PrintStream out, PrintStream err, Path cgroup) {
        if (arguments.size() != 2) {
            err.println(USAGE_LINE + " (workflows: " + String.join(", ", registry.keySet()) + ")");
            return USAGE;
        }
        String workflow = arguments.get(0);
        String stepName = arguments.get(1);
        Map<String, Supplier<Step>> steps = registry.get(workflow);
        if (steps == null) {
            err.println(USAGE_LINE + " (unknown workflow '" + workflow + "'; workflows: "
                    + String.join(", ", registry.keySet()) + ")");
            return USAGE;
        }
        Supplier<Step> stepSupplier = steps.get(stepName);
        Console console = new Console(workflow, out, err);
        if (stepSupplier == null) {
            console.error("unknown step '" + stepName + "'; steps: " + String.join(", ", steps.keySet()));
            return USAGE;
        }
        try {
            stepSupplier.get().run();
            return SUCCESS;
        } catch (StepFailure failure) {
            console.error(failure.getMessage());
            return FAILURE;
        } catch (Throwable unexpected) {
            console.error("unexpected " + unexpected.getClass().getName() + ": " + unexpected.getMessage());
            unexpected.printStackTrace(err);
            return FAILURE;
        } finally {
            printPeakMemory(console, cgroup);
        }
    }

    /**
     * {@code memory: peak <N> MiB of <M> MiB} from the container's cgroup v2 files, rounded down. It prints nothing
     * when they are absent or unreadable (a laptop, cgroup v1): the line is a measurement, never a failure.
     */
    private static void printPeakMemory(Console console, Path cgroup) {
        String peak;
        String max;
        try {
            peak = Files.readString(cgroup.resolve("memory.peak")).strip();
            max = Files.readString(cgroup.resolve("memory.max")).strip();
        } catch (IOException absent) {
            return;
        }
        try {
            String limit = max.equals("max") ? ", no limit" : " of " + Long.parseLong(max) / MEBIBYTE + " MiB";
            console.say("memory: peak " + Long.parseLong(peak) / MEBIBYTE + " MiB" + limit);
        } catch (NumberFormatException unreadable) {
            // not a number: print nothing rather than a wrong figure
        }
    }
}

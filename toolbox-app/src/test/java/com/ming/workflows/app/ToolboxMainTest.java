package com.ming.workflows.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ming.workflows.common.Step;
import com.ming.workflows.common.StepFailure;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ToolboxMainTest {

    private final ByteArrayOutputStream outBytes = new ByteArrayOutputStream();
    private final ByteArrayOutputStream errBytes = new ByteArrayOutputStream();

    /** The cgroup folder the runs read; empty unless a test writes {@code memory.peak} and {@code memory.max}. */
    @TempDir
    Path cgroup;

    private static Map<String, Map<String, Supplier<Step>>> registry() {
        Map<String, Supplier<Step>> demoSteps = new LinkedHashMap<>();
        demoSteps.put("ok", () -> () -> { });
        demoSteps.put("fails", () -> () -> {
            throw new StepFailure("boom");
        });
        demoSteps.put("crashes", () -> () -> {
            throw new IllegalStateException("bug");
        });
        demoSteps.put("breaks", () -> () -> {
            throw new NoClassDefFoundError("missing/Thing");
        });
        return Map.of("demo", demoSteps);
    }

    private int run(String... arguments) {
        PrintStream out = new PrintStream(outBytes, true, StandardCharsets.UTF_8);
        PrintStream err = new PrintStream(errBytes, true, StandardCharsets.UTF_8);
        return ToolboxMain.run(List.of(arguments), registry(), out, err, cgroup);
    }

    private String out() {
        return outBytes.toString(StandardCharsets.UTF_8);
    }

    private void cgroupFiles(String peak, String max) throws IOException {
        Files.writeString(cgroup.resolve("memory.peak"), peak);
        Files.writeString(cgroup.resolve("memory.max"), max);
    }

    private String err() {
        return errBytes.toString(StandardCharsets.UTF_8);
    }

    @Test
    void runsTheStepAndExitsZero() {
        assertEquals(0, run("demo", "ok"));
        assertEquals("", err());
    }

    @Test
    void stepFailureExitsOneWithMessage() {
        assertEquals(1, run("demo", "fails"));
        assertTrue(err().contains("demo: ERROR: boom"), err());
    }

    @Test
    void unexpectedExceptionExitsOne() {
        assertEquals(1, run("demo", "crashes"));
        assertTrue(err().contains("IllegalStateException"), err());
        assertTrue(err().contains("bug"), err());
    }

    @Test
    void errorExitsOneWithErrorLine() {
        assertEquals(1, run("demo", "breaks"));
        assertTrue(err().contains("demo: ERROR: unexpected java.lang.NoClassDefFoundError: missing/Thing"), err());
    }

    @Test
    void unknownWorkflowExitsTwo() {
        assertEquals(2, run("nope", "ok"));
        assertTrue(err().contains("usage: toolbox <workflow> <step>"), err());
    }

    @Test
    void unknownStepExitsTwo() {
        assertEquals(2, run("demo", "nope"));
        assertTrue(err().contains("fails"), err());
        assertTrue(err().contains("ok"), err());
        assertTrue(err().contains("crashes"), err());
    }

    @Test
    void wrongArgumentCountExitsTwo() {
        assertEquals(2, run());
        assertEquals(2, run("demo"));
        assertTrue(err().contains("usage: toolbox <workflow> <step>"), err());
    }

    @Test
    void printsPeakMemoryAfterTheStep() throws IOException {
        cgroupFiles("201327615\n", "402653184\n");

        assertEquals(0, run("demo", "ok"));

        assertEquals("demo: memory: peak 192 MiB of 384 MiB\n", out());
    }

    @Test
    void printsPeakMemoryAfterAFailedStep() throws IOException {
        cgroupFiles("104857600\n", "402653184\n");

        assertEquals(1, run("demo", "fails"));

        assertEquals("demo: memory: peak 100 MiB of 384 MiB\n", out());
    }

    @Test
    void printsNoLimitForMax() throws IOException {
        cgroupFiles("104857600\n", "max\n");

        assertEquals(0, run("demo", "ok"));

        assertEquals("demo: memory: peak 100 MiB, no limit\n", out());
    }

    @Test
    void printsNothingWithoutCgroupFiles() {
        assertEquals(0, run("demo", "ok"));

        assertEquals("", out());
    }

    @Test
    void unknownStepPrintsNoMemoryLine() throws IOException {
        cgroupFiles("104857600\n", "402653184\n");

        assertEquals(2, run("demo", "nope"));

        assertEquals("", out());
    }

    @Test
    void realRegistryListsLoadRunSteps() {
        PrintStream out = new PrintStream(outBytes, true, StandardCharsets.UTF_8);
        PrintStream err = new PrintStream(errBytes, true, StandardCharsets.UTF_8);
        assertEquals(2, ToolboxMain.run(List.of("load-run", "nope"), ToolboxMain.registry(), out, err));
        assertTrue(err().contains("load-run: ERROR: unknown step 'nope'; steps: preflight, run, cancel, collect"),
                err());
    }
}

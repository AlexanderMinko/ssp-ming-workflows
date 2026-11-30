package com.ming.workflows.loadrun;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.ming.workflows.common.Console;
import com.ming.workflows.common.Environment;
import com.ming.workflows.common.StepFailure;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.junit.jupiter.api.Test;

class LoadRunContextTest {

    /**
     * Task 7's smoke test runs the image with a bad form, no AWS credentials and no WORKFLOW_NAME: building the real
     * context must make no AWS call and read no variable, so the form error comes first, as in the bash.
     */
    @Test
    void createdContextValidatesTheFormBeforeAnyAwsCall() {
        Environment environment = new Environment(
                Map.of("RPS", "five", "RAMP_SECONDS", "1", "STEADY_SECONDS", "1", "GIT_REF", "main"));
        ByteArrayOutputStream sink = new ByteArrayOutputStream();
        PrintStream stream = new PrintStream(sink, true, StandardCharsets.UTF_8);
        LoadRunContext context = LoadRunContext.create(environment, new Console("load-run", stream, stream));

        StepFailure failure = assertThrows(StepFailure.class, () -> new PreflightStep(context).run());

        assertEquals("RPS 'five' is not a whole number without leading zeros", failure.getMessage());
    }
}

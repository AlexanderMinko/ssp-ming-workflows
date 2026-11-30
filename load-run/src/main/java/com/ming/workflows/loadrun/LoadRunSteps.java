package com.ming.workflows.loadrun;

import com.ming.workflows.common.Console;
import com.ming.workflows.common.Environment;
import com.ming.workflows.common.Step;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Supplier;

/**
 * load-run's entry in the toolbox registry: step name (the second argument in {@code workflow.yaml}) → step.
 */
public final class LoadRunSteps {

    private LoadRunSteps() {
    }

    /**
     * The four steps, in workflow order. Each supplier builds the context and the step only when called, so looking up
     * an unknown step creates no AWS client.
     */
    public static Map<String, Supplier<Step>> steps(Environment environment, Console console) {
        Map<String, Supplier<Step>> steps = new LinkedHashMap<>();
        steps.put("preflight", () -> new PreflightStep(LoadRunContext.create(environment, console)));
        steps.put("run", () -> new RunStep(LoadRunContext.create(environment, console)));
        steps.put("cancel", () -> new CancelStep(LoadRunContext.create(environment, console)));
        steps.put("collect", () -> CollectStep.create(LoadRunContext.create(environment, console)));
        return Collections.unmodifiableMap(steps);
    }
}

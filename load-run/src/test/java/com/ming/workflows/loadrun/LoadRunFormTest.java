package com.ming.workflows.loadrun;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.ming.workflows.common.Environment;
import com.ming.workflows.common.StepFailure;
import java.util.HashMap;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/** The ten cases from the ConfigMap version's {@code scripts/check.sh}: 3 accepted, 7 rejected. */
class LoadRunFormTest {

    private static final Map<String, String> REQUIRED =
            Map.of("RPS", "5", "RAMP_SECONDS", "10", "STEADY_SECONDS", "30", "GIT_REF", "main");

    @Test
    void acceptsMinimalForm() {
        LoadRunForm form = LoadRunForm.from(new Environment(REQUIRED));

        assertEquals(new LoadRunForm("", 5, 10, 30, "", "", "", "", "main"), form);
    }

    @Test
    void acceptsFullForm() {
        Map<String, String> variables = new HashMap<>();
        variables.put("BASE_URL", "http://k8s-edge-shared-1.eu-central-1.elb.amazonaws.com");
        variables.put("RPS", "500");
        variables.put("RAMP_SECONDS", "180");
        variables.put("STEADY_SECONDS", "600");
        variables.put("RPS_MIN", "450");
        variables.put("RPS_MAX", "550");
        variables.put("BLOCK_SECONDS", "30");
        variables.put("SEED", "7");
        variables.put("GIT_REF", "feature/x");

        LoadRunForm form = LoadRunForm.from(new Environment(variables));

        assertEquals(new LoadRunForm("http://k8s-edge-shared-1.eu-central-1.elb.amazonaws.com", 500, 180, 600,
                "450", "550", "30", "7", "feature/x"), form);
    }

    @Test
    void acceptsZeroRamp() {
        LoadRunForm form = LoadRunForm.from(
                new Environment(Map.of("RPS", "5", "RAMP_SECONDS", "0", "STEADY_SECONDS", "30", "GIT_REF", "main")));

        assertEquals(0, form.rampSeconds());
    }

    static Stream<Arguments> badForms() {
        return Stream.of(
                Arguments.of("a URL with a shell command", withRequired("BASE_URL", "http://x;reboot"),
                        "baseUrl 'http://x;reboot' is not a plain http(s) URL"),
                Arguments.of("rpsMin without rpsMax", withRequired("RPS_MIN", "450"),
                        "rpsMin and rpsMax come together: give both or neither"),
                Arguments.of("a leading zero", withRequired("STEADY_SECONDS", "07200"),
                        "STEADY_SECONDS '07200' is not a whole number without leading zeros"),
                Arguments.of("a word for a number", withRequired("RPS", "five"),
                        "RPS 'five' is not a whole number without leading zeros"),
                Arguments.of("a ref with a shell command", withRequired("GIT_REF", "main;id"),
                        "gitRef 'main;id' is not a branch or tag name"),
                Arguments.of("a ref that is a git option", withRequired("GIT_REF", "--upload-pack=x"),
                        "gitRef '--upload-pack=x' is not a branch or tag name"),
                Arguments.of("a missing rps",
                        Map.of("RAMP_SECONDS", "10", "STEADY_SECONDS", "30", "GIT_REF", "main"),
                        "RPS is required"));
    }

    @ParameterizedTest(name = "rejects {0}")
    @MethodSource("badForms")
    void rejects(String caseName, Map<String, String> variables, String message) {
        StepFailure failure = assertThrows(StepFailure.class, () -> LoadRunForm.from(new Environment(variables)));

        assertEquals(message, failure.getMessage());
    }

    private static Map<String, String> withRequired(String name, String value) {
        Map<String, String> variables = new HashMap<>(REQUIRED);
        variables.put(name, value);
        return variables;
    }
}

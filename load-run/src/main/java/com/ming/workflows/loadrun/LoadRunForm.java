package com.ming.workflows.loadrun;

import com.ming.workflows.common.Environment;
import com.ming.workflows.common.StepFailure;
import java.util.List;
import java.util.regex.Pattern;

/**
 * The load-run form, validated. Every value here may reach a shell on the load generator, so {@link #from} checks
 * it the way {@code validate_form} in the ConfigMap version's {@code lib.sh} did, in the same order and with the same
 * messages. Optional values stay strings, "" when unset.
 */
public record LoadRunForm(String baseUrl, int rps, int rampSeconds, int steadySeconds, String rpsMin, String rpsMax,
                          String blockSeconds, String seed, String gitRef) {

    public static final Pattern URL_PATTERN =
            Pattern.compile("^https?://[A-Za-z0-9.-]+(:[0-9]+)?(/[A-Za-z0-9._/-]*)?$");

    /** No leading zeros: bash arithmetic read 07200 as octal. */
    private static final Pattern NUMBER_PATTERN = Pattern.compile("^(0|[1-9][0-9]*)$");

    private static final Pattern REF_PATTERN = Pattern.compile("^[A-Za-z0-9._][A-Za-z0-9._/-]*$");

    // The form's environment variables, one per workflow.yaml parameter.
    static final String BASE_URL = "BASE_URL";
    static final String RPS = "RPS";
    static final String RAMP_SECONDS = "RAMP_SECONDS";
    static final String STEADY_SECONDS = "STEADY_SECONDS";
    static final String RPS_MIN = "RPS_MIN";
    static final String RPS_MAX = "RPS_MAX";
    static final String BLOCK_SECONDS = "BLOCK_SECONDS";
    static final String SEED = "SEED";
    static final String GIT_REF = "GIT_REF";

    private static final List<String> REQUIRED_NUMBERS = List.of(RPS, RAMP_SECONDS, STEADY_SECONDS);

    private static final List<String> ALL_NUMBERS =
            List.of(RPS, RAMP_SECONDS, STEADY_SECONDS, RPS_MIN, RPS_MAX, BLOCK_SECONDS, SEED);

    /** Reads and validates the form; throws {@link StepFailure} with the first problem found. */
    public static LoadRunForm from(Environment environment) {
        for (String name : REQUIRED_NUMBERS) {
            environment.required(name);
        }
        for (String name : ALL_NUMBERS) {
            String value = environment.optional(name);
            if (!value.isEmpty() && !NUMBER_PATTERN.matcher(value).matches()) {
                throw new StepFailure(name + " '" + value + "' is not a whole number without leading zeros");
            }
        }
        String rpsMin = environment.optional(RPS_MIN);
        String rpsMax = environment.optional(RPS_MAX);
        if (rpsMin.isEmpty() != rpsMax.isEmpty()) {
            throw new StepFailure("rpsMin and rpsMax come together: give both or neither");
        }
        String baseUrl = environment.optional(BASE_URL);
        if (!baseUrl.isEmpty() && !URL_PATTERN.matcher(baseUrl).matches()) {
            throw new StepFailure("baseUrl '" + baseUrl + "' is not a plain http(s) URL");
        }
        String gitRef = environment.optional(GIT_REF);
        if (!REF_PATTERN.matcher(gitRef).matches()) {
            throw new StepFailure("gitRef '" + gitRef + "' is not a branch or tag name");
        }
        return new LoadRunForm(baseUrl, wholeNumber(environment, RPS), wholeNumber(environment, RAMP_SECONDS),
                wholeNumber(environment, STEADY_SECONDS), rpsMin, rpsMax, environment.optional(BLOCK_SECONDS),
                environment.optional(SEED), gitRef);
    }

    /** A value that already matched NUMBER_PATTERN; only its size can still fail. */
    private static int wholeNumber(Environment environment, String name) {
        String value = environment.required(name);
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException exception) {
            throw new StepFailure(name + " '" + value + "' is too large", exception);
        }
    }
}

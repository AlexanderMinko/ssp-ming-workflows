package com.ming.workflows.loadrun;

/**
 * The shell scripts SSM runs on the load generator: the only bash left. Each one is built from validated values only
 * and matches the ConfigMap version's text character for character.
 */
public final class RemoteScripts {

    /** A run is going (preflight's busy check). */
    public static final String PROCESS_PATTERN = "gatling|sbt-launch";

    /** Everything a run starts (cancel). */
    public static final String KILL_PATTERN = "gatling|sbt-launch|remote-run.sh|scripts/run.sh";

    public static final String REPO_URL = "https://github.com/AlexanderMinko/ssp-ming-publishers.git";

    /** remote-run.sh's timeout beyond the load's ramp and steady time: 15 min. */
    private static final long RUN_TIMEOUT_MARGIN_SECONDS = 900;

    /** SSM's limit beyond the load: 30 min, above remote-run.sh's, so remote-run.sh's own timeout fires first. */
    private static final long SSM_TIMEOUT_MARGIN_SECONDS = 1800;

    private RemoteScripts() {
    }

    /**
     * {@code scripts/remote-run.sh} as ec2-user in the workflow's own clone. {@code form} passed
     * {@link LoadRunForm#from}, and {@code baseUrl} must match {@link LoadRunForm#URL_PATTERN}: the caller checks both.
     */
    public static String run(LoadRunForm form, String baseUrl, String workflowName) {
        StringBuilder script = new StringBuilder();
        script.append("sudo -iu ec2-user bash <<'AS_EC2_USER'\n");
        script.append("set -euo pipefail\n");
        script.append("clone=\"$HOME/load-run/ssp-ming-publishers\"\n");
        script.append("if [ ! -d \"$clone/.git\" ]; then\n");
        script.append("  git clone --quiet ").append(REPO_URL).append(" \"$clone\"\n");
        script.append("fi\n");
        script.append("cd \"$clone\"\n");
        script.append("git fetch --quiet origin '").append(form.gitRef()).append("'\n");
        script.append("git reset --quiet --hard FETCH_HEAD\n");
        script.append("export RUN_TIMEOUT_SECONDS=").append(runTimeoutSeconds(form)).append('\n');
        script.append("export RUN_LOG=\"$HOME/load-run/logs/").append(workflowName).append(".log\"\n");
        if (!form.blockSeconds().isEmpty()) {
            script.append("export BLOCK_SECONDS=").append(form.blockSeconds()).append('\n');
        }
        if (!form.seed().isEmpty()) {
            script.append("export SEED=").append(form.seed()).append('\n');
        }
        script.append("scripts/remote-run.sh '").append(baseUrl).append("' ").append(form.rps()).append(' ')
                .append(form.rampSeconds()).append(' ').append(form.steadySeconds());
        if (!form.rpsMin().isEmpty()) {
            script.append(' ').append(form.rpsMin()).append(' ').append(form.rpsMax());
        }
        script.append('\n');
        script.append("AS_EC2_USER\n");
        return script.toString();
    }

    /** Lists a Gatling or sbt process already running (a manual run?); empty output means free. */
    public static String busyCheck() {
        return "pgrep -u ec2-user -fl '" + PROCESS_PATTERN + "' || true";
    }

    /** Ends everything a run started, SIGTERM first, then SIGKILL, and prints what is left. */
    public static String killLeftovers() {
        return "pkill -u ec2-user -f '" + KILL_PATTERN + "' || true\n"
                + "sleep 10\n"
                + "if pgrep -u ec2-user -f '" + KILL_PATTERN + "' >/dev/null; then\n"
                + "  pkill -KILL -u ec2-user -f '" + KILL_PATTERN + "' || true\n"
                + "  sleep 2\n"
                + "fi\n"
                + "pgrep -u ec2-user -fl '" + KILL_PATTERN + "' || echo 'nothing left'";
    }

    /** remote-run.sh's own timeout: the load always ends. */
    public static long runTimeoutSeconds(LoadRunForm form) {
        return (long) form.rampSeconds() + form.steadySeconds() + RUN_TIMEOUT_MARGIN_SECONDS;
    }

    /** SSM's limit, above remote-run.sh's. */
    public static long executionTimeoutSeconds(LoadRunForm form) {
        return (long) form.rampSeconds() + form.steadySeconds() + SSM_TIMEOUT_MARGIN_SECONDS;
    }
}

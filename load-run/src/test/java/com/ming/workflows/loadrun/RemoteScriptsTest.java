package com.ming.workflows.loadrun;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class RemoteScriptsTest {

    private static final String BASE_URL = "http://k8s-edge-shared-1.elb.amazonaws.com";
    private static final String WORKFLOW = "load-run-x7k2p";

    @Test
    void runScriptMatchesTheWalkthrough() {
        // ssp-ming-exchange-helm/docs/load-run-workflow-4-step-scripts-and-ssm.md, lines 35-48
        String expected = """
                sudo -iu ec2-user bash <<'AS_EC2_USER'
                set -euo pipefail
                clone="$HOME/load-run/ssp-ming-publishers"
                if [ ! -d "$clone/.git" ]; then
                  git clone --quiet https://github.com/AlexanderMinko/ssp-ming-publishers.git "$clone"
                fi
                cd "$clone"
                git fetch --quiet origin 'main'
                git reset --quiet --hard FETCH_HEAD
                export RUN_TIMEOUT_SECONDS=1680
                export RUN_LOG="$HOME/load-run/logs/load-run-x7k2p.log"
                export SEED=7
                scripts/remote-run.sh 'http://k8s-edge-shared-1.elb.amazonaws.com' 500 180 600 450 550
                AS_EC2_USER
                """;
        LoadRunForm form = new LoadRunForm("", 500, 180, 600, "450", "550", "", "7", "main");

        assertEquals(expected, RemoteScripts.run(form, BASE_URL, WORKFLOW));
    }

    @Test
    void runScriptWithoutOptionalValues() {
        LoadRunForm form = new LoadRunForm("", 5, 10, 30, "", "", "", "", "main");

        String script = RemoteScripts.run(form, BASE_URL, WORKFLOW);

        assertFalse(script.contains("export SEED"));
        assertFalse(script.contains("export BLOCK_SECONDS"));
        assertTrue(script.contains("export RUN_TIMEOUT_SECONDS=940\n"));
        assertTrue(script.endsWith("export RUN_LOG=\"$HOME/load-run/logs/load-run-x7k2p.log\"\n"
                + "scripts/remote-run.sh 'http://k8s-edge-shared-1.elb.amazonaws.com' 5 10 30\n"
                + "AS_EC2_USER\n"));
    }

    @Test
    void runScriptWithBlockSeconds() {
        LoadRunForm form = new LoadRunForm("", 5, 10, 30, "", "", "30", "7", "main");

        String script = RemoteScripts.run(form, BASE_URL, WORKFLOW);

        assertTrue(script.contains("export RUN_LOG=\"$HOME/load-run/logs/load-run-x7k2p.log\"\n"
                + "export BLOCK_SECONDS=30\n"
                + "export SEED=7\n"
                + "scripts/remote-run.sh "));
    }

    @Test
    void killScriptMatchesBash() {
        // the bash cancel step's kill_script (commit fe189bc) with KILL_PATTERN filled in
        String expected = """
                pkill -u ec2-user -f 'gatling|sbt-launch|remote-run.sh|scripts/run.sh' || true
                sleep 10
                if pgrep -u ec2-user -f 'gatling|sbt-launch|remote-run.sh|scripts/run.sh' >/dev/null; then
                  pkill -KILL -u ec2-user -f 'gatling|sbt-launch|remote-run.sh|scripts/run.sh' || true
                  sleep 2
                fi
                pgrep -u ec2-user -fl 'gatling|sbt-launch|remote-run.sh|scripts/run.sh' || echo 'nothing left'""";

        assertEquals(expected, RemoteScripts.killLeftovers());
    }

    @Test
    void busyCheckMatchesBash() {
        assertEquals("pgrep -u ec2-user -fl 'gatling|sbt-launch' || true", RemoteScripts.busyCheck());
    }

    @Test
    void timeouts() {
        LoadRunForm form = new LoadRunForm("", 500, 180, 600, "", "", "", "", "main");

        assertEquals(1680, RemoteScripts.runTimeoutSeconds(form));
        assertEquals(2580, RemoteScripts.executionTimeoutSeconds(form));
    }
}

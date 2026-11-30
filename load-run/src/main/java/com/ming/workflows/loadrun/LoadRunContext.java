package com.ming.workflows.loadrun;

import com.ming.workflows.common.AwsClients;
import com.ming.workflows.common.CallerIdentity;
import com.ming.workflows.common.Console;
import com.ming.workflows.common.Environment;
import com.ming.workflows.common.SsmCommands;
import com.ming.workflows.common.StateStore;
import java.time.Clock;

/**
 * Everything a load-run step uses. Tests build one with mocked clients, a sleeper that never sleeps and a fixed clock.
 */
public record LoadRunContext(Environment environment, AwsClients clients, CallerIdentity identity,
                             ReportsBucket reports, StateStore state, SsmCommands commands, Console console,
                             Clock clock) {

    /** Argo's name of this run ({@code {{workflow.name}}} in workflow.yaml); it names the state file. */
    public static final String WORKFLOW_NAME = "WORKFLOW_NAME";

    /**
     * Real clients, the state file of {@code WORKFLOW_NAME} in the account's reports bucket, real sleeps. Makes no AWS
     * call and reads no environment variable: the state store resolves its bucket (STS) and key on first use, so a
     * step validates its form first, as the bash did.
     */
    public static LoadRunContext create(Environment environment, Console console) {
        AwsClients clients = AwsClients.create();
        CallerIdentity identity = new CallerIdentity(clients.sts());
        ReportsBucket reports = new ReportsBucket(identity);
        StateStore state = new StateStore(clients.s3(), reports::name,
                () -> ReportsBucket.stateKey(environment.required(WORKFLOW_NAME)));
        SsmCommands commands = new SsmCommands(clients.ssm(), Thread::sleep);
        return new LoadRunContext(environment, clients, identity, reports, state, commands, console,
                Clock.systemUTC());
    }

    /** {@code WORKFLOW_NAME}, Argo's name of this run. */
    public String workflowName() {
        return environment.required(WORKFLOW_NAME);
    }
}

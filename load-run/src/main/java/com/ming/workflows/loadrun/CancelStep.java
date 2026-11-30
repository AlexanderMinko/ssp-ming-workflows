package com.ming.workflows.loadrun;

import com.ming.workflows.common.SsmCommands.CommandResult;
import com.ming.workflows.common.StateStore;
import com.ming.workflows.common.Step;
import java.time.Duration;
import java.util.Set;

/**
 * Exit handler, first: if the run started but didn't finish (Stop, a failure elsewhere), cancel its SSM command and
 * make sure nothing it started is left on the instance.
 */
public final class CancelStep implements Step {

    private static final Set<String> CANCELLABLE_STATUSES = Set.of("Pending", "InProgress", "Delayed");
    private static final long KILL_TIMEOUT_SECONDS = 120;
    private static final Duration KILL_POLL = Duration.ofSeconds(3);

    private final LoadRunContext context;

    public CancelStep(LoadRunContext context) {
        this.context = context;
    }

    @Override
    public void run() {
        StateStore state = context.state();
        String startUtc = state.get("startUtc");
        String endUtc = state.get("endUtc");
        String commandId = state.get("commandId");
        String instanceId = state.get("instanceId");
        if (startUtc.isEmpty()) {
            context.console().say("no run was started; nothing to cancel");
            return;
        }
        if (!endUtc.isEmpty()) {
            context.console().say("the run ended at " + endUtc + "; nothing to cancel");
            return;
        }

        // Started, not ended. The command id may be missing if Stop hit between send-command and saving its id.
        if (!commandId.isEmpty()) {
            String reported = context.commands().status(commandId, instanceId);
            String status = reported == null ? "None" : reported;  // the CLI's text for no status
            if (CANCELLABLE_STATUSES.contains(status)) {
                context.console().say("cancelling SSM command " + commandId + " (status " + status + ")");
                context.commands().cancel(commandId, instanceId);
            } else {
                context.console().say("SSM command " + commandId + " is " + status);
            }
        } else {
            context.console().say("the run started but its command id was never saved; killing by process name only");
        }

        // cancel-command may end only the outer shell: end everything the run started, SIGTERM first, then SIGKILL.
        String killId = context.commands().send(instanceId, RemoteScripts.killLeftovers(), KILL_TIMEOUT_SECONDS,
                "load-run " + context.workflowName() + ": stop leftovers");
        CommandResult kill = context.commands().waitFor(killId, instanceId, KILL_POLL);
        context.console().say("leftover check (" + kill.status() + "): " + kill.output().replaceAll("\n+$", ""));
    }
}

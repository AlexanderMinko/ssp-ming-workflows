package com.ming.workflows.loadrun;

import com.ming.workflows.common.StateStore;

/**
 * What the load-run steps hand to each other through the state file. "" means unset: never written, or dropped for a
 * retry. Who writes what:
 * <ul>
 *   <li>preflight: {@code instanceId}, {@code baseUrl}, {@code gitRef}</li>
 *   <li>run: {@code startUtc} before sending the command, {@code commandId} right after, {@code endUtc} and
 *       {@code runFolder} when it ends</li>
 *   <li>cancel and collect only read</li>
 * </ul>
 * The names are the file's format: {@code aws s3 cp} shows them, so renaming one breaks a running workflow's retry.
 */
record RunState(String instanceId, String baseUrl, String gitRef, String startUtc, String commandId, String endUtc,
                String runFolder) {

    static final String INSTANCE_ID = "instanceId";
    static final String BASE_URL = "baseUrl";
    static final String GIT_REF = "gitRef";
    static final String START_UTC = "startUtc";
    static final String COMMAND_ID = "commandId";
    static final String END_UTC = "endUtc";
    static final String RUN_FOLDER = "runFolder";

    /** The state as the file holds it now (the store reads the file once per step). */
    static RunState read(StateStore state) {
        return new RunState(state.get(INSTANCE_ID), state.get(BASE_URL), state.get(GIT_REF), state.get(START_UTC),
                state.get(COMMAND_ID), state.get(END_UTC), state.get(RUN_FOLDER));
    }

    /** The run step got as far as sending its command (or was stopped right after recording its start). */
    boolean started() {
        return !startUtc.isEmpty();
    }

    /** The run step saw its command finish. */
    boolean ended() {
        return !endUtc.isEmpty();
    }
}

package com.ming.workflows.common;

import java.io.PrintStream;

/**
 * Step output: progress as {@code <prefix>: <text>} on out, failures as {@code <prefix>: ERROR: <text>} on err.
 */
public final class Console {

    private final String prefix;
    private final PrintStream out;
    private final PrintStream err;

    public Console(String prefix, PrintStream out, PrintStream err) {
        this.prefix = prefix;
        this.out = out;
        this.err = err;
    }

    public void say(String text) {
        out.println(prefix + ": " + text);
    }

    public void error(String text) {
        err.println(prefix + ": ERROR: " + text);
    }
}

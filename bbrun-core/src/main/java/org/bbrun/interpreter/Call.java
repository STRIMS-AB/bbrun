package org.bbrun.interpreter;

/**
 * One call a script made: its resource and operation ({@code orderService}, {@code GET}), its
 * path as the script wrote it, before {@code ${...}} was filled in ({@code /orders/${order.id}}),
 * so calls of one line count together; the status answered (0 when none came) and how long it
 * took, in milliseconds.
 */
public record Call(String resource, String operation, String path, int status, long ms) {

    /** Answered with an error, or not answered. */
    public boolean failed() {
        return status == 0 || status >= 400;
    }
}

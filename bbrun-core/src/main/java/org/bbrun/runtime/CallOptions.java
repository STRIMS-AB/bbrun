package org.bbrun.runtime;

import java.time.Duration;

/**
 * Options of one resource call, made by {@code timeout(ms)} in a script and passed as an argument:
 * {@code tser.get("/points/x?waitSeconds=30", timeout(40000))}.
 */
public record CallOptions(Duration timeout) {

    public static final CallOptions NONE = new CallOptions(null);

    /** These options, with what {@code other} sets in place of theirs. */
    public CallOptions with(CallOptions other) {
        if (other == null) return this;
        return new CallOptions(other.timeout != null ? other.timeout : timeout);
    }
}

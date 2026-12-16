package org.bbrun.load;

import java.util.List;
import java.util.Map;

/**
 * One step of a load test by rate: {@code rate} runs of the script a second, started on time
 * whatever the earlier runs were doing, for the step's length. A run's time is counted from when it
 * was due, so a system (or a client) that falls behind shows in the times instead of slowing the
 * sending down. {@code perSecond}: runs that ended, a second of the step; {@code skipped}: runs not
 * started because the client already had {@code maxInFlight} out; {@code errors}: the most frequent
 * reasons runs failed, with their counts.
 */
public record StepReport(int rate, long startedAt, long endedAt, long runs, long failed, long skipped,
                         double perSecond, double p50Ms, double p95Ms, double p99Ms, double maxMs,
                         long requests, List<CallStats> calls, Map<String, Long> errors) {

    public StepReport {
        calls = calls != null ? List.copyOf(calls) : List.of();
        errors = errors != null ? Map.copyOf(errors) : Map.of();
    }

    public double failedPercent() {
        return runs == 0 ? 0 : failed * 100.0 / runs;
    }
}

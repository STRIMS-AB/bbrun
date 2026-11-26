package org.bbrun.load;

import org.bbrun.interpreter.Call;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * One call of the script over a whole load test: its resource, operation and path as the script
 * wrote it, {@code n} times made, {@code failed} of them answered with an error or not at all,
 * and their times in milliseconds. An iteration's latency mixes every call it makes; this says
 * which call is slow.
 */
public record CallStats(String resource, String operation, String path, long n, long failed,
                        double avgMs, double p50Ms, double p90Ms, double p95Ms, double p99Ms, double maxMs) {

    /** The calls of a run, one entry per resource, operation and path, the most made first. */
    public static List<CallStats> of(List<Call> calls) {
        Map<String, List<Call>> by = new TreeMap<>();
        for (Call c : calls) {
            by.computeIfAbsent(c.resource() + " " + c.operation() + " " + c.path(), k -> new ArrayList<>()).add(c);
        }
        List<CallStats> out = new ArrayList<>();
        for (List<Call> same : by.values()) {
            long[] ms = same.stream().mapToLong(Call::ms).sorted().toArray();
            long failed = same.stream().filter(Call::failed).count();
            double avg = java.util.Arrays.stream(ms).average().orElse(0);
            Call first = same.getFirst();
            out.add(new CallStats(first.resource(), first.operation(), first.path(), ms.length, failed, avg,
                    LoadTestReport.percentile(ms, 50), LoadTestReport.percentile(ms, 90), LoadTestReport.percentile(ms, 95),
                    LoadTestReport.percentile(ms, 99), ms.length == 0 ? 0 : ms[ms.length - 1]));
        }
        out.sort(Comparator.comparingLong(CallStats::n).reversed().thenComparing(CallStats::resource)
                .thenComparing(CallStats::path, Comparator.nullsFirst(Comparator.naturalOrder())));
        return out;
    }
}

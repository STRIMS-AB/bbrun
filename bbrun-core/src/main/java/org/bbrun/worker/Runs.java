package org.bbrun.worker;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * What a run gives its work and what the work gives back: the payload, the {@code context}
 * a script or a task sees, and the value it returns as the run's {@code outputs}.
 */
final class Runs {

    /** srun keeps at most 64 KiB of outputs for a run, as compact JSON. */
    static final int MAX_OUTPUT_BYTES = 64 * 1024;

    private Runs() {
    }

    /** Where a worker works: what its address and its settings say, for the context of its runs. */
    record Where(String project, String environment, String pool, String zone, String worker) {}

    /** A run this worker has nothing to run for. */
    static final class NoWork extends RuntimeException {
        NoWork(String message) {
            super(message);
        }
    }

    /** The run's payload: a script's {@code request}, a task's input. Empty when the run has none. */
    static Map<String, Object> payload(JSONObject run) {
        Map<String, Object> payload = new LinkedHashMap<>();
        if (run.get("payload") instanceof Map<?, ?> map) {
            map.forEach((name, value) -> payload.put(String.valueOf(name), value));
        }
        return payload;
    }

    /**
     * What the worker knows of the run, never what a job's author wrote: the {@code context}.
     * The names are those srun's own worker gives a bbrun job.
     */
    static Map<String, Object> context(JSONObject run, Where where) {
        Map<String, Object> context = new LinkedHashMap<>();
        context.put("runId", run.getString("id"));
        context.put("job", run.getString("job"));
        context.put("jobName", run.getString("jobName"));
        context.put("projectId", where.project());
        context.put("environment", where.environment());
        context.put("zone", run.getString("zone") != null ? run.getString("zone") : where.zone());
        context.put("pool", where.pool());
        context.put("worker", where.worker());
        context.put("scheduledAt", run.get("scheduledAt"));
        context.put("attempt", run.get("attempt"));
        context.put("trigger", run.getString("trigger"));
        return context;
    }

    /** What the work returned as the run's outputs, or why it cannot be. */
    record Outputs(Object value, String dropped) {}

    /**
     * What the work returned, when srun can keep it. A value over 64 KiB is not sent: the
     * run keeps a short note in its place, and how it ended does not change.
     */
    static Outputs outputs(Object value) {
        if (value == null) return new Outputs(null, null);
        int bytes;
        try {
            bytes = JSON.toJSONString(value).getBytes(StandardCharsets.UTF_8).length;
        } catch (RuntimeException e) {
            String why = "The value returned is not JSON: " + e.getMessage();
            return new Outputs(JSONObject.of("dropped", true, "reason", why), why);
        }
        if (bytes <= MAX_OUTPUT_BYTES) return new Outputs(value, null);
        return tooLarge(bytes);
    }

    static Outputs tooLarge(int bytes) {
        String why = "The run returned " + (bytes > 0 ? bytes + " bytes" : "more") + " as JSON; a run keeps at most "
                + MAX_OUTPUT_BYTES + " (64 KiB)";
        JSONObject note = JSONObject.of("dropped", true, "reason", why);
        if (bytes > 0) note.put("bytes", bytes);
        return new Outputs(note, why);
    }
}

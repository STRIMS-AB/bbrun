package org.bbrun.worker;

import org.bbrun.json.Json;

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
    /** What a call of Kombi's answers: at most 1 MiB, as compact JSON. */
    static final int MAX_ANSWER_BYTES = 1024 * 1024;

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

    /** A map of the names and values given in turn, in that order: {@code object("status", "failed")}. */
    static Map<String, Object> object(Object... namesAndValues) {
        Map<String, Object> object = new LinkedHashMap<>();
        for (int i = 0; i < namesAndValues.length; i += 2) {
            object.put((String) namesAndValues[i], namesAndValues[i + 1]);
        }
        return object;
    }

    /** The value as a JSON object; null when it is not one. */
    @SuppressWarnings("unchecked")
    static Map<String, Object> asObject(Object value) {
        return value instanceof Map<?, ?> map ? (Map<String, Object>) map : null;
    }

    /** The value of {@code name} as text; null when there is none. */
    static String string(Map<String, ?> object, String name) {
        Object value = object.get(name);
        return value == null ? null : String.valueOf(value);
    }

    /** The value of {@code name} as a whole number; {@code otherwise} when there is none. */
    static int integer(Map<String, ?> object, String name, int otherwise) {
        Object value = object.get(name);
        if (value instanceof Number number) return number.intValue();
        if (value instanceof String text) {
            try {
                return Integer.parseInt(text.trim());
            } catch (NumberFormatException notANumber) {
                return otherwise;
            }
        }
        return otherwise;
    }

    /** The run's payload: a script's {@code request}, a task's input. Empty when the run has none. */
    static Map<String, Object> payload(Map<String, Object> run) {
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
    static Map<String, Object> context(Map<String, Object> run, Where where) {
        Map<String, Object> context = new LinkedHashMap<>();
        if (isCall(run)) {
            // A call of Kombi's brings the context its script sees on the node; the worker adds where it ran
            ((Map<?, ?>) run.get("context")).forEach((name, value) -> context.put(String.valueOf(name), value));
            context.put("runId", string(run, "id"));
            context.put("pool", where.pool());
            context.put("worker", where.worker());
            return context;
        }
        context.put("runId", string(run, "id"));
        context.put("job", string(run, "job"));
        context.put("jobName", string(run, "jobName"));
        context.put("projectId", where.project());
        context.put("environment", where.environment());
        context.put("zone", string(run, "zone") != null ? string(run, "zone") : where.zone());
        context.put("pool", where.pool());
        context.put("worker", where.worker());
        context.put("scheduledAt", run.get("scheduledAt"));
        context.put("attempt", run.get("attempt"));
        context.put("trigger", string(run, "trigger"));
        return context;
    }

    /**
     * True for a run that is a call of Kombi's (an operation or a consumer whose script this
     * worker runs): it brings its own {@code context}, and Kombi answers its caller with how
     * the run ends.
     */
    static boolean isCall(Map<String, Object> run) {
        return run.get("context") instanceof Map<?, ?>;
    }

    /** What the work returned as the run's outputs, or why it cannot be. */
    record Outputs(Object value, String dropped) {}

    /**
     * What the work returned, when srun can keep it. A value over 64 KiB is not sent: the
     * run keeps a short note in its place, and how it ended does not change.
     */
    static Outputs outputs(Object value) {
        return outputs(value, MAX_OUTPUT_BYTES);
    }

    /** As {@link #outputs(Object)}, with the most srun takes for this run. */
    static Outputs outputs(Object value, int max) {
        if (value == null) return new Outputs(null, null);
        int bytes;
        try {
            bytes = Json.write(value).getBytes(StandardCharsets.UTF_8).length;
        } catch (RuntimeException e) {
            String why = "The value returned is not JSON: " + e.getMessage();
            return new Outputs(object("dropped", true, "reason", why), why);
        }
        if (bytes <= max) return new Outputs(value, null);
        return tooLarge(bytes, max);
    }

    static Outputs tooLarge(int bytes) {
        return tooLarge(bytes, MAX_OUTPUT_BYTES);
    }

    static Outputs tooLarge(int bytes, int max) {
        String why = "The run returned " + (bytes > 0 ? bytes + " bytes" : "more") + " as JSON; "
                + (max == MAX_ANSWER_BYTES ? "a call answers at most " + max + " (1 MiB)" : "a run keeps at most " + max + " (64 KiB)");
        Map<String, Object> note = object("dropped", true, "reason", why);
        if (bytes > 0) note.put("bytes", bytes);
        return new Outputs(note, why);
    }
}

package org.bbrun.worker;

import org.bbrun.interpreter.ScriptOutput;

import java.util.Map;

/**
 * What a {@link Worker} does for a run of a job of kind {@code task}: work written in Java,
 * where a {@code bbrun} job brings a script. A worker given a task gets every run that
 * brings no script; a worker given none answers the two tasks it knows itself, {@code query}
 * and {@code describe}.
 *
 * <pre>{@code
 * Worker.at(address).key(key).pool("dc1")
 *       .task((payload, context, log) -> {
 *           log.line("INFO", "Exporting " + payload.get("merchant"));
 *           return exports.run((String) payload.get("merchant"));     // the run's outputs
 *       })
 *       .build().run();
 * }</pre>
 */
@FunctionalInterface
public interface Task {

    /**
     * Does the work of one run. The thread is interrupted when the run is cancelled, runs
     * past its timeout, or the worker stops: work that can take long should let that end it.
     *
     * @param payload what the run brings: the job's payload, or the one its caller gave this run
     * @param context what the worker knows of the run: {@code runId}, {@code job}, {@code jobName},
     *                {@code projectId}, {@code environment}, {@code zone}, {@code pool}, {@code worker},
     *                {@code scheduledAt}, {@code attempt}, {@code trigger}
     * @param log     the run's log, sent to srun as the lines come: levels {@code DEBUG},
     *                {@code INFO}, {@code WARN} and {@code ERROR}
     * @return the run's outputs, JSON-compatible (maps, lists, strings, numbers, booleans), or null
     * @throws Exception the run ends {@code failed}, with the exception's message as its error
     */
    Object run(Map<String, Object> payload, Map<String, Object> context, ScriptOutput log) throws Exception;
}

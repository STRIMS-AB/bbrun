package org.bbrun.worker;

import org.bbrun.IntegrationEngine;
import org.bbrun.config.ResourceDefinition;
import org.bbrun.interpreter.ExecutionResult;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * One run, from the moment srun gave it to the moment srun knows how it ended.
 *
 * <p>The work (a job's bbrun script, or a task done in Java) runs on a thread of its own.
 * This class, on the slot's thread, reports while it runs: about every second it sends the
 * lines the work wrote. A run is the worker's for 60 seconds after its last log call and no
 * longer, so a second thread keeps one log call open that only waits ({@code waitSeconds}):
 * it keeps the run, and srun answers it with 409 the moment the run is cancelled or given
 * up. The work is then interrupted and nothing more is said. Work that runs past the run's
 * {@code timeoutSeconds} is interrupted too. At the end the last lines go, then how it
 * ended ({@code POST /runs/{id}/done}).
 *
 * <p>A call may name resources by their keys in kfig ({@code resources}, beside its
 * {@code payload} and {@code context}). They are built on the work's thread, before the
 * script starts and within the run's time: a name the engine has already is the engine's,
 * the others are read from kfig ({@link KfigResources}) and last for this run only.
 *
 * <p>A run without a script is a task. A worker given a {@link Task} hands it every one.
 * Without one the worker knows two tasks of its own, named by the payload's {@code task}:
 * {@code query}, one read of one resource answered with a report of numbers
 * ({@link Queries}), and {@code describe}, which says what the worker is and which queries
 * it keeps. A worker that runs no script answers tasks and refuses every script.
 */
final class RunTask {

    /** How often things happen, in milliseconds. Tests shorten them. */
    record Timing(long flush, long keep, long grace, long retry) {
        /** Lines every second; a call at least every 10 s; 10 s for an interrupted script to stop; 2 s between tries. */
        static final Timing DEFAULT = new Timing(1_000, 10_000, 10_000, 2_000);
    }

    private static final Duration CALL = Duration.ofSeconds(10);
    /** How long srun holds the call that listens for a cancel, and how long the worker gives it. */
    private static final int LISTEN_SECONDS = 25;
    private static final Duration LISTEN = Duration.ofSeconds(LISTEN_SECONDS + 10);
    private static final int MAX_ERROR = 4_000;

    private final Api srun;
    private final Runs.Where where;
    private final IntegrationEngine engine;       // null: this worker runs no scripts
    private final Task task;                      // null: this worker does no tasks
    private final KfigResources kfig;             // null: this worker takes no resource from kfig
    private final Queries queries;                // the queries it keeps, and the answering of one
    private final boolean noScripts;              // true: it runs no script and answers tasks only
    private final String version;                 // what the worker says it is, for describe
    private final Timing timing;
    private final BooleanSupplier stopNow;
    private final Consumer<String> say;

    /**
     * @param stopNow true once the worker must stop and running work with it
     * @param say     the worker's own log, on its machine
     */
    RunTask(Api srun, Runs.Where where, IntegrationEngine engine, Task task, Timing timing, BooleanSupplier stopNow,
            Consumer<String> say) {
        this(srun, where, engine, task, null, timing, stopNow, say);
    }

    /**
     * @param kfig    where the resources a call names are read; null for a worker that takes none from kfig
     * @param stopNow true once the worker must stop and running work with it
     * @param say     the worker's own log, on its machine
     */
    RunTask(Api srun, Runs.Where where, IntegrationEngine engine, Task task, KfigResources kfig, Timing timing,
            BooleanSupplier stopNow, Consumer<String> say) {
        this(srun, where, engine, task, kfig, Queries.of(engine, kfig), false, "bbrun", timing, stopNow, say);
    }

    /**
     * @param kfig      where the resources a call names are read; null for a worker that takes none from kfig
     * @param queries   the queries the worker keeps, and what answers one
     * @param noScripts true for a worker that runs no script: it answers tasks only
     * @param version   what the worker says it is, as it tells srun: what describe answers
     * @param stopNow   true once the worker must stop and running work with it
     * @param say       the worker's own log, on its machine
     */
    RunTask(Api srun, Runs.Where where, IntegrationEngine engine, Task task, KfigResources kfig, Queries queries,
            boolean noScripts, String version, Timing timing, BooleanSupplier stopNow, Consumer<String> say) {
        this.srun = srun;
        this.where = where;
        this.engine = engine;
        this.task = task;
        this.kfig = kfig;
        this.queries = queries;
        this.noScripts = noScripts;
        this.version = version;
        this.timing = timing;
        this.stopNow = stopNow;
        this.say = say;
    }

    /** Runs the run to its end and tells srun. The answer says how it went, for the worker's own log. */
    String run(Map<String, Object> run) {
        String id = Runs.string(run, "id");
        LogBuffer log = new LogBuffer();
        Report report = new Report(id, log);

        Callable<Map<String, Object>> work;
        try {
            work = work(run, log);
        } catch (Runs.NoWork none) {
            log.add("ERROR", none.getMessage());
            return end(report, ended("failed", null, null, none.getMessage()));
        }

        int timeoutSeconds = Math.max(1, Runs.integer(run, "timeoutSeconds", 300));
        CompletableFuture<Map<String, Object>> result = new CompletableFuture<>();
        Thread script = Thread.ofVirtual().name("run-" + id).start(() -> {
            try {
                result.complete(work.call());
            } catch (Throwable crash) {
                result.completeExceptionally(crash);
            }
        });

        Thread listener = Thread.ofVirtual().name("listen-" + id).start(() -> report.listen(script));
        try {
            return report(run, id, log, report, script, result, timeoutSeconds);
        } finally {
            listener.interrupt();
        }
    }

    /**
     * What the run asks of this worker, ready to run: the script of a {@code bbrun} job with
     * the run's payload as its {@code request}, or, for a run that brings none, the task with
     * that payload: the host's own {@link Task}, else one of the two the worker knows.
     */
    private Callable<Map<String, Object>> work(Map<String, Object> run, LogBuffer log) {
        Map<String, Object> payload = Runs.payload(run);
        Map<String, Object> context = Runs.context(run, where);
        if (run.get("script") instanceof String script && !script.isBlank()) {
            if (noScripts) {
                throw new Runs.NoWork("This worker runs no script (it was started with --no-scripts): it answers tasks only (queries)");
            }
            if (engine == null) {
                throw new Runs.NoWork("This worker runs no scripts and the job is a bbrun script: "
                        + "give the job a pool whose workers run scripts");
            }
            return () -> {
                boolean call = Runs.isCall(run);
                List<ResourceDefinition> resources;
                try {
                    resources = resources(run, log);
                } catch (Runs.NoWork none) {
                    // The script never started: the words say which resource, and never what kfig holds of it
                    log.add("ERROR", none.getMessage());
                    Map<String, Object> failed = ended("failed", null, null, none.getMessage());
                    if (call) failed.put("response", Runs.object("status", 500));
                    return failed;
                }
                ExecutionResult outcome = engine.execute(script, payload, context, log::add, resources);
                String summary = outcome.durationMs() + " ms, " + outcome.passedAssertions() + " assertions passed"
                        + (outcome.failedAssertions() > 0 ? ", " + outcome.failedAssertions() + " failed" : "")
                        + (outcome.warnings() == null || outcome.warnings().isEmpty() ? "" : ", " + outcome.warnings().size() + " warnings");
                if (!outcome.isSuccess()) {
                    // A call's caller gets the script's own words (its assert's message), as on the node
                    String why = call && outcome.reason() != null && !outcome.reason().isBlank() ? outcome.reason()
                            : outcome.errorMessage() != null && !outcome.errorMessage().isBlank() ? outcome.errorMessage()
                            : outcome.reason() != null ? outcome.reason() : "The script failed";
                    Map<String, Object> failed = ended("failed", summary, null, why);
                    // Kombi answers a failed assertion with 400, another error with 500
                    if (call) failed.put("response", Runs.object("status", outcome.failedAssertions() > 0 ? 400 : 500));
                    return failed;
                }
                Map<String, Object> done = succeeded(summary, outcome.value(), log, call ? Runs.MAX_ANSWER_BYTES : Runs.MAX_OUTPUT_BYTES);
                // What the script set with status(n) and header(name, value): the answer of a call
                Map<String, Object> response = new LinkedHashMap<>();
                if (outcome.statusCode() != null) response.put("status", outcome.statusCode());
                if (outcome.responseHeaders() != null && !outcome.responseHeaders().isEmpty()) response.put("headers", outcome.responseHeaders());
                if (!response.isEmpty()) done.put("response", response);
                return done;
            };
        }
        if (task != null) {
            return () -> {
                long started = System.nanoTime();
                Object value = task.run(payload, context, log::add);
                return succeeded((System.nanoTime() - started) / 1_000_000 + " ms", value, log, Runs.MAX_OUTPUT_BYTES);
            };
        }
        return own(run, payload, log);
    }

    /**
     * A task of the worker's own, the one the payload's {@code task} names: {@code query} or
     * {@code describe}.
     *
     * @throws Runs.NoWork when the payload names none, or one the worker does not know: the message is the run's error
     */
    private Callable<Map<String, Object>> own(Map<String, Object> run, Map<String, Object> payload, LogBuffer log) {
        Object named = payload.get("task");
        if (named == null) {
            throw new Runs.NoWork("This worker knows the tasks query and describe, and the run's payload names none: "
                    + "a task's payload names it, \"task\": \"query\" or \"task\": \"describe\"");
        }
        if ("query".equals(named)) return query(run, payload, log);
        if ("describe".equals(named)) return this::describe;
        // a plain name as it is, anything else as its JSON; a long one cut
        String name = named instanceof String text && text.matches("[A-Za-z0-9_.-]+") ? text : Query.shown(named);
        throw new Runs.NoWork("This worker knows the tasks query and describe, not " + (name.length() > 40 ? name.substring(0, 40) + "…" : name));
    }

    /**
     * The task {@code describe}: what the worker is. Its version, whether it reads kfig, and
     * the queries it keeps in its own configuration, each by its name and what it reads, in
     * the order of their names. Never a statement, a path, a resource's name or a field.
     */
    private Map<String, Object> describe() {
        long started = System.nanoTime();
        List<Object> kept = queries.held();
        Map<String, Object> described = Runs.object("version", version, "kfig", queries.readsKfig(), "queries", kept);
        return ended("succeeded", (System.nanoTime() - started) / 1_000_000 + " ms, " + (kept.size() == 1 ? "1 query" : kept.size() + " queries"),
                described, null);
    }

    /**
     * The task {@code query}: the read of the payload's {@code query}, within the run's
     * {@code timeoutSeconds}, and its answer. The run ends {@code succeeded} with the report as
     * its outputs, a list of fields each with its name, its type and its value, or
     * {@code failed} with one sentence.
     *
     * @throws Runs.NoWork when the worker has no such query to answer: the message is the run's error
     */
    private Callable<Map<String, Object>> query(Map<String, Object> run, Map<String, Object> payload, LogBuffer log) {
        Query query = queries.asked(payload);
        int timeoutSeconds = Math.max(1, Runs.integer(run, "timeoutSeconds", 300));
        return () -> {
            long started = System.nanoTime();
            try {
                Queries.Answer answer = queries.answer(query, timeoutSeconds, log, say);
                log.add("INFO", "query: " + answer.said());
                return ended("succeeded", (System.nanoTime() - started) / 1_000_000 + " ms, " + answer.said(), answer.outputs(), null);
            } catch (Runs.NoWork none) {
                log.add("ERROR", none.getMessage());
                return ended("failed", null, null, none.getMessage());
            }
        };
    }

    /**
     * The resources a call names that the engine does not have, built from kfig for this run.
     * A name the engine has (a resource of {@code bbrun.yaml}, a service of the host) is the
     * machine's own: kfig is not asked for it. The run's log says which is which, and of a
     * resource of kfig its key and its kind, never where it is.
     *
     * @throws Runs.NoWork when a resource cannot be given: the message is the run's error
     */
    private List<ResourceDefinition> resources(Map<String, Object> run, LogBuffer log) throws InterruptedException {
        List<ResourceDefinition> built = new ArrayList<>();
        for (Map.Entry<String, String> named : Runs.resources(run).entrySet()) {
            String name = named.getKey();
            String key = named.getValue();
            if (engine.hasResource(name)) {
                log.add("DEBUG", name + ": this worker's own; kfig is not asked for " + key);
                continue;
            }
            if (kfig == null) {
                throw new Runs.NoWork("The run names " + name + " as " + key + " in kfig and this worker takes nothing from kfig: "
                        + "start it with --kfig <kfig's API address>, or declare " + name + " in bbrun.yaml");
            }
            ResourceDefinition resource = kfig.resource(name, key);
            log.add("DEBUG", name + ": " + key + " of kfig, " + KfigResources.kind(resource));
            built.add(resource);
        }
        return built;
    }

    private static Map<String, Object> succeeded(String summary, Object value, LogBuffer log, int max) {
        Runs.Outputs outputs = Runs.outputs(value, max);
        if (outputs.dropped() != null) log.add("WARN", outputs.dropped());
        return ended("succeeded", summary, outputs.value(), null);
    }

    private String report(Map<String, Object> run, String id, LogBuffer log, Report report, Thread script,
                          CompletableFuture<Map<String, Object>> result, int timeoutSeconds) {
        long started = System.nanoTime();
        String stopped = null;         // why the script was interrupted: "lost", "timeout" or "shutdown"
        long stoppedAt = 0;
        while (true) {
            boolean over;
            try {
                over = script.join(Duration.ofMillis(timing.flush()));
            } catch (InterruptedException e) {
                over = !script.isAlive();
                report.hurry = true;       // the worker is stopping: no more waiting
            }
            report.send();
            if (over) break;

            long now = System.nanoTime();
            if (stopped == null) {
                if (report.lost != null) {
                    stopped = "lost";
                } else if (now - started >= timeoutSeconds * 1_000_000_000L) {
                    stopped = "timeout";
                    log.add("ERROR", "Stopped: ran past its timeout of " + timeoutSeconds + "s");
                } else if (report.hurry || stopNow.getAsBoolean()) {
                    stopped = "shutdown";
                    log.add("WARN", "Stopped: the worker is shutting down");
                }
                if (stopped != null) {
                    script.interrupt();       // bbrun stops the script before its next statement
                    stoppedAt = now;
                }
            } else if (now - stoppedAt >= timing.grace() * 1_000_000L) {
                say.accept(id + ": the script did not stop when interrupted; leaving it");
                break;
            }
        }
        long ms = (System.nanoTime() - started) / 1_000_000;

        if (report.lost != null) return "stopped, srun said: " + report.lost;
        if ("timeout".equals(stopped)) {
            return end(report, ended("failed", "Stopped after " + ms + " ms", null, "Ran past its timeout of " + timeoutSeconds + "s"));
        }
        if ("shutdown".equals(stopped)) {
            return end(report, ended("failed", "Stopped after " + ms + " ms", null, "The worker was stopped while the script ran"));
        }

        try {
            return end(report, result.join());
        } catch (RuntimeException crash) {
            // the script could not be read, or the task threw
            Throwable cause = crash.getCause() != null ? crash.getCause() : crash;
            String why = cause.getMessage() != null ? cause.getMessage() : cause.toString();
            log.add("ERROR", why);
            return end(report, ended("failed", null, null, why));
        }
    }

    private static Map<String, Object> ended(String status, String summary, Object outputs, String error) {
        Map<String, Object> done = Runs.object("status", status);
        if (summary != null) done.put("summary", summary);
        if (outputs != null) done.put("outputs", outputs);
        if (error != null) done.put("error", error.length() > MAX_ERROR ? error.substring(0, MAX_ERROR) : error);
        return done;
    }

    /** The last lines, then how the run ended. */
    private String end(Report report, Map<String, Object> done) {
        for (int attempt = 1; attempt <= 3 && report.lost == null; attempt++) {
            report.send();
            if (report.log.isEmpty() || !report.pause()) break;
        }
        if (report.lost != null) return "ended " + Runs.string(done, "status") + ", but srun said: " + report.lost;

        String status = Runs.string(done, "status");
        for (int attempt = 1; attempt <= 4; attempt++) {
            Api.Answer answer;
            try {
                answer = srun.post("/runs/" + report.id + "/done", done, CALL);
            } catch (IOException e) {
                say.accept(report.id + ": srun did not take the end of the run (" + e + ")");
                if (!report.pause()) break;
                continue;
            } catch (InterruptedException e) {
                break;
            }
            if (answer.ok()) return status + (done.get("summary") instanceof String summary ? " (" + summary + ")" : "");
            if (answer.status() == 409 || answer.status() == 404) return status + ", but srun said: " + answer.message();
            if (answer.status() == 413 && done.containsKey("outputs")) {
                done.put("outputs", Runs.tooLarge(0).value());      // srun counts otherwise than this worker did
                continue;
            }
            if (answer.status() < 500 && answer.status() != 429) return status + ", but srun refused it: " + answer.message();
            say.accept(report.id + ": srun did not take the end of the run (" + answer.message() + ")");
            if (!report.pause()) break;
        }
        return status + ", but srun was not told: it will see the run go silent";
    }

    /** What srun is told while the script runs. */
    private final class Report {
        final String id;
        final LogBuffer log;
        volatile long last = System.nanoTime();      // the last call srun took; taking the run counts as one
        volatile String lost;               // srun's words once the run is no longer this worker's
        boolean hurry;                      // the worker is stopping: do not wait

        Report(String id, LogBuffer log) {
            this.id = id;
            this.log = log;
        }

        /**
         * Sends the lines waiting, a batch a call. With no line, a call still goes when the
         * last one is {@code keep} old: it keeps the run.
         */
        void send() {
            while (lost == null) {
                LogBuffer.Batch batch = log.next();
                if (batch.isEmpty() && System.nanoTime() - last < timing.keep() * 1_000_000L) return;
                List<Object> lines = new ArrayList<>();
                for (LogBuffer.Line line : batch.lines()) {
                    lines.add(Runs.object("level", line.level(), "message", line.message(), "at", line.at()));
                }
                Api.Answer answer;
                try {
                    answer = srun.post("/runs/" + id + "/logs", Runs.object("lines", lines), CALL);
                } catch (IOException e) {
                    say.accept(id + ": srun did not take the log (" + e + "); its lines wait");
                    return;
                } catch (InterruptedException e) {
                    hurry = true;
                    return;
                }
                if (answer.status() == 409 || answer.status() == 404) {
                    lost = answer.message();        // cancelled, timed out, or another worker's
                    return;
                }
                if (answer.status() == 400 || answer.status() == 413) {
                    say.accept(id + ": srun refused " + batch.lines().size() + " log lines (" + answer.message() + "); dropped");
                    log.sent(batch);
                    continue;
                }
                if (!answer.ok()) {
                    say.accept(id + ": srun did not take the log (" + answer.message() + "); its lines wait");
                    return;
                }
                last = System.nanoTime();
                log.sent(batch);
                if (batch.isEmpty()) return;
            }
        }

        /**
         * Keeps a call open that sends nothing and waits: srun answers it with 409 as soon as
         * the run is cancelled or given up. A srun that does not wait is asked again only
         * every {@code keep}.
         */
        void listen(Thread script) {
            while (lost == null && script.isAlive()) {
                long asked = System.nanoTime();
                try {
                    Api.Answer answer = srun.post("/runs/" + id + "/logs",
                            Runs.object("lines", List.of(), "waitSeconds", LISTEN_SECONDS), LISTEN);
                    if (answer.status() == 409 || answer.status() == 404) {
                        if (lost == null) lost = answer.message();
                        return;
                    }
                    if (answer.ok()) last = System.nanoTime();
                    if (System.nanoTime() - asked < 1_000_000_000L) Thread.sleep(timing.keep());
                } catch (IOException e) {
                    try {
                        Thread.sleep(timing.keep());
                    } catch (InterruptedException over) {
                        return;
                    }
                } catch (InterruptedException over) {
                    return;
                }
            }
        }

        /** Waits before another try; false when there is no time to. */
        boolean pause() {
            if (hurry) return false;
            try {
                Thread.sleep(timing.retry());
                return true;
            } catch (InterruptedException e) {
                hurry = true;
                return false;
            }
        }
    }
}

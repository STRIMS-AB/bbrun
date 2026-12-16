package org.bbrun;

import org.bbrun.config.ConfigurationException;
import org.bbrun.interpreter.Call;
import org.bbrun.interpreter.ExecutionResult;
import org.bbrun.interpreter.LogCollector;
import org.bbrun.interpreter.ScriptOutput;
import org.bbrun.runtime.ServiceHandler;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Host services as a platform's worker gives them to the scripts it runs: an engine that reads
 * no files and no environment, with services in Java that answer or refuse.
 */
class PlatformServicesTest {

    @TempDir
    Path dir;

    /** What a service was asked: the operation and the arguments as the handler got them. */
    private final List<String> asked = new CopyOnWriteArrayList<>();

    /** The engine as a worker makes it: no files, no environment, its services. */
    private static IntegrationEngine.Builder worker() {
        return IntegrationEngine.create().env(Map.of()).noFiles();
    }

    private static ExecutionResult run(IntegrationEngine engine, String script, List<String> lines) {
        return engine.execute(script, Map.of(), Map.of(), (level, message) -> lines.add(level + " " + message));
    }

    private static ExecutionResult run(IntegrationEngine engine, String script) {
        return run(engine, script, new ArrayList<>());
    }

    @Test
    void theHandlerGetsTheOperationAndTheArgumentsAsTheScriptWroteThem() {
        List<List<Object>> args = new ArrayList<>();
        IntegrationEngine engine = worker().service("kfig", (op, a) -> {
            asked.add(op);
            args.add(a);
            return Map.of();
        }).build();
        ExecutionResult r = run(engine, """
                kfig.get("payments/limit")
                kfig.set("payments/limit", {"n": 5, "rate": 0.5, "on": true, "none": null, "list": [1, "x"]})
                kfig.list()
                """);
        assertTrue(r.isSuccess(), r.errorMessage());
        assertEquals(List.of("get", "set", "list"), asked);
        assertEquals(List.of("payments/limit"), args.get(0));
        Map<?, ?> value = (Map<?, ?>) args.get(1).get(1);
        assertEquals(5L, value.get("n"), "a whole number is a Long");
        assertEquals(0.5, value.get("rate"));
        assertEquals(true, value.get("on"));
        assertTrue(value.containsKey("none") && value.get("none") == null, "a null member is kept");
        assertEquals(List.of(1L, "x"), value.get("list"));
        assertEquals(List.of(), args.get(2), "no arguments is an empty list");
    }

    @Test
    void whatTheHandlerReturnsIsTheBodyAndNothingIs204() {
        IntegrationEngine engine = worker().service("pressi", (op, a) -> switch (op) {
            case "list" -> List.of(Map.of("key", "docs/a"), Map.of("key", "docs/b"));
            case "text" -> "plain text";
            default -> null;
        }).build();
        ExecutionResult r = run(engine, """
                let docs = pressi.list("docs")
                assert response.status == 200
                assert pluck(docs, "key") == ["docs/a", "docs/b"]
                assert pressi.text() == "plain text"
                pressi.delete("docs/a")
                assert response.status == 204 : "nothing to say"
                assert response.body == null
                assert response.headers == {}
                assert response.time >= 0
                """);
        assertTrue(r.isSuccess(), r.errorMessage());
    }

    @Test
    void numbersOfEveryJavaKindAddAndCompare() {
        IntegrationEngine engine = worker().service("tser", (op, a) -> {
            Map<String, Object> answer = new HashMap<>();
            answer.put("int", 5);
            answer.put("long", 5_000_000_000L);
            answer.put("double", 2.5);
            answer.put("decimal", new BigDecimal("1.25"));
            answer.put("big", new BigInteger("12"));
            return answer;
        }).build();
        ExecutionResult r = run(engine, """
                let p = tser.latest("cpu")
                assert p.int + 1 == 6
                assert p.long > p.int
                assert p.double * 2 == 5
                assert p.decimal + 0.75 == 2
                assert p.big == 12
                assert p.int == 5.0 : "equal by value"
                """);
        assertTrue(r.isSuccess(), r.errorMessage());
    }

    @Test
    void aRefusalAnswersItsStatusAndAMessageAndTheScriptGoesOn() {
        IntegrationEngine engine = worker().service("q10", (op, a) -> {
            int status = ((Number) a.get(0)).intValue();
            throw new ServiceHandler.ServiceException(status, "refused with " + status);
        }).build();
        ExecutionResult r = run(engine, """
                let seen = []
                for status in [400, 403, 404, 409] {
                    q10.send(status)
                    seen = seen + [response.status]
                    assert response.body == {"message": "refused with " + status}
                }
                return seen
                """);
        assertTrue(r.isSuccess(), r.errorMessage());
        assertEquals(List.of(400, 403, 404, 409), r.value());
    }

    @Test
    void anyOtherExceptionAnswers500WithItsMessage() {
        IntegrationEngine engine = worker().service("zbyte", (op, a) -> { throw new IllegalStateException("store unreachable"); }).build();
        ExecutionResult r = run(engine, """
                zbyte.put("files/a.txt", "x")
                return {"status": response.status, "message": response.body.message}
                """);
        assertTrue(r.isSuccess(), r.errorMessage());
        assertEquals(Map.of("status", 500, "message", "store unreachable"), r.value());
    }

    @Test
    void aServiceIsAValueThatFunctionsStepsAndCleanupsReach() {
        IntegrationEngine engine = worker().service("kfig", (op, a) -> {
            asked.add(op + a);
            return Map.of("ok", true);
        }).build();
        ExecutionResult r = run(engine, """
                function setUp(settings, key) {
                    settings.set(key, 1)
                    cleanup {
                        settings.delete(key)
                    }
                }
                setUp(kfig, "a/b")
                step "reads it back" {
                    assert kfig.get("a/b").ok
                }
                """);
        assertTrue(r.isSuccess(), r.errorMessage());
        assertEquals(List.of("set[a/b, 1]", "get[a/b]", "delete[a/b]"), asked, "the cleanup runs last");
    }

    @Test
    void everyCallIsLoggedAndCountedWithThePathAsWritten() {
        IntegrationEngine engine = worker()
                .service("kfig", (op, a) -> Map.of())
                .service("srun", (op, a) -> { throw new ServiceHandler.ServiceException(409, "busy"); })
                .build();
        List<String> lines = new ArrayList<>();
        ExecutionResult r = run(engine, """
                let key = "limit"
                kfig.get("payments/${key}")
                kfig.set({"key": "x"})
                srun.call("batch")
                """, lines);
        assertTrue(r.isSuccess(), r.errorMessage());
        List<String> calls = lines.stream().filter(l -> l.startsWith("CALL ")).toList();
        assertEquals(3, calls.size(), lines.toString());
        assertTrue(calls.get(0).matches("CALL kfig\\.get payments/limit → 200 \\(\\d+ ms\\)"), calls.get(0));
        assertTrue(calls.get(1).matches("CALL kfig\\.set → 200 \\(\\d+ ms\\)"), "an argument that is not text is not shown: " + calls.get(1));
        assertTrue(calls.get(2).matches("CALL srun\\.call batch → 409 \\(\\d+ ms\\)"), calls.get(2));
        assertEquals(3, r.requestCount());
        List<Call> recorded = r.calls();
        assertEquals(List.of("kfig GET payments/${key} 200", "kfig SET null 200", "srun CALL batch 409"),
                recorded.stream().map(c -> c.resource() + " " + c.operation() + " " + c.path() + " " + c.status()).toList(),
                "a path is recorded before ${...} is filled in, so the calls of one line count together");
    }

    @Test
    void aCancelThatComesDuringACallStopsTheScriptBeforeItsNextStatement() {
        IntegrationEngine engine = worker().service("srun", (op, a) -> {
            asked.add(op);
            Thread.currentThread().interrupt(); // what Future.cancel(true) does to the running script
            return Map.of();
        }).build();
        List<String> lines = new ArrayList<>();
        try {
            ExecutionResult r = run(engine, "srun.call(\"batch\")\nprint \"never\"\nsrun.call(\"again\")", lines);
            assertFalse(r.isSuccess());
            assertEquals("Cancelled before line 2", r.errorMessage());
            assertEquals(List.of("call"), asked);
            assertFalse(lines.contains("INFO never"), lines.toString());
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void aSleepingScriptStopsWhenItsThreadIsInterrupted() throws Exception {
        CountDownLatch sleeping = new CountDownLatch(1);
        IntegrationEngine engine = worker().service("signal", (op, a) -> { sleeping.countDown(); return null; }).build();
        AtomicReference<ExecutionResult> result = new AtomicReference<>();
        List<String> lines = new CopyOnWriteArrayList<>();
        Thread runner = new Thread(() -> result.set(run(engine, "signal.ready()\nsleep(60000)\nprint \"never\"", lines)));
        runner.start();
        assertTrue(sleeping.await(10, TimeUnit.SECONDS));
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (runner.getState() != Thread.State.TIMED_WAITING && System.nanoTime() < deadline) {
            Thread.onSpinWait(); // until the script is inside sleep(), not before it
        }
        runner.interrupt();
        runner.join(10_000);
        assertFalse(runner.isAlive(), "the sleep ended at the interrupt");
        assertFalse(result.get().isSuccess());
        assertTrue(result.get().errorMessage().contains("Cancelled while sleeping"), result.get().errorMessage());
        assertFalse(lines.contains("INFO never"));
    }

    @Test
    void runsOfOneEngineAtTheSameTimeKeepTheirOwnVariables() throws Exception {
        CyclicBarrier together = new CyclicBarrier(2);
        IntegrationEngine engine = worker().service("q10", (op, a) -> {
            try {
                together.await(10, TimeUnit.SECONDS); // both runs are inside a call at once
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
            return a.get(0);
        }).build();
        String script = """
                let mine = request.n
                q10.send(mine)
                return [mine, response.body]
                """;
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<ExecutionResult> one = pool.submit(() -> engine.execute(script, Map.of("n", 1), Map.of(), ScriptOutput.NONE));
            Future<ExecutionResult> two = pool.submit(() -> engine.execute(script, Map.of("n", 2), Map.of(), ScriptOutput.NONE));
            assertEquals(List.of(1, 1), one.get(20, TimeUnit.SECONDS).value());
            assertEquals(List.of(2, 2), two.get(20, TimeUnit.SECONDS).value());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void aRunStartsWithNothingOfTheRunBefore() {
        IntegrationEngine engine = worker().service("kfig", (op, a) -> Map.of("v", 1)).build();
        assertTrue(run(engine, "let leftover = 1\nkfig.get(\"a\")\nstatus(201)").isSuccess());
        ExecutionResult next = run(engine, "return [leftover, response]");
        assertTrue(next.isSuccess(), next.errorMessage());
        assertEquals(Arrays.asList(null, null), next.value());
        assertNull(next.statusCode(), "no status of the run before");
    }

    @Test
    void theRequestAndTheContextAreTheScriptsOwnCopies() {
        Map<String, Object> request = new HashMap<>(Map.of("n", 1));
        Map<String, Object> context = new HashMap<>(Map.of("job", "nightly", "runId", "r1", "projectId", "shop", "environment", "dev"));
        ExecutionResult r = worker().build().execute("""
                request.n = 2
                context.extra = true
                return [request.n, context.job, context.runId, context.projectId, context.environment]
                """, request, context, ScriptOutput.NONE);
        assertTrue(r.isSuccess(), r.errorMessage());
        assertEquals(List.of(2L, "nightly", "r1", "shop", "dev"), r.value());
        assertEquals(Map.of("n", 1), request, "the host's map stays as it was");
        assertFalse(context.containsKey("extra"));
    }

    @Test
    void aNameIsEitherAServiceOrAResourceNeverBoth() throws Exception {
        ConfigurationException twice = assertThrows(ConfigurationException.class,
                () -> worker().service("kfig", (op, a) -> null).service("kfig", (op, a) -> null));
        assertEquals("Duplicate resource name: 'kfig'", twice.getMessage());
        assertThrows(ConfigurationException.class,
                () -> worker().resource(IntegrationEngine.mockResource("kfig")).service("kfig", (op, a) -> null),
                "a service cannot take a resource's name");
        assertThrows(ConfigurationException.class,
                () -> worker().service("kfig", (op, a) -> null).resource(IntegrationEngine.mockResource("kfig")),
                "nor a resource a service's");
        assertThrows(ConfigurationException.class,
                () -> worker().definedIn(Files.writeString(dir.resolve("bbrun.yaml"),
                        "defaultEnvironment: t\nenvironments:\n  t:\n    resources:\n      kfig: { type: mock }\n"))
                        .service("kfig", (op, a) -> null).build(),
                "nor a resource of the configuration file");

        IntegrationEngine engine = worker().service("kfig", (op, a) -> null).build();
        assertTrue(engine.hasResource("kfig"));
        assertFalse(engine.hasResource("q10"));
        ConfigurationException run = assertThrows(ConfigurationException.class, () -> engine.execute("return 1", Map.of(), Map.of(),
                ScriptOutput.NONE, List.of(IntegrationEngine.mockResource("kfig").definition())));
        assertEquals("Duplicate resource name: 'kfig': the engine has one already, and a run adds resources, it replaces none", run.getMessage());
    }

    @Test
    void aWorkersScriptReadsNoFilesAndNoEnvironment() {
        IntegrationEngine engine = worker().build();
        ExecutionResult files = run(engine, "readText(\"secrets.txt\")");
        assertFalse(files.isSuccess());
        ExecutionResult env = run(engine, "return [env(\"HOME\"), env(\"HOME\", \"none\")]");
        assertTrue(env.isSuccess(), env.errorMessage());
        assertEquals(Arrays.asList(null, "none"), env.value());
    }

    @Test
    void aSinkThatFailsDoesNotStopTheOthersOrTheScript() {
        LogCollector collected = new LogCollector();
        ScriptOutput broken = (level, message) -> { throw new IllegalStateException("disk full"); };
        ExecutionResult r = worker().build().execute("print \"one\"\nwarn false : \"two\"\nreturn 3", Map.of(), Map.of(),
                ScriptOutput.both(broken, collected));
        assertTrue(r.isSuccess(), r.errorMessage());
        assertEquals(List.of("INFO", "WARN", "DONE"), collected.entries().stream().map(e -> e.level()).toList());
        assertEquals("one", collected.entries().get(0).message());
        assertEquals(3L, r.value());
    }

    @Test
    void aRunWithNoOutputStillGivesItsWholeResult() {
        ExecutionResult r = worker().service("kfig", (op, a) -> Map.of()).build().execute("""
                goal "set a limit"
                step "set" {
                    kfig.set("a", 1)
                    assert response.status == 200
                }
                warn false : "noted"
                """, Map.of(), Map.of(), ScriptOutput.NONE);
        assertTrue(r.isSuccess(), r.errorMessage());
        assertEquals(List.of("set a limit"), r.goals());
        assertEquals(1, r.steps().size());
        assertEquals(List.of("noted"), r.warnings());
        assertEquals(1, r.passedAssertions());
        assertEquals(1, r.requestCount());
    }
}

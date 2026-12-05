package org.bbrun.worker;

import org.bbrun.IntegrationEngine;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A whole run against a stand-in srun: what the worker sends, when, and when it stops. */
class RunTaskTest {

    private static final String KEY = "sk_test_0123456789abcdef";
    // lines every 50 ms; a call at least every 300 ms; 2 s for an interrupted script; 50 ms between tries
    private static final RunTask.Timing FAST = new RunTask.Timing(50, 300, 2_000, 50);

    @TempDir
    Path folder;
    private FakeSrun srun;
    private IntegrationEngine engine;
    private RunTask task;
    private final List<String> said = new CopyOnWriteArrayList<>();
    private final AtomicBoolean stopNow = new AtomicBoolean();

    @BeforeEach
    void start() throws IOException {
        Files.writeString(folder.resolve("bbrun.yaml"), """
                defaultEnvironment: here
                environments:
                  here:
                    resources:
                      shopApi:
                        type: mock
                        routes:
                          - method: get
                            path: /products/P100
                            status: 200
                            data: { id: P100, name: Travel mug, stock: 12 }
                          - method: get
                            path: /big
                            status: 200
                            data: { blob: "%s" }
                """.formatted("x".repeat(70_000)));
        srun = new FakeSrun();
        Files.writeString(folder.resolve("secret.txt"), "the worker's own");
        // as `bbrun worker` builds it: scripts see no file and no variable of the machine
        engine = IntegrationEngine.fromConfig(folder.resolve("bbrun.yaml")).noFiles().env(Map.of()).build();
        task = worker(engine, null);
    }

    private RunTask worker(IntegrationEngine scripts, Task tasks) {
        return new RunTask(new Api(srun.url() + "/shop/prd/api", KEY), new Runs.Where("shop", "prd", "private", "onprem-1", "dc1-a"),
                scripts, tasks, FAST, stopNow::get, said::add);
    }

    @AfterEach
    void stop() {
        srun.close();
    }

    /** A run of a bbrun job with {@code script}; of a task when it is null. */
    private static Map<String, Object> run(String script, int timeoutSeconds) {
        Map<String, Object> run = Runs.object("id", "run_abc", "job", "stock/check", "jobName", "Stock check", "trigger", "manual",
                "attempt", 1, "scheduledAt", 1793880900000L, "timeoutSeconds", timeoutSeconds);
        run.put("kind", script != null ? "bbrun" : "task");
        run.put("payload", Runs.object("sku", "P100"));
        if (script != null) run.put("script", script);
        return run;
    }

    @Test
    void aScriptRunsAgainstALocalResourceAndItsLogAndValueReachSrun() {
        String how = task.run(run("""
                step "Look at the product" {
                    shopApi.get("/products/" + request.sku)
                    assert response.status == 200
                }
                print "stock of " + response.body.name + ": " + response.body.stock
                return { "sku": response.body.id, "stock": response.body.stock, "run": context.runId, "zone": context.zone }
                """, 60));

        Map<String, Object> done = srun.done();
        assertNotNull(done);
        assertEquals("succeeded", Runs.string(done, "status"));
        assertTrue(Runs.string(done, "summary").matches("\\d+ ms, 1 assertions passed"), Runs.string(done, "summary"));
        assertEquals(Runs.object("sku", "P100", "stock", 12, "run", "run_abc", "zone", "onprem-1"), Runs.asObject(done.get("outputs")));
        assertNull(done.get("error"));
        assertTrue(how.startsWith("succeeded"), how);

        List<String> log = srun.log();
        assertEquals("INFO Step: Look at the product", log.get(0));
        assertTrue(log.get(1).startsWith("DEBUG shopApi.get /products/P100 → 200"), log.get(1));
        assertEquals("INFO stock of Travel mug: 12", log.get(2));
        assertTrue(log.getLast().startsWith("INFO Done: passed"), log.getLast());

        assertEquals("/shop/prd/api/runs/run_abc/done", srun.calls.getLast().path(), "done comes last, after every line");
        assertTrue(srun.calls.stream().allMatch(call -> KEY.equals(call.key())));
        assertTrue(said.stream().noneMatch(line -> line.contains(KEY)));
    }

    @Test
    void aTaskOfTheHostsOwnFailsOnAWorkerGivenNoneAndSaysWhichTasksItKnows() {
        // The payload of a job made for a host's own Java names no task this worker knows
        task.run(run(null, 60));
        Map<String, Object> done = srun.done();
        assertEquals("failed", Runs.string(done, "status"));
        assertEquals("This worker knows the tasks query and describe, and the run's payload names none: "
                + "a task's payload names it, \"task\": \"query\" or \"task\": \"describe\"", Runs.string(done, "error"));
        assertEquals(List.of("ERROR " + Runs.string(done, "error")), srun.log());

        srun.calls.clear();
        Map<String, Object> export = run(null, 60);
        export.put("payload", Runs.object("task", "export", "merchant", "acme"));
        task.run(export);
        assertEquals("This worker knows the tasks query and describe, not export", Runs.string(srun.done(), "error"));
    }

    @Test
    void aWorkerGivenATaskOfItsOwnHandsItEveryTaskWithItsPayloadUntouched() {
        // The names the worker's own tasks have are the host's to use: its Task gets them like any payload
        List<Map<String, Object>> got = new CopyOnWriteArrayList<>();
        RunTask own = worker(engine, (payload, context, log) -> {
            got.add(payload);
            return Runs.object("got", payload, "job", context.get("job"));
        });
        List<Map<String, Object>> payloads = List.of(
                Runs.object("task", "describe"),
                Runs.object("task", "query", "query", Runs.object("name", "orders_rows")),
                Runs.object("task", "query", "query", Runs.object("resource", "orders/db", "select", "delete from orders",
                        "fields", List.of(Runs.object("name", "rows", "type", "number")))),
                Runs.object("task", "export", "merchant", "acme"),
                Runs.object("merchant", "acme"));
        for (Map<String, Object> payload : payloads) {
            srun.calls.clear();
            Map<String, Object> run = run(null, 60);
            run.put("payload", payload);
            own.run(run);
            Map<String, Object> done = srun.done();
            assertEquals("succeeded", Runs.string(done, "status"), String.valueOf(done));
            assertEquals(Runs.object("got", payload, "job", "stock/check"), Runs.asObject(done.get("outputs")),
                    "the host's task answered, with the payload as srun handed it");
            assertEquals(List.of(), srun.log(), "the worker's own tasks said nothing");
        }
        assertEquals(payloads, got);

        // And without scripts too: a task is the host's whatever the worker runs else
        srun.calls.clear();
        RunTask tasksOnly = worker(null, (payload, context, log) -> payload.get("task"));
        Map<String, Object> describe = run(null, 60);
        describe.put("payload", Runs.object("task", "describe"));
        tasksOnly.run(describe);
        assertEquals("describe", srun.done().get("outputs"));
    }

    @Test
    void aScriptFailsOnAWorkerThatDoesTasksOnlyAndSaysWhy() {
        worker(null, (payload, context, log) -> "never").run(run("return 1", 60));
        Map<String, Object> done = srun.done();
        assertEquals("failed", Runs.string(done, "status"));
        assertEquals("This worker runs no scripts and the job is a bbrun script: give the job a pool whose workers run scripts",
                Runs.string(done, "error"));
    }

    @Test
    void aTaskIsDoneInJavaWithTheRunsPayloadAndItsValueIsTheOutputs() {
        String how = worker(engine, (payload, context, log) -> {
            log.line("INFO", "counting " + payload.get("sku"));
            log.line("DEBUG", "asked the warehouse");
            return Map.of("sku", payload.get("sku"), "stock", 12, "run", context.get("runId"), "pool", context.get("pool"));
        }).run(run(null, 60));

        Map<String, Object> done = srun.done();
        assertEquals("succeeded", Runs.string(done, "status"));
        assertEquals(Runs.object("sku", "P100", "stock", 12, "run", "run_abc", "pool", "private"), Runs.asObject(done.get("outputs")));
        assertTrue(Runs.string(done, "summary").matches("\\d+ ms"), Runs.string(done, "summary"));
        assertEquals(List.of("INFO counting P100", "DEBUG asked the warehouse"), srun.log());
        assertTrue(how.startsWith("succeeded"), how);
    }

    @Test
    void aTaskThatThrowsFailsTheRunWithItsMessage() {
        worker(null, (payload, context, log) -> {
            throw new IllegalStateException("The warehouse is closed");
        }).run(run(null, 60));
        Map<String, Object> done = srun.done();
        assertEquals("failed", Runs.string(done, "status"));
        assertEquals("The warehouse is closed", Runs.string(done, "error"));
        assertEquals(List.of("ERROR The warehouse is closed"), srun.log());
    }

    @Test
    void aCancelledTaskIsInterrupted() {
        srun.answer(call -> call.listens()
                ? FakeSrun.Answer.refused(409, "Run run_abc was cancelled: stop it") : FakeSrun.Answer.OK);
        AtomicBoolean interrupted = new AtomicBoolean();
        long started = System.currentTimeMillis();
        worker(null, (payload, context, log) -> {
            try {
                Thread.sleep(30_000);
            } catch (InterruptedException stop) {
                interrupted.set(true);
                throw stop;
            }
            return "never";
        }).run(run(null, 60));
        assertTrue(System.currentTimeMillis() - started < 3_000, "the task was interrupted, not waited for");
        assertTrue(interrupted.get());
        assertNull(srun.done(), "a cancelled run is not ended by its worker");
    }

    @Test
    void aScriptSeesNoFileAndNoVariableOfTheWorkersMachine() {
        task.run(run("""
                return { "home": env("HOME", "nothing"), "path": env("PATH", "nothing") }
                """, 60));
        assertEquals(Runs.object("home", "nothing", "path", "nothing"), Runs.asObject(srun.done().get("outputs")));

        srun.calls.clear();
        task.run(run("return readText(\"" + folder.resolve("secret.txt").toString().replace("\\", "/") + "\")", 60));
        Map<String, Object> done = srun.done();
        assertEquals("failed", Runs.string(done, "status"));
        assertTrue(Runs.string(done, "error").contains("scripts read no files here"), Runs.string(done, "error"));
        assertFalse(srun.calls.toString().contains("the worker's own"));
    }

    @Test
    void aResourceThatIsNotInBbrunYamlFailsTheRunByName() {
        task.run(run("""
                ledger.get("/accounts")
                return response.body
                """, 60));
        Map<String, Object> done = srun.done();
        assertEquals("failed", Runs.string(done, "status"));
        assertTrue(Runs.string(done, "error").contains("ledger"), Runs.string(done, "error"));
        assertNull(done.get("outputs"));
        assertTrue(srun.log().stream().anyMatch(line -> line.startsWith("ERROR") && line.contains("ledger")), srun.log().toString());
    }

    @Test
    void aScriptBbrunCannotReadFailsTheRun() {
        task.run(run("this is not ( bbrun", 60));
        Map<String, Object> done = srun.done();
        assertEquals("failed", Runs.string(done, "status"));
        assertFalse(Runs.string(done, "error").isBlank());
        assertTrue(srun.log().stream().anyMatch(line -> line.startsWith("ERROR")));
    }

    @Test
    void aFailedAssertionFailsTheRunWithItsWords() {
        task.run(run("""
                shopApi.get("/products/P100")
                assert response.body.stock > 100 : "stock is too low"
                """, 60));
        Map<String, Object> done = srun.done();
        assertEquals("failed", Runs.string(done, "status"));
        assertTrue(Runs.string(done, "error").contains("stock is too low"), Runs.string(done, "error"));
        assertTrue(Runs.string(done, "summary").endsWith("0 assertions passed, 1 failed"), Runs.string(done, "summary"));
    }

    @Test
    void aSilentScriptKeepsItsRunWithEmptyLogCalls() {
        long started = System.currentTimeMillis();
        task.run(run("""
                sleep(1100)
                return "done"
                """, 60));
        long took = System.currentTimeMillis() - started;
        assertEquals("succeeded", Runs.string(srun.done(), "status"));
        assertEquals("done", srun.done().get("outputs"));

        // The call that listens keeps the run; this srun answers it at once, so it comes back each 300 ms
        List<FakeSrun.Call> silent = srun.calls.stream().filter(call -> call.listens() && call.lines().isEmpty()).toList();
        assertTrue(silent.size() >= 2 && silent.size() <= took / 300 + 2,
                silent.size() + " empty log calls in " + took + " ms, one each 300 ms");
        long last = started;
        for (FakeSrun.Call call : srun.calls) {
            assertTrue(call.at() - last < 1_000, "srun heard nothing for " + (call.at() - last) + " ms");
            last = call.at();
        }
    }

    @Test
    void aCancelledRunStopsItsScriptAndSaysNothingMore() {
        // srun takes the first line, and answers the call that brings the second with the cancel
        srun.answer(call -> call.logs() && brings(call, "second")
                ? FakeSrun.Answer.refused(409, "Run run_abc was cancelled: stop it") : FakeSrun.Answer.OK);
        long started = System.currentTimeMillis();
        String how = task.run(run("""
                print "first"
                sleep(500)
                print "second"
                sleep(30000)
                print "never"
                return "never"
                """, 60));
        long took = System.currentTimeMillis() - started;

        assertTrue(took < 10_000, "the script was interrupted, not waited for: " + took + " ms");
        assertNull(srun.done(), "a cancelled run is not ended by its worker");
        assertEquals("stopped, srun said: 409 Run run_abc was cancelled: stop it", how);
        assertTrue(brings(srun.logCalls().getLast(), "second"), "no call with lines after the 409");
        assertFalse(srun.log().contains("INFO never"), srun.log().toString());
    }

    private static boolean brings(FakeSrun.Call call, String message) {
        return call.lines().stream().anyMatch(line -> message.equals(Runs.string(line, "message")));
    }

    @Test
    void aCancelIsHeardByTheCallThatListens() {
        // The calls with lines are taken; the one that only listens is answered with the cancel
        srun.answer(call -> call.listens()
                ? FakeSrun.Answer.refused(409, "Run run_abc was cancelled: stop it") : FakeSrun.Answer.OK);
        long started = System.currentTimeMillis();
        String how = task.run(run("""
                print "started"
                sleep(30000)
                return "never"
                """, 60));
        long took = System.currentTimeMillis() - started;

        assertTrue(took < 3_000, "the script was interrupted, not waited for: " + took + " ms");
        assertNull(srun.done(), "a cancelled run is not ended by its worker");
        assertEquals("stopped, srun said: 409 Run run_abc was cancelled: stop it", how);
        FakeSrun.Call listening = srun.calls.stream().filter(FakeSrun.Call::listens).findFirst().orElseThrow();
        assertEquals(25, Runs.integer(listening.body(), "waitSeconds", 0));
        assertTrue(listening.lines().isEmpty(), "it sends no line");
    }

    @Test
    void aScriptPastItsTimeoutIsInterruptedAndTheRunFails() {
        long started = System.currentTimeMillis();
        task.run(run("""
                print "started"
                sleep(30000)
                return "never"
                """, 1));
        long took = System.currentTimeMillis() - started;

        assertTrue(took >= 1_000 && took < 4_000, took + " ms");
        Map<String, Object> done = srun.done();
        assertEquals("failed", Runs.string(done, "status"));
        assertEquals("Ran past its timeout of 1s", Runs.string(done, "error"));
        assertNull(done.get("outputs"));
        assertTrue(srun.log().contains("ERROR Stopped: ran past its timeout of 1s"), srun.log().toString());
    }

    @Test
    void aStoppingWorkerInterruptsTheScriptAndFailsTheRun() {
        stopNow.set(true);
        task.run(run("sleep(30000)", 60));
        Map<String, Object> done = srun.done();
        assertEquals("failed", Runs.string(done, "status"));
        assertEquals("The worker was stopped while the script ran", Runs.string(done, "error"));
    }

    @Test
    void linesSrunDidNotTakeAreSentAgainAndNoneTwice() {
        AtomicInteger logCalls = new AtomicInteger();
        srun.answer(call -> call.logs() && logCalls.incrementAndGet() <= 2
                ? FakeSrun.Answer.refused(503, "srun is restarting") : FakeSrun.Answer.OK);
        task.run(run("""
                print "one"
                sleep(120)
                print "two"
                return 2
                """, 60));
        assertEquals("succeeded", Runs.string(srun.done(), "status"));
        List<String> taken = srun.calls.stream().filter(FakeSrun.Call::logs).skip(2).flatMap(call -> call.lines().stream())
                .map(line -> Runs.string(line, "message")).filter(message -> !message.startsWith("Done")).toList();
        assertEquals(List.of("one", "two"), taken);
        assertTrue(said.stream().anyMatch(line -> line.contains("503 srun is restarting")), said.toString());
    }

    /** A call of Kombi's: an operation's script, with the request and the context it sees on the node. */
    private static Map<String, Object> call(String script) {
        Map<String, Object> run = Runs.object("id", "run_call", "jobName", "GET /products/{sku} of shop/catalog", "trigger", "kombi",
                "attempt", 1, "timeoutSeconds", 10, "kind", "bbrun", "script", script);
        run.put("payload", Runs.object("method", "GET", "path", "/products/P100", "params", Runs.object("sku", "P100"),
                "query", Runs.object(), "headers", Runs.object("x-trace", "t1"), "body", null));
        run.put("context", Runs.object("projectId", "shop", "environment", "prd", "api", "shop/catalog", "operation", "get_product",
                "caller", "storefront", "zone", "eu", "host", "kombi.dev"));
        return run;
    }

    @Test
    void aCallOfKombisSeesItsRequestAndContextAndAnswersWithStatusAndHeaders() {
        task.run(call("""
                shopApi.get("/products/" + request.params.sku)
                status(201)
                header("X-Stock", "" + response.body.stock)
                return { "name": response.body.name, "api": context.api, "caller": context.caller, "zone": context.zone,
                         "trace": request.headers["x-trace"], "worker": context.worker, "pool": context.pool, "run": context.runId }
                """));
        Map<String, Object> done = srun.done();
        assertEquals("succeeded", Runs.string(done, "status"));
        assertEquals(Runs.object("name", "Travel mug", "api", "shop/catalog", "caller", "storefront", "zone", "eu", "trace", "t1",
                "worker", "dc1-a", "pool", "private", "run", "run_call"), Runs.asObject(done.get("outputs")));
        assertEquals(Runs.object("status", 201, "headers", Runs.object("X-Stock", "12")), Runs.asObject(done.get("response")));
    }

    @Test
    void aCallThatSetsNothingSendsNoResponseAndAJobsRunNeverNeedsOne() {
        task.run(call("return 1"));
        assertNull(srun.done().get("response"));
    }

    @Test
    void aFailedAssertionOfACallIs400WithTheScriptsOwnWordsAndAnotherError500() {
        task.run(call("""
                assert request.params.sku == "P999" : "No such product"
                """));
        Map<String, Object> refused = srun.done();
        assertEquals("failed", Runs.string(refused, "status"));
        assertEquals("No such product", Runs.string(refused, "error"));
        assertEquals(Runs.object("status", 400), Runs.asObject(refused.get("response")));

        srun.calls.clear();
        task.run(call("warehouse.get(\"/stock\")"));
        Map<String, Object> failed = srun.done();
        assertEquals("failed", Runs.string(failed, "status"));
        assertEquals(Runs.object("status", 500), Runs.asObject(failed.get("response")));
    }

    @Test
    void aCallAnswersMoreThanARunKeeps() {
        task.run(call("""
                shopApi.get("/big")
                return response.body
                """));
        Map<String, Object> done = srun.done();
        assertEquals("succeeded", Runs.string(done, "status"));
        assertEquals(70_000, Runs.string(Runs.asObject(done.get("outputs")), "blob").length(), "over 64 KiB, under a call's 1 MiB");
    }

    @Test
    void aValueOver64KiBIsNotSentAndTheRunStillSucceeds() {
        task.run(run("""
                shopApi.get("/big")
                return response.body
                """, 60));
        Map<String, Object> done = srun.done();
        assertEquals("succeeded", Runs.string(done, "status"));
        Map<String, Object> outputs = Runs.asObject(done.get("outputs"));
        assertEquals(true, outputs.get("dropped"));
        assertTrue(Runs.integer(outputs, "bytes", 0) > Runs.MAX_OUTPUT_BYTES);
        assertTrue(srun.log().stream().anyMatch(line -> line.startsWith("WARN The run returned")), srun.log().toString());
    }

    @Test
    void aLongLogGoesInCallsOfAtMost500Lines() {
        task.run(run("""
                for i in 0..1199 {
                    print "line " + i
                }
                return 1200
                """, 60));
        assertEquals("succeeded", Runs.string(srun.done(), "status"));
        assertTrue(srun.logCalls().stream().allMatch(call -> call.lines().size() <= 500));
        List<String> prints = srun.log().stream().filter(line -> line.startsWith("INFO line ")).toList();
        assertEquals(1200, prints.size());
        assertEquals("INFO line 0", prints.getFirst());
        assertEquals("INFO line 1199", prints.getLast());
    }
}

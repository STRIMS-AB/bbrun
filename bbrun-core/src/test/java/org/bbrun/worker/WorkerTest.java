package org.bbrun.worker;

import org.bbrun.json.Json;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What a worker is told, and its loop against a stand-in srun: ask, run, ask again, stop. */
class WorkerTest {

    private static final String KEY = "sk_test_0123456789abcdef";
    private static final Task NOTHING = (payload, context, log) -> null;

    private static Worker.Builder valid() {
        return Worker.at("https://srun.dev/shop/prd/api").key(KEY).pool("dc1").task(NOTHING);
    }

    private static String refused(Worker.Builder builder) {
        return assertThrows(IllegalArgumentException.class, builder::build).getMessage();
    }

    @Test
    void saysWhatIsMissingOrCannotWork() {
        assertEquals("A worker needs srun's address, like https://srun.dev/<project>/<environment>/api",
                refused(Worker.at(" ").key(KEY).pool("dc1").task(NOTHING)));
        assertEquals("A worker needs its API key: a key of the project with the grant JOBS_WORK",
                refused(Worker.at("https://srun.dev/shop/prd/api").pool("dc1").task(NOTHING)));
        assertEquals("A worker needs its pool: the one its jobs name",
                refused(Worker.at("https://srun.dev/shop/prd/api").key(KEY).task(NOTHING)));
        assertEquals("A worker runs scripts (scripts) or tasks (task): give it one",
                refused(Worker.at("https://srun.dev/shop/prd/api").key(KEY).pool("dc1")));
        assertEquals("A pool holds lowercase letters, digits, '_' and '-': DC 1", refused(valid().pool("DC 1")));
        assertEquals("The pool internal is srun's own: name a pool of yours", refused(valid().pool("internal")));
        assertEquals("slots is 1 to 64, not 0", refused(valid().slots(0)));
        assertEquals("slots is 1 to 64, not 65", refused(valid().slots(65)));
        assertEquals("A worker's name is 1 to 96 letters, digits or _ . : @ -, not my worker", refused(valid().name("my worker")));
        assertEquals("The API key holds a space or a character no key has", refused(valid().key("sk test")));
    }

    @Test
    void theKeyTravelsOverHttpsOnly() {
        assertEquals("The address must be https: the API key travels in every call",
                refused(Worker.at("http://srun.example.com/shop/prd/api").key(KEY).pool("dc1").task(NOTHING)));
        Worker.at("http://localhost:8080/shop/prd/api").key(KEY).pool("dc1").task(NOTHING).build();
        Worker.at("http://127.0.0.1:8080/shop/prd/api").key(KEY).pool("dc1").task(NOTHING).build();
        assertEquals("Not an address: srun.dev/shop", refused(Worker.at("srun.dev/shop").key(KEY).pool("dc1").task(NOTHING)));
    }

    @Test
    void kfigsAddressIsCheckedAsSrunsIsAndIsForScripts() {
        org.bbrun.IntegrationEngine engine = org.bbrun.IntegrationEngine.create().build();
        Worker.Builder scripts = Worker.at("https://srun.dev/shop/prd/api").key(KEY).pool("dc1").scripts(engine);

        assertEquals("https://kfig.dev/shop/prd/api", scripts.kfig(" https://kfig.dev/shop/prd/api/ ").build().kfig());
        assertEquals("http://localhost:8443/shop/prd/api", scripts.kfig("http://localhost:8443/shop/prd/api").build().kfig());
        assertEquals("http://127.0.0.1:8443/shop/prd/api", scripts.kfig("http://127.0.0.1:8443/shop/prd/api").build().kfig());
        assertEquals("kfig's address must be https: the API key travels in every call",
                refused(scripts.kfig("http://kfig.example.com/shop/prd/api")));
        assertEquals("Not kfig's address: kfig.dev/shop/prd/api", refused(scripts.kfig("kfig.dev/shop/prd/api")));
        assertEquals("kfig's address ends with /api, like https://kfig.dev/<project>/<environment>/api: https://kfig.dev/shop/prd",
                refused(scripts.kfig("https://kfig.dev/shop/prd")));
        assertEquals("kfig's address ends with /api, like https://kfig.dev/<project>/<environment>/api: https://kfig.dev/shop/prd/api?zone=eu",
                refused(scripts.kfig("https://kfig.dev/shop/prd/api?zone=eu")));
        assertEquals(null, scripts.kfig(null).build().kfig(), "without it the worker takes nothing from kfig");
        assertEquals(null, scripts.kfig(" ").build().kfig());

        assertEquals("kfig gives scripts their resources and this worker runs no scripts: give it scripts, or leave kfig out",
                refused(valid().kfig("https://kfig.dev/shop/prd/api")));
        assertFalse(scripts.kfig("https://kfig.dev/shop/prd/api").build().toString().contains(KEY));
    }

    @Test
    void theKeyIsNeverInWhatIsPrinted() {
        Worker worker = valid().zone("eu-west-1").name("dc1-a").slots(4).build();
        assertEquals("runs of pool dc1 in zone eu-west-1 at https://srun.dev/shop/prd/api, 4 at a time", worker.toString());
        assertEquals("dc1-a", worker.name());
        assertFalse(worker.toString().contains(KEY));
    }

    @Test
    void itAsksRunsWhatItIsGivenAndStopsWhenTold() throws Exception {
        try (FakeSrun srun = new FakeSrun()) {
            AtomicInteger asked = new AtomicInteger();
            srun.answer(call -> {
                if (!call.path().endsWith("/runs/next")) return FakeSrun.Answer.OK;
                if (asked.incrementAndGet() == 1) {
                    return new FakeSrun.Answer(200, Json.write(List.of(Runs.object("id", "run_abc", "job", "stock/count",
                            "kind", "task", "timeoutSeconds", 60, "payload", Runs.object("sku", "P100")))));
                }
                try {
                    Thread.sleep(100);       // a real srun waits for a run; this one would be asked in a tight loop
                } catch (InterruptedException ignored) {
                }
                return new FakeSrun.Answer(200, "[]");
            });
            List<String> said = new CopyOnWriteArrayList<>();
            List<Object> done = new CopyOnWriteArrayList<>();
            Worker.Builder builder = Worker.at(srun.url() + "/shop/prd/api").key(KEY).pool("dc1").zone("eu-west-1").name("dc1-a")
                    .slots(1).version("bbrun/test").log(said::add)
                    .task((payload, context, log) -> {
                        done.add(payload.get("sku") + " in " + context.get("projectId") + "/" + context.get("environment"));
                        return payload;
                    });
            builder.timing = new RunTask.Timing(50, 300, 2_000, 50);
            Worker worker = builder.build();
            Thread running = Thread.ofVirtual().start(() -> {
                try {
                    worker.run();
                } catch (InterruptedException ignored) {
                }
            });
            long until = System.currentTimeMillis() + 5_000;
            while (srun.done() == null && System.currentTimeMillis() < until) Thread.sleep(20);
            worker.stop();
            running.join(5_000);

            assertFalse(running.isAlive(), "run() returns once the worker is stopped");
            assertEquals(List.of("P100 in shop/prd"), done, "the address says the project and the environment");
            assertEquals("succeeded", Runs.string(srun.done(), "status"));
            assertEquals(Runs.object("sku", "P100"), Runs.asObject(srun.done().get("outputs")));
            Map<String, Object> ask = srun.calls.getFirst().body();
            assertEquals("/shop/prd/api/runs/next", srun.calls.getFirst().path());
            assertEquals(KEY, srun.calls.getFirst().key());
            assertEquals(Runs.object("worker", "dc1-a", "pool", "dc1", "zone", "eu-west-1", "version", "bbrun/test",
                    "waitSeconds", 20), ask, "its name, its pool, its zone and its version, and how long srun may hold the ask");
            assertTrue(said.contains("run_abc of stock/count: started"), said.toString());
            assertTrue(said.stream().noneMatch(line -> line.contains(KEY)));
            assertThrows(IllegalStateException.class, worker::run, "a worker runs once");

            // Stopped, it said so: srun ends what it still asked for and hands it nothing more
            List<FakeSrun.Call> left = srun.calls.stream().filter(FakeSrun.Call::leaves).toList();
            assertEquals(List.of("/shop/prd/api/workers/dc1-a"), left.stream().map(FakeSrun.Call::path).toList());
            assertEquals(KEY, left.getFirst().key());
        }
    }

    @Test
    void itStopsAllTheSameWhenSrunDoesNotKnowTheGoodbye() throws Exception {
        try (FakeSrun srun = new FakeSrun()) {
            srun.answer(call -> {
                if (call.leaves()) return FakeSrun.Answer.refused(404, "No worker dc1-a");
                try {
                    Thread.sleep(100);
                } catch (InterruptedException ignored) {
                }
                return new FakeSrun.Answer(200, "[]");
            });
            Worker worker = Worker.at(srun.url() + "/shop/prd/api").key(KEY).pool("dc1").name("dc1-a").slots(2).task(NOTHING).log(line -> { }).build();
            Thread running = Thread.ofVirtual().start(() -> {
                try {
                    worker.run();
                } catch (InterruptedException ignored) {
                }
            });
            long until = System.currentTimeMillis() + 5_000;
            while (srun.calls.isEmpty() && System.currentTimeMillis() < until) Thread.sleep(20);
            worker.stop();
            running.join(5_000);

            assertFalse(running.isAlive());
            assertEquals(1, srun.calls.stream().filter(FakeSrun.Call::leaves).count(), "said once, whatever its slots");
        }
    }
}

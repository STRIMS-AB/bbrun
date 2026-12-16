package org.bbrun.load;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.bbrun.BBRun;
import org.bbrun.config.BBRunConfig;
import org.bbrun.config.EnvironmentConfig;
import org.bbrun.config.ResourceDefinition;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** A load test against a real HTTP server: connections shared, a setup run once, steps by rate. */
public class LoadSessionTest {

    @TempDir
    Path tmp;

    private HttpServer server;
    private BBRun bbrun;
    private final Set<Integer> clientPorts = ConcurrentHashMap.newKeySet();
    private final Map<String, AtomicInteger> hits = new ConcurrentHashMap<>();
    private final Set<String> authorizations = ConcurrentHashMap.newKeySet();
    private volatile long slowMs;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::answer);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.start();
        String base = "http://127.0.0.1:" + server.getAddress().getPort();
        ResourceDefinition api = new ResourceDefinition("api", null, base, null, null);
        BBRunConfig config = new BBRunConfig("1.0", "dev", Map.of("dev", new EnvironmentConfig("dev", Map.of("api", api))), null);
        bbrun = BBRun.builder().withConfig(config).withEnvironment("dev").build();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private void answer(HttpExchange exchange) throws IOException {
        clientPorts.add(exchange.getRemoteAddress().getPort());
        String path = exchange.getRequestURI().getPath();
        hits.computeIfAbsent(exchange.getRequestMethod() + " " + path, k -> new AtomicInteger()).incrementAndGet();
        String auth = exchange.getRequestHeaders().getFirst("Authorization");
        if (auth != null) authorizations.add(auth);
        exchange.getRequestBody().readAllBytes();
        if (slowMs > 0) {
            try {
                Thread.sleep(slowMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        int status = path.equals("/broken") ? 500 : 200;
        byte[] body = ("{\"path\":\"" + path + "\",\"query\":\"" + exchange.getRequestURI().getQuery() + "\"}").getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, body.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(body);
        }
    }

    private Path script(String name, String text) throws IOException {
        Path p = tmp.resolve(name);
        Files.writeString(p, text);
        return p;
    }

    private int hits(String call) {
        AtomicInteger n = hits.get(call);
        return n == null ? 0 : n.get();
    }

    @Test
    void runsShareTheirConnections() throws IOException {
        Path run = script("run.bbrun", """
                api.get("/item")
                assert response.status == 200
                """);
        LoadTestReport report = new LoadTestRunner(bbrun, LoadTestConfig.builder().script(run).users(4).iterations(200).build()).run();

        assertEquals(200, report.succeeded(), () -> String.valueOf(report.samples().stream().filter(s -> !s.success()).findFirst()));
        assertTrue(clientPorts.size() <= 8, "200 runs by 4 users over a handful of connections, not one each: " + clientPorts.size());
    }

    @Test
    void theSetupRunsOnceAndEveryRunStartsFromIt() throws IOException {
        Path setup = script("setup.bbrun", """
                api.post("/projects", { "id": "load" })
                assert response.status == 200
                let projectId = "load"
                authenticate(api, { "type": "bearer", "token": "from-setup" })
                cleanup {
                    api.delete("/projects/load")
                }
                """);
        Path run = script("run.bbrun", """
                api.get("/projects/${projectId}/item")
                assert response.status == 200
                assert response.body.path == "/projects/load/item"
                """);
        LoadTestConfig config = LoadTestConfig.builder().script(run).setup(setup).users(3).iterations(30).build();

        LoadTestReport report = new LoadTestRunner(bbrun, config).run();

        assertEquals(30, report.succeeded(), () -> String.valueOf(report.samples().stream().filter(s -> !s.success()).findFirst()));
        assertEquals(1, hits("POST /projects"));
        assertEquals(30, hits("GET /projects/load/item"));
        assertEquals(1, hits("DELETE /projects/load"), "the setup's cleanup runs once, at the end");
        assertEquals(Set.of("Bearer from-setup"), authorizations, "every run signs in as the setup did");
    }

    @Test
    void aFailedSetupStopsTheTestAndCleansUp() throws IOException {
        Path setup = script("setup.bbrun", """
                api.post("/projects", { "id": "load" })
                cleanup {
                    api.delete("/projects/load")
                }
                api.get("/broken")
                assert response.status == 200
                """);
        Path run = script("run.bbrun", "api.get(\"/item\")\n");
        LoadTestRunner runner = new LoadTestRunner(bbrun, LoadTestConfig.builder().script(run).setup(setup).users(1).iterations(5).build());

        LoadTestRunner.NotStarted failed = assertThrows(LoadTestRunner.NotStarted.class, runner::run);

        assertTrue(failed.getMessage().contains("setup.bbrun"), failed.getMessage());
        assertEquals(0, hits("GET /item"));
        assertEquals(1, hits("DELETE /projects/load"));
    }

    @Test
    void ratesRunStepAfterStep() throws IOException {
        Path run = script("run.bbrun", """
                api.get("/item")
                assert response.status == 200
                """);
        LoadTestConfig config = LoadTestConfig.builder().script(run).rates(List.of(20, 40)).step(Duration.ofSeconds(1))
                .warmUp(Duration.ZERO).build();

        RateTestReport report = new LoadTestRunner(bbrun, config).runRates();

        assertNull(report.limit(), () -> "both steps hold: " + report);
        assertEquals(40, report.held());
        assertEquals(2, report.steps().size());
        StepReport first = report.steps().get(0);
        StepReport second = report.steps().get(1);
        assertEquals(20, first.rate());
        assertTrue(first.runs() >= 18 && first.runs() <= 21, "about 20 runs in a second at 20/s: " + first.runs());
        assertTrue(second.runs() >= 37 && second.runs() <= 41, "about 40 runs in a second at 40/s: " + second.runs());
        assertEquals(0, first.failed() + second.failed() + first.skipped() + second.skipped());
        assertEquals(1, second.calls().size());
        assertEquals(second.runs(), second.calls().getFirst().n());
        assertTrue(second.startedAt() >= first.endedAt());
    }

    @Test
    void theWarmUpClimbsToTheRateAndIsNotCounted() throws IOException {
        Path run = script("run.bbrun", "api.get(\"/item\")\n");
        LoadTestConfig config = LoadTestConfig.builder().script(run).rates(List.of(40)).step(Duration.ofSeconds(1))
                .warmUp(Duration.ofSeconds(1)).build();

        RateTestReport report = new LoadTestRunner(bbrun, config).runRates();

        StepReport step = report.steps().getFirst();
        assertTrue(step.runs() >= 37 && step.runs() <= 41, "only the second after the warm-up counts: " + step.runs());
        int sent = hits("GET /item");
        assertTrue(sent >= step.runs() + 10 && sent <= step.runs() + 30,
                "the warm-up sent about half the rate for its second, climbing from 0: " + (sent - step.runs()));
        assertTrue(step.endedAt() - step.startedAt() <= 1100, "the step's span is the counted second: " + (step.endedAt() - step.startedAt()));
    }

    @Test
    void aStepTooSlowIsTheLimitAndNoLaterStepRuns() throws IOException {
        slowMs = 150;
        Path run = script("run.bbrun", "api.get(\"/item\")\n");
        LoadTestConfig config = LoadTestConfig.builder().script(run).rates(List.of(10, 20)).step(Duration.ofMillis(500))
                .warmUp(Duration.ZERO).maxP99(Duration.ofMillis(100)).build();

        RateTestReport report = new LoadTestRunner(bbrun, config).runRates();

        assertEquals(1, report.steps().size(), "the step that passed max-p99 is the last");
        assertEquals(0, report.held());
        assertNotNull(report.limit());
        assertTrue(report.limit().contains("p99"), report.limit());
        assertTrue(report.steps().getFirst().p50Ms() >= 150, "a run is timed from when it was due: " + report.steps().getFirst());
    }

    @Test
    void failedRunsAboveTheLimitStopTheSteps() throws IOException {
        Path run = script("run.bbrun", """
                api.get("/broken")
                assert response.status == 200
                """);
        LoadTestConfig config = LoadTestConfig.builder().script(run).rates(List.of(10, 20)).step(Duration.ofMillis(500)).warmUp(Duration.ZERO).build();

        RateTestReport report = new LoadTestRunner(bbrun, config).runRates();

        assertEquals(1, report.steps().size());
        assertTrue(report.limit().contains("failed"), report.limit());
        assertEquals(report.steps().getFirst().runs(), report.steps().getFirst().failed());
        assertFalse(report.steps().getFirst().errors().isEmpty());
    }

    @Test
    void aRunScriptThatDoesNotParseStopsTheTestBeforeTheSetup() throws IOException {
        Path setup = script("setup.bbrun", "api.post(\"/projects\", { \"id\": \"load\" })\n");
        Path run = script("run.bbrun", "if a && b {\n}\n");
        LoadTestRunner runner = new LoadTestRunner(bbrun, LoadTestConfig.builder().script(run).setup(setup).rates(List.of(5)).build());

        LoadTestRunner.NotStarted failed = assertThrows(LoadTestRunner.NotStarted.class, runner::runRates);

        assertTrue(failed.getMessage().startsWith("run.bbrun does not parse"), failed.getMessage());
        assertEquals(0, hits("POST /projects"), "nothing made");
    }

    @Test
    void aRateNeedsAPositiveNumber() {
        Path run = tmp.resolve("run.bbrun");
        assertThrows(IllegalArgumentException.class, () -> LoadTestConfig.builder().script(run).rates(List.of(10, 0)).build());
        assertTrue(LoadTestConfig.builder().script(run).rates(List.of(5)).build().byRate());
    }
}

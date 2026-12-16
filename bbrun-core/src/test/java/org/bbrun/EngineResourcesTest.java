package org.bbrun;

import com.sun.net.httpserver.HttpServer;
import org.bbrun.interpreter.ExecutionResult;
import org.bbrun.interpreter.LogCollector;
import org.bbrun.interpreter.LogEntry;
import org.bbrun.interpreter.ScriptOutput;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** Resources a host declares in Java, a script run from its file, and a run followed through its log. */
class EngineResourcesTest {

    @TempDir
    Path dir;

    private HttpServer server;
    private String baseUrl;
    private final List<Map<String, String>> requests = new CopyOnWriteArrayList<>();

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            Map<String, String> seen = new TreeMap<>();
            seen.put("path", exchange.getRequestURI().getPath());
            exchange.getRequestHeaders().forEach((name, values) -> seen.put(name.toLowerCase(), values.get(0)));
            requests.add(seen);
            byte[] out = "{\"seen\": true}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, out.length);
            exchange.getResponseBody().write(out);
            exchange.close();
        });
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private Map<String, String> only() {
        assertEquals(1, requests.size(), requests.toString());
        return requests.get(0);
    }

    @Test
    void anHttpResourceSendsItsHeadersAndItsBasicCredentials() {
        IntegrationEngine engine = IntegrationEngine.create()
                .resource(IntegrationEngine.httpRequest("catalogApi", baseUrl)
                        .header("X-Tenant", "shop")
                        .authBasic("ana", "pw"))
                .build();
        ExecutionResult r = engine.execute("catalogApi.get(\"/products/P1\")\nreturn response.body", Map.of(), Map.of(), ScriptOutput.NONE);
        assertTrue(r.isSuccess(), r.errorMessage());
        assertEquals(Map.of("seen", true), r.value());
        assertEquals("/products/P1", only().get("path"));
        assertEquals("shop", only().get("x-tenant"));
        assertEquals("Basic " + Base64.getEncoder().encodeToString("ana:pw".getBytes(StandardCharsets.UTF_8)), only().get("authorization"));
    }

    @Test
    void anHttpResourceSendsAnApiKeyOrABearerToken() {
        IntegrationEngine engine = IntegrationEngine.create()
                .resource(IntegrationEngine.httpRequest("keyed", baseUrl).authApiKey("X-Key", "k1"))
                .resource(IntegrationEngine.httpRequest("bearer", baseUrl).authBearer("t1"))
                .build();
        ExecutionResult r = engine.execute("keyed.get(\"/a\")\nbearer.get(\"/b\")", Map.of(), Map.of(), ScriptOutput.NONE);
        assertTrue(r.isSuccess(), r.errorMessage());
        assertEquals("k1", requests.get(0).get("x-key"));
        assertNull(requests.get(0).get("authorization"));
        assertEquals("Bearer t1", requests.get(1).get("authorization"));
    }

    @Test
    void aScriptRunFromItsFileGetsTheRequestAndTheContextAndNamesItselfToItsResources() throws IOException {
        Path script = Files.writeString(dir.resolve("place-order.bbrun"), """
                api.post("/orders", request.body)
                status(201)
                header("Location", "/orders/" + request.path.id)
                return {"id": request.path.id, "customer": context.customerId}
                """);
        IntegrationEngine engine = IntegrationEngine.create().resource(IntegrationEngine.httpRequest("api", baseUrl)).build();
        ExecutionResult r = engine.execute(script, Map.of("path", Map.of("id", "o1"), "body", Map.of("n", 1)),
                Map.of("customerId", "c1"));
        assertTrue(r.isSuccess(), r.errorMessage());
        assertEquals(Map.of("id", "o1", "customer", "c1"), r.value());
        assertEquals(201, r.statusCode());
        assertEquals(Map.of("Location", "/orders/o1"), r.responseHeaders());
        assertEquals("place-order.bbrun", only().get("x-bbrun-script"), "a mock can tell which script called it");
    }

    @Test
    void aScriptWithoutReturnHasNoValueNoStatusAndNoHeaders() {
        ExecutionResult r = IntegrationEngine.create().build().execute("let a = 1", Map.of(), Map.of(), ScriptOutput.NONE);
        assertTrue(r.isSuccess(), r.errorMessage());
        assertNull(r.value());
        assertNull(r.statusCode());
        assertNull(r.responseHeaders());
        assertNull(r.reason());
    }

    @Test
    void aMockDeclaredInJavaAnswersFromDataAnExpressionOrAScript() throws IOException {
        Path handler = Files.writeString(dir.resolve("refund.bbrun"), "respond(202, {\"refund\": params.id, \"amount\": body.amount})\n");
        IntegrationEngine engine = IntegrationEngine.create()
                .resource(IntegrationEngine.mockResource("ratesApi")
                        .route(Set.of("get"), "/rates/{currency}", 200, Map.of("rate", 1.08))
                        .exprRoute(Set.of("post"), "/charges", 201, "{\"id\": \"ch_1\", \"amount\": body.amount}")
                        .scriptRoute(Set.of("post"), "/charges/{id}/refund", null, handler.toString()))
                .build();
        ExecutionResult r = engine.execute("""
                ratesApi.get("/rates/EUR")
                assert response.body.rate == 1.08
                ratesApi.post("/charges", {"amount": 5})
                assert response.status == 201
                assert response.body == {"id": "ch_1", "amount": 5}
                ratesApi.post("/charges/ch_1/refund", {"amount": 2})
                assert response.status == 202
                return response.body
                """, Map.of(), Map.of(), ScriptOutput.NONE);
        assertTrue(r.isSuccess(), r.errorMessage());
        assertEquals(Map.of("refund", "ch_1", "amount", 2L), r.value());
    }

    @Test
    void aMockOfAQueueDeclaredInJavaAnswersByOperationAndRefusesAnOtherOne() {
        IntegrationEngine engine = IntegrationEngine.create()
                .resource(IntegrationEngine.mockResource("jobs", "queue")
                        .opRoute("receive", Map.of("job", "invoice_1"))
                        .opExprRoute("send", "{\"queued\": args[0].name, \"op\": op}"))
                .build();
        ExecutionResult r = engine.execute("""
                assert jobs.receive().job == "invoice_1"
                return jobs.send({"name": "nightly"})
                """, Map.of(), Map.of(), ScriptOutput.NONE);
        assertTrue(r.isSuccess(), r.errorMessage());
        assertEquals(Map.of("queued", "nightly", "op", "send"), r.value());

        ExecutionResult other = engine.execute("jobs.purge()", Map.of(), Map.of(), ScriptOutput.NONE);
        assertFalse(other.isSuccess(), "a mock of a queue has no lifecycle to fall back on");
        assertTrue(other.errorMessage().contains("purge"), other.errorMessage());
    }

    @Test
    void aHostFollowsTheLogWhileTheScriptRuns() throws Exception {
        LogCollector log = new LogCollector();
        assertFalse(log.await(0, 20), "nothing written: the wait times out");
        Thread writer = new Thread(() -> IntegrationEngine.create().build()
                .execute("print \"one\"\nprint \"two\"", Map.of(), Map.of(), log));
        writer.start();
        assertTrue(log.await(0, TimeUnit.SECONDS.toMillis(10)), "the first line ends the wait");
        writer.join(10_000);
        List<LogEntry> first = log.after(0, 1);
        assertEquals(List.of("one"), first.stream().map(LogEntry::message).toList());
        List<LogEntry> rest = log.after(first.get(0).seq(), 10);
        assertEquals(List.of("INFO", "DONE"), rest.stream().map(LogEntry::level).toList());
        assertEquals(3, log.last());
        assertFalse(log.await(log.last(), 20), "no line after the last");
    }
}

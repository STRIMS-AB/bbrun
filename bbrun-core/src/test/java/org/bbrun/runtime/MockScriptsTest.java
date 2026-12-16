package org.bbrun.runtime;

import org.bbrun.BBRun;
import org.bbrun.config.ConfigLoader;
import org.bbrun.interpreter.ExecutionResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** A mock's handler scripts: respond and return, the bindings they see, and what a broken route says. */
class MockScriptsTest {

    @TempDir
    Path dir;

    private ExecutionResult run(String routesYaml, String script) throws IOException {
        String yaml = "defaultEnvironment: t\nenvironments:\n  t:\n    resources:\n" + routesYaml.stripIndent().indent(6);
        BBRun bbrun = BBRun.builder().withConfig(ConfigLoader.parse(yaml, dir)).withEnvironment("t").build();
        Path file = Files.writeString(dir.resolve("scenario.bbrun"), script);
        List<String> lines = new ArrayList<>();
        return bbrun.execute(file, (level, message) -> lines.add(level + " " + message));
    }

    private static final String SHOP = """
                  shop:
                    type: mock
                    routes:
                      - method: get
                        path: /items/{id}
                        script: mocks/item.bbrun
                        headers: { X-Route: "r" }
            """;

    @Test
    void respondSetsTheStatusTheBodyAndTheHeaders() throws IOException {
        Files.createDirectories(dir.resolve("mocks"));
        Files.writeString(dir.resolve("mocks/item.bbrun"), """
                if params.id == "missing" {
                    respond(404, {"error": "no item " + params.id}, {"X-Reason": "gone", "Retry-After": 5})
                } else {
                    return {"id": params.id}
                }
                """);
        ExecutionResult r = run(SHOP, """
                shop.get("/items/missing")
                assert response.status == 404
                assert response.body.error == "no item missing"
                assert response.headers["x-reason"] == "gone" : "the headers given to respond"
                assert response.headers["Retry-After"] == "5"
                assert response.headers["X-Route"] == "r" : "beside the route's own"
                shop.get("/items/a1")
                assert response.status == 200 : "return is respond(200, value)"
                assert response.body == {"id": "a1"}
                assert response.headers["x-reason"] == null
                """);
        assertTrue(r.isSuccess(), r.errorMessage());
    }

    @Test
    void aScriptThatNeitherRespondsNorReturnsAnswers200WithNoBody() throws IOException {
        Files.createDirectories(dir.resolve("mocks"));
        Files.writeString(dir.resolve("mocks/item.bbrun"), "let seen = params.id\n");
        ExecutionResult r = run(SHOP, "shop.get(\"/items/a1\")\nassert response.status == 200\nassert response.body == null");
        assertTrue(r.isSuccess(), r.errorMessage());
    }

    @Test
    void aHandlerSeesTheQueryTheBodyTheVerbAndThePath() throws IOException {
        Files.createDirectories(dir.resolve("mocks"));
        Files.writeString(dir.resolve("mocks/echo.bbrun"), """
                return {"verb": verb, "path": path, "query": query, "body": body, "params": params}
                """);
        ExecutionResult r = run("""
                  shop:
                    type: mock
                    routes:
                      - methods: [post, put]
                        path: /echo/{id}
                        script: mocks/echo.bbrun
                """, """
                shop.post("/echo/7?flag&size=2&name=a%20b", {"n": 1})
                assert response.body.verb == "post"
                assert response.body.path.startsWith("/echo/7") : "path holds the query string too"
                assert response.body.query == {"flag": "", "size": "2", "name": "a b"}
                assert response.body.body == {"n": 1}
                assert response.body.params == {"id": "7"}
                """);
        assertTrue(r.isSuccess(), r.errorMessage());
    }

    @Test
    void respondTakesANumberABodyAndAnObjectOfHeaders() throws IOException {
        Files.createDirectories(dir.resolve("mocks"));
        for (String[] wrong : new String[][] {
                {"respond(\"404\", {})", "'respond' status must be a number"},
                {"respond(404)", "'respond' expects respond(status, body[, headers])"},
                {"respond(404, {}, \"X-A: 1\")", "'respond' headers must be a map"}}) {
            Files.writeString(dir.resolve("mocks/item.bbrun"), wrong[0] + "\n");
            ExecutionResult r = run(SHOP, "shop.get(\"/items/a1\")");
            assertFalse(r.isSuccess(), wrong[0]);
            assertTrue(r.errorMessage().startsWith("Mock script '" + dir.resolve("mocks/item.bbrun") + "' failed for 'get /items/a1': " + wrong[1]),
                    r.errorMessage());
        }
    }

    @Test
    void aScriptRouteWhoseFileIsMissingSaysWhich() throws IOException {
        ExecutionResult r = run(SHOP, "shop.get(\"/items/a1\")");
        assertFalse(r.isSuccess());
        assertTrue(r.errorMessage().startsWith("Mock script '" + dir.resolve("mocks/item.bbrun") + "' could not be read"), r.errorMessage());
    }

    @Test
    void anExprThatFailsNamesItsRoute() throws IOException {
        ExecutionResult r = run("""
                  shop:
                    type: mock
                    routes:
                      - method: get
                        path: /broken
                        expr: 'nosuch(body)'
                """, "shop.get(\"/broken\")");
        assertFalse(r.isSuccess());
        assertEquals("Mock route expr for 'get /broken' failed: Unknown function nosuch()", r.errorMessage());
    }

    @Test
    void aFixtureFileThatIsMissingSaysWhich() throws IOException {
        ExecutionResult r = run("""
                  shop:
                    type: mock
                    routes:
                      - method: get
                        path: /items
                        file: fixtures/items.json
                """, "shop.get(\"/items\")");
        assertFalse(r.isSuccess());
        assertTrue(r.errorMessage().startsWith("Mock route: cannot read fixture file '" + dir.resolve("fixtures/items.json") + "'"), r.errorMessage());
    }

    @Test
    void aRouteAnswersWithItsStatusAndADataList() throws IOException {
        ExecutionResult r = run("""
                  shop:
                    type: mock
                    routes:
                      - method: get
                        path: /items
                        status: 206
                        data: [{"id": "a"}, {"id": "b"}]
                """, """
                shop.get("/items")
                assert response.status == 206
                assert pluck(response.body, "id") == ["a", "b"]
                """);
        assertTrue(r.isSuccess(), r.errorMessage());
    }

    @Test
    void aMockOfAQueueAnswersFromItsScriptAndItsFile() throws IOException {
        Files.createDirectories(dir.resolve("mocks"));
        Files.writeString(dir.resolve("mocks/send.bbrun"), """
                if args[0].amount > 100 {
                    respond(422, {"refused": args[0].amount}, {"X-Why": "too much"})
                } else {
                    return {"accepted": true, "op": op}
                }
                """);
        Files.createDirectories(dir.resolve("fixtures"));
        Files.writeString(dir.resolve("fixtures/job.json"), "{\"job\": \"invoice_1\"}");
        ExecutionResult r = run("""
                  jobs:
                    type: mock
                    mock: queue
                    routes:
                      - op: send
                        script: mocks/send.bbrun
                      - op: receive
                        file: fixtures/job.json
                """, """
                jobs.send({"amount": 5})
                assert response.status == 200
                assert response.body == {"accepted": true, "op": "send"}
                jobs.send({"amount": 500})
                assert response.status == 422
                assert response.body.refused == 500
                assert response.headers["X-Why"] == "too much"
                let job = jobs.receive()
                assert job.job == "invoice_1"
                """);
        assertTrue(r.isSuccess(), r.errorMessage());
    }

    @Test
    void aFailingScriptOfANonHttpMockNamesItsOperation() throws IOException {
        Files.createDirectories(dir.resolve("mocks"));
        Files.writeString(dir.resolve("mocks/query.bbrun"), "abort \"no database here\"\n");
        ExecutionResult r = run("""
                  db:
                    type: mock
                    mock: sql
                    routes:
                      - op: query
                        script: mocks/query.bbrun
                """, "db.query(\"select 1\")");
        assertFalse(r.isSuccess());
        assertEquals("Mock script '" + dir.resolve("mocks/query.bbrun") + "' failed for op 'query': Aborted at line 1: no database here",
                r.errorMessage());
    }

    @Test
    void aMockOfAQueuePicksTheFirstRouteWhoseWhenHolds() throws IOException {
        ExecutionResult r = run("""
                  jobs:
                    type: mock
                    mock: queue
                    routes:
                      - op: send
                        when: 'args[0].priority'
                        data: {"lane": "fast"}
                      - op: send
                        data: {"lane": "normal"}
                """, """
                assert jobs.send({"priority": 2}).lane == "fast"
                assert jobs.send({"priority": "high"}).lane == "fast"
                assert jobs.send({"priority": 0}).lane == "normal" : "0 is false"
                assert jobs.send({"priority": ""}).lane == "normal" : "an empty text is false"
                assert jobs.send({}).lane == "normal" : "null is false"
                """);
        assertTrue(r.isSuccess(), r.errorMessage());
    }

    @Test
    void aRouteOfAMockOfAQueueNamesItsOperationNotAPath() {
        RuntimeException e = assertThrows(RuntimeException.class, () -> run("""
                  jobs:
                    type: mock
                    mock: queue
                    routes:
                      - method: post
                        path: /send
                        data: {}
                """, "jobs.send({})"));
        assertEquals("Route on queue mock must use 'op', not 'method'/'path'", e.getMessage());
    }
}

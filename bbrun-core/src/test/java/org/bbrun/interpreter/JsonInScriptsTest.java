package org.bbrun.interpreter;

import com.sun.net.httpserver.HttpServer;
import org.bbrun.BBRun;
import org.bbrun.config.ConfigLoader;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a script sees of JSON: numbers of their own types (Integer, then Long, then BigInteger; a
 * fraction a BigDecimal; an exponent a Double), and the text it prints and writes.
 */
class JsonInScriptsTest {

    private static final String ORDER = """
            {"id": "o-1", "total": 12.50, "count": 3, "big": 12345678901234567890, "rate": 1e-3,
             "lines": [{"sku": "P1", "qty": 2}], "note": null}""";

    @TempDir
    Path dir;

    private HttpServer server;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/order", exchange -> answer(exchange, "application/json", ORDER));
        server.createContext("/text", exchange -> answer(exchange, "text/plain", "OK, {not json"));
        server.start();
    }

    private static void answer(com.sun.net.httpserver.HttpExchange exchange, String type, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", type);
        exchange.sendResponseHeaders(200, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    /** Runs the script; {@code printed} gets what it printed. */
    private ExecutionResult run(String script, List<String> printed) throws IOException {
        String yaml = "defaultEnvironment: test\nenvironments:\n  test:\n    resources:\n"
                + "      shop: { baseUrl: \"http://127.0.0.1:" + server.getAddress().getPort() + "\" }\n";
        BBRun bbrun = BBRun.builder().withConfig(ConfigLoader.parse(yaml, dir)).withEnvironment("test").build();
        Path file = dir.resolve("json.bbrun");
        Files.writeString(file, script);
        return bbrun.execute(file, (level, message) -> {
            if (level.equals("INFO")) printed.add(message);
        });
    }

    @Test
    void parseJsonGivesEachNumberItsOwnType() throws IOException {
        ExecutionResult r = run("""
                return parseJson('[1, 2147483648, 12345678901234567890, 1.50, 1e2, "x", true, null, {"a": 1}]')
                """, new ArrayList<>());
        assertTrue(r.isSuccess(), r.errorMessage());
        // Integer 1 does not equal Long 1, and BigDecimal 1.50 not 1.5: the list compares the types and the scale
        assertEquals(Arrays.asList(1, 2147483648L, new BigInteger("12345678901234567890"), new BigDecimal("1.50"), 100.0,
                "x", true, null, Map.of("a", 1)), r.value());
    }

    @Test
    void anAnswersJsonBodyIsReadPrintedAndJoinedAsJson() throws IOException {
        List<String> printed = new ArrayList<>();
        ExecutionResult r = run("""
                shop.get("/order")
                print response.body
                print "total " + response.body.total + ", lines " + response.body.lines
                print "big ${response.body.big}, rate ${response.body.rate}, first ${response.body.lines[0]}"
                return response.body
                """, printed);
        assertTrue(r.isSuccess(), r.errorMessage());
        assertEquals(List.of(
                "{\"id\":\"o-1\",\"total\":12.50,\"count\":3,\"big\":12345678901234567890,\"rate\":0.001,\"lines\":[{\"sku\":\"P1\",\"qty\":2}]}",
                "total 12.50, lines [{\"sku\":\"P1\",\"qty\":2}]",
                "big 12345678901234567890, rate 0.001, first {\"sku\":\"P1\",\"qty\":2}"), printed);
        Map<?, ?> body = (Map<?, ?>) r.value();
        assertEquals(new BigDecimal("12.50"), body.get("total"));
        assertEquals(3, body.get("count"));
        assertEquals(new BigInteger("12345678901234567890"), body.get("big"));
        assertEquals(0.001, body.get("rate"));
    }

    @Test
    void aBodyThatIsNotJsonStaysText() throws IOException {
        ExecutionResult r = run("""
                shop.get("/text")
                return response.body
                """, new ArrayList<>());
        assertTrue(r.isSuccess(), r.errorMessage());
        assertEquals("OK, {not json", r.value());
    }

    @Test
    void toJsonLeavesOutNullMembersAndKeepsTheRest() throws IOException {
        ExecutionResult r = run("""
                let order = parseJson('{"total": 12.50, "lines": [], "gift": {}}')
                return toJson({"name": "a/b", "none": null, "list": [null, 2, true], "order": order, "rate": parseJson("1e-3")})
                """, new ArrayList<>());
        assertTrue(r.isSuccess(), r.errorMessage());
        assertEquals("{\"name\":\"a/b\",\"list\":[null,2,true],\"order\":{\"total\":12.50,\"lines\":[],\"gift\":{}},\"rate\":0.001}",
                r.value());
    }
}

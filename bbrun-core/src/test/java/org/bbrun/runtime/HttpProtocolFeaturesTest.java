package org.bbrun.runtime;

import com.sun.net.httpserver.HttpServer;
import org.bbrun.BBRun;
import org.bbrun.config.ConfigLoader;
import org.bbrun.config.ConfigurationException;
import org.bbrun.interpreter.ExecutionResult;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.*;

/** Bytes both ways, every value of a header, timeouts, absolute addresses and WebSockets, against real servers. */
class HttpProtocolFeaturesTest {

    @TempDir
    Path dir;

    private HttpServer server;
    private TestWebSocketServer sockets;
    private final Map<String, Object> seen = new ConcurrentHashMap<>();

    /** Six bytes no text decoding keeps: a PNG's signature start, a zero, 0xff. */
    private static final byte[] PNG = {(byte) 0x89, 'P', 'N', 'G', 0, (byte) 0xff};

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/files", ex -> {
            byte[] in = ex.getRequestBody().readAllBytes();
            seen.put("bytes", in);
            seen.put("content-type", String.valueOf(ex.getRequestHeaders().getFirst("Content-Type")));
            ex.getResponseHeaders().set("Content-Type", String.valueOf(ex.getRequestHeaders().getFirst("Content-Type")));
            ex.getResponseHeaders().add("Set-Cookie", "a=1");
            ex.getResponseHeaders().add("Set-Cookie", "b=2");
            ex.sendResponseHeaders(200, in.length == 0 ? -1 : in.length);
            ex.getResponseBody().write(in);
            ex.close();
        });
        server.createContext("/echo", ex -> {
            seen.put("authorization", String.valueOf(ex.getRequestHeaders().getFirst("Authorization")));
            seen.put("x-api-key", String.valueOf(ex.getRequestHeaders().getFirst("X-API-Key")));
            ex.sendResponseHeaders(204, -1);
            ex.close();
        });
        server.createContext("/slow", ex -> {
            try {
                Thread.sleep(700);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            ex.sendResponseHeaders(204, -1);
            ex.close();
        });
        server.start();
        sockets = new TestWebSocketServer();
    }

    @AfterEach
    void stop() throws IOException {
        server.stop(0);
        sockets.close();
    }

    private int port() {
        return server.getAddress().getPort();
    }

    private ExecutionResult run(String script, List<String> lines) throws IOException {
        String yaml = "defaultEnvironment: test\nenvironments:\n  test:\n    resources:\n"
                + "      api: { baseUrl: \"http://127.0.0.1:" + port() + "\" }\n"
                + "      slowApi: { baseUrl: \"http://127.0.0.1:" + port() + "\", timeout: 300ms }\n"
                + "      events: { baseUrl: \"http://127.0.0.1:" + sockets.port() + "\" }\n"
                + "      shop: { type: mock }\n";
        BBRun bbrun = BBRun.builder().withConfig(ConfigLoader.parse(yaml, dir)).withEnvironment("test").build();
        Path file = dir.resolve("scenario.bbrun");
        Files.writeString(file, script);
        return bbrun.execute(file, (level, message) -> lines.add(level + " " + message));
    }

    private ExecutionResult run(String script) throws IOException {
        return run(script, new ArrayList<>());
    }

    @Test
    void aFileGoesAsItsBytesAndAnAnswerKeepsItsBytes() throws IOException {
        Files.write(dir.resolve("logo.png"), PNG);
        ExecutionResult r = run("""
                let logo = bytes("logo.png")
                assert logo.size == 6
                assert logo.contentType == "image/png"
                api.put("/files/logo", logo)
                assert response.status == 200
                assert response.size == logo.size
                assert response.sha256 == logo.sha256
                assert response.sha256 == sha256Hex(logo)
                assert response.bytes == logo.base64
                assert response.headers["content-type"] == "image/png"
                assert response.headerValues["set-cookie"] == ["a=1", "b=2"]
                assert response.headers["set-cookie"] == "a=1"
                // what came back can go again, from its base64
                api.put("/files/copy", base64Bytes(response.bytes, "image/png"))
                assert response.sha256 == logo.sha256
                // a type of one's own
                api.put("/files/raw", bytes("logo.png", "application/octet-stream"))
                assert response.headers["content-type"] == "application/octet-stream"
                """);
        assertTrue(r.isSuccess(), r.errorMessage());
        assertArrayEquals(PNG, (byte[]) seen.get("bytes"));
    }

    @Test
    void aMockGetsBytesAsBase64() throws IOException {
        Files.write(dir.resolve("logo.png"), PNG);
        ExecutionResult r = run("""
                shop.put("/files/1", bytes("logo.png"))
                assert response.body == "iVBORwD/"
                """);
        assertTrue(r.isSuccess(), r.errorMessage());
    }

    @Test
    void aResourceWaitsItsTimeoutAndACallMayWaitLonger() throws IOException {
        ExecutionResult r = run("""
                slowApi.get("/slow")
                """);
        assertFalse(r.isSuccess());
        assertTrue(r.errorMessage().contains("had no answer within 300 ms"), r.errorMessage());
        assertTrue(r.errorMessage().contains("timeout(ms) on the call"), r.errorMessage());

        r = run("""
                slowApi.get("/slow", timeout(3000))
                assert response.status == 204
                slowApi.get("/slow", headers({"X-A": "1"}), timeout("3s"))
                assert response.status == 204
                """);
        assertTrue(r.isSuccess(), r.errorMessage());

        r = run("""
                api.get("/echo", timeout("soon"))
                """);
        assertFalse(r.isSuccess());
        assertTrue(r.errorMessage().contains("timeout() takes milliseconds"), r.errorMessage());
    }

    @Test
    void aTimeoutInTheConfigurationIsADuration() {
        assertNotNull(ConfigLoader.parse("environments:\n  e:\n    resources:\n      a: { baseUrl: \"http://x\", timeout: 45s }\n", dir));
        assertNotNull(ConfigLoader.parse("environments:\n  e:\n    resources:\n      a: { baseUrl: \"http://x\", timeout: 45000 }\n", dir));
        ConfigurationException e = assertThrows(ConfigurationException.class, () ->
                ConfigLoader.parse("environments:\n  e:\n    resources:\n      a: { baseUrl: \"http://x\", timeout: soon }\n", dir));
        assertTrue(e.getMessage().contains("write it as 30s, 500ms"), e.getMessage());
    }

    @Test
    void anAbsoluteAddressGetsTheResourcesCredentialsOnItsOriginOnly() throws IOException {
        ExecutionResult r = run("""
                authenticate(api, {"type": "bearer", "token": "t1"})
                api.get("http://localhost:%d/echo")
                assert response.status == 204
                """.formatted(port()));
        assertTrue(r.isSuccess(), r.errorMessage());
        assertEquals("null", seen.get("authorization"), "localhost is another origin than 127.0.0.1");

        r = run("""
                authenticate(api, {"type": "bearer", "token": "t1"})
                api.get("http://127.0.0.1:%d/echo")
                """.formatted(port()));
        assertTrue(r.isSuccess(), r.errorMessage());
        assertEquals("Bearer t1", seen.get("authorization"));

        r = run("""
                let next = "http://localhost:%d/echo"
                api.get(next, headers({"X-API-Key": "k2"}))
                """.formatted(port()));
        assertTrue(r.isSuccess(), r.errorMessage());
        assertEquals("k2", seen.get("x-api-key"), "the call's own headers go wherever it goes");
    }

    @Test
    void aWebSocketOpensWithTheResourcesCredentialsAndTalksBothWays() throws IOException {
        List<String> lines = new ArrayList<>();
        ExecutionResult r = run("""
                authenticate(events, {"type": "bearer", "token": "t1"})
                let ws = events.websocket("/ws/echo?max=2")
                assert response.status == 101
                assert ws.open
                let hello = ws.receive(2000)
                assert hello.type == "hello"
                assert hello.auth == "Bearer t1"
                ws.send({"type": "ack", "id": "m1"})
                let back = ws.receive(2000)
                assert back.type == "ack"
                assert back.id == "m1"
                ws.send("plain text")
                assert ws.receive(2000) == "plain text"
                assert ws.receive(100) == null : "nothing more came"
                ws.send("bye")
                assert ws.receive(2000) == null
                assert ws.open == false
                assert ws.closeCode == 1008
                assert ws.closeReason == "policy"
                """, lines);
        assertTrue(r.isSuccess(), r.errorMessage());
        assertEquals("/ws/echo?max=2", sockets.seen.get("path"));
        assertTrue(lines.stream().anyMatch(l -> l.startsWith("CALL events.websocket /ws/echo?max=2 → 101 (")), lines.toString());
        assertTrue(lines.stream().anyMatch(l -> l.startsWith("CALL events websocket receive → {\"type\":\"hello\"")), lines.toString());
        assertEquals(1, r.requestCount(), "the opening is the one request");
    }

    @Test
    void aRefusedWebSocketIsTheServersAnswer() throws IOException {
        ExecutionResult r = run("""
                let ws = events.websocket("/ws/nowhere", headers({"Sec-WebSocket-Protocol": "q10, bearer.abc"}))
                assert response.status == 403
                assert response.body.message == "no"
                assert ws.message == "no" : "like any call, its value is the answer's body"
                """);
        assertTrue(r.isSuccess(), r.errorMessage());
        assertEquals("q10, bearer.abc", sockets.seen.get("protocols"));
    }

    @Test
    void aWebSocketLeftOpenIsClosedWhenTheScriptEnds() throws Exception {
        ExecutionResult r = run("""
                let ws = events.websocket("/ws/echo")
                assert ws.receive(2000).type == "hello"
                """);
        assertTrue(r.isSuccess(), r.errorMessage());
        for (int i = 0; i < 50 && sockets.seen.get("ended") == null; i++) Thread.sleep(50);
        assertEquals("closed by the client", sockets.seen.get("ended"));
    }

    @Test
    void aMockCannotOpenAWebSocket() throws IOException {
        ExecutionResult r = run("""
                shop.websocket("/x")
                """);
        assertFalse(r.isSuccess());
    }
}

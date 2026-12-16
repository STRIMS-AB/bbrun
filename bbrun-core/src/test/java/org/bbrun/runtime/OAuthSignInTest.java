package org.bbrun.runtime;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.bbrun.BBRun;
import org.bbrun.config.BBRunConfig;
import org.bbrun.config.EnvironmentConfig;
import org.bbrun.config.ResourceDefinition;
import org.bbrun.interpreter.ExecutionResult;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@code authenticate(api, {type: oauth})}: the resource answers 401 with where to sign in; the
 * member signs in in the browser (here a thread that follows the address); the call goes again.
 */
public class OAuthSignInTest {

    private HttpServer server;
    private String base;
    private BBRun bbrun;
    private final AtomicInteger registrations = new AtomicInteger();
    private final AtomicInteger signIns = new AtomicInteger();
    private final List<Map<String, String>> tokenForms = new CopyOnWriteArrayList<>();
    private final Map<String, String> challenges = new ConcurrentHashMap<>();
    private volatile String validToken = "tok1";
    private volatile int issued;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        base = "http://127.0.0.1:" + server.getAddress().getPort();
        server.createContext("/api/", this::api);
        server.createContext("/.well-known/oauth-protected-resource/api", ex -> json(ex, 200,
                "{\"resource\":\"" + base + "/api\",\"authorization_servers\":[\"" + base + "\"]}"));
        server.createContext("/.well-known/oauth-authorization-server", ex -> json(ex, 200,
                "{\"issuer\":\"" + base + "\",\"authorization_endpoint\":\"" + base + "/authorize\",\"token_endpoint\":\"" + base
                        + "/token\",\"registration_endpoint\":\"" + base + "/register\"}"));
        server.createContext("/register", ex -> {
            registrations.incrementAndGet();
            ex.getRequestBody().readAllBytes();
            json(ex, 201, "{\"client_id\":\"client-1\"}");
        });
        server.createContext("/authorize", ex -> {
            signIns.incrementAndGet();
            Map<String, String> q = query(ex.getRequestURI().getRawQuery());
            challenges.put("code-" + signIns.get(), q.get("code_challenge"));
            ex.getResponseHeaders().set("Location", q.get("redirect_uri") + "?code=code-" + signIns.get() + "&state=" + q.get("state"));
            ex.sendResponseHeaders(302, -1);
            ex.close();
        });
        server.createContext("/token", ex -> {
            Map<String, String> form = query(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            tokenForms.add(form);
            if ("authorization_code".equals(form.get("grant_type"))) {
                String expected = challenges.get(form.get("code"));
                if (expected == null || !expected.equals(s256(form.get("code_verifier")))) {
                    json(ex, 400, "{\"error\":\"invalid_grant\"}");
                    return;
                }
            } else if (!"refresh_token".equals(form.get("grant_type")) || !"refresh-1".equals(form.get("refresh_token"))) {
                json(ex, 400, "{\"error\":\"invalid_grant\"}");
                return;
            }
            issued++;
            validToken = "tok" + issued;
            json(ex, 200, "{\"access_token\":\"" + validToken + "\",\"refresh_token\":\"refresh-1\",\"token_type\":\"Bearer\"}");
        });
        server.start();

        ResourceDefinition api = new ResourceDefinition("api", null, base + "/api", null, null);
        BBRunConfig config = new BBRunConfig("1.0", "dev", Map.of("dev", new EnvironmentConfig("dev", Map.of("api", api))), null);
        bbrun = BBRun.builder().withConfig(config).withEnvironment("dev").build();

        OAuthSignIn.forget();
        // The browser: follows the sign-in page's redirect back to bbrun's loopback address
        HttpClient browser = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.ALWAYS).build();
        OAuthSignIn.useBrowser(address -> Thread.ofVirtual().start(() -> {
            try {
                browser.send(HttpRequest.newBuilder(URI.create(address)).build(), HttpResponse.BodyHandlers.discarding());
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }));
    }

    @AfterEach
    void stop() {
        OAuthSignIn.useBrowser(null);
        OAuthSignIn.forget();
        server.stop(0);
    }

    private void api(HttpExchange ex) throws IOException {
        String auth = ex.getRequestHeaders().getFirst("Authorization");
        if (!("Bearer " + validToken).equals(auth)) {
            ex.getResponseHeaders().set("WWW-Authenticate",
                    "Bearer resource_metadata=\"" + base + "/.well-known/oauth-protected-resource/api\", scope=\"api\"");
            json(ex, 401, "{\"message\":\"Sign in\"}");
            return;
        }
        json(ex, 200, "{\"me\":\"usr_1\"}");
    }

    @Test
    void signsInOnceInTheBrowserThenCallsAgain() {
        ExecutionResult result = bbrun.execute("""
                authenticate(api, { "type": "oauth", "clientName": "load test" })
                api.get("/me")
                assert response.status == 200
                assert response.body.me == "usr_1"
                api.get("/me")
                assert response.status == 200
                """);

        assertTrue(result.isSuccess(), result.errorMessage());
        assertEquals(1, registrations.get());
        assertEquals(1, signIns.get(), "one sign-in for both calls");
        Map<String, String> exchange = tokenForms.getFirst();
        assertEquals("client-1", exchange.get("client_id"));
        assertEquals(base + "/api", exchange.get("resource"), "the token is asked for the resource");
        assertTrue(exchange.get("redirect_uri").startsWith("http://127.0.0.1:"), exchange.get("redirect_uri"));
    }

    @Test
    void aRefusedTokenIsRenewedWithoutAnotherSignIn() {
        assertTrue(bbrun.execute("authenticate(api, { \"type\": \"oauth\" })\napi.get(\"/me\")\nassert response.status == 200\n").isSuccess());
        validToken = "rotated";   // the server no longer takes tok1

        ExecutionResult again = bbrun.execute("authenticate(api, { \"type\": \"oauth\" })\napi.get(\"/me\")\nassert response.status == 200\n");

        assertTrue(again.isSuccess(), again.errorMessage());
        assertEquals(1, signIns.get(), "the refresh token, not the browser");
        assertEquals("refresh_token", tokenForms.getLast().get("grant_type"));
    }

    @Test
    void anotherScriptOfTheSameProgramUsesTheTokenKept() {
        assertTrue(bbrun.execute("authenticate(api, { \"type\": \"oauth\" })\napi.get(\"/me\")\n").isSuccess());
        ExecutionResult second = bbrun.execute("authenticate(api, { \"type\": \"oauth\" })\napi.get(\"/me\")\nassert response.status == 200\n");

        assertTrue(second.isSuccess(), second.errorMessage());
        assertEquals(1, signIns.get());
        assertEquals(1, tokenForms.size());
    }

    private static void json(HttpExchange ex, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = ex.getResponseBody()) {
            out.write(bytes);
        }
    }

    private static Map<String, String> query(String raw) {
        Map<String, String> map = new HashMap<>();
        if (raw == null) return map;
        for (String pair : raw.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0) map.put(URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8),
                    URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8));
        }
        return map;
    }

    private static String s256(String verifier) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.US_ASCII));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}

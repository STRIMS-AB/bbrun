package org.bbrun.worker;

import com.sun.net.httpserver.HttpServer;
import org.bbrun.json.Json;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * kfig's one call a worker makes ({@code GET /values/<scope>/<key>}), on this machine, for the
 * environment {@code shop/prd}: it answers the values a test gives it, 404 for the others.
 */
final class FakeKfig implements AutoCloseable {

    /** A read a worker made: the key asked, and the API key it came with. */
    record Read(String key, String apiKey) {}

    /** What to answer for a key: a status and a JSON body. */
    record Answer(int status, String body) {}

    private static final String VALUES = "/shop/prd/api/values/";

    final List<Read> reads = new CopyOnWriteArrayList<>();
    private final Map<String, Answer> answers = new ConcurrentHashMap<>();
    private final HttpServer server;

    FakeKfig() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            String key = path.startsWith(VALUES) ? path.substring(VALUES.length()) : path;
            reads.add(new Read(key, exchange.getRequestHeaders().getFirst("X-API-Key")));
            Answer answer = "GET".equals(exchange.getRequestMethod()) && path.startsWith(VALUES) && answers.containsKey(key)
                    ? answers.get(key)
                    : new Answer(404, Json.write(Map.of("message", "No entry " + key + " in prd")));
            byte[] bytes = answer.body().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(answer.status(), bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
    }

    /** The key holds this value, written as JSON: a service ({@code {"type": "http", …}}) or a setting ({@code 90}). */
    void value(String key, String valueJson) {
        int slash = key.indexOf('/');
        answers.put(key, new Answer(200, "{\"scope\": \"" + key.substring(0, slash) + "\", \"key\": \""
                + key.substring(slash + 1) + "\", \"value\": " + valueJson + "}"));
    }

    /** The key is refused, or kfig is in trouble: this status, with this message. */
    void refuses(String key, int status, String message) {
        answers.put(key, new Answer(status, Json.write(Map.of("message", message))));
    }

    /** The key is no entry: 404, as at the start. */
    void forget(String key) {
        answers.remove(key);
    }

    /** kfig's API address for the environment, as a worker is given it. */
    String address() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/shop/prd/api";
    }

    /** The keys asked, in order. */
    List<String> asked() {
        return reads.stream().map(Read::key).toList();
    }

    @Override
    public void close() {
        server.stop(0);
    }
}

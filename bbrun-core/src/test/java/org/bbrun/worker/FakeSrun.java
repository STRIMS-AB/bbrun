package org.bbrun.worker;

import com.sun.net.httpserver.HttpServer;
import org.bbrun.json.Json;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;

/** srun's worker calls, on this machine, answering what a test tells it to. */
final class FakeSrun implements AutoCloseable {

    /** A call a worker made. */
    record Call(String path, String key, Map<String, Object> body, long at, String method) {
        /** The call a worker that stops says so with. */
        boolean leaves() {
            return "DELETE".equals(method);
        }

        /** A log call that brings lines or keeps the run; not the one that only listens. */
        boolean logs() {
            return path.endsWith("/logs") && !listens();
        }

        /** The call a worker keeps open to hear a cancel. */
        boolean listens() {
            return path.endsWith("/logs") && body.containsKey("waitSeconds");
        }

        boolean done() {
            return path.endsWith("/done");
        }

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> lines() {
            return (List<Map<String, Object>>) body.get("lines");
        }
    }

    /** What to answer: a status and a JSON body. */
    record Answer(int status, String body) {
        static final Answer OK = new Answer(200, "{\"last\": 1}");

        static Answer refused(int status, String message) {
            return new Answer(status, Json.write(Map.of("message", message)));
        }
    }

    final List<Call> calls = new CopyOnWriteArrayList<>();
    private final HttpServer server;
    private volatile Function<Call, Answer> answers = call -> Answer.OK;

    FakeSrun() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            Call call = new Call(exchange.getRequestURI().getPath(), exchange.getRequestHeaders().getFirst("X-API-Key"),
                    body.isBlank() ? Map.of() : Json.parseObject(body), System.currentTimeMillis(), exchange.getRequestMethod());
            calls.add(call);
            Answer answer = answers.apply(call);
            byte[] bytes = answer.body().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(answer.status(), bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
    }

    void answer(Function<Call, Answer> answers) {
        this.answers = answers;
    }

    String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    /** Every line the worker sent, in the order srun got them, as {@code LEVEL message}. */
    List<String> log() {
        return calls.stream().filter(Call::logs).flatMap(call -> call.lines().stream())
                .map(line -> line.get("level") + " " + line.get("message")).toList();
    }

    List<Call> logCalls() {
        return calls.stream().filter(Call::logs).toList();
    }

    /** The one {@code done} call, or null when the worker made none. */
    Map<String, Object> done() {
        List<Call> done = calls.stream().filter(Call::done).toList();
        if (done.size() > 1) throw new AssertionError("done was called " + done.size() + " times");
        return done.isEmpty() ? null : done.getFirst().body();
    }

    @Override
    public void close() {
        server.stop(0);
    }
}

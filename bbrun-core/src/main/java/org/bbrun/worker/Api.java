package org.bbrun.worker;

import org.bbrun.json.Json;

import java.io.IOException;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * srun, as a worker calls it: three calls ({@code /runs/next}, {@code /runs/{id}/logs},
 * {@code /runs/{id}/done}), all {@code POST}, all outbound, with the API key in
 * {@code X-API-Key}. The key goes nowhere else: no message of this class holds it.
 */
final class Api {

    /** What srun answered. */
    record Answer(int status, String body) {
        boolean ok() {
            return status >= 200 && status < 300;
        }

        /** The answer as a JSON list (what {@code /runs/next} answers); null for a body that is not one. */
        List<Object> list() {
            if (body == null || body.isBlank()) return null;
            try {
                return Json.parseArray(body);
            } catch (RuntimeException notAList) {
                return null;
            }
        }

        /** The answer as a JSON object; null for a body that is not one. */
        Map<String, Object> json() {
            if (body == null || body.isBlank()) return null;
            try {
                return Json.parseObject(body);
            } catch (RuntimeException notAnObject) {
                return null;
            }
        }

        /** The message of an error answer, else its status. */
        String message() {
            Map<String, Object> json = json();
            String message = json != null ? Runs.string(json, "message") : null;
            return message != null ? status + " " + message : "HTTP " + status;
        }
    }

    private final String api;
    private final String key;
    private final HttpClient http;

    Api(String api, String key) {
        this.api = api;
        this.key = key;
        // the JVM's proxy settings (-Dhttps.proxyHost, -Dhttps.proxyPort) apply
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).proxy(ProxySelector.getDefault()).build();
    }

    Answer post(String path, Object body, Duration timeout) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(URI.create(api + path))
                .timeout(timeout)
                .header("X-API-Key", key)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(Json.write(body)))
                .build();
        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
        return new Answer(response.statusCode(), response.body());
    }

    Answer delete(String path, Duration timeout) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(URI.create(api + path))
                .timeout(timeout)
                .header("X-API-Key", key)
                .DELETE()
                .build();
        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
        return new Answer(response.statusCode(), response.body());
    }
}

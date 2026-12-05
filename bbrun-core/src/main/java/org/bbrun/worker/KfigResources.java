package org.bbrun.worker;

import org.bbrun.config.ResourceAuth;
import org.bbrun.config.ResourceDefinition;

import java.io.IOException;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;

/**
 * The resources a call names by their keys in kfig, built for that call, and the one a
 * query names ({@link #forQuery}).
 *
 * <p>kfig is the suite's configuration service: a key of it ({@code orders/db}) holds how to
 * reach a service in one environment. A worker started with kfig's address reads the key
 * there ({@code GET /values/<scope>/<key>}, with the worker's own API key) and makes the
 * resource the script calls: an HTTP service, or a database. The read goes out, like the
 * worker's calls to srun; it sends the key's name and the worker's key, nothing else.
 *
 * <p>kfig never answers a secret, only its name ({@code {"$secret": "orders.db_password"}}):
 * its value is read where the worker runs ({@link Secrets}). A value read is used for
 * {@value #KEEP_MILLIS} ms before kfig is asked again; a read that failed is not kept.
 *
 * <p>A database made here is read-only ({@link ResourceDefinition#asReadOnly()}). Mocked
 * services and the other kinds (queues, storage, caches, mail) are refused with words that
 * say so. No message of this class holds the worker's key, a secret's value, or what kfig
 * answered beyond the kind of the service.
 */
final class KfigResources {

    /** How long a value read from kfig is used before it is read again. */
    static final long KEEP_MILLIS = 60_000;

    private static final int MAX_KEPT = 256;
    private static final Duration CALL = Duration.ofSeconds(10);
    private static final int MAX_SAID = 300;
    private static final Pattern KIND = Pattern.compile("[A-Za-z][A-Za-z0-9_-]{0,31}");
    private static final Pattern HEADER_NAME = Pattern.compile("[!#$%&'*+.^_`|~0-9A-Za-z-]+");

    /**
     * Where a secret's value is read, by its name. {@code variables} is true when that is the
     * environment variable named after it, so that a secret that is not set can say which
     * variable to set.
     */
    record Secrets(Function<String, String> values, boolean variables) {

        /**
         * iconn's rule: the secret {@code orders.db_password} is the variable
         * {@code ORDERS_DB_PASSWORD} of {@code environment} (the process's: {@code System::getenv}).
         */
        static Secrets ofEnvironment(Function<String, String> environment) {
            return new Secrets(secret -> environment.apply(variable(secret)), true);
        }

        /** The host's own source of secrets: the name gives the value, or null. */
        static Secrets of(Function<String, String> values) {
            return new Secrets(values, false);
        }
    }

    /** A service as kfig answered it (secrets by name only), and when. */
    private record Kept(Map<String, Object> service, long at) {}

    private final String address;
    private final String key;
    private final Secrets secrets;
    private final LongSupplier clock;
    private final HttpClient http;
    private final Map<String, Kept> kept = new ConcurrentHashMap<>();

    /**
     * @param address kfig's API address for the worker's environment, {@code https://kfig.dev/<project>/<environment>/api}
     * @param key     the worker's own API key: sent to kfig as to srun
     * @param secrets where the value of a secret is read
     * @param clock   the time in milliseconds, for the keeping of what was read
     */
    KfigResources(String address, String key, Secrets secrets, LongSupplier clock) {
        this.address = address;
        this.key = key;
        this.secrets = secrets;
        this.clock = clock;
        // the JVM's proxy settings apply, as for srun
        this.http = HttpClient.newBuilder().connectTimeout(CALL).proxy(ProxySelector.getDefault()).build();
    }

    /** As above, with the machine's own clock. */
    KfigResources(String address, String key, Secrets secrets) {
        this(address, key, secrets, () -> System.nanoTime() / 1_000_000);
    }

    /** {@code orders.db_password} → {@code ORDERS_DB_PASSWORD}: every character that is not a letter or a digit is {@code _}. */
    static String variable(String secret) {
        return secret.replaceAll("[^A-Za-z0-9]", "_").toUpperCase(Locale.ROOT);
    }

    /**
     * The resource {@code name} of a run, as the kfig key {@code key} declares it in the
     * worker's environment.
     *
     * @throws Runs.NoWork when kfig has no such service, the worker cannot reach that kind,
     *                     or a secret of it is not set: the message is the run's error
     */
    ResourceDefinition resource(String name, String key) throws InterruptedException {
        Map<String, Object> service = service(key);
        return "database".equals(service.get("type")) ? database(name, key, service)
                : http(name, key, service, "declare " + name + " in bbrun.yaml to reach it");
    }

    /**
     * The resource a query reads, as the kfig key {@code key} declares it: a database for a
     * {@code select}, an HTTP service for a {@code get}. Read, kept and refused as
     * {@link #resource} does; a key of the other kind is refused before anything of it is used.
     *
     * @param database true for a query that reads a database, false for one that reads an HTTP service
     * @throws Runs.NoWork as {@link #resource}, and when the key is of the other kind
     */
    ResourceDefinition forQuery(String name, String key, boolean database) throws InterruptedException {
        Map<String, Object> service = service(key);
        boolean isDatabase = "database".equals(service.get("type"));
        if (database && !isDatabase) throw new Runs.NoWork(key + " is an HTTP service in kfig: a select reads a database");
        if (!database && isDatabase) throw new Runs.NoWork(key + " is a database in kfig: a get reads an HTTP service");
        return isDatabase ? database(name, key, service)
                : http(name, key, service, "a worker that keeps the query, with the service in its bbrun.yaml, reaches it");
    }

    /** What the resource is, for a run's log: never where it is. */
    static String kind(ResourceDefinition resource) {
        return "sql".equals(resource.type()) ? "a database, read-only" : "an HTTP service";
    }

    // ---------------------------------------------------------------
    // The read
    // ---------------------------------------------------------------

    /** The service of {@code key}: what was read within the last minute, else what kfig answers now. */
    private Map<String, Object> service(String key) throws InterruptedException {
        long now = clock.getAsLong();
        Kept last = kept.get(key);
        if (last != null && now - last.at() < KEEP_MILLIS) return last.service();
        Map<String, Object> service = read(key);
        if (kept.size() >= MAX_KEPT) {
            kept.values().removeIf(old -> now - old.at() >= KEEP_MILLIS);
            if (kept.size() >= MAX_KEPT) kept.clear();
        }
        kept.put(key, new Kept(service, now));
        return service;
    }

    /** Asks kfig for {@code key}; answers only a service this worker can reach. */
    private Map<String, Object> read(String key) throws InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(URI.create(address + "/values/" + key))
                .timeout(CALL)
                .header("X-API-Key", this.key)
                .header("Accept", "application/json")
                .GET()
                .build();
        Api.Answer answer;
        try {
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            answer = new Api.Answer(response.statusCode(), response.body());
        } catch (IOException e) {
            throw new Runs.NoWork("kfig did not answer for " + key + ": " + why(e));
        }
        if (answer.status() == 404) throw new Runs.NoWork("kfig has no " + key + " in this environment");
        Map<String, Object> body = answer.json();
        if (answer.status() == 401 || answer.status() == 403) {
            String said = body != null ? Runs.string(body, "message") : null;
            throw new Runs.NoWork("kfig refused the worker's key for " + key + ": "
                    + (said == null || said.isBlank() ? "HTTP " + answer.status() : brief(said)));
        }
        if (!answer.ok()) throw new Runs.NoWork("kfig did not answer for " + key + ": " + brief(answer.message()));
        if (body == null) throw new Runs.NoWork("kfig did not answer for " + key + ": its answer is not JSON");

        Map<String, Object> service = Runs.asObject(body.get("value"));
        if (service == null || !(service.get("type") instanceof String type) || !KIND.matcher(type).matches()) {
            throw new Runs.NoWork(key + " is a setting in kfig, not a service");
        }
        if (service.containsKey("mock")) {
            throw new Runs.NoWork(key + " is mocked in this environment: a worker reaches real services only");
        }
        if (!type.equals("http") && !type.equals("database")) {
            throw new Runs.NoWork(key + " is " + ("aeiou".indexOf(Character.toLowerCase(type.charAt(0))) >= 0 ? "an " : "a ") + type
                    + " in kfig: a worker reaches HTTP services and databases from kfig so far");
        }
        return service;
    }

    /** What went wrong, in words: the first message along the causes, else their kinds. */
    private static String why(Throwable e) {
        StringBuilder kinds = new StringBuilder();
        for (Throwable t = e; t != null; t = t.getCause() == t ? null : t.getCause()) {
            if (t.getMessage() != null && !t.getMessage().isBlank()) return brief(t.getClass().getSimpleName() + ": " + t.getMessage());
            if (!kinds.isEmpty()) kinds.append(", ");
            kinds.append(t.getClass().getSimpleName());
        }
        return kinds.toString();
    }

    private static String brief(String said) {
        String line = said.strip().replaceAll("\\s+", " ");
        return line.length() > MAX_SAID ? line.substring(0, MAX_SAID) + "…" : line;
    }

    // ---------------------------------------------------------------
    // The resources
    // ---------------------------------------------------------------

    /**
     * A database, as {@code bbrun.yaml} declares a real one ({@code type: sql} with its
     * {@code engine}), read-only. What kfig holds is checked here, so that a value that is not
     * written as a database's fails with a field's name and never with its content.
     */
    private ResourceDefinition database(String name, String key, Map<String, Object> service) {
        Map<String, Object> connection = new LinkedHashMap<>();
        String engine = required(key, service, "engine");
        if (!KIND.matcher(engine).matches()) throw new Runs.NoWork(key + ".engine in kfig is not an engine's name");
        connection.put("engine", engine);
        connection.put("host", inAddress(key, "host", required(key, service, "host")));
        Object port = plain(key, "port", service.get("port"));
        if (port != null) {
            if (!(wholeNumber(port) instanceof Long number) || number < 1 || number > 65535) {
                throw new Runs.NoWork(key + ".port in kfig is not a port, a number from 1 to 65535");
            }
            connection.put("port", number.intValue());
        }
        connection.put("database", inAddress(key, "database", required(key, service, "database")));
        String username = text(key, "username", plain(key, "username", service.get("username")));
        if (username != null) connection.put("username", username);
        String password = text(key, "password", plain(key, "password", service.get("password")));
        if (password != null) connection.put("password", password);
        Object ssl = plain(key, "ssl", service.get("ssl"));
        if (ssl != null) {
            if (!(ssl instanceof Boolean) && !"true".equals(ssl) && !"false".equals(ssl)) {
                throw new Runs.NoWork(key + ".ssl in kfig is not true or false");
            }
            connection.put("ssl", ssl instanceof Boolean ? ssl : Boolean.valueOf((String) ssl));
        }
        return new ResourceDefinition(name, "sql", null, Map.of(), ResourceAuth.none(), null, List.of(),
                null, null, null, null, connection).asReadOnly();
    }

    /**
     * An HTTP service: its {@code url}, the headers kfig gives it, the header that carries its
     * API key, and how long a call waits. A {@code security} block (OAuth2 and the like) is
     * refused: called without it, the service would only answer 401.
     *
     * @param otherwise how such a service is reached all the same, for the words of that refusal
     */
    private ResourceDefinition http(String name, String key, Map<String, Object> service, String otherwise) {
        String url = required(key, service, "url");
        boolean address;
        try {
            URI uri = URI.create(url);
            address = uri.getHost() != null && ("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()));
        } catch (IllegalArgumentException e) {
            address = false;
        }
        if (!address) throw new Runs.NoWork(key + ".url in kfig is not an http or https address");
        for (String block : List.of("security", "auth", "oauth2", "authentication")) {
            if (service.get(block) != null) {
                throw new Runs.NoWork(key + " has " + block + " in kfig: of an HTTP service's credentials a worker sends headers"
                        + " and an API key so far; " + otherwise);
            }
        }

        Map<String, String> headers = new LinkedHashMap<>();
        if (service.get("headers") != null) {
            if (!(service.get("headers") instanceof Map<?, ?> given)) {
                throw new Runs.NoWork(key + ".headers in kfig is not an object of header names and values");
            }
            given.forEach((header, value) -> header(headers, key, "headers." + header, String.valueOf(header),
                    plain(key, "headers." + header, value)));
        }
        Object apiKey = plain(key, "apiKey", service.get("apiKey"));
        if (service.get("apiKeyHeader") instanceof String header && !header.isBlank() && apiKey != null) {
            header(headers, key, "apiKey", header.strip(), apiKey);
        }
        Map<String, Object> connection = wholeNumber(service.get("timeoutMs")) instanceof Long ms && ms > 0
                ? Map.of("timeout", ms) : null;
        return new ResourceDefinition(name, "http", url, headers, ResourceAuth.none(), null, List.of(),
                null, null, null, null, connection);
    }

    /** Adds a header, refused here when a call could not carry it: the failure of a call would say its value. */
    private static void header(Map<String, String> headers, String key, String field, String name, Object value) {
        String text = text(key, field, value);
        if (text == null) return;
        if (!HEADER_NAME.matcher(name).matches()) {
            throw new Runs.NoWork(key + "." + field + " in kfig is not a header's name");
        }
        if (text.chars().anyMatch(c -> (c < ' ' && c != '\t') || c == 127)) {
            throw new Runs.NoWork(key + "." + field + " holds a line break or a character no header carries");
        }
        headers.put(name, text);
    }

    /** The text of a field a service must have. */
    private String required(String key, Map<String, Object> service, String field) {
        String text = text(key, field, plain(key, field, service.get(field)));
        if (text == null || text.isBlank()) {
            throw new Runs.NoWork(key + " has no " + field + " in kfig: "
                    + ("url".equals(field) ? "an HTTP service has its url" : "a database has its engine, host and database"));
        }
        return text.strip();
    }

    /** A host or a database's name: never a way to add options to the connection. */
    private static String inAddress(String key, String field, String value) {
        if (value.chars().anyMatch(c -> Character.isWhitespace(c) || "?;&=#".indexOf(c) >= 0)) {
            throw new Runs.NoWork(key + "." + field + " in kfig holds a character no " + field + " has");
        }
        return value;
    }

    /** A value as text; null for none. An object or a list is not text. */
    private static String text(String key, String field, Object value) {
        if (value == null) return null;
        if (value instanceof Map<?, ?> || value instanceof List<?>) {
            throw new Runs.NoWork(key + "." + field + " in kfig is not text");
        }
        return String.valueOf(value);
    }

    /** A whole number, written as a number or as text; the value itself when it is not one. */
    private static Object wholeNumber(Object value) {
        if (value instanceof Integer || value instanceof Long) return ((Number) value).longValue();
        if (value instanceof String text && text.strip().matches("\\d{1,9}")) return Long.parseLong(text.strip());
        return value;
    }

    /** A field's value to use: as kfig wrote it, or the secret it names, read where the worker runs. */
    private Object plain(String key, String field, Object value) {
        if (!(value instanceof Map<?, ?> named) || named.size() != 1 || !(named.get("$secret") instanceof String secret)) {
            return value;
        }
        String read;
        try {
            read = secrets.values().apply(secret);
        } catch (RuntimeException e) {
            throw new Runs.NoWork(key + "." + field + " is the secret " + secret + ": the worker's secrets failed on it ("
                    + e.getClass().getSimpleName() + ")");
        }
        if (read == null) {
            throw new Runs.NoWork(key + "." + field + " is the secret " + secret + ": "
                    + (secrets.variables() ? "set " + variable(secret) + " where the worker runs"
                    : "the worker's secrets have none of that name"));
        }
        if (read.contains(this.key)) {
            throw new Runs.NoWork(key + "." + field + " is the secret " + secret
                    + ", which holds the worker's own API key: no resource is given it");
        }
        return read;
    }
}

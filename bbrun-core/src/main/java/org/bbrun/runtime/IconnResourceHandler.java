package org.bbrun.runtime;

import org.bbrun.config.ResourceDefinition;
import org.bbrun.json.Json;
import dev.iconn.api.Resource;
import dev.iconn.api.database.DatabaseResource;
import dev.iconn.api.email.CapturedEmails;
import dev.iconn.api.email.Email;
import dev.iconn.api.email.EmailResource;
import dev.iconn.api.file.FileResource;
import dev.iconn.api.http.HttpRequest;
import dev.iconn.api.http.HttpResponse;
import dev.iconn.api.http.HttpResource;
import dev.iconn.api.http.WebSocketRefusedException;
import dev.iconn.api.http.WebSocketSession;
import dev.iconn.api.queue.QueueResource;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Universal bridge handler that dispatches operations from BBRun's execution model
 * directly to iconn's {@link Resource} implementations.
 */
public class IconnResourceHandler implements ResourceHandler, ResourceContextAware {

    private final ResourceDefinition definition;
    private final Resource resource;
    private final AtomicLong emailIdCounter = new AtomicLong();
    private ResourceContext context;
    private Connection runConnection;

    public IconnResourceHandler(ResourceDefinition definition, Resource resource) {
        this.definition = definition;
        this.resource = resource;
    }

    @Override
    public ResourceDefinition getDefinition() {
        return definition;
    }

    public Resource getResource() {
        return resource;
    }

    @Override
    public ResponseObject execute(String operation, List<Object> args, Map<String, String> customHeaders) {
        return execute(operation, args, customHeaders, CallOptions.NONE);
    }

    @Override
    public ResponseObject execute(String operation, List<Object> args, Map<String, String> customHeaders, CallOptions options) {
        if (resource instanceof HttpResource http && !(resource instanceof FileResource || resource instanceof QueueResource
                || resource instanceof EmailResource || resource instanceof DatabaseResource)) {
            return executeHttp(http, operation, args, customHeaders, options != null ? options : CallOptions.NONE);
        }
        // Bytes mean something on an HTTP wire only: other resources read them as base64 text
        List<Object> plain = new ArrayList<>(args.size());
        for (Object arg : args) plain.add(arg instanceof BinaryBody b ? b.base64() : arg);
        args = plain;
        if (resource instanceof FileResource file) {
            return executeFile(file, operation, args);
        } else if (resource instanceof QueueResource queue) {
            return executeQueue(queue, operation, args);
        } else if (resource instanceof EmailResource email) {
            return executeEmail(email, operation, args);
        } else if (resource instanceof DatabaseResource db) {
            return executeDatabase(db, operation, args);
        }
        throw new RuntimeException("Unsupported resource type: " + (resource != null ? resource.getClass().getName() : "null"));
    }

    private ResponseObject executeFile(FileResource file, String operation, List<Object> args) {
        long start = System.currentTimeMillis();
        String op = operation.toLowerCase(Locale.ROOT);
        Object body = switch (op) {
            case "get" -> file.get(argString(args, 0));
            case "put" -> file.put(argString(args, 0), args.size() > 1 ? args.get(1) : "");
            case "list" -> file.list(argString(args, 0));
            case "delete" -> file.delete(argString(args, 0));
            default -> throw new RuntimeException(
                    "file resource '" + definition.name() + "' does not support operation '" + operation + "'");
        };
        int status = "get".equals(op) && isMissing(body) ? 404 : 200;
        return new ResponseObject(status, Map.of("Content-Type", "application/json"), body,
                System.currentTimeMillis() - start);
    }

    private boolean isMissing(Object body) {
        return body instanceof Map<?, ?> m && Boolean.FALSE.equals(m.get("exists"));
    }

    private ResponseObject executeQueue(QueueResource queue, String operation, List<Object> args) {
        long start = System.currentTimeMillis();
        String op = operation.toLowerCase(Locale.ROOT);
        Map<String, String> headers = Map.of("Content-Type", "application/json");
        return switch (op) {
            case "send" -> {
                Object payload = args.isEmpty() ? null : args.get(0);
                Map<String, Object> body = queue.send(payload);
                yield new ResponseObject(200, headers, body, System.currentTimeMillis() - start);
            }
            case "receive" -> {
                Object item = queue.receive();
                int status = item != null ? 200 : 204;
                yield new ResponseObject(status, headers, item, System.currentTimeMillis() - start);
            }
            case "peek" -> {
                Object item = queue.peek();
                int status = item != null ? 200 : 204;
                yield new ResponseObject(status, headers, item, System.currentTimeMillis() - start);
            }
            default -> throw new RuntimeException(
                    "queue resource '" + definition.name() + "' does not support operation '" + operation + "'");
        };
    }

    private ResponseObject executeEmail(EmailResource email, String operation, List<Object> args) {
        long start = System.currentTimeMillis();
        String op = operation.toLowerCase(Locale.ROOT);
        Map<String, String> headers = Map.of("Content-Type", "application/json");
        return switch (op) {
            case "send" -> {
                Object value = args.isEmpty() ? null : args.get(0);
                if (!(value instanceof Map<?, ?> message)) {
                    throw new RuntimeException("email resource: send expects a message object");
                }
                String to = recipients(message.get("to"));
                String subject = String.valueOf(message.get("subject"));
                String from = message.get("from") != null
                        ? String.valueOf(message.get("from"))
                        : (definition.from() != null ? definition.from() : "_no-reply@bbrun");
                String body = message.get("body") != null ? String.valueOf(message.get("body")) : "";
                if (subject == null || "null".equals(subject)) {
                    throw new RuntimeException("email resource: message requires a 'subject'");
                }
                if (to == null || to.isBlank()) {
                    throw new RuntimeException("email resource: message requires a 'to' recipient");
                }

                email.send(Email.of(from, to, subject, body));

                String msgId = "msg_" + emailIdCounter.incrementAndGet();
                Map<String, Object> accepted = new LinkedHashMap<>();
                accepted.put("accepted", true);
                accepted.put("messageId", msgId);
                accepted.put("from", from);
                accepted.put("to", to);
                accepted.put("subject", subject);
                yield new ResponseObject(200, headers, accepted, System.currentTimeMillis() - start);
            }
            case "outbox" -> {
                List<Map<String, Object>> outboxList = new ArrayList<>();
                Optional<CapturedEmails> captured = email.capability(CapturedEmails.class);
                if (captured.isEmpty() && email instanceof CapturedEmails cap) {
                    captured = Optional.of(cap);
                }
                if (captured.isPresent()) {
                    int counter = 1;
                    for (Email msg : captured.get().messages()) {
                        Map<String, Object> record = new LinkedHashMap<>();
                        record.put("id", "msg_" + (counter++));
                        record.put("from", msg.from());
                        record.put("to", String.join(", ", msg.to()));
                        record.put("subject", msg.subject());
                        record.put("body", msg.body());
                        record.put("timestampMs", System.currentTimeMillis());
                        outboxList.add(record);
                    }
                }
                yield new ResponseObject(200, headers, outboxList, System.currentTimeMillis() - start);
            }
            default -> throw new RuntimeException(
                    "email resource '" + definition.name() + "' does not support operation '" + operation + "'");
        };
    }

    private ResponseObject executeDatabase(DatabaseResource db, String operation, List<Object> args) {
        long start = System.currentTimeMillis();
        String op = operation.toLowerCase(Locale.ROOT);
        if (!"query".equals(op) && !"execute".equals(op)) {
            throw new RuntimeException("sql resource '" + definition.name() + "' does not support operation '" + operation + "'");
        }
        String sql = args.isEmpty() || args.get(0) == null
                ? null
                : String.valueOf(args.get(0));
        if (sql == null || sql.isBlank()) {
            throw new RuntimeException("sql resource: '" + operation + "' expects a SQL string");
        }
        List<?> parameters = parameters(args);

        // Refused before it runs: a statement that changes rows never runs as a query, nor a select as a change
        String firstWord = sql.trim().split("\\s+")[0].toUpperCase(Locale.ROOT);
        boolean answersRows = ANSWERS_ROWS.contains(firstWord);
        boolean returning = RETURNING.matcher(sql).find();
        // A read-only database is told nothing that changes it: said here, the same for every engine
        if (definition.readOnly()) refuseAChange(op, firstWord);
        if ("query".equals(op) && CHANGES_ROWS.contains(firstWord) && !returning) {
            throw new RuntimeException("sql resource: 'query' answers rows, and this statement (" + firstWord
                    + ") changes them: use execute");
        }
        if ("execute".equals(op) && answersRows) {
            throw new RuntimeException("sql resource: 'execute' changes rows, and a " + firstWord
                    + " answers them: use query");
        }

        Connection runs = null;
        Connection own = null;
        try {
            runs = runConnection(db);
            Connection conn = runs != null ? runs : (own = db.connection());
            if (own != null && definition.readOnly()) own.setReadOnly(true);
            try (PreparedStatement stmt = conn.prepareStatement(sql)) {
                for (int i = 0; i < parameters.size(); i++) {
                    bind(stmt, i + 1, parameters.get(i));
                }
                boolean rows = stmt.execute();
                Map<String, String> headers = Map.of("Content-Type", "application/json");
                if ("query".equals(op)) {
                    if (!rows) {
                        throw new RuntimeException("sql resource: 'query' answers rows, and this statement answered none: use execute");
                    }
                    try (ResultSet rs = stmt.getResultSet()) {
                        return new ResponseObject(200, headers, rows(rs), System.currentTimeMillis() - start);
                    }
                }
                if (rows) {
                    throw new RuntimeException("sql resource: 'execute' changes rows, and this statement answered rows: use query");
                }
                Map<String, Object> res = Map.of("affectedRows", stmt.getUpdateCount());
                return new ResponseObject(200, headers, res, System.currentTimeMillis() - start);
            }
        } catch (SQLException e) {
            String msg = e.getMessage() != null ? e.getMessage() : "";
            if (msg.toLowerCase(Locale.ROOT).contains("not found")) {
                throw new RuntimeException("sql resource: unknown table in query: " + msg, e);
            }
            // A pool that could not connect says it timed out; why it could not is in its cause
            Throwable cause = e;
            while (cause.getCause() != null && cause.getCause() != cause) cause = cause.getCause();
            String why = cause != e && cause.getMessage() != null ? " (" + cause.getMessage().lines().findFirst().orElse("") + ")" : "";
            throw new RuntimeException("sql resource error on " + definition.name() + ": " + msg + why, e);
        } finally {
            if (own != null) {
                if (definition.readOnly()) {
                    try { own.setReadOnly(false); } catch (SQLException ignored) { }
                }
                try { own.close(); } catch (SQLException ignored) { }
            }
        }
    }

    /** What a database that is only read is not told: a statement that changes rows, and any {@code execute} that answers none. */
    private void refuseAChange(String op, String firstWord) {
        if (CHANGES_ROWS.contains(firstWord)) {
            throw new RuntimeException("sql resource '" + definition.name() + "' is read-only: this statement (" + firstWord
                    + ") changes rows, and this database is only read");
        }
        if ("execute".equals(op) && !ANSWERS_ROWS.contains(firstWord)) {
            throw new RuntimeException("sql resource '" + definition.name()
                    + "' is read-only: 'execute' changes rows, and this database is only read");
        }
    }

    /** What reads the rows a statement answered: {@link #read}. */
    @FunctionalInterface
    public interface Rows<T> {
        T read(ResultSet rows) throws SQLException;
    }

    /**
     * Runs one statement that only reads and hands its rows to {@code reader} as the database
     * answers them, values in their JDBC types: for a host that takes the values itself, where
     * {@code query} gives a script rows of text and numbers. Whatever the resource is declared
     * as, the database is only read here, in the three ways of a
     * {@linkplain ResourceDefinition#asReadOnly() read-only} one: a statement that changes rows
     * is refused before it runs, the connection is read-only (JDBC's {@code setReadOnly}), and
     * what the statement did all the same is rolled back, however the read ends. The connection
     * is this read's own, never a run's.
     *
     * @param timeoutSeconds how long the statement may run (JDBC's query timeout); 0 for no limit
     * @param maxRows        the most rows the database sends; 0 for all
     * @throws SQLException what the database or its driver said
     */
    public <T> T read(String sql, int timeoutSeconds, int maxRows, Rows<T> reader) throws SQLException {
        if (!(resource instanceof DatabaseResource db)) {
            throw new RuntimeException("Resource '" + definition.name() + "' is not a database: only a database is read with a statement");
        }
        if (sql == null || sql.isBlank()) throw new RuntimeException("sql resource: a read expects a SQL string");
        refuseAChange("query", sql.trim().split("\\s+")[0].toUpperCase(Locale.ROOT));
        Connection conn = db.connection();
        try {
            // Read-only is said before the transaction starts, as for a run's connection
            conn.setReadOnly(true);
            conn.setAutoCommit(false);
            try (PreparedStatement stmt = conn.prepareStatement(sql)) {
                if (timeoutSeconds > 0) stmt.setQueryTimeout(timeoutSeconds);
                if (maxRows > 0) stmt.setMaxRows(maxRows);
                try (ResultSet rows = stmt.executeQuery()) {
                    return reader.read(rows);
                }
            } finally {
                try { conn.rollback(); } catch (SQLException ignored) { }
            }
        } finally {
            // the pool's next borrower commits and writes again
            try { conn.setAutoCommit(true); } catch (SQLException ignored) { }
            try { conn.setReadOnly(false); } catch (SQLException ignored) { }
            try { conn.close(); } catch (SQLException ignored) { }
        }
    }

    private static final Set<String> ANSWERS_ROWS = Set.of("SELECT", "VALUES", "SHOW", "DESCRIBE", "DESC", "EXPLAIN", "TABLE");
    private static final Set<String> CHANGES_ROWS = Set.of("INSERT", "UPDATE", "DELETE", "MERGE", "UPSERT", "REPLACE",
            "CREATE", "DROP", "ALTER", "TRUNCATE", "GRANT", "REVOKE");
    /** A change that answers rows: INSERT … RETURNING (PostgreSQL, MariaDB, Oracle 23), OUTPUT (SQL Server). */
    private static final java.util.regex.Pattern RETURNING =
            java.util.regex.Pattern.compile("(?i)\\b(returning|output)\\b");

    /** The values of the statement's ? marks: a list after the SQL, {@code db.query("… where id = ?", [id])}. */
    private static List<?> parameters(List<Object> args) {
        if (args.size() < 2 || args.get(1) == null) return List.of();
        if (args.get(1) instanceof List<?> values) return values;
        throw new RuntimeException("sql resource: the values of the statement's ? marks are a list, like [id, total]");
    }

    private static void bind(PreparedStatement stmt, int index, Object value) throws SQLException {
        if (value == null) {
            stmt.setNull(index, java.sql.Types.NULL);
        } else if (value instanceof Map<?, ?> || value instanceof List<?>) {
            stmt.setString(index, Json.write(value));   // a JSON column, or a value kept as text
        } else if (value instanceof Double d && d == Math.rint(d) && !d.isInfinite() && Math.abs(d) < 1e15) {
            stmt.setLong(index, d.longValue());
        } else {
            stmt.setObject(index, value);
        }
    }

    /** The rows, each a map by column; a column is also there in lower case, as databases differ in case. */
    private static List<Map<String, Object>> rows(ResultSet rs) throws SQLException {
        ResultSetMetaData meta = rs.getMetaData();
        int cols = meta.getColumnCount();
        List<Map<String, Object>> rows = new ArrayList<>();
        while (rs.next()) {
            Map<String, Object> row = new LinkedHashMap<>();
            for (int i = 1; i <= cols; i++) {
                String label = meta.getColumnLabel(i);
                Object val = plain(rs.getObject(i));
                row.put(label, val);
                if (!label.toLowerCase(Locale.ROOT).equals(label)) {
                    row.put(label.toLowerCase(Locale.ROOT), val);
                }
            }
            rows.add(row);
        }
        return rows;
    }

    /** A value a script can compare and send on: numbers, text, booleans, and dates as ISO text. */
    private static Object plain(Object value) throws SQLException {
        if (value == null || value instanceof String || value instanceof Number || value instanceof Boolean) return value;
        if (value instanceof java.sql.Timestamp t) return t.toLocalDateTime().format(java.time.format.DateTimeFormatter.ISO_LOCAL_DATE_TIME);
        if (value instanceof java.sql.Date d) return d.toLocalDate().toString();
        if (value instanceof java.sql.Time t) return t.toLocalTime().format(java.time.format.DateTimeFormatter.ISO_LOCAL_TIME);
        if (value instanceof java.time.temporal.TemporalAccessor t) return value.toString();
        if (value instanceof java.sql.Clob c) return c.getSubString(1, (int) c.length());
        if (value instanceof byte[] b) return Base64.getEncoder().encodeToString(b);
        if (value instanceof java.sql.Array a) {
            List<Object> items = new ArrayList<>();
            for (Object item : (Object[]) a.getArray()) items.add(plain(item));
            return items;
        }
        // UUID, JSON and the like: as the database writes them
        return String.valueOf(value);
    }

    // ---------------------------------------------------------------
    // One transaction per database for a run that keeps them (a script run as a function)
    // ---------------------------------------------------------------

    /** The run's own connection to this database, opened in a transaction on first use; null when each statement commits by itself. */
    private Connection runConnection(DatabaseResource db) throws SQLException {
        if (context == null || !context.keepsOneTransactionPerDatabase()) return null;
        if (runConnection == null) {
            Connection opened = db.connection();
            try {
                // Read-only is said before the transaction starts: a database that enforces it (PostgreSQL)
                // then refuses a write itself; to the others (H2 for one) it is only a hint
                if (definition.readOnly()) opened.setReadOnly(true);
                opened.setAutoCommit(false);
            } catch (SQLException e) {
                try { opened.close(); } catch (SQLException ignored) { }
                throw e;
            }
            runConnection = opened;
            context.enlist(this);
        }
        return runConnection;
    }

    /** True for a database scripts only read: its run's transaction is rolled back, never committed. */
    boolean readOnly() {
        return definition.readOnly();
    }

    /** Makes what this run wrote to the database permanent. */
    void commit() throws SQLException {
        if (runConnection != null) runConnection.commit();
    }

    /** Undoes what this run wrote to the database, and gives its connection back. */
    void rollbackAndRelease() {
        if (runConnection == null) return;
        try {
            runConnection.rollback();
        } catch (SQLException ignored) {
            // the connection is given back below; the pool drops one that is broken
        }
        release();
    }

    /** Gives the run's connection back to the pool. */
    void release() {
        if (runConnection == null) return;
        try {
            runConnection.setAutoCommit(true);
            // the pool's next borrower writes again
            if (definition.readOnly()) runConnection.setReadOnly(false);
        } catch (SQLException ignored) {
            // as above
        }
        try {
            runConnection.close();
        } catch (SQLException ignored) {
            // as above
        }
        runConnection = null;
    }

    @Override
    public void attachResourceContext(ResourceContext context) {
        this.context = context;
    }

    private ResponseObject executeHttp(HttpResource http, String operation, List<Object> args, Map<String, String> customHeaders,
                                       CallOptions options) {
        String path = argString(args, 0);
        if (path.startsWith("#")) {
            path = path.substring(1);
        }
        if (!path.startsWith("/") && !HttpResource.isAbsolute(path)) {
            path = "/" + path;
        }
        if ("websocket".equalsIgnoreCase(operation)) {
            return openWebSocket(http, path, customHeaders, options);
        }
        String normalizedVerb = operation.toUpperCase(Locale.ROOT);

        HttpRequest.Builder builder = HttpRequest.builder()
                .method(normalizedVerb)
                .path(path)
                .timeout(options.timeout());

        Object body = args.size() > 1 ? args.get(1) : null;
        if (body instanceof BinaryBody bytes) {
            builder.bytes(bytes.bytes());
            builder.header("Content-Type", bytes.contentType() != null ? bytes.contentType() : "application/octet-stream");
        } else {
            if (body != null) {
                builder.body(body instanceof String s ? s : Json.write(body));
            }
            builder.header("Content-Type", "application/json");
        }
        builder.header("Accept", "application/json");

        if (customHeaders != null) {
            builder.headers(customHeaders);
        }

        long start = System.currentTimeMillis();
        HttpResponse resp;
        try {
            resp = http.send(builder.build());
        } catch (dev.iconn.api.ResourceException e) {
            if (e.getCause() instanceof java.net.http.HttpTimeoutException) {
                throw new RuntimeException(definition.name() + "." + operation + " " + path + ": " + e.getCause().getMessage()
                        + " (a longer wait: timeout in the resource's configuration, or timeout(ms) on the call)", e);
            }
            throw e;
        }
        long duration = System.currentTimeMillis() - start;

        Object parsedBody = parseBody(resp.body());
        return new ResponseObject(resp.statusCode(), resp.headers(), parsedBody, duration, resp.bytes(), resp.headerValues());
    }

    /**
     * {@code resource.websocket(path)}: opens a WebSocket with the call's headers (credentials
     * included). The answer is 101 with the open socket as its body; a refused opening is the
     * server's HTTP answer (403, 426...), with its body.
     */
    private ResponseObject openWebSocket(HttpResource http, String path, Map<String, String> customHeaders, CallOptions options) {
        long start = System.currentTimeMillis();
        try {
            WebSocketSession session = http.openWebSocket(path, customHeaders != null ? customHeaders : Map.of(), options.timeout());
            return new ResponseObject(101, Map.of(), new WebSocketConnection(definition.name(), path, session),
                    System.currentTimeMillis() - start);
        } catch (WebSocketRefusedException refused) {
            HttpResponse resp = refused.response();
            return new ResponseObject(resp.statusCode(), resp.headers(), parseBody(resp.body()),
                    System.currentTimeMillis() - start, resp.bytes(), resp.headerValues());
        } catch (UnsupportedOperationException e) {
            throw new RuntimeException("Resource '" + definition.name() + "' cannot open a WebSocket: " + e.getMessage(), e);
        }
    }

    private static String argString(List<Object> args, int index) {
        if (args == null || args.size() <= index || args.get(index) == null) {
            throw new RuntimeException("operation expects a path string as its first argument");
        }
        Object value = args.get(index);
        if (!(value instanceof String s)) {
            throw new RuntimeException("operation expects a path string, got: " + value.getClass().getSimpleName());
        }
        return s;
    }

    private String recipients(Object to) {
        if (to == null) {
            return null;
        }
        if (to instanceof List<?> list) {
            StringBuilder sb = new StringBuilder();
            for (Object item : list) {
                if (sb.length() > 0) sb.append(", ");
                sb.append(item);
            }
            return sb.toString();
        }
        return String.valueOf(to);
    }

    private Object parseBody(String body) {
        if (body == null || body.isBlank()) {
            return null;
        }
        try {
            return Json.parse(body);
        } catch (Exception e) {
            return body;
        }
    }
}

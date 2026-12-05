package org.bbrun.worker;

import org.bbrun.IntegrationEngine;
import org.bbrun.config.EnvironmentConfig;
import org.bbrun.config.MissingLibraryException;
import org.bbrun.config.ResourceDefinition;
import org.bbrun.runtime.CallOptions;
import org.bbrun.runtime.IconnResourceHandler;
import org.bbrun.runtime.ResourceContext;
import org.bbrun.runtime.ResponseObject;

import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpTimeoutException;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.SQLNonTransientConnectionException;
import java.sql.SQLTimeoutException;
import java.sql.SQLTransientConnectionException;
import java.sql.Types;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.TemporalAccessor;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * The queries a worker answers, and the answering of one.
 *
 * <p>A query is one read of one resource ({@link Query}), asked by a task whose payload
 * names it ({@code "task": "query"}). The worker keeps those of its own configuration (the
 * {@code queries:} of {@code bbrun.yaml}) and answers one by its name; a query written
 * outside names a key of kfig, and is answered only by a worker that reads kfig. A resource
 * of the worker's configuration is reached through the queries the worker keeps and no other
 * way: a query written outside never reads it, whatever it names.
 *
 * <p>The answer is a report: a list of fields, each with its name, its type and its value.
 * A {@code number} is a number as it was read, a boolean 1 or 0; an {@code age} is the whole
 * seconds from a date to now. The value read says which: no query declares a type. A select
 * answers every column of its one row, in the statement's order; a get answers the status
 * of the HTTP answer first, then the fields the query names. Nothing else of what was read
 * leaves this class: no text, no row, no body, and of a failure neither the database's words
 * nor an address. A database is only read: the statement is one SELECT, its connection is
 * read-only and what it did is rolled back, whether the database comes from kfig or from the
 * worker's file.
 */
final class Queries {

    /**
     * What a query answered: its report, {@code {"fields": [{"name": "rows", "type": "number",
     * "value": 1200}, …]}}, and what the run's log says of the read.
     */
    record Answer(Map<String, Object> outputs, String said) {}

    private static final String NO_KFIG =
            "This worker reads no kfig (it was started without --kfig): it runs the queries it keeps, and no other";

    private final Map<String, Query> kept;
    private final IntegrationEngine engine;      // whose configuration the kept queries read; null with none kept
    private final KfigResources kfig;            // null: this worker reads no kfig
    private final LongSupplier now;              // the time, in milliseconds since 1970: what an age is counted to

    /**
     * @param kept   the queries of the worker's configuration, by name ({@link #kept})
     * @param engine the engine of that configuration
     * @param kfig   where the resource of a query written outside is read; null for a worker that reads no kfig
     * @param now    the time in milliseconds since 1970
     */
    Queries(Map<String, Query> kept, IntegrationEngine engine, KfigResources kfig, LongSupplier now) {
        this.kept = new TreeMap<>(kept);
        this.engine = engine;
        this.kfig = kfig;
        this.now = now;
    }

    /** The queries of the engine's configuration and those kfig's resources allow, with the machine's clock. */
    static Queries of(IntegrationEngine engine, KfigResources kfig) {
        return new Queries(kept(engine), engine, kfig, System::currentTimeMillis);
    }

    /**
     * The queries the engine's configuration keeps, by name: the {@code queries:} of its
     * environment, each checked against the resources of that environment. None for a worker
     * without an engine.
     *
     * @throws Query.NotRight for the first that is not right, naming it
     */
    static Map<String, Query> kept(IntegrationEngine engine) {
        Map<String, Query> kept = new TreeMap<>();
        if (engine == null) return kept;
        EnvironmentConfig environment = engine.getConfig().getEnvironment(null);
        environment.queries().forEach((name, written) -> kept.put(name, Query.kept(name, written, environment)));
        return kept;
    }

    /** The names of the queries the worker keeps, in order. */
    List<String> names() {
        return List.copyOf(kept.keySet());
    }

    /** True for a worker that reads kfig: it answers a query written outside, on a key of kfig. */
    boolean readsKfig() {
        return kfig != null;
    }

    /**
     * The queries the worker keeps, as it describes them: each by its name and what it reads
     * ({@code database} or {@code http}), in the order of their names. Never a statement, a
     * path, a resource's name or a field.
     */
    List<Object> held() {
        List<Object> queries = new ArrayList<>();
        for (Query query : kept.values()) queries.add(query.held());
        return queries;
    }

    /**
     * The query a task asks, the {@code query} of its payload: the one the worker keeps under
     * the {@code name} it gives, and nothing beside that name, or the one written there, which
     * names a key of kfig.
     *
     * @throws Runs.NoWork when the worker keeps no such query, reads no kfig, or the query is not written as one
     */
    Query asked(Map<String, Object> payload) {
        Map<String, Object> asked = Runs.asObject(payload.get("query"));
        if (asked == null) {
            throw new Runs.NoWork("The task is a query and brings none: a query names a resource of kfig with a select or a get, "
                    + "or a query the worker keeps");
        }
        if (asked.get("name") != null) {
            // The statement, the path and the resource of a kept query are the worker's file's: nothing is added from outside
            for (Map.Entry<String, Object> beside : asked.entrySet()) {
                if (!beside.getKey().equals("name") && beside.getValue() != null) {
                    throw new Runs.NoWork("The query has " + Query.shown(beside.getKey())
                            + " beside its name: a query the worker keeps is asked by its name alone");
                }
            }
            Query query = asked.get("name") instanceof String name ? kept.get(name) : null;
            if (query == null) {
                String name = asked.get("name") instanceof String text && Query.NAME.matcher(text).matches() ? text : "of that name";
                throw new Runs.NoWork("This worker keeps no query " + name + "; it keeps"
                        + (kept.isEmpty() ? " none" : ": " + String.join(", ", kept.keySet())));
            }
            return query;
        }
        if (kfig == null) throw new Runs.NoWork(NO_KFIG);
        try {
            return Query.typed(asked);
        } catch (Query.NotRight wrong) {
            throw new Runs.NoWork(wrong.getMessage());
        }
    }

    /**
     * Reads what the query reads and answers its report. The run's log gets what was read (the
     * key of kfig or the kept query's name, and the kind) and how the read went (rows and
     * fields, or the status), never the statement, the path or a value.
     *
     * @param timeoutSeconds how long the read may take: the statement's timeout, or the wait for the HTTP answer
     * @param say            the worker's own log, on its machine
     * @throws Runs.NoWork when the read fails or a value of its answer is neither a number nor a date: the message is the run's error
     */
    Answer answer(Query query, int timeoutSeconds, LogBuffer log, Consumer<String> say) throws InterruptedException {
        boolean database = query.select() != null;
        // What the failures of the read name: the key of kfig, or the kept query; never where the resource is
        String source;
        ResourceDefinition resource;
        java.nio.file.Path folder = null;
        if (query.name() == null) {
            if (kfig == null) throw new Runs.NoWork(NO_KFIG);
            source = query.resource();
            resource = kfig.forQuery(database ? "db" : "api", query.resource(), database);
            log.add("DEBUG", resource.name() + ": " + query.resource() + " of kfig, " + KfigResources.kind(resource));
        } else {
            source = "The " + (database ? "database" : "service") + " of " + query.name();
            EnvironmentConfig environment = engine.getConfig().getEnvironment(null);
            resource = environment.getResource(query.resource());
            folder = engine.getConfig().baseDir();
            log.add("DEBUG", query.name() + ": a query this worker keeps, of " + (database ? "a database, read-only" : "an HTTP service"));
        }
        if (database) resource = resource.asReadOnly();

        ResourceContext context;
        try {
            context = new ResourceContext(new EnvironmentConfig("query", Map.of(resource.name(), resource)), folder);
        } catch (MissingLibraryException missing) {
            // which driver to add: the engine's name and the library's, nothing of the database
            throw new Runs.NoWork(missing.getMessage());
        } catch (RuntimeException e) {
            if (query.name() == null) throw new Runs.NoWork(e.getMessage() != null ? e.getMessage() : source + " could not be opened");
            // What the worker's file says of the resource stays on the machine
            say.accept("query " + query.name() + ": its resource could not be opened: " + e.getMessage());
            throw new Runs.NoWork(source + " could not be opened (" + e.getClass().getSimpleName() + "): the worker's own log says why");
        }
        try (context) {
            return database ? select(query, source, context, resource.name(), timeoutSeconds)
                    : get(query, source, context, resource.name(), timeoutSeconds);
        } catch (Runs.NoWork none) {
            throw none;
        } catch (RuntimeException e) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
            // Whatever it is, its words may hold what was read
            throw new Runs.NoWork("The query failed (" + e.getClass().getSimpleName() + ")");
        }
    }

    // ---------------------------------------------------------------
    // A database
    // ---------------------------------------------------------------

    private Answer select(Query query, String source, ResourceContext context, String name, int timeoutSeconds) {
        IconnResourceHandler database = (IconnResourceHandler) context.getHandler(name);
        List<Object> fields;
        try {
            // two rows at most are asked of the database: one is the answer, a second says there are more
            fields = database.read(query.select(), timeoutSeconds, 2, this::oneRow);
        } catch (SQLException e) {
            throw new Runs.NoWork(why(source, e, timeoutSeconds));
        }
        return new Answer(Runs.object("fields", fields), "1 row, " + fields(fields.size()));
    }

    /** The one row the statement returned, as fields: every column, in the statement's order, typed by its value. */
    private List<Object> oneRow(ResultSet rows) throws SQLException {
        ResultSetMetaData meta = rows.getMetaData();
        int columns = meta.getColumnCount();
        if (columns > Query.MAX_FIELDS) {
            throw new Runs.NoWork("The query returned " + columns + " columns: a query returns at most " + Query.MAX_FIELDS
                    + ", each a field of its answer");
        }
        List<String> names = new ArrayList<>();
        for (int column = 1; column <= columns; column++) names.add(named(column, meta.getColumnLabel(column), names));
        if (!rows.next()) throw new Runs.NoWork("The query returned no row");
        Object[] row = new Object[columns];
        boolean[] dates = new boolean[columns];
        for (int i = 0; i < columns; i++) {
            Object value = rows.getObject(i + 1);
            dates[i] = isDate(meta.getColumnType(i + 1));
            // A driver's own kind of date (SQL Server's, Oracle's) is asked again as JDBC's
            if (value != null && !(value instanceof Number || value instanceof Boolean || value instanceof CharSequence)
                    && instant(value, false) == null && dates[i]) {
                value = rows.getTimestamp(i + 1);
            }
            row[i] = value;
        }
        if (rows.next()) throw new Runs.NoWork("The query returned more than one row: a query returns one");
        List<Object> fields = new ArrayList<>();
        for (int i = 0; i < columns; i++) {
            // No value says no type: the column does
            fields.add(row[i] == null ? field(names.get(i), dates[i] ? "age" : "number", null) : field(names.get(i), row[i], false));
        }
        return fields;
    }

    /**
     * The name of the field a column is: its label in lower case. A label that is no name of a
     * field (an expression nobody named, a name an answer has of its own, one a column before
     * it has) fails the read, with the label cut short and what to write.
     */
    private static String named(int column, String label, List<String> taken) {
        String name = label == null ? "" : label.strip().toLowerCase(Locale.ROOT);
        if (name.isEmpty()) throw new Runs.NoWork("Column " + column + " has no name: name it, like count(*) as rows");
        if (Query.ANSWERS_OWN.contains(name)) {
            throw new Runs.NoWork("The column " + name + " has a name no field takes: an answer has its own " + name
                    + ", so no field is named status or ms");
        }
        if (!Query.FIELD.matcher(name).matches()) {
            String shown = name.replaceAll("[\\s\\p{Cntrl}]+", " ");
            if (shown.length() > 40) shown = shown.substring(0, 40) + "…";
            throw new Runs.NoWork("The column " + shown + " has no name a field takes: name it, like " + shown + " as rows");
        }
        if (taken.contains(name)) throw new Runs.NoWork("Two columns are named " + name);
        return name;
    }

    private static boolean isDate(int type) {
        return type == Types.TIMESTAMP || type == Types.TIMESTAMP_WITH_TIMEZONE || type == Types.DATE
                || type == -101 || type == -102        // Oracle: TIMESTAMP WITH (LOCAL) TIME ZONE
                || type == -155;                       // SQL Server: DATETIMEOFFSET
    }

    /** Why a read of a database failed, by the kind of its SQLSTATE: never the database's own words, which may hold a value. */
    private static String why(String source, SQLException e, int timeoutSeconds) {
        String state = null;
        boolean timedOut = false;
        boolean connection = false;
        int depth = 0;
        for (Throwable t = e; t != null && depth++ < 20; t = t.getCause() == t ? null : t.getCause()) {
            if (t instanceof SQLTimeoutException) timedOut = true;
            if (t instanceof SQLTransientConnectionException || t instanceof SQLNonTransientConnectionException) connection = true;
            if (state == null && t instanceof SQLException sql && sql.getSQLState() != null
                    && sql.getSQLState().matches("[0-9A-Z]{5}")) {
                state = sql.getSQLState();
            }
        }
        String code = state != null ? " (SQLSTATE " + state + ")" : "";
        // 57014: the statement was cancelled, which is how PostgreSQL and H2 end one that runs too long; HYT00: the driver's timeout
        if ((timedOut && !connection) || "57014".equals(state) || "HYT00".equals(state)) {
            return "Ran past its timeout of " + timeoutSeconds + "s";
        }
        if (state != null && state.startsWith("28")) return source + " refused the account it is opened with" + code;
        if (connection || (state != null && state.startsWith("08"))) return source + " could not be reached" + code;
        if (state != null && state.startsWith("42")) {
            return source + " refused the statement: an error in it, or a table, a column or a right it lacks" + code;
        }
        if (state != null && state.startsWith("22")) return source + " refused the statement: a value it could not compute or convert" + code;
        return source + " refused the statement" + (state != null ? code : " (" + e.getClass().getSimpleName() + ")");
    }

    // ---------------------------------------------------------------
    // An HTTP service
    // ---------------------------------------------------------------

    private Answer get(Query query, String source, ResourceContext context, String name, int timeoutSeconds) {
        ResponseObject response;
        try {
            response = context.getHandler(name).execute("get", List.of(query.get()), null,
                    new CallOptions(Duration.ofSeconds(timeoutSeconds)));
        } catch (RuntimeException e) {
            if (Thread.currentThread().isInterrupted()) throw e;
            // The account of a call that failed names the address it called: only its kind is said
            Throwable root = e;
            boolean timedOut = false;
            int depth = 0;
            for (Throwable t = e; t != null && depth++ < 20; t = t.getCause() == t ? null : t.getCause()) {
                if (t instanceof HttpTimeoutException && !(t instanceof HttpConnectTimeoutException)) timedOut = true;
                root = t;
            }
            if (timedOut) throw new Runs.NoWork("Ran past its timeout of " + timeoutSeconds + "s");
            throw new Runs.NoWork(source + " did not answer (" + root.getClass().getSimpleName() + ")");
        }
        // The status first, whatever it is, then the fields the query names
        List<Object> fields = new ArrayList<>();
        fields.add(field("status", "number", response.status()));
        for (Query.Field field : query.fields()) {
            fields.add(field(field.name(), at(response.body(), field.path() != null ? field.path() : field.name()), true));
        }
        return new Answer(Runs.object("fields", fields), "GET answered " + response.status() + ", " + fields(query.fields().size()));
    }

    /** The value at {@code path} of a JSON body: keys joined by dots, a number the position in a list; null when the body has none. */
    static Object at(Object body, String path) {
        Object value = body;
        for (String step : path.split("\\.")) {
            if (value instanceof Map<?, ?> object) {
                value = object.get(step);
            } else if (value instanceof List<?> list && step.matches("\\d{1,9}")) {
                int position = Integer.parseInt(step);
                value = position < list.size() ? list.get(position) : null;
            } else {
                return null;
            }
        }
        return value;
    }

    // ---------------------------------------------------------------
    // Fields
    // ---------------------------------------------------------------

    private static String fields(int count) {
        return count == 1 ? "1 field" : count + " fields";
    }

    /** A field of the report: its name, its type, and its value when it has one. */
    private static Map<String, Object> field(String name, String type, Object value) {
        Map<String, Object> field = Runs.object("name", name, "type", type);
        if (value != null) field.put("value", value);
        return field;
    }

    /**
     * The field a value is, typed by the value itself. A number is a {@code number} as it is
     * and a boolean one as 1 or 0; a date is an {@code age}, the whole seconds from it to now,
     * never below 0. What has no value is a {@code number} without one.
     *
     * @param json true for a value of a JSON body, where a date is ISO 8601 text
     * @throws Runs.NoWork for a value that is neither: text, or anything else
     */
    private Map<String, Object> field(String name, Object value, boolean json) {
        if (value == null) return field(name, "number", null);
        if (value instanceof Boolean yes) return field(name, "number", yes ? 1 : 0);
        if (value instanceof Number number) return field(name, "number", plain(number));
        Long then = instant(value, json);
        if (then != null) return field(name, "age", Math.max(0, Math.floorDiv(now.getAsLong() - then, 1000L)));
        if (value instanceof CharSequence || value instanceof Character || value instanceof java.sql.Clob || value instanceof java.util.UUID) {
            throw new Runs.NoWork(name + " is text: a field is a number or a date");
        }
        throw new Runs.NoWork(name + " is neither a number nor a date: a field is a number or a date");
    }

    /** A number as JSON writes one: whole numbers and decimals as they are; what is not a number (NaN, an infinity) is no value. */
    private static Object plain(Number number) {
        if (number instanceof Integer || number instanceof Long || number instanceof java.math.BigInteger
                || number instanceof java.math.BigDecimal) {
            return number;
        }
        if (number instanceof Short || number instanceof Byte) return number.intValue();
        // a float's digits as it prints them, not the nearest double's
        double value = number instanceof Float ? Double.parseDouble(number.toString()) : number.doubleValue();
        return Double.isFinite(value) ? (Object) value : null;
    }

    /**
     * The moment a value says, in milliseconds since 1970; null when it is not a date. A date
     * or a timestamp without a time zone is read in the time zone of this machine, as JDBC
     * does. In a JSON body a date is ISO 8601 text, read as UTC when it names no zone; a number
     * there is a number, never a date.
     */
    private static Long instant(Object value, boolean json) {
        try {
            if (value instanceof java.sql.Time) return null;
            if (value instanceof java.util.Date date) return date.getTime();
            if (value instanceof Instant instant) return instant.toEpochMilli();
            if (value instanceof OffsetDateTime dateTime) return dateTime.toInstant().toEpochMilli();
            if (value instanceof ZonedDateTime dateTime) return dateTime.toInstant().toEpochMilli();
            if (value instanceof LocalDateTime dateTime) return dateTime.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
            if (value instanceof LocalDate date) return date.atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli();
            if (json && value instanceof String text) {
                String written = text.strip();
                if (written.length() > 64) return null;
                if (written.matches("\\d{4}-\\d{2}-\\d{2}")) {
                    return LocalDate.parse(written).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli();
                }
                TemporalAccessor parsed = DateTimeFormatter.ISO_DATE_TIME.parseBest(written, ZonedDateTime::from, LocalDateTime::from);
                return parsed instanceof ZonedDateTime zoned ? zoned.toInstant().toEpochMilli()
                        : ((LocalDateTime) parsed).toInstant(ZoneOffset.UTC).toEpochMilli();
            }
            return null;
        } catch (DateTimeException | ArithmeticException notADate) {
            return null;
        }
    }
}

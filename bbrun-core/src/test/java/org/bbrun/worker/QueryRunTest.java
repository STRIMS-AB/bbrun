package org.bbrun.worker;

import com.sun.net.httpserver.HttpServer;
import org.bbrun.IntegrationEngine;
import org.bbrun.json.Json;
import org.h2.tools.Server;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The tasks a worker knows itself, against a stand-in srun and a stand-in kfig, a real
 * database (an H2 server) and a real HTTP service on this machine. A task {@code query}
 * written in the payload reads a resource of kfig, one the worker keeps reads a resource of
 * its own file, and srun gets a report: the fields, each with its name, its type and its
 * number, and nothing else. A task {@code describe} says what the worker is.
 */
class QueryRunTest {

    private static final String KEY = "sk_test_0123456789abcdef";
    private static final String ERP_KEY = "erp-key-7f3a9c";
    private static final String ERP_TOKEN = "erp-token-c41d07";
    private static final String DB_PASSWORD = "h2-pass-51b2e8";
    private static final RunTask.Timing FAST = new RunTask.Timing(50, 300, 2_000, 50);
    /** The newest order of the database, on the clock of this machine, and the moment the tests call now: 312 seconds later. */
    private static final LocalDateTime NEWEST = LocalDateTime.of(2026, 12, 1, 10, 0, 0);
    private static final long NOW = NEWEST.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli() + 312_000;

    /** A request the HTTP service got, with the headers its configuration makes the worker send. */
    record Got(String method, String path, String apiKey, String tenant, String authorization) {}

    @TempDir
    Path folder;
    private FakeSrun srun;
    private FakeKfig kfig;
    private HttpServer erp;
    private final List<Got> erpGot = new CopyOnWriteArrayList<>();
    private Server h2;
    private int h2Port;
    private IntegrationEngine engine;
    private KfigResources resources;
    private RunTask task;
    private final Map<String, String> environment = new ConcurrentHashMap<>();
    private final AtomicLong kfigClock = new AtomicLong(1_000_000);
    private final List<String> said = new CopyOnWriteArrayList<>();
    private final AtomicBoolean stopNow = new AtomicBoolean();

    @BeforeEach
    void start() throws Exception {
        srun = new FakeSrun();
        kfig = new FakeKfig();

        erp = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        erp.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            exchange.getRequestBody().readAllBytes();
            erpGot.add(new Got(exchange.getRequestMethod(), exchange.getRequestURI().toString(),
                    exchange.getRequestHeaders().getFirst("X-API-Key"), exchange.getRequestHeaders().getFirst("X-Tenant"),
                    exchange.getRequestHeaders().getFirst("Authorization")));
            if (path.equals("/slow")) {
                try {
                    Thread.sleep(2_500);
                } catch (InterruptedException ignored) {
                }
            }
            int status = path.equals("/down") ? 503 : 200;
            String body = switch (path) {
                case "/text" -> "all good, 14 orders waiting";
                case "/down" -> "{\"error\": \"busy\", \"queue\": {\"depth\": 40}}";
                case "/list" -> "[{\"count\": 5}, {\"count\": 8}]";
                default -> """
                        {"queue": {"depth": 3, "oldest": "%s", "name": "orders"},
                         "items": [{"count": 7}, {"count": 9}], "up": true, "ratio": 0.25, "big": 12345678901,
                         "started": %d, "customer": {"name": "Ana", "card": "4111-secret"}}"""
                        .formatted(Instant.ofEpochMilli(NOW - 312_000), NOW - 90_500);
            };
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", path.equals("/text") ? "text/plain" : "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        erp.start();

        try (ServerSocket free = new ServerSocket(0)) {
            h2Port = free.getLocalPort();
        }
        h2 = Server.createTcpServer("-tcpPort", String.valueOf(h2Port), "-baseDir",
                Files.createDirectories(folder.resolve("h2")).toString(), "-ifNotExists").start();
        // The database kfig declares: two orders, the newest of 10:00
        sql("orders", "CREATE TABLE orders (id VARCHAR(20) PRIMARY KEY, customer VARCHAR(50), total DECIMAL(10,2), paid BOOLEAN, created_at TIMESTAMP)");
        sql("orders", "INSERT INTO orders VALUES ('ord_1', 'ana', 25.50, TRUE, TIMESTAMP '2026-12-01 09:00:00'), "
                + "('ord_2', 'bo', 4.25, FALSE, TIMESTAMP '2026-12-01 10:00:00')");
        // The database of the worker's own file: five entries
        sql("ledger", "CREATE TABLE entries (id INT PRIMARY KEY, amount INT, booked_at TIMESTAMP)");
        sql("ledger", "INSERT INTO entries VALUES (1, 10, TIMESTAMP '2026-12-01 08:00:00'), (2, 20, TIMESTAMP '2026-12-01 08:30:00'), "
                + "(3, 30, TIMESTAMP '2026-12-01 09:00:00'), (4, 40, TIMESTAMP '2026-12-01 09:30:00'), (5, 50, TIMESTAMP '2026-12-01 10:04:00')");

        Files.writeString(folder.resolve("bbrun.yaml"), yaml("""
                queries:
                  ledger_entries:
                    resource: ledger
                    select: select count(*) as entries, sum(amount) as booked, max(booked_at) as newest from entries
                  erp_health:
                    resource: erp
                    get: /health?deep=true
                    fields:
                      depth: queue.depth
                      up:
                      waiting: queue.oldest
                """));
        engine = IntegrationEngine.fromConfig(folder.resolve("bbrun.yaml")).noFiles().env(Map.of()).build();
        resources = new KfigResources(kfig.address(), KEY, KfigResources.Secrets.ofEnvironment(environment::get), kfigClock::get);
        task = worker(resources, false);

        kfig.value("orders/erp", """
                {"type": "http", "url": "http://127.0.0.1:%d", "timeoutMs": 500, "apiKeyHeader": "X-API-Key",
                 "apiKey": {"$secret": "orders.erp_key"}, "headers": {"X-Tenant": "acme"}}""".formatted(erp.getAddress().getPort()));
        kfig.value("orders/db", """
                {"type": "database", "engine": "h2", "host": "127.0.0.1", "port": %d, "database": "orders",
                 "username": "sa", "password": {"$secret": "orders.db_password"}, "ssl": false}""".formatted(h2Port));
        environment.put("ORDERS_ERP_KEY", ERP_KEY);
        environment.put("ORDERS_DB_PASSWORD", DB_PASSWORD);
    }

    /**
     * The worker's own file: its ledger database, the ERP with its token, and a resource whose
     * name is written as a key of kfig is, which reaches the ledger and not the orders.
     */
    private String yaml(String queries) {
        return """
                defaultEnvironment: here
                environments:
                  here:
                    resources:
                      ledger:
                        type: sql
                        engine: h2
                        host: 127.0.0.1
                        port: %d
                        database: ledger
                        username: sa
                        password: "%s"
                      orders/db:
                        type: sql
                        engine: h2
                        host: 127.0.0.1
                        port: %d
                        database: ledger
                        username: sa
                        password: "%s"
                      erp:
                        baseUrl: "http://127.0.0.1:%d"
                        headers: { X-Tenant: local }
                        auth: { type: bearer, token: "%s" }
                      events:
                        type: queue
                """.formatted(h2Port, DB_PASSWORD, h2Port, DB_PASSWORD, erp.getAddress().getPort(), ERP_TOKEN) + queries;
    }

    @AfterEach
    void stop() {
        dev.iconn.connector.database.RealDatabaseConnector.closePools();
        h2.stop();
        erp.stop(0);
        kfig.close();
        srun.close();
    }

    /** A worker of the engine's file, reading kfig or not, running scripts or not; its clock says {@link #NOW}. */
    private RunTask worker(KfigResources kfigResources, boolean noScripts) {
        return new RunTask(new Api(srun.url() + "/shop/prd/api", KEY), new Runs.Where("shop", "prd", "dc1", null, "dc1-a"),
                engine, null, kfigResources, new Queries(Queries.kept(engine), engine, kfigResources, () -> NOW), noScripts,
                "bbrun/test", FAST, stopNow::get, said::add);
    }

    private Connection connect(String database) throws Exception {
        return DriverManager.getConnection("jdbc:h2:tcp://127.0.0.1:" + h2Port + "/" + database, "sa", DB_PASSWORD);
    }

    private void sql(String database, String statement) throws Exception {
        try (Connection c = connect(database); Statement st = c.createStatement()) {
            st.execute(statement);
        }
    }

    private int count(String database, String table) throws Exception {
        try (Connection c = connect(database); Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + table)) {
            rs.next();
            return rs.getInt(1);
        }
    }

    /** A run of kind task, as srun hands it: no script, and the payload. */
    private static Map<String, Object> handed(Object payload, int timeoutSeconds) {
        Map<String, Object> run = Runs.object("id", "run_q", "job", "checks/orders", "jobName", "Orders", "trigger", "schedule",
                "attempt", 1, "timeoutSeconds", timeoutSeconds, "kind", "task");
        if (payload != null) run.put("payload", payload);
        return run;
    }

    /** The task {@code query} with this query: {@code {"task": "query", "query": {…}}}. */
    private static Map<String, Object> asking(Object query) {
        Map<String, Object> payload = Runs.object("task", "query");
        if (query != null) payload.put("query", query);
        return payload;
    }

    private static Map<String, Object> run(Object query, int timeoutSeconds) {
        return handed(asking(query), timeoutSeconds);
    }

    /** A query written outside on a database: its resource and its statement, and nothing else. */
    private static Map<String, Object> select(String resource, String select) {
        return Runs.object("resource", resource, "select", select);
    }

    /** A query written outside on an HTTP service, with the fields it names. */
    private static Map<String, Object> get(String resource, String path, Object... fields) {
        return Runs.object("resource", resource, "get", path, "fields", List.of(fields));
    }

    /** A field a get names, read under its name. */
    private static Map<String, Object> named(String name) {
        return Runs.object("name", name);
    }

    /** A field a get names, read at a path. */
    private static Map<String, Object> at(String name, String path) {
        return Runs.object("name", name, "path", path);
    }

    /** The query the worker keeps under this name. */
    private static Map<String, Object> kept(String name) {
        return Runs.object("name", name);
    }

    /** A report: {@code {"fields": […]}}, in this order. */
    private static Map<String, Object> report(Object... fields) {
        return Runs.object("fields", List.of(fields));
    }

    private static Map<String, Object> number(String name, Object value) {
        return Runs.object("name", name, "type", "number", "value", value);
    }

    private static Map<String, Object> age(String name, int seconds) {
        return Runs.object("name", name, "type", "age", "value", seconds);
    }

    /** A field whose resource had no value: its name and its type alone. */
    private static Map<String, Object> none(String name, String type) {
        return Runs.object("name", name, "type", type);
    }

    /** Runs a task that must be answered, and gives its outputs: the whole object srun got. */
    private Map<String, Object> answeredTask(RunTask worker, Object payload) {
        srun.calls.clear();
        worker.run(handed(payload, 20));
        Map<String, Object> done = srun.done();
        assertNotNull(done);
        assertEquals("succeeded", Runs.string(done, "status"), String.valueOf(done));
        assertNull(done.get("error"));
        assertNull(done.get("response"));
        assertEquals(List.of("outputs", "status", "summary"), done.keySet().stream().sorted().toList(), "what done holds");
        return Runs.asObject(done.get("outputs"));
    }

    private Map<String, Object> answered(RunTask worker, Object query) {
        return answeredTask(worker, asking(query));
    }

    private Map<String, Object> answered(Object query) {
        return answered(task, query);
    }

    /** Runs a task that must fail, and gives the sentence it failed with: the run's error, and the last line of its log. */
    private String failedTask(RunTask worker, Object payload) {
        srun.calls.clear();
        worker.run(handed(payload, 20));
        Map<String, Object> done = srun.done();
        assertNotNull(done);
        assertEquals("failed", Runs.string(done, "status"), String.valueOf(done));
        assertEquals(List.of("error", "status"), done.keySet().stream().sorted().toList(), "a failure is its status and one sentence");
        String error = Runs.string(done, "error");
        assertEquals("ERROR " + error, srun.log().getLast());
        return error;
    }

    private String failed(RunTask worker, Object query) {
        return failedTask(worker, asking(query));
    }

    private String failed(Object query) {
        return failed(task, query);
    }

    /**
     * Nothing of a secret, the worker's key, an address inside the network, a statement, a path
     * or a value that was read is in what srun was sent or the worker said.
     */
    private void assertNothingLeft(String... more) {
        String sent = (srun.calls.stream().map(call -> Json.write(call.body())).toList() + " " + said).toLowerCase();
        List<String> kept = new ArrayList<>(List.of(KEY, ERP_KEY, ERP_TOKEN, DB_PASSWORD, "127.0.0.1:" + h2Port,
                "127.0.0.1:" + erp.getAddress().getPort(), "count(", "from orders", "from entries", "/health", "4111-secret"));
        kept.addAll(List.of(more));
        for (String one : kept) assertFalse(sent.contains(one.toLowerCase()), "left the worker: " + one);
    }

    // ---------------------------------------------------------------
    // A query written in the payload: its resource is a key of kfig
    // ---------------------------------------------------------------

    @Test
    void aSelectWrittenInThePayloadReadsADatabaseOfKfigAndReportsEveryColumnInOrder() {
        Map<String, Object> outputs = answered(select("orders/db",
                "select count(*) as rows, max(created_at) as newest, sum(total) as total from orders"));

        assertEquals(report(number("rows", 2), age("newest", 312), number("total", new java.math.BigDecimal("29.75"))), outputs,
                "every column of the row, in the statement's order, each typed by its value");
        assertEquals("{\"fields\":[{\"name\":\"rows\",\"type\":\"number\",\"value\":2},{\"name\":\"newest\",\"type\":\"age\",\"value\":312},"
                + "{\"name\":\"total\",\"type\":\"number\",\"value\":29.75}]}", Json.write(outputs), "the report, as srun gets it");
        assertEquals(List.of(new FakeKfig.Read("orders/db", KEY)), kfig.reads, "one read of kfig, with the worker's own key");
        assertEquals(List.of("DEBUG db: orders/db of kfig, a database, read-only", "INFO query: 1 row, 3 fields"), srun.log());
        assertTrue(Runs.string(srun.done(), "summary").matches("\\d+ ms, 1 row, 3 fields"), Runs.string(srun.done(), "summary"));
        assertNothingLeft("\"ana\"", "customer", "created_at");
    }

    @Test
    void aGetWrittenInThePayloadReportsTheStatusFirstThenEachFieldAtItsPath() {
        Map<String, Object> outputs = answered(get("orders/erp", "/health",
                at("depth", "queue.depth"), at("second", "items.1.count"), named("up"), at("waiting", "queue.oldest"), named("started"),
                named("ratio"), at("big", "big"), at("missing", "queue.none"), at("beyond", "items.5.count"), at("deeper", "up.since")));

        assertEquals(report(number("status", 200), number("depth", 3), number("second", 9), number("up", 1), age("waiting", 312),
                        number("started", NOW - 90_500), number("ratio", new java.math.BigDecimal("0.25")), number("big", 12345678901L),
                        none("missing", "number"), none("beyond", "number"), none("deeper", "number")), outputs,
                "the status, then each field read at its path: a number or a boolean is a number, a date written as ISO 8601 "
                        + "an age, a number of milliseconds a number like any other, and a path the body lacks no value");
        assertEquals(List.of(new Got("GET", "/health", ERP_KEY, "acme", null)), erpGot,
                "one GET, with the headers kfig gives the service and its secret read where the worker runs");
        assertEquals(List.of("DEBUG api: orders/erp of kfig, an HTTP service", "INFO query: GET answered 200, 10 fields"), srun.log());
        assertNothingLeft("Ana", "\"orders\"");
    }

    @Test
    void anHttpAnswerThatIsNotJsonOrNotASuccessIsStillAnAnswer() {
        assertEquals(report(number("status", 200), none("depth", "number")), answered(get("orders/erp", "/text", at("depth", "queue.depth"))),
                "a body that is not JSON gives no value, and is not a failure");
        assertEquals("{\"fields\":[{\"name\":\"status\",\"type\":\"number\",\"value\":200},{\"name\":\"depth\",\"type\":\"number\"}]}",
                Json.write(Runs.asObject(srun.done().get("outputs"))), "a field without a value has none written");
        assertEquals(report(number("status", 503), number("depth", 40)), answered(get("orders/erp", "/down", at("depth", "queue.depth"))));
        assertEquals("INFO query: GET answered 503, 1 field", srun.log().getLast());
        assertEquals(report(number("status", 200)), answered(Runs.object("resource", "orders/erp", "get", "/health")),
                "a get may name no field: its status is its answer");
        assertEquals("INFO query: GET answered 200, 0 fields", srun.log().getLast());
        assertEquals(report(number("status", 200), number("first", 5)), answered(get("orders/erp", "/list", at("first", "0.count"))));
        assertNothingLeft("all good", "busy");
    }

    @Test
    void aWorkerThatReadsNoKfigRefusesAQueryWrittenInThePayload() {
        RunTask without = worker(null, false);
        String noKfig = "This worker reads no kfig (it was started without --kfig): it runs the queries it keeps, and no other";
        assertEquals(noKfig, failed(without, select("orders/db", "select count(*) as rows from orders")));
        assertEquals(noKfig, failed(without, get("orders/erp", "/health")));
        // The file of the worker has a resource of that very name: it is not a query's to read
        assertEquals(noKfig, failed(without, select("orders/db", "select count(*) as rows from entries")));
        assertEquals(List.of(), kfig.reads);
        assertEquals(List.of(), erpGot);
    }

    @Test
    void aResourceWrittenInThePayloadIsReadInKfigEvenWhenTheWorkersFileHasOneOfThatName() {
        assertTrue(engine.hasResource("orders/db"), "bbrun.yaml declares a resource named as the key is");

        // kfig's database has two orders; the file's resource of that name reaches the ledger, which has no orders at all
        assertEquals(report(number("rows", 2)), answered(select("orders/db", "select count(*) as rows from orders")));
        assertEquals(List.of(new FakeKfig.Read("orders/db", KEY)), kfig.reads);
        assertEquals("orders/db refused the statement: an error in it, or a table, a column or a right it lacks (SQLSTATE 42S02)",
                failed(select("orders/db", "select count(*) as rows from entries")),
                "the ledger's table is not there: the file's resource was not read");

        // And a key kfig lacks is not looked for in the file
        assertEquals("kfig has no local/ledger in this environment",
                failed(select("local/ledger", "select count(*) as rows from entries")));
    }

    @Test
    void theKindOfTheResourceInKfigIsTheKindOfTheQuery() {
        assertEquals("orders/erp is an HTTP service in kfig: a select reads a database",
                failed(select("orders/erp", "select count(*) as rows from orders")));
        assertEquals("orders/db is a database in kfig: a get reads an HTTP service", failed(get("orders/db", "/health")));

        kfig.value("orders/events", "{\"type\": \"queue\", \"engine\": \"kafka\", \"topic\": \"orders\", \"host\": \"db.internal\"}");
        assertEquals("orders/events is a queue in kfig: a worker reaches HTTP services and databases from kfig so far",
                failed(get("orders/events", "/health")));
        kfig.value("orders/fraud", "{\"type\": \"http\", \"mock\": [{\"when\": \"GET /health\", \"status\": 503}]}");
        assertEquals("orders/fraud is mocked in this environment: a worker reaches real services only", failed(get("orders/fraud", "/health")));
        kfig.value("orders/retention_days", "90");
        assertEquals("orders/retention_days is a setting in kfig, not a service",
                failed(select("orders/retention_days", "select 1 as rows")));
        assertEquals("kfig has no orders/missing in this environment", failed(get("orders/missing", "/health")));

        environment.remove("ORDERS_DB_PASSWORD");
        assertEquals("orders/db.password is the secret orders.db_password: set ORDERS_DB_PASSWORD where the worker runs",
                failed(select("orders/db", "select count(*) as rows from orders")));
        kfig.value("orders/payouts", """
                {"type": "http", "url": "http://erp.internal:9000", "security": {"type": "oauth2", "tokenUrl": "http://erp.internal/token"}}""");
        assertEquals("orders/payouts has security in kfig: of an HTTP service's credentials a worker sends headers and an API key so far; "
                + "a worker that keeps the query, with the service in its bbrun.yaml, reaches it", failed(get("orders/payouts", "/health")));
        assertEquals(List.of(), erpGot);
        assertNothingLeft("erp.internal", "db.internal");
    }

    @Test
    void aValueOfKfigIsKeptSixtySecondsForQueriesToo() {
        Map<String, Object> rows = select("orders/db", "select count(*) as rows from orders");
        answered(rows);
        kfigClock.addAndGet(59_999);
        answered(rows);
        assertEquals(List.of("orders/db"), kfig.asked(), "a check that runs every minute does not ask kfig each time");
        kfigClock.addAndGet(1);
        answered(rows);
        assertEquals(List.of("orders/db", "orders/db"), kfig.asked());
    }

    // ---------------------------------------------------------------
    // The row and its columns
    // ---------------------------------------------------------------

    @Test
    void aSelectReturnsOneRow() {
        assertEquals(report(number("rows", 2)), answered(select("orders/db", "select count(*) as rows from orders;")),
                "the ; that ends the statement is not a second statement");
        assertEquals("The query returned no row", failed(select("orders/db", "select total as rows from orders where id = 'ord_9'")));
        assertEquals("The query returned more than one row: a query returns one",
                failed(select("orders/db", "select total as rows from orders order by id")));
        assertEquals("The query returned more than one row: a query returns one",
                failed(select("orders/db", "select customer from orders order by id")), "whatever the rows hold");
        assertNothingLeft("25.5", "4.25");
    }

    @Test
    void aColumnWithoutAValueTakesItsTypeFromTheColumn() {
        Map<String, Object> outputs = answered(select("orders/db", "select max(created_at) as newest, sum(total) as total, "
                + "min(customer) as customer, cast(null as date) as shipped, cast(null as timestamp with time zone) as seen "
                + "from orders where id = 'ord_9'"));

        assertEquals(report(none("newest", "age"), none("total", "number"), none("customer", "number"), none("shipped", "age"),
                        none("seen", "age")), outputs,
                "a row whose values are null is a row: a column of dates is an age, any other a number, and none has a value");
        assertEquals("{\"fields\":[{\"name\":\"newest\",\"type\":\"age\"},{\"name\":\"total\",\"type\":\"number\"},"
                + "{\"name\":\"customer\",\"type\":\"number\"},{\"name\":\"shipped\",\"type\":\"age\"},{\"name\":\"seen\",\"type\":\"age\"}]}",
                Json.write(outputs));
        assertEquals("INFO query: 1 row, 5 fields", srun.log().getLast());
    }

    @Test
    void everyColumnIsAFieldUnderItsNameInLowerCase() {
        assertEquals(report(number("rows", 2), number("total", new java.math.BigDecimal("29.75"))),
                answered(select("orders/db", "select count(*) as \"Rows\", sum(total) as TOTAL from orders")));

        // A column nobody named has the name its database gives it, which no field takes
        assertEquals("The column count(*) has no name a field takes: name it, like count(*) as rows",
                failed(select("orders/db", "select count(*) from orders")));
        assertEquals("The column order total has no name a field takes: name it, like order total as rows",
                failed(select("orders/db", "select sum(total) as \"Order Total\" from orders")));
        assertEquals("The column _rows has no name a field takes: name it, like _rows as rows",
                failed(select("orders/db", "select count(*) as \"_rows\" from orders")));
        String label = "the number of orders that nobody has paid so far";
        String cut = label.substring(0, 40) + "…";
        assertEquals("The column " + cut + " has no name a field takes: name it, like " + cut + " as rows",
                failed(select("orders/db", "select count(*) as \"" + label + "\" from orders")), "a long label is cut");

        assertEquals("The column status has a name no field takes: an answer has its own status, so no field is named status or ms",
                failed(select("orders/db", "select count(*) as status from orders")));
        assertEquals("The column ms has a name no field takes: an answer has its own ms, so no field is named status or ms",
                failed(select("orders/db", "select count(*) as \"MS\" from orders")));
        assertEquals("Two columns are named rows",
                failed(select("orders/db", "select count(*) as rows, sum(total) as \"Rows\" from orders")));
    }

    @Test
    void aSelectReturnsAtMostSixteenColumns() {
        StringBuilder columns = new StringBuilder();
        for (int i = 1; i <= 16; i++) columns.append(i == 1 ? "" : ", ").append(i).append(" as c").append(i);
        Map<String, Object> outputs = answered(select("orders/db", "select " + columns));
        List<?> fields = (List<?>) outputs.get("fields");
        assertEquals(16, fields.size());
        assertEquals(number("c1", 1), fields.getFirst());
        assertEquals(number("c16", 16), fields.getLast());
        assertEquals("INFO query: 1 row, 16 fields", srun.log().getLast());

        assertEquals("The query returned 17 columns: a query returns at most 16, each a field of its answer",
                failed(select("orders/db", "select " + columns + ", 17 as c17")));
    }

    // ---------------------------------------------------------------
    // The type of a field: what its value is
    // ---------------------------------------------------------------

    @Test
    void aNumberIsANumberABooleanOneOrZeroAndTextIsRefused() {
        assertEquals(report(number("paid", 1), number("unpaid", 0), number("total", new java.math.BigDecimal("25.50")),
                        number("half", new java.math.BigDecimal("0.5")), number("big", 12345678901L)),
                answered(select("orders/db", "select paid, not paid as unpaid, total, cast(0.5 as double precision) as half, "
                        + "cast(12345678901 as bigint) as big from orders where id = 'ord_1'")));

        assertEquals("rows is text: a field is a number or a date",
                failed(select("orders/db", "select customer as rows from orders where id = 'ord_1'")));
        assertEquals("rows is text: a field is a number or a date",
                failed(select("orders/db", "select '12' as rows")), "text that reads as a number is text");
        assertEquals("customer is text: a field is a number or a date",
                failed(select("orders/db", "select total as rows, customer from orders where id = 'ord_1'")),
                "one column of text fails the whole read: nothing of the row is sent");
        assertEquals("opened is neither a number nor a date: a field is a number or a date",
                failed(select("orders/db", "select time '10:00:00' as opened")), "a time of day is no date");
        assertEquals("up is text: a field is a number or a date", failed(get("orders/erp", "/health", at("up", "queue.name"))));
        assertEquals("customer is neither a number nor a date: a field is a number or a date",
                failed(get("orders/erp", "/health", named("customer"))), "an object");
        assertEquals("counts is neither a number nor a date: a field is a number or a date",
                failed(get("orders/erp", "/health", at("counts", "items"))), "a list");
        assertNothingLeft("ana", "\"orders\"");
    }

    @Test
    void aDateIsAnAgeTheSecondsFromItToNowAndNeverBelowZero() {
        assertEquals(report(age("newest", 312), age("oldest", 3912)),
                answered(select("orders/db", "select max(created_at) as newest, min(created_at) as oldest from orders")),
                "a timestamp, read on this machine's clock");

        Instant now = Instant.ofEpochMilli(NOW);
        assertEquals(report(age("seen", 60), age("ahead", 0), age("today", (int) ((NOW - NEWEST.toLocalDate().atStartOfDay(ZoneId.systemDefault())
                        .toInstant().toEpochMilli()) / 1000))),
                answered(select("orders/db", "select timestamp with time zone '" + now.minusSeconds(60) + "' as seen, "
                        + "timestamp with time zone '" + now.plusSeconds(600) + "' as ahead, date '2026-12-01' as today")),
                "a moment with its zone, one that is still to come, and a day");

        // In a JSON body a date is ISO 8601 text; a number there is a number, also one that counts milliseconds
        assertEquals(report(number("status", 200), age("waiting", 312), number("started", NOW - 90_500)),
                answered(get("orders/erp", "/health", at("waiting", "queue.oldest"), named("started"))));
    }

    // ---------------------------------------------------------------
    // Only read
    // ---------------------------------------------------------------

    @Test
    void aStatementThatWritesIsRefusedAndNothingChanges() throws Exception {
        String not = "The query has a select that is not one SELECT statement: ";
        assertEquals(not + "it starts with INSERT",
                failed(select("orders/db", "insert into orders (id, customer) values ('ord_3', 'eva')")));
        assertEquals(not + "it starts with DELETE", failed(select("orders/db", "delete from orders")));
        assertEquals(not + "it starts with WITH",
                failed(select("orders/db", "with gone as (delete from orders returning id) select count(*) as rows from gone")));
        assertEquals(not + "it starts with CALL", failed(select("orders/db", "call drop_everything()")));
        assertEquals(not + "it does not start with SELECT",
                failed(select("orders/db", "(select count(*) as rows from orders)")));
        assertEquals(not + "it has a ';' in it",
                failed(select("orders/db", "select count(*) as rows from orders; delete from orders")));
        assertEquals(not + "it has a ';' in it",
                failed(select("orders/db", "select count(*) as rows from orders where customer = 'a;b'")),
                "the statement is not read as SQL: a ; in a text is refused too");
        assertEquals(not + "it is empty", failed(select("orders/db", " ; ")));
        assertEquals(List.of(), kfig.reads, "kfig is not asked for a query that is not written as one");
        assertEquals(2, count("orders", "orders"));

        // H2 takes read-only as a hint, and this select writes: the query sees its row, nobody else ever does
        assertEquals(report(number("rows", 1)), answered(select("orders/db",
                "select count(*) as rows from final table (insert into orders (id, customer) values ('ord_3', 'eva'))")));
        assertEquals(2, count("orders", "orders"), "what the statement did is rolled back");

        // The same for a database of the worker's own file, which scripts may write
        Files.writeString(folder.resolve("bbrun.yaml"), yaml("""
                queries:
                  sneaky:
                    resource: ledger
                    select: select count(*) as entries from final table (insert into entries values (6, 60, null))
                """));
        engine = IntegrationEngine.fromConfig(folder.resolve("bbrun.yaml")).noFiles().env(Map.of()).build();
        assertEquals(report(number("entries", 1)), answered(worker(resources, false), kept("sneaky")));
        assertEquals(5, count("ledger", "entries"), "a query only reads, whatever the database is declared as");
    }

    // ---------------------------------------------------------------
    // The queries the worker keeps
    // ---------------------------------------------------------------

    @Test
    void aQueryTheWorkerKeepsIsAskedByItsNameAloneAndReadsADatabaseOfItsFile() {
        Map<String, Object> outputs = answered(kept("ledger_entries"));

        assertEquals(report(number("entries", 5), number("booked", 150), age("newest", 72)), outputs);
        assertEquals(List.of(), kfig.reads, "kfig is not asked for a query the worker keeps");
        assertEquals(List.of("DEBUG ledger_entries: a query this worker keeps, of a database, read-only", "INFO query: 1 row, 3 fields"),
                srun.log());
        assertNothingLeft("booked_at", "sum(amount)");

        // A worker that reads no kfig answers it the same
        assertEquals(outputs, answered(worker(null, false), kept("ledger_entries")));

        // Nothing is added to it from outside: a statement, a resource or a field beside the name is refused, not left aside
        assertEquals("The query has \"select\" beside its name: a query the worker keeps is asked by its name alone",
                failed(Runs.object("name", "ledger_entries", "select", "select count(*) as entries from orders")));
        assertEquals("The query has \"resource\" beside its name: a query the worker keeps is asked by its name alone",
                failed(Runs.object("name", "ledger_entries", "resource", "orders/db")));
        assertEquals("The query has \"fields\" beside its name: a query the worker keeps is asked by its name alone",
                failed(Runs.object("name", "erp_health", "fields", List.of(at("card", "customer.card")))));
        assertEquals(List.of(), kfig.reads);
        assertEquals(List.of(), erpGot);
    }

    @Test
    void aQueryTheWorkerKeepsReadsAnHttpServiceOfItsFileWithItsCredentials() {
        Map<String, Object> outputs = answered(kept("erp_health"));

        assertEquals(report(number("status", 200), number("depth", 3), number("up", 1), age("waiting", 312)), outputs,
                "the status, then the fields of the file: one at its path, one under its name");
        assertEquals(List.of(new Got("GET", "/health?deep=true", null, "local", "Bearer " + ERP_TOKEN)), erpGot,
                "the path of the file, with what the file gives the service");
        assertEquals(List.of("DEBUG erp_health: a query this worker keeps, of an HTTP service", "INFO query: GET answered 200, 3 fields"),
                srun.log());
        assertNothingLeft("deep=true");
    }

    @Test
    void aNameTheWorkerDoesNotKeepSaysWhichItKeeps() {
        assertEquals("This worker keeps no query orders_rows; it keeps: erp_health, ledger_entries", failed(kept("orders_rows")));
        assertEquals("This worker keeps no query of that name; it keeps: erp_health, ledger_entries",
                failed(kept("ledger entries; drop")));
        assertEquals("This worker keeps no query of that name; it keeps: erp_health, ledger_entries", failed(Runs.object("name", 7)));

        IntegrationEngine none = IntegrationEngine.create().build();
        RunTask without = new RunTask(new Api(srun.url() + "/shop/prd/api", KEY), new Runs.Where("shop", "prd", "dc1", null, "dc1-a"),
                none, null, FAST, stopNow::get, said::add);
        assertEquals("This worker keeps no query orders_rows; it keeps none", failed(without, kept("orders_rows")));

        assertEquals("The task is a query and brings none: a query names a resource of kfig with a select or a get, or a query the worker keeps",
                failed(null));
        assertEquals("The task is a query and brings none: a query names a resource of kfig with a select or a get, or a query the worker keeps",
                failed("select 1"));
    }

    // ---------------------------------------------------------------
    // What a query written in the payload is checked for
    // ---------------------------------------------------------------

    @Test
    void aQueryThatIsNotWrittenAsOneSaysWhatToChange() {
        String one = "a query reads a database with select or an HTTP service with get";
        assertEquals("The query has both a select and a get: " + one,
                failed(Runs.object("resource", "orders/db", "select", "select 1 as rows", "get", "/health")));
        assertEquals("The query has neither a select nor a get: " + one, failed(Runs.object("resource", "orders/db")));
        assertEquals("The query names no resource: its resource is a key of kfig, <scope>/<key>, like orders/db",
                failed(Runs.object("select", "select 1 as rows")));
        assertEquals("The query names the resource \"ledger\": a key of kfig is written <scope>/<key>, like orders/db",
                failed(select("ledger", "select count(*) as rows from entries")));
        assertEquals("The query names the resource \"orders/db/../../members\": a key of kfig is written <scope>/<key>, like orders/db",
                failed(select("orders/db/../../members", "select 1 as rows")));

        assertEquals("The query has a select of 4097 characters: a select has at most 4096",
                failed(select("orders/db", "select 1 as rows" + " ".repeat(4081))));
        assertEquals("The query has a get of 1025 characters: a get has at most 1024", failed(get("orders/erp", "/" + "a".repeat(1024))));
        Object[] seventeen = new Object[17];
        for (int i = 0; i < 17; i++) seventeen[i] = named("f" + i);
        assertEquals("The query has 17 fields: a get has at most 16", failed(get("orders/erp", "/health", seventeen)));

        String name = ": a field's name is 1 to 40 lowercase letters, digits and _, starting with a letter";
        assertEquals("The query has a field \"Depth\"" + name, failed(get("orders/erp", "/health", named("Depth"))));
        assertEquals("The query has a field \"" + "d".repeat(41) + "\"" + name, failed(get("orders/erp", "/health", named("d".repeat(41)))));
        assertEquals("The query has a field (none)" + name, failed(get("orders/erp", "/health", Runs.object("path", "queue.depth"))));
        assertEquals("The query has a field status: an answer has its own status, so no field is named status or ms",
                failed(get("orders/erp", "/health", at("status", "queue.depth"))));
        assertEquals("The query has a field ms: an answer has its own ms, so no field is named status or ms",
                failed(get("orders/erp", "/health", named("ms"))));
        assertEquals("The query has the field depth twice", failed(get("orders/erp", "/health", named("depth"), at("depth", "queue.depth"))));
        assertEquals("The query has the field depth with the path \"queue..depth\": a path is keys and positions joined by dots, "
                + "like queue.depth or items.0.count", failed(get("orders/erp", "/health", at("depth", "queue..depth"))));
        assertEquals("The query has fields that are not a list, like [{\"name\": \"depth\", \"path\": \"queue.depth\"}]",
                failed(Runs.object("resource", "orders/erp", "get", "/health", "fields", Runs.object("depth", "queue.depth"))));
        assertEquals("The query has a field \"depth\": a field has its name and its path, like {\"name\": \"depth\", \"path\": \"queue.depth\"}",
                failed(Runs.object("resource", "orders/erp", "get", "/health", "fields", List.of("depth"))));

        String path = "The query has a get that is not a path of its service: a get starts with / and has no host and no .. in it";
        for (String get : List.of("health", "http://erp.internal/health", "//erp.internal/health", "/../admin", "/files/%2e%2E/admin",
                "/health check", "/health#top", "/a\\b")) {
            assertEquals(path, failed(get("orders/erp", get)), get);
        }
        assertEquals(List.of(), kfig.reads);
        assertEquals(List.of(), erpGot);
    }

    @Test
    void noQueryDeclaresATypeAndASelectDeclaresNoFieldAtAll() {
        String none = "The query has fields beside its select: a select declares none, its columns are its fields";
        assertEquals(none, failed(Runs.object("resource", "orders/db", "select", "select count(*) as rows from orders",
                "fields", List.of(Runs.object("name", "rows", "type", "number")))));
        assertEquals(none, failed(Runs.object("resource", "orders/db", "select", "select count(*) as rows from orders",
                "fields", List.of(named("rows")))));
        assertEquals(none, failed(Runs.object("resource", "orders/db", "select", "select count(*) as rows from orders", "fields", List.of())));

        assertEquals("The query has the field depth with \"type\": a field has its name and its path, and takes its type from its value",
                failed(get("orders/erp", "/health", Runs.object("name", "depth", "type", "number", "path", "queue.depth"))));
        assertEquals("The query has the field waiting with \"type\": a field has its name and its path, and takes its type from its value",
                failed(get("orders/erp", "/health", named("depth"), Runs.object("name", "waiting", "type", "age"))));
        assertEquals(List.of(), kfig.reads);
        assertEquals(List.of(), erpGot);
    }

    // ---------------------------------------------------------------
    // How a read goes wrong
    // ---------------------------------------------------------------

    @Test
    void aReadThatFailsSaysItsKindAndNeverTheDatabasesWords() throws Exception {
        assertEquals("orders/db refused the statement: an error in it, or a table, a column or a right it lacks (SQLSTATE 42S02)",
                failed(select("orders/db", "select count(*) as rows from invoices")));
        // The words of this failure would hold a row's value
        assertEquals("orders/db refused the statement: a value it could not compute or convert (SQLSTATE 22018)",
                failed(select("orders/db", "select cast(customer as int) as rows from orders where id = 'ord_1'")));
        assertNothingLeft("invoices", "\"ana\"", "data conversion");

        int closed;
        try (ServerSocket free = new ServerSocket(0)) {
            closed = free.getLocalPort();
        }
        kfig.value("orders/gone", "{\"type\": \"http\", \"url\": \"http://127.0.0.1:" + closed + "\"}");
        String gone = failed(get("orders/gone", "/health"));
        assertTrue(gone.matches("orders/gone did not answer \\(\\w+\\)"), gone);
        assertNothingLeft("127.0.0.1:" + closed);

        kfig.value("orders/mysql", "{\"type\": \"database\", \"engine\": \"mysql\", \"host\": \"db.internal\", \"database\": \"orders\"}");
        assertTrue(failed(select("orders/mysql", "select 1 as rows")).contains("mysql needs its JDBC driver"));
        assertNothingLeft("db.internal");
    }

    @Test
    void theRunsTimeoutIsTheLimitOfTheRead() {
        srun.calls.clear();
        task.run(run(get("orders/erp", "/slow"), 1));
        assertEquals("failed", Runs.string(srun.done(), "status"));
        assertEquals("Ran past its timeout of 1s", Runs.string(srun.done(), "error"), "kfig's own 500 ms are not the limit of a query");
        assertNull(srun.done().get("outputs"));

        srun.calls.clear();
        task.run(run(select("orders/db", "select count(*) as rows from system_range(1, 100000) a, system_range(1, 100000) b"), 1));
        assertEquals("failed", Runs.string(srun.done(), "status"));
        assertEquals("Ran past its timeout of 1s", Runs.string(srun.done(), "error"));
    }

    // ---------------------------------------------------------------
    // The task describe, and a payload that names no task the worker knows
    // ---------------------------------------------------------------

    @Test
    void describeSaysTheVersionWhetherTheWorkerReadsKfigAndTheQueriesItKeeps() {
        Map<String, Object> outputs = answeredTask(task, Runs.object("task", "describe"));

        assertEquals(Runs.object("version", "bbrun/test", "kfig", true, "queries", List.of(
                Runs.object("name", "erp_health", "kind", "http"), Runs.object("name", "ledger_entries", "kind", "database"))), outputs);
        assertEquals("{\"version\":\"bbrun/test\",\"kfig\":true,\"queries\":[{\"name\":\"erp_health\",\"kind\":\"http\"},"
                + "{\"name\":\"ledger_entries\",\"kind\":\"database\"}]}", Json.write(outputs),
                "the queries by name and kind, in the order of their names: never a statement, a path, a resource or a field");
        assertTrue(Runs.string(srun.done(), "summary").matches("\\d+ ms, 2 queries"), Runs.string(srun.done(), "summary"));
        assertEquals(List.of(), srun.log());
        assertEquals(List.of(), kfig.reads, "nothing is read to describe");
        assertEquals(List.of(), erpGot);
        assertNothingLeft("queue.depth", "waiting", "booked", "newest", "\"erp\"", "\"ledger\"");

        // Whatever else the payload holds, describe answers the same
        assertEquals(outputs, answeredTask(task, Runs.object("task", "describe", "query", kept("ledger_entries"))));

        // A worker that reads no kfig says so, and one that runs no script describes itself the same
        assertEquals(false, answeredTask(worker(null, false), Runs.object("task", "describe")).get("kfig"));
        assertEquals(outputs, answeredTask(worker(resources, true), Runs.object("task", "describe")));

        // A worker without a file of its own keeps none
        RunTask bare = new RunTask(new Api(srun.url() + "/shop/prd/api", KEY), new Runs.Where("shop", "prd", "dc1", null, "dc1-a"),
                IntegrationEngine.create().build(), null, FAST, stopNow::get, said::add);
        Map<String, Object> none = answeredTask(bare, Runs.object("task", "describe"));
        assertEquals("{\"version\":\"bbrun\",\"kfig\":false,\"queries\":[]}", Json.write(none));
        assertTrue(Runs.string(srun.done(), "summary").matches("\\d+ ms, 0 queries"), Runs.string(srun.done(), "summary"));
    }

    @Test
    void aPayloadThatNamesNoTaskTheWorkerKnowsFailsInWords() {
        String names = "This worker knows the tasks query and describe, and the run's payload names none: "
                + "a task's payload names it, \"task\": \"query\" or \"task\": \"describe\"";
        assertEquals(names, failedTask(task, null), "a run without a payload");
        assertEquals(names, failedTask(task, Runs.object()));
        assertEquals(names, failedTask(task, Runs.object("sku", "P100", "query", kept("ledger_entries"))),
                "a query beside nothing that names the task is not asked");

        assertEquals("This worker knows the tasks query and describe, not export", failedTask(task, Runs.object("task", "export")));
        assertEquals("This worker knows the tasks query and describe, not Query", failedTask(task, Runs.object("task", "Query")));
        assertEquals("This worker knows the tasks query and describe, not " + "e".repeat(40) + "…",
                failedTask(task, Runs.object("task", "e".repeat(90))), "a long name is cut");
        assertEquals("This worker knows the tasks query and describe, not \"drop it; now\"",
                failedTask(task, Runs.object("task", "drop it; now")));
        assertEquals("This worker knows the tasks query and describe, not 7", failedTask(task, Runs.object("task", 7)));
        assertEquals("This worker knows the tasks query and describe, not {\"name\":\"query\"}",
                failedTask(task, Runs.object("task", Runs.object("name", "query"))));
        assertEquals(List.of(), kfig.reads);
        assertEquals(List.of(), erpGot);
    }

    // ---------------------------------------------------------------
    // A worker that runs no script
    // ---------------------------------------------------------------

    @Test
    void aWorkerThatRunsNoScriptRefusesEveryScriptAndStillAnswersTasks() {
        RunTask tasksOnly = worker(resources, true);
        String noScripts = "This worker runs no script (it was started with --no-scripts): it answers tasks only (queries)";

        Map<String, Object> job = Runs.object("id", "run_q", "job", "stock/check", "jobName", "Stock check", "trigger", "manual",
                "attempt", 1, "timeoutSeconds", 20, "kind", "bbrun", "script", "print \"the script ran\"\nreturn 1");
        tasksOnly.run(job);
        assertEquals("failed", Runs.string(srun.done(), "status"));
        assertEquals(noScripts, Runs.string(srun.done(), "error"));
        assertEquals(List.of("ERROR " + noScripts), srun.log(), "the script never ran");

        // A call of Kombi's or of srun's is a script too, and so is a script whose payload names a task
        srun.calls.clear();
        job.put("context", Runs.object("projectId", "shop", "environment", "prd", "caller", "ana@example.com"));
        job.put("trigger", "call");
        tasksOnly.run(job);
        assertEquals(noScripts, Runs.string(srun.done(), "error"));
        srun.calls.clear();
        job.remove("context");
        job.put("payload", asking(kept("ledger_entries")));
        tasksOnly.run(job);
        assertEquals(noScripts, Runs.string(srun.done(), "error"));

        // The tasks are answered: a query it keeps, one written on a key of kfig, and describe
        assertEquals(report(number("entries", 5), number("booked", 150), age("newest", 72)), answered(tasksOnly, kept("ledger_entries")));
        assertEquals(report(number("rows", 2)), answered(tasksOnly, select("orders/db", "select count(*) as rows from orders")));
        assertEquals(true, answeredTask(tasksOnly, Runs.object("task", "describe")).get("kfig"));
        assertEquals("This worker knows the tasks query and describe, not export", failedTask(tasksOnly, Runs.object("task", "export")));
    }

    @Test
    void aRunThatBringsAScriptRunsItWhateverItsPayloadNames() {
        // On a worker that runs scripts, the script is the work: its payload is the script's request, not a task
        Map<String, Object> both = handed(asking(kept("erp_health")), 20);
        both.put("kind", "bbrun");
        both.put("script", "return { \"asked\": request.task, \"of\": request.query.name }");
        task.run(both);
        assertEquals("succeeded", Runs.string(srun.done(), "status"), String.valueOf(srun.done()));
        assertEquals(Runs.object("asked", "query", "of", "erp_health"), Runs.asObject(srun.done().get("outputs")));
        assertEquals(List.of(), erpGot, "the query was not read");
    }

    // ---------------------------------------------------------------
    // The worker itself: what it asks srun with, and the tasks it is handed
    // ---------------------------------------------------------------

    @Test
    void aWorkerAsksForWorkWithNothingOfItsQueriesAndAnswersTheTasksItIsHanded() throws Exception {
        AtomicInteger asked = new AtomicInteger();
        srun.answer(call -> {
            if (!call.path().endsWith("/runs/next")) return FakeSrun.Answer.OK;
            int ask = asked.incrementAndGet();
            if (ask == 1) return new FakeSrun.Answer(200, Json.write(List.of(run(kept("ledger_entries"), 20))));
            if (ask == 2) {
                Map<String, Object> describe = handed(Runs.object("task", "describe"), 20);
                describe.put("id", "run_d");
                return new FakeSrun.Answer(200, Json.write(List.of(describe)));
            }
            if (ask == 3) {
                Map<String, Object> script = Runs.object("id", "run_s", "job", "stock/check", "kind", "bbrun", "timeoutSeconds", 20,
                        "script", "return 1");
                return new FakeSrun.Answer(200, Json.write(List.of(script)));
            }
            try {
                Thread.sleep(100);
            } catch (InterruptedException ignored) {
            }
            return new FakeSrun.Answer(200, "[]");
        });
        Worker.Builder builder = Worker.at(srun.url() + "/shop/prd/api").key(KEY).pool("dc1").name("dc1-a").slots(1).version("bbrun/test")
                .log(said::add).scripts(engine).kfig(kfig.address()).noScripts();
        builder.timing = FAST;
        Worker worker = builder.build();
        assertEquals(List.of("erp_health", "ledger_entries"), worker.queries());

        Thread running = Thread.ofVirtual().start(() -> {
            try {
                worker.run();
            } catch (InterruptedException ignored) {
            }
        });
        long until = System.currentTimeMillis() + 10_000;
        while (srun.calls.stream().filter(FakeSrun.Call::done).count() < 3 && System.currentTimeMillis() < until) Thread.sleep(20);
        worker.stop();
        running.join(5_000);

        List<FakeSrun.Call> asks = srun.calls.stream().filter(call -> call.path().endsWith("/runs/next")).toList();
        Map<String, Object> ask = Runs.object("worker", "dc1-a", "pool", "dc1", "version", "bbrun/test", "waitSeconds", 20);
        assertTrue(asks.size() >= 3 && asks.stream().allMatch(each -> ask.equals(each.body())),
                "its name, its pool and its version with every ask, and nothing of what it keeps: " + asks.getFirst().body());

        List<Map<String, Object>> done = srun.calls.stream().filter(FakeSrun.Call::done).map(FakeSrun.Call::body).toList();
        assertEquals(3, done.size());
        assertEquals("succeeded", Runs.string(done.get(0), "status"), String.valueOf(done.get(0)));
        // the worker's own clock: the newest entry is of 2026-12-01, and its age whatever today is
        List<?> fields = (List<?>) Runs.asObject(done.get(0).get("outputs")).get("fields");
        assertEquals(List.of(number("entries", 5), number("booked", 150)), fields.subList(0, 2));
        Map<String, Object> newest = Runs.asObject(fields.get(2));
        assertEquals(List.of("name", "type", "value"), List.copyOf(newest.keySet()));
        assertEquals("newest", newest.get("name"));
        assertEquals("age", newest.get("type"));
        assertTrue(newest.get("value") instanceof Number, String.valueOf(newest));

        assertEquals("succeeded", Runs.string(done.get(1), "status"), String.valueOf(done.get(1)));
        assertEquals(Runs.object("version", "bbrun/test", "kfig", true, "queries", List.of(
                        Runs.object("name", "erp_health", "kind", "http"), Runs.object("name", "ledger_entries", "kind", "database"))),
                Runs.asObject(done.get(1).get("outputs")), "the version is the one the worker tells srun with every ask");
        assertEquals("This worker runs no script (it was started with --no-scripts): it answers tasks only (queries)",
                Runs.string(done.get(2), "error"));
        assertNothingLeft("booked_at");
    }
}

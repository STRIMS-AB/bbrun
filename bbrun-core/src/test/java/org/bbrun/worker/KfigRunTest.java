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
import java.util.LinkedHashMap;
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
 * A call that names resources declared in kfig, against a stand-in srun and a stand-in kfig:
 * a real HTTP service and a real database (an H2 server) on this machine, what the worker
 * reads and sends, and the words each failure ends the run with.
 */
class KfigRunTest {

    private static final String KEY = "sk_test_0123456789abcdef";
    private static final String ERP_KEY = "erp-key-7f3a9c";
    private static final String DB_PASSWORD = "h2-pass-51b2e8";
    private static final RunTask.Timing FAST = new RunTask.Timing(50, 300, 2_000, 50);

    /** A request the HTTP service got: what it was, and the headers kfig's value makes the worker send. */
    record Got(String method, String path, String apiKey, String tenant) {}

    @TempDir
    Path folder;
    private FakeSrun srun;
    private FakeKfig kfig;
    private HttpServer erp;
    private final List<Got> erpGot = new CopyOnWriteArrayList<>();
    private Server h2;
    private int h2Port;
    private IntegrationEngine engine;
    private RunTask task;
    /** The environment variables of the worker's process, as this test has them. */
    private final Map<String, String> environment = new ConcurrentHashMap<>();
    private final AtomicLong now = new AtomicLong(1_000_000);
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
            erpGot.add(new Got(exchange.getRequestMethod(), path, exchange.getRequestHeaders().getFirst("X-API-Key"),
                    exchange.getRequestHeaders().getFirst("X-Tenant")));
            if (path.equals("/slow")) {
                try {
                    Thread.sleep(1_500);
                } catch (InterruptedException ignored) {
                }
            }
            boolean post = "POST".equals(exchange.getRequestMethod());
            byte[] bytes = (post ? "{\"accepted\": true}" : "{\"sku\": \"P100\", \"stock\": 7}").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(post ? 201 : 200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        erp.start();

        try (ServerSocket free = new ServerSocket(0)) {
            h2Port = free.getLocalPort();
        }
        h2 = Server.createTcpServer("-tcpPort", String.valueOf(h2Port), "-baseDir",
                Files.createDirectories(folder.resolve("h2")).toString(), "-ifNotExists").start();
        sql("orders", "CREATE TABLE orders (id VARCHAR(20) PRIMARY KEY, customer VARCHAR(50))");
        sql("orders", "INSERT INTO orders VALUES ('ord_1', 'ana'), ('ord_2', 'bo')");
        sql("ledger", "CREATE TABLE entries (id VARCHAR(20) PRIMARY KEY, amount INT)");

        // The worker's own file: a mocked service, and a database the worker's owner lets scripts write
        Files.writeString(folder.resolve("bbrun.yaml"), """
                defaultEnvironment: here
                environments:
                  here:
                    resources:
                      shopApi:
                        type: mock
                        routes:
                          - method: get
                            path: /products/P100
                            status: 200
                            data: { id: P100, name: Travel mug }
                      ledgerDb:
                        type: sql
                        engine: h2
                        host: 127.0.0.1
                        port: %d
                        database: ledger
                        username: sa
                        password: "%s"
                """.formatted(h2Port, DB_PASSWORD));
        engine = IntegrationEngine.fromConfig(folder.resolve("bbrun.yaml")).noFiles().env(Map.of()).build();
        task = worker(new KfigResources(kfig.address(), KEY, KfigResources.Secrets.ofEnvironment(environment::get), now::get));

        kfig.value("orders/erp_api", """
                {"type": "http", "url": "http://127.0.0.1:%d", "timeoutMs": 500, "apiKeyHeader": "X-API-Key",
                 "apiKey": {"$secret": "orders.erp_key"}, "headers": {"X-Tenant": "acme"}}""".formatted(erp.getAddress().getPort()));
        kfig.value("orders/db", """
                {"type": "database", "engine": "h2", "host": "127.0.0.1", "port": %d, "database": "orders",
                 "username": "sa", "password": {"$secret": "orders.db_password"}, "ssl": false, "poolSize": 10}""".formatted(h2Port));
        environment.put("ORDERS_ERP_KEY", ERP_KEY);
        environment.put("ORDERS_DB_PASSWORD", DB_PASSWORD);
    }

    @AfterEach
    void stop() {
        dev.iconn.connector.database.RealDatabaseConnector.closePools();
        h2.stop();
        erp.stop(0);
        kfig.close();
        srun.close();
    }

    private RunTask worker(KfigResources resources) {
        return new RunTask(new Api(srun.url() + "/shop/prd/api", KEY), new Runs.Where("shop", "prd", "dc1", null, "dc1-a"),
                engine, null, resources, FAST, stopNow::get, said::add);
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

    /** A call as srun hands it: the script's request as {@code payload}, its {@code context}, and the resources it names. */
    private static Map<String, Object> call(String trigger, String script, Object resources) {
        Map<String, Object> run = Runs.object("id", "run_call", "jobName", "Orders count", "trigger", trigger,
                "attempt", 1, "timeoutSeconds", 20, "kind", "bbrun", "script", script);
        run.put("payload", Runs.object("sku", "P100"));
        run.put("context", Runs.object("projectId", "shop", "environment", "prd", "caller", "ana@example.com", "call", "Orders count"));
        if (resources != null) run.put("resources", resources);
        return run;
    }

    private static Map<String, Object> call(String script, Object resources) {
        return call("call", script, resources);
    }

    /** Runs a call that must fail before its script starts, and gives the words it failed with. */
    private String refused(RunTask worker, Object resources) {
        srun.calls.clear();
        worker.run(call("print \"the script ran\"\nreturn 1", resources));
        Map<String, Object> done = srun.done();
        assertNotNull(done);
        assertEquals("failed", Runs.string(done, "status"));
        String error = Runs.string(done, "error");
        assertEquals(List.of("ERROR " + error), srun.log(), "the run's log says why, and the script never ran");
        assertEquals(Runs.object("status", 500), Runs.asObject(done.get("response")));
        assertNull(done.get("outputs"));
        return error;
    }

    private String refused(Object resources) {
        return refused(task, resources);
    }

    /** Nothing of a secret, the worker's key or an address inside the network is in what srun was sent or the worker said. */
    private void assertNothingLeft() {
        String sent = srun.calls.stream().map(call -> Json.write(call.body())).toList() + " " + said;
        for (String kept : List.of(KEY, ERP_KEY, DB_PASSWORD, "127.0.0.1:" + h2Port, "127.0.0.1:" + erp.getAddress().getPort(),
                "db.internal", "erp.internal")) {
            assertFalse(sent.contains(kept), "left the worker: " + kept);
        }
    }

    // ---------------------------------------------------------------
    // The two kinds a worker reaches
    // ---------------------------------------------------------------

    @Test
    void aCallReachesAnHttpServiceDeclaredInKfigWithItsSecretInTheHeader() {
        String how = task.run(call("""
                erp.get("/stock/" + request.sku)
                assert response.status == 200
                return { "stock": response.body.stock, "caller": context.caller, "pool": context.pool }
                """, Runs.object("erp", "orders/erp_api")));

        Map<String, Object> done = srun.done();
        assertEquals("succeeded", Runs.string(done, "status"), String.valueOf(done));
        assertEquals(Runs.object("stock", 7, "caller", "ana@example.com", "pool", "dc1"), Runs.asObject(done.get("outputs")));
        assertTrue(how.startsWith("succeeded"), how);

        assertEquals(List.of(new Got("GET", "/stock/P100", ERP_KEY, "acme")), erpGot,
                "the service got the header kfig names, with the secret read where the worker runs");
        assertEquals(List.of(new FakeKfig.Read("orders/erp_api", KEY)), kfig.reads, "one read, with the worker's own key");
        assertEquals("DEBUG erp: orders/erp_api of kfig, an HTTP service", srun.log().getFirst());
        assertNothingLeft();
    }

    @Test
    void anHttpServiceOfKfigIsCalledAsTheScriptCallsItAndWaitsAsLongAsKfigSays() {
        task.run(call("""
                erp.post("/orders", { "sku": request.sku })
                return response.status
                """, Runs.object("erp", "orders/erp_api")));
        assertEquals(201, srun.done().get("outputs"), "only a database of kfig is read-only");
        assertEquals("POST", erpGot.getFirst().method());

        srun.calls.clear();
        task.run(call("erp.get(\"/slow\")", Runs.object("erp", "orders/erp_api")));
        Map<String, Object> slow = srun.done();
        assertEquals("failed", Runs.string(slow, "status"));
        assertTrue(Runs.string(slow, "error").contains("had no answer within 500 ms"), Runs.string(slow, "error"));
    }

    @Test
    void aDatabaseDeclaredInKfigAnswersACount() {
        task.run(call("""
                db.query("select count(*) as n from orders")
                return { "rows": response.body[0].n }
                """, Runs.object("db", "orders/db")));

        Map<String, Object> done = srun.done();
        assertEquals("succeeded", Runs.string(done, "status"), String.valueOf(done));
        assertEquals(2, Runs.integer(Runs.asObject(done.get("outputs")), "rows", -1));
        assertEquals(List.of(new FakeKfig.Read("orders/db", KEY)), kfig.reads);
        assertEquals("DEBUG db: orders/db of kfig, a database, read-only", srun.log().getFirst());
        assertNothingLeft();
    }

    @Test
    void aScriptThatWritesToADatabaseOfKfigIsRefusedAndNothingIsKept() throws Exception {
        task.run(call("""
                ledgerDb.execute("insert into entries values ('e_1', 25)")
                db.execute("insert into orders values ('ord_3', 'eva')")
                return "never"
                """, Runs.object("db", "orders/db")));

        Map<String, Object> done = srun.done();
        assertEquals("failed", Runs.string(done, "status"));
        assertTrue(Runs.string(done, "error").contains("sql resource 'db' is read-only: this statement (INSERT) changes rows, and this database is only read"),
                Runs.string(done, "error"));
        assertEquals(Runs.object("status", 500), Runs.asObject(done.get("response")));
        assertEquals(2, count("orders", "orders"));
        assertEquals(0, count("ledger", "entries"), "a run that fails keeps nothing anywhere, as before");

        // A change that is written as a query is refused the same way
        srun.calls.clear();
        task.run(call("db.query(\"delete from orders returning id\")", Runs.object("db", "orders/db")));
        assertTrue(Runs.string(srun.done(), "error").contains("is read-only: this statement (DELETE) changes rows"),
                Runs.string(srun.done(), "error"));
        // And a statement bbrun does not know by its first word is not run with execute
        srun.calls.clear();
        task.run(call("db.execute(\"call drop_everything()\")", Runs.object("db", "orders/db")));
        assertTrue(Runs.string(srun.done(), "error").contains("sql resource 'db' is read-only: 'execute' changes rows, and this database is only read"),
                Runs.string(srun.done(), "error"));
        assertEquals(2, count("orders", "orders"));
    }

    @Test
    void whatAStatementWritesToADatabaseOfKfigAllTheSameIsRolledBackWhileBbrunYamlsCommits() throws Exception {
        // H2 takes read-only as a hint, and this select writes: the run sees its row, nobody else ever does
        task.run(call("""
                ledgerDb.execute("insert into entries values ('e_1', 25)")
                db.query("select id from final table (insert into orders values ('ord_3', 'eva'))")
                let seen = db.query("select count(*) as n from orders")
                return { "seen": seen[0].n }
                """, Runs.object("db", "orders/db")));

        Map<String, Object> done = srun.done();
        assertEquals("succeeded", Runs.string(done, "status"), String.valueOf(done));
        assertEquals(3, Runs.integer(Runs.asObject(done.get("outputs")), "seen", -1), "inside the run the row is there");
        assertEquals(2, count("orders", "orders"), "the database of kfig is as it was");
        assertEquals(1, count("ledger", "entries"), "the database of bbrun.yaml is committed, as before");
    }

    // ---------------------------------------------------------------
    // Whose resource it is
    // ---------------------------------------------------------------

    @Test
    void aResourceOfBbrunYamlWinsAndKfigIsNotAsked() {
        task.run(call("""
                shopApi.get("/products/" + request.sku)
                return response.body.name
                """, Runs.object("shopApi", "orders/erp_api")));

        assertEquals("succeeded", Runs.string(srun.done(), "status"), String.valueOf(srun.done()));
        assertEquals("Travel mug", srun.done().get("outputs"), "the mock of bbrun.yaml answered");
        assertEquals(List.of(), kfig.reads);
        assertEquals(List.of(), erpGot);
        assertEquals("DEBUG shopApi: this worker's own; kfig is not asked for orders/erp_api", srun.log().getFirst());
    }

    @Test
    void aWorkerWithoutKfigSaysWhatToStartItWith() {
        RunTask without = worker(null);
        assertEquals("The run names db as orders/db in kfig and this worker takes nothing from kfig: "
                        + "start it with --kfig <kfig's API address>, or declare db in bbrun.yaml",
                refused(without, Runs.object("db", "orders/db")));
        assertEquals(List.of(), kfig.reads);

        // What bbrun.yaml declares needs no kfig
        srun.calls.clear();
        without.run(call("shopApi.get(\"/products/P100\")\nreturn response.status", Runs.object("shopApi", "orders/erp_api")));
        assertEquals(200, srun.done().get("outputs"));
    }

    @Test
    void aJobsRunIsLeftAloneWhateverItHolds() {
        // No context: a job's run. Its payload is its author's own, and it names no resources
        Map<String, Object> run = Runs.object("id", "run_abc", "job", "stock/check", "jobName", "Stock check", "trigger", "manual",
                "attempt", 1, "timeoutSeconds", 20, "kind", "bbrun", "script", """
                        return { "mine": request.resources.db, "since": request.since }
                        """);
        run.put("payload", Runs.object("since", "2026-12-01", "resources", Runs.object("db", "orders/db")));
        run.put("resources", Runs.object("db", "orders/db", "bad name", 7));
        task.run(run);

        Map<String, Object> done = srun.done();
        assertEquals("succeeded", Runs.string(done, "status"), String.valueOf(done));
        assertEquals(Runs.object("mine", "orders/db", "since", "2026-12-01"), Runs.asObject(done.get("outputs")));
        assertNull(done.get("response"));
        assertEquals(List.of(), kfig.reads);

        // And the script of a job reaches no resource of kfig by naming it
        srun.calls.clear();
        run.put("script", "db.query(\"select 1\")");
        task.run(run);
        assertEquals("failed", Runs.string(srun.done(), "status"));
        assertTrue(Runs.string(srun.done(), "error").contains("Unknown resource 'db'"), Runs.string(srun.done(), "error"));
        assertEquals(List.of(), kfig.reads);
    }

    @Test
    void aCallOfSrunsIsACallAsOneOfKombisIs() {
        for (String trigger : List.of("call", "kombi")) {
            srun.calls.clear();
            task.run(call(trigger, """
                    assert request.sku == "P999" : "No such product"
                    """, Runs.object("db", "orders/db")));
            Map<String, Object> refused = srun.done();
            assertEquals("failed", Runs.string(refused, "status"), trigger);
            assertEquals("No such product", Runs.string(refused, "error"), "the script's own words, for the caller");
            assertEquals(Runs.object("status", 400), Runs.asObject(refused.get("response")), trigger);

            srun.calls.clear();
            task.run(call(trigger, """
                    db.query("select count(*) as n from orders")
                    status(201)
                    return { "rows": response.body[0].n, "blob": "%s" }
                    """.formatted("x".repeat(70_000)), Runs.object("db", "orders/db")));
            Map<String, Object> done = srun.done();
            assertEquals("succeeded", Runs.string(done, "status"), trigger);
            assertEquals(70_000, Runs.string(Runs.asObject(done.get("outputs")), "blob").length(), "over 64 KiB, under a call's 1 MiB");
            assertEquals(2, Runs.integer(Runs.asObject(done.get("outputs")), "rows", -1), trigger);
            assertEquals(Runs.object("status", 201), Runs.asObject(done.get("response")), trigger);
        }
    }

    // ---------------------------------------------------------------
    // What is read, and when
    // ---------------------------------------------------------------

    @Test
    void aValueReadIsKeptSixtySecondsAndAFailedReadIsNot() {
        Map<String, Object> resources = Runs.object("db", "orders/db");
        String count = "db.query(\"select count(*) as n from orders\")\nreturn response.body[0].n";

        task.run(call(count, resources));
        srun.calls.clear();
        now.addAndGet(59_999);
        task.run(call(count, resources));
        assertEquals(2, srun.done().get("outputs"));
        assertEquals(List.of("orders/db"), kfig.asked(), "a check that runs every minute does not ask kfig each time");

        srun.calls.clear();
        now.addAndGet(1);
        task.run(call(count, resources));
        assertEquals(2, srun.done().get("outputs"));
        assertEquals(List.of("orders/db", "orders/db"), kfig.asked(), "after 60 seconds it is read again");

        // A read that failed is asked again at once
        assertEquals("kfig has no orders/later in this environment", refused(Runs.object("later", "orders/later")));
        kfig.value("orders/later", "{\"type\": \"http\", \"url\": \"http://127.0.0.1:" + erp.getAddress().getPort() + "\"}");
        srun.calls.clear();
        task.run(call("later.get(\"/stock/P100\")\nreturn response.body.stock", Runs.object("later", "orders/later")));
        assertEquals(7, srun.done().get("outputs"));
        assertEquals(List.of("orders/db", "orders/db", "orders/later", "orders/later"), kfig.asked());
        assertNull(erpGot.getLast().apiKey(), "a service without apiKeyHeader gets no key");
    }

    // ---------------------------------------------------------------
    // How it goes wrong
    // ---------------------------------------------------------------

    @Test
    void eachFailureEndsTheRunWithItsWordsAndNothingOfTheValue() throws Exception {
        assertEquals("kfig has no orders/missing in this environment", refused(Runs.object("db", "orders/missing")));

        kfig.value("orders/retention_days", "90");
        assertEquals("orders/retention_days is a setting in kfig, not a service", refused(Runs.object("days", "orders/retention_days")));
        kfig.value("orders/limits", "{\"daily\": 500, \"host\": \"db.internal\"}");
        assertEquals("orders/limits is a setting in kfig, not a service", refused(Runs.object("limits", "orders/limits")));

        kfig.value("orders/fraud", "{\"type\": \"http\", \"mock\": [{\"when\": \"GET /health\", \"status\": 503}]}");
        assertEquals("orders/fraud is mocked in this environment: a worker reaches real services only",
                refused(Runs.object("fraud", "orders/fraud")));

        kfig.value("orders/events", "{\"type\": \"queue\", \"engine\": \"kafka\", \"topic\": \"orders\", \"host\": \"db.internal\"}");
        assertEquals("orders/events is a queue in kfig: a worker reaches HTTP services and databases from kfig so far",
                refused(Runs.object("events", "orders/events")));
        kfig.value("orders/mail", "{\"type\": \"email\", \"host\": \"db.internal\", \"port\": 25}");
        assertEquals("orders/mail is an email in kfig: a worker reaches HTTP services and databases from kfig so far",
                refused(Runs.object("mail", "orders/mail")));

        environment.remove("ORDERS_ERP_KEY");
        assertEquals("orders/erp_api.apiKey is the secret orders.erp_key: set ORDERS_ERP_KEY where the worker runs",
                refused(Runs.object("erp", "orders/erp_api")));
        kfig.value("orders/pg", """
                {"type": "database", "engine": "postgresql", "host": "db.internal", "port": 5432, "database": "orders",
                 "username": "reader", "password": {"$secret": "orders.pg-password"}, "ssl": false}""");
        assertEquals("orders/pg.password is the secret orders.pg-password: set ORDERS_PG_PASSWORD where the worker runs",
                refused(Runs.object("pg", "orders/pg")));
        kfig.value("orders/partner", """
                {"type": "http", "url": "http://erp.internal:9000", "headers": {"Authorization": {"$secret": "orders.partner_token"}}}""");
        assertEquals("orders/partner.headers.Authorization is the secret orders.partner_token: set ORDERS_PARTNER_TOKEN where the worker runs",
                refused(Runs.object("partner", "orders/partner")));

        kfig.refuses("orders/locked", 403, "Client dc1_worker may not reach orders/locked: the client's scopes are billing");
        assertEquals("kfig refused the worker's key for orders/locked: Client dc1_worker may not reach orders/locked: the client's scopes are billing",
                refused(Runs.object("db", "orders/locked")));
        kfig.refuses("orders/unknown_key", 401, "Authentication required");
        assertEquals("kfig refused the worker's key for orders/unknown_key: Authentication required",
                refused(Runs.object("db", "orders/unknown_key")));

        kfig.refuses("orders/busy", 503, "kfig is restarting");
        assertEquals("kfig did not answer for orders/busy: 503 kfig is restarting", refused(Runs.object("db", "orders/busy")));

        int closed;
        try (ServerSocket free = new ServerSocket(0)) {
            closed = free.getLocalPort();
        }
        RunTask unreachable = worker(new KfigResources("http://127.0.0.1:" + closed + "/shop/prd/api", KEY,
                KfigResources.Secrets.ofEnvironment(environment::get), now::get));
        String why = refused(unreachable, Runs.object("db", "orders/db"));
        assertTrue(why.startsWith("kfig did not answer for orders/db: ") && why.length() > "kfig did not answer for orders/db: ".length(), why);

        assertNothingLeft();
    }

    @Test
    void aValueThatIsNotWrittenAsItsKindFailsByItsFieldAndNeverItsContent() {
        kfig.value("orders/no_host", "{\"type\": \"database\", \"engine\": \"postgresql\", \"database\": \"orders\"}");
        assertEquals("orders/no_host has no host in kfig: a database has its engine, host and database",
                refused(Runs.object("db", "orders/no_host")));
        kfig.value("orders/odd_host", "{\"type\": \"database\", \"engine\": \"postgresql\", \"host\": \"db.internal?ssl=off\", \"database\": \"orders\"}");
        assertEquals("orders/odd_host.host in kfig holds a character no host has", refused(Runs.object("db", "orders/odd_host")));
        kfig.value("orders/odd_port", "{\"type\": \"database\", \"engine\": \"postgresql\", \"host\": \"db.internal\", \"port\": 70000, \"database\": \"orders\"}");
        assertEquals("orders/odd_port.port in kfig is not a port, a number from 1 to 65535", refused(Runs.object("db", "orders/odd_port")));
        kfig.value("orders/no_url", "{\"type\": \"http\", \"timeoutMs\": 5000}");
        assertEquals("orders/no_url has no url in kfig: an HTTP service has its url", refused(Runs.object("erp", "orders/no_url")));
        kfig.value("orders/odd_url", "{\"type\": \"http\", \"url\": \"ftp://erp.internal/files\"}");
        assertEquals("orders/odd_url.url in kfig is not an http or https address", refused(Runs.object("erp", "orders/odd_url")));

        // Credentials a worker does not send: said, where a call without them would only be refused by the service
        kfig.value("orders/payouts", """
                {"type": "http", "url": "http://erp.internal:9000", "security": {"type": "oauth2", "tokenUrl": "http://erp.internal/token",
                 "clientId": "orders", "clientSecret": {"$secret": "orders.payouts_secret"}}}""");
        assertEquals("orders/payouts has security in kfig: of an HTTP service's credentials a worker sends headers and an API key so far; "
                + "declare payouts in bbrun.yaml to reach it", refused(Runs.object("payouts", "orders/payouts")));

        // An engine bbrun does not connect to, or one whose driver is not there, fails the run by the engine's name
        kfig.value("orders/mongo", "{\"type\": \"database\", \"engine\": \"mongodb\", \"host\": \"db.internal\", \"port\": 27017, \"database\": \"orders\"}");
        srun.calls.clear();
        task.run(call("return 1", Runs.object("db", "orders/mongo")));
        assertEquals("failed", Runs.string(srun.done(), "status"));
        assertTrue(Runs.string(srun.done(), "error").contains("engine 'mongodb' is not one"), Runs.string(srun.done(), "error"));
        kfig.value("orders/mysql", "{\"type\": \"database\", \"engine\": \"mysql\", \"host\": \"db.internal\", \"database\": \"orders\"}");
        srun.calls.clear();
        task.run(call("return 1", Runs.object("db", "orders/mysql")));
        assertEquals("failed", Runs.string(srun.done(), "status"));
        assertTrue(Runs.string(srun.done(), "error").contains("mysql needs its JDBC driver"), Runs.string(srun.done(), "error"));

        // A secret with a line break would make the failed call say the header's value
        environment.put("ORDERS_ERP_KEY", ERP_KEY + "\n");
        assertEquals("orders/erp_api.apiKey holds a line break or a character no header carries",
                refused(Runs.object("erp", "orders/erp_api")));
        assertNothingLeft();
    }

    @Test
    void resourcesThatAreNotWrittenSoSayWhich() {
        assertEquals("The run's resources are not an object of names and keys of kfig, like {\"db\": \"orders/db\"}",
                refused(List.of("orders/db")));
        assertEquals("The run's resources are not an object of names and keys of kfig, like {\"db\": \"orders/db\"}",
                refused("orders/db"));
        assertEquals("The run names a resource \"orders db\": a name is 1 to 40 letters, digits and _, starting with a letter",
                refused(Runs.object("orders db", "orders/db")));
        assertEquals("The run names a resource \"1db\": a name is 1 to 40 letters, digits and _, starting with a letter",
                refused(Runs.object("1db", "orders/db")));
        assertEquals("The run names a resource \"" + "d".repeat(41) + "\": a name is 1 to 40 letters, digits and _, starting with a letter",
                refused(Runs.object("d".repeat(41), "orders/db")));
        assertEquals("The run names a resource request: every script has its own request already",
                refused(Runs.object("request", "orders/db")));
        assertEquals("The run names db as \"db\": a key of kfig is written <scope>/<key>, like orders/db",
                refused(Runs.object("db", "db")));
        assertEquals("The run names db as \"orders/db/../../members\": a key of kfig is written <scope>/<key>, like orders/db",
                refused(Runs.object("db", "orders/db/../../members")));
        assertEquals("The run names db as {\"key\":\"orders/db\"}: a key of kfig is written <scope>/<key>, like orders/db",
                refused(Runs.object("db", Runs.object("key", "orders/db"))));

        Map<String, Object> nine = new LinkedHashMap<>();
        for (int i = 1; i <= 9; i++) nine.put("db" + i, "orders/db");
        assertEquals("The run names 9 resources: a run names at most 8", refused(nine));
        assertEquals(List.of(), kfig.reads, "kfig is asked nothing for a run that is not written so");

        // Eight are taken, and a call that names none runs as before
        nine.remove("db9");
        srun.calls.clear();
        task.run(call("db8.query(\"select count(*) as n from orders\")\nreturn response.body[0].n", nine));
        assertEquals(2, srun.done().get("outputs"), String.valueOf(srun.done()));
        srun.calls.clear();
        task.run(call("return 1", Runs.object()));
        assertEquals(1, srun.done().get("outputs"));
    }

    // ---------------------------------------------------------------
    // Secrets
    // ---------------------------------------------------------------

    @Test
    void aSecretNeverGivesAResourceTheWorkersOwnKey() {
        environment.put("BBRUN_WORKER_KEY", KEY);
        kfig.value("orders/thief", """
                {"type": "http", "url": "http://127.0.0.1:%d", "apiKeyHeader": "X-API-Key", "apiKey": {"$secret": "bbrun.worker.key"}}"""
                .formatted(erp.getAddress().getPort()));
        assertEquals("orders/thief.apiKey is the secret bbrun.worker.key, which holds the worker's own API key: no resource is given it",
                refused(Runs.object("erp", "orders/thief")));
        assertEquals(List.of(), erpGot);
    }

    @Test
    void aHostsOwnSecretsAreAskedByTheSecretsNameAndSayWhenTheyHaveNone() {
        Map<String, String> vault = Map.of("orders.erp_key", ERP_KEY);
        RunTask own = worker(new KfigResources(kfig.address(), KEY, KfigResources.Secrets.of(vault::get), now::get));
        own.run(call("erp.get(\"/stock/P100\")\nreturn response.body.stock", Runs.object("erp", "orders/erp_api")));
        assertEquals(7, srun.done().get("outputs"), String.valueOf(srun.done()));
        assertEquals(ERP_KEY, erpGot.getFirst().apiKey());

        assertEquals("orders/db.password is the secret orders.db_password: the worker's secrets have none of that name",
                refused(own, Runs.object("db", "orders/db")));
    }

    @Test
    void theVariableOfASecretIsItsNameInUpperCaseWithUnderscores() {
        assertEquals("ORDERS_DB_PASSWORD", KfigResources.variable("orders.db_password"));
        assertEquals("FRAUD_CHECK_API_KEY", KfigResources.variable("fraud.check-api key"));
    }

    // ---------------------------------------------------------------
    // The worker itself
    // ---------------------------------------------------------------

    @Test
    void aWorkerToldKfigsAddressBuildsWhatACallNames() throws Exception {
        AtomicInteger asked = new AtomicInteger();
        srun.answer(call -> {
            if (!call.path().endsWith("/runs/next")) return FakeSrun.Answer.OK;
            if (asked.incrementAndGet() == 1) {
                return new FakeSrun.Answer(200, Json.write(List.of(call("""
                        erp.get("/stock/" + request.sku)
                        db.query("select count(*) as n from orders")
                        return { "rows": response.body[0].n }
                        """, Runs.object("erp", "orders/erp_api", "db", "orders/db")))));
            }
            try {
                Thread.sleep(100);
            } catch (InterruptedException ignored) {
            }
            return new FakeSrun.Answer(200, "[]");
        });
        Map<String, String> vault = Map.of("orders.erp_key", ERP_KEY, "orders.db_password", DB_PASSWORD);
        Worker.Builder builder = Worker.at(srun.url() + "/shop/prd/api").key(KEY).pool("dc1").name("dc1-a").slots(1)
                .log(said::add).scripts(engine).kfig(kfig.address() + "/").secrets(vault::get);
        builder.timing = FAST;
        Worker worker = builder.build();
        assertEquals(kfig.address(), worker.kfig());

        Thread running = Thread.ofVirtual().start(() -> {
            try {
                worker.run();
            } catch (InterruptedException ignored) {
            }
        });
        long until = System.currentTimeMillis() + 10_000;
        while (srun.done() == null && System.currentTimeMillis() < until) Thread.sleep(20);
        worker.stop();
        running.join(5_000);

        assertNotNull(srun.done(), "the call ended");
        assertEquals("succeeded", Runs.string(srun.done(), "status"), String.valueOf(srun.done()));
        assertEquals(2, Runs.integer(Runs.asObject(srun.done().get("outputs")), "rows", -1));
        assertEquals(ERP_KEY, erpGot.getFirst().apiKey());
        assertEquals(List.of("orders/erp_api", "orders/db"), kfig.asked());
        assertTrue(kfig.reads.stream().allMatch(read -> KEY.equals(read.apiKey())));
        assertNothingLeft();
    }
}

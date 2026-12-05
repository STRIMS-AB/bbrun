package org.bbrun.runtime;

import org.bbrun.BBRun;
import org.bbrun.IntegrationEngine;
import org.bbrun.config.BBRunConfig;
import org.bbrun.config.ConfigLoader;
import org.bbrun.config.ConfigurationException;
import org.bbrun.interpreter.ExecutionResult;
import org.h2.tools.Server;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Real databases, reached by their engine's driver: here two H2 servers, which need nothing
 * installed. A script run as a function keeps one transaction per database; a scenario run by
 * the bbrun command commits each statement as it runs.
 */
class RealDatabaseTest {

    @TempDir
    Path folder;

    private final List<Server> servers = new ArrayList<>();
    private int ordersPort;
    private int stockPort;

    @BeforeEach
    void startServers() throws Exception {
        ordersPort = startServer("orders");
        stockPort = startServer("stock");
        sql(ordersPort, "orders", "CREATE TABLE orders (id VARCHAR(20) PRIMARY KEY, customer VARCHAR(50), note VARCHAR(50), total DECIMAL(10,2))");
        sql(stockPort, "stock", "CREATE TABLE reservations (sku VARCHAR(20), qty INT)");
    }

    @AfterEach
    void stopServers() {
        dev.iconn.connector.database.RealDatabaseConnector.closePools();
        servers.forEach(Server::stop);
    }

    private int startServer(String name) throws Exception {
        int port;
        try (ServerSocket free = new ServerSocket(0)) {
            port = free.getLocalPort();
        }
        Path dir = Files.createDirectories(folder.resolve(name));
        servers.add(Server.createTcpServer("-tcpPort", String.valueOf(port), "-baseDir", dir.toString(), "-ifNotExists").start());
        return port;
    }

    private static Connection connect(int port, String database) throws Exception {
        return DriverManager.getConnection("jdbc:h2:tcp://127.0.0.1:" + port + "/" + database, "sa", "");
    }

    private static void sql(int port, String database, String statement) throws Exception {
        try (Connection c = connect(port, database); Statement st = c.createStatement()) {
            st.execute(statement);
        }
    }

    private static int count(int port, String database, String table) throws Exception {
        try (Connection c = connect(port, database); Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + table)) {
            rs.next();
            return rs.getInt(1);
        }
    }

    private Path config() throws Exception {
        return Files.writeString(folder.resolve("bbrun.yaml"), """
                defaultEnvironment: prod
                environments:
                  prod:
                    resources:
                      ordersDb:
                        type: sql
                        engine: h2
                        host: 127.0.0.1
                        port: %d
                        database: orders
                        username: sa
                        password: ""
                      stockDb:
                        type: sql
                        engine: h2
                        host: 127.0.0.1
                        port: %d
                        database: stock
                        username: sa
                        password: ""
                """.formatted(ordersPort, stockPort));
    }

    private static final String PLACE_ORDER = """
            ordersDb.execute("insert into orders (id, customer, total) values (?, ?, ?)", [request.id, "ana", 25])
            stockDb.execute("insert into reservations values (?, ?)", ["P100", 2])
            """;

    @Test
    void aFunctionCommitsEveryDatabaseWhenItEndsWell() throws Exception {
        IntegrationEngine engine = IntegrationEngine.fromConfig(config()).build();

        ExecutionResult result = engine.execute(PLACE_ORDER + "return { \"placed\": request.id }",
                Map.of("id", "ord_1"), Map.of());

        assertTrue(result.isSuccess(), result.errorMessage());
        assertEquals(Map.of("placed", "ord_1"), result.value());
        assertEquals(1, count(ordersPort, "orders", "orders"));
        assertEquals(1, count(stockPort, "stock", "reservations"));
    }

    @Test
    void aFunctionThatFailsLeavesEveryDatabaseAsItWas() throws Exception {
        IntegrationEngine engine = IntegrationEngine.fromConfig(config()).build();

        ExecutionResult result = engine.execute(PLACE_ORDER + "abort \"payment declined\"", Map.of("id", "ord_1"), Map.of());

        assertFalse(result.isSuccess());
        assertEquals(0, count(ordersPort, "orders", "orders"));
        assertEquals(0, count(stockPort, "stock", "reservations"));
    }

    @Test
    void aFunctionReadsWhatItWroteBeforeAnyoneElseCan() throws Exception {
        int[] seenOutside = {-1};
        IntegrationEngine engine = IntegrationEngine.fromConfig(config())
                .service("outside", (op, args) -> {
                    try {
                        seenOutside[0] = count(ordersPort, "orders", "orders");
                        return null;
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                })
                .build();

        ExecutionResult result = engine.execute("""
                ordersDb.execute("insert into orders (id, customer, total) values ('ord_1', 'ana', 25)")
                let rows = ordersDb.query("select * from orders")
                assert rows.length == 1
                outside.look()
                """, Map.of(), Map.of());

        assertTrue(result.isSuccess(), result.errorMessage());
        assertEquals(0, seenOutside[0], "nobody else sees the order before the script ends");
        assertEquals(1, count(ordersPort, "orders", "orders"));
    }

    @Test
    void whenACommitFailsTheResultSaysWhatWasCommittedAndWhatWasNot() throws Exception {
        IntegrationEngine engine = IntegrationEngine.fromConfig(config())
                // The stock database goes away while the script runs
                .service("chaos", (op, args) -> {
                    servers.get(1).stop();
                    return null;
                })
                .build();

        ExecutionResult result = engine.execute(PLACE_ORDER + """
                chaos.stopStock()
                status(201)
                return { "placed": request.id }
                """, Map.of("id", "ord_1"), Map.of());

        assertFalse(result.isSuccess());
        assertTrue(result.errorMessage().startsWith("The commit of stockDb failed: "), result.errorMessage());
        assertTrue(result.errorMessage().endsWith("Rolled back: [stockDb]; already committed: [ordersDb]"), result.errorMessage());
        assertNull(result.value(), "nothing of what the script returned stands");
        assertNull(result.statusCode());
        assertEquals(1, count(ordersPort, "orders", "orders"));
    }

    @Test
    void aScenarioCommitsEachStatementAsItRunsForTheServicesItTests() throws Exception {
        BBRun bbrun = BBRun.builder().withConfigFile(config()).build();

        ExecutionResult result = bbrun.execute("""
                ordersDb.execute("insert into orders (id, customer, total) values ('ord_1', 'ana', 25)")
                abort "the service under test did not answer"
                """);

        assertFalse(result.isSuccess());
        assertEquals(1, count(ordersPort, "orders", "orders"));
    }

    @Test
    void valuesGoThroughQuestionMarksNeverIntoTheSql() throws Exception {
        BBRun bbrun = BBRun.builder().withConfigFile(config()).build();

        ExecutionResult result = bbrun.execute("""
                let name = "O'Brien'); drop table orders; --"
                ordersDb.execute("insert into orders values (?, ?, ?, ?)", ["ord_1", name, null, 12.5])
                let rows = ordersDb.query("select * from orders where customer = ?", [name])
                assert rows.length == 1
                assert rows[0].customer == name
                assert rows[0].note == null
                assert rows[0].total == 12.5
                let changed = ordersDb.execute("update orders set note = ? where id = ?", ["gift", "ord_1"])
                assert changed.affectedRows == 1
                """);

        assertTrue(result.isSuccess(), result.errorMessage());
        assertEquals(1, count(ordersPort, "orders", "orders"));
    }

    @Test
    void aReadOnlyDatabaseRefusesAChangeAndARunKeepsNothingOfWhatAStatementWroteAllTheSame() throws Exception {
        IntegrationEngine engine = IntegrationEngine.fromConfig(config()).build();
        // The orders database again, as a resource of one run that scripts only read
        var orders = engine.getConfig().getEnvironment(null).getResource("ordersDb");
        var archive = new org.bbrun.config.ResourceDefinition("archiveDb", "sql", null, null, null, null, null,
                null, null, null, null, orders.connection()).asReadOnly();
        assertTrue(archive.readOnly());
        assertFalse(orders.readOnly());

        ExecutionResult refused = engine.execute("""
                archiveDb.execute("insert into orders (id, customer, total) values ('ord_9', 'eva', 5)")
                """, Map.of(), Map.of(), org.bbrun.interpreter.ScriptOutput.NONE, List.of(archive));
        assertFalse(refused.isSuccess());
        assertTrue(refused.errorMessage().contains("sql resource 'archiveDb' is read-only: this statement (INSERT) changes rows"),
                refused.errorMessage());
        ExecutionResult asAQuery = engine.execute("""
                archiveDb.query("update orders set note = 'x' returning id")
                """, Map.of(), Map.of(), org.bbrun.interpreter.ScriptOutput.NONE, List.of(archive));
        assertTrue(asAQuery.errorMessage().contains("is read-only: this statement (UPDATE) changes rows"), asAQuery.errorMessage());

        // H2 takes read-only as a hint, and this select writes: the run rolls it back, and commits the other database
        ExecutionResult result = engine.execute("""
                stockDb.execute("insert into reservations values ('P100', 2)")
                archiveDb.query("select id from final table (insert into orders (id, customer, total) values ('ord_9', 'eva', 5))")
                let seen = archiveDb.query("select count(*) as n from orders")
                return seen[0].n
                """, Map.of(), Map.of(), org.bbrun.interpreter.ScriptOutput.NONE, List.of(archive));
        assertTrue(result.isSuccess(), result.errorMessage());
        assertEquals(1, ((Number) result.value()).intValue(), "the run reads what it wrote");
        assertEquals(0, count(ordersPort, "orders", "orders"), "and nothing of it is kept");
        assertEquals(1, count(stockPort, "stock", "reservations"));

        // The same database by its own name is written as before
        ExecutionResult own = engine.execute(PLACE_ORDER, Map.of("id", "ord_1"), Map.of(),
                org.bbrun.interpreter.ScriptOutput.NONE, List.of(archive));
        assertTrue(own.isSuccess(), own.errorMessage());
        assertEquals(1, count(ordersPort, "orders", "orders"));
    }

    @Test
    void aRealDatabaseIsNeverSeededAndAlwaysNamesItsEngine() {
        ConfigurationException seeded = assertThrows(ConfigurationException.class, () -> ConfigLoader.parse("""
                environments:
                  prod:
                    resources:
                      ordersDb:
                        type: sql
                        engine: postgresql
                        host: db.internal
                        database: orders
                        data:
                          orders: [{ id: 1 }]
                """, folder));
        assertTrue(seeded.getMessage().contains("is a real database (engine postgresql) and has data"), seeded.getMessage());

        ConfigurationException noEngine = assertThrows(ConfigurationException.class, () -> ConfigLoader.parse("""
                environments:
                  prod:
                    resources:
                      ordersDb:
                        type: sql
                        host: db.internal
                        database: orders
                """, folder));
        assertTrue(noEngine.getMessage().contains("has host, database but no engine"), noEngine.getMessage());

        BBRunConfig embedded = ConfigLoader.parse("""
                environments:
                  local:
                    resources:
                      ordersDb:
                        type: sql
                        data:
                          orders: [{ id: 1 }]
                """, folder);
        assertFalse(embedded.getEnvironment("local").resources().get("ordersDb").isReal());
    }
}

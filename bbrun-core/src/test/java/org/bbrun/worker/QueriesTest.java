package org.bbrun.worker;

import org.bbrun.IntegrationEngine;
import org.bbrun.config.ConfigurationException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * The {@code queries:} of a worker's configuration file: how a query is written there, and
 * the sentence a worker stops with at its start when one is not right.
 */
class QueriesTest {

    private static final String KEY = "sk_test_0123456789abcdef";

    @TempDir
    Path folder;

    /** The file: two environments with a database and an HTTP service each, a queue and a mock, and these queries. */
    private Path file(String queries) throws IOException {
        return Files.writeString(folder.resolve("bbrun.yaml"), """
                defaultEnvironment: production
                environments:
                  production:
                    resources:
                      db: { type: sql, engine: postgresql, host: db.internal, database: orders, username: reader, password: "s3cret" }
                      erp: { baseUrl: "http://erp.internal:9000" }
                      events: { type: queue }
                      shopApi:
                        type: mock
                        routes:
                          - { method: get, path: /health, status: 200, data: { up: true } }
                  staging:
                    resources:
                      db: { type: sql }
                      erp: { baseUrl: "http://erp.staging:9000" }
                """ + queries);
    }

    private IntegrationEngine engine(String queries, String environment) throws IOException {
        return IntegrationEngine.fromConfig(file(queries)).environment(environment).noFiles().env(Map.of()).build();
    }

    /** The sentence a worker of the file stops with at its start. */
    private String refused(String queries) throws IOException {
        IntegrationEngine engine = engine(queries, null);
        Worker.Builder worker = Worker.at("https://srun.dev/shop/prd/api").key(KEY).pool("dc1").scripts(engine);
        return assertThrows(IllegalArgumentException.class, worker::build).getMessage();
    }

    @Test
    void aQueryHasItsResourceAndASelectOrAGetWithTheFieldsItNames() throws IOException {
        Map<String, Query> kept = Queries.kept(engine("""
                queries:
                  orders_rows:
                    resource: db            # a resource of this file
                    select: select count(*) as rows, max(created_at) as newest from orders
                  erp_health:
                    resource: erp
                    get: /health
                    fields:
                      depth: queue.depth    # where the value is in the answer
                      up:                   # under its own name
                      first: 0
                      waiting: ""
                  erp-ping:
                    resource: erp
                    get: /ping
                """, null));

        assertEquals(List.of("erp-ping", "erp_health", "orders_rows"), List.copyOf(kept.keySet()), "by name");
        assertEquals(new Query("orders_rows", "db", "select count(*) as rows, max(created_at) as newest from orders", null, List.of()),
                kept.get("orders_rows"), "a select declares no field: its columns are its fields");
        assertEquals(new Query("erp_health", "erp", null, "/health", List.of(new Query.Field("depth", "queue.depth"),
                new Query.Field("up", null), new Query.Field("first", "0"), new Query.Field("waiting", null))), kept.get("erp_health"),
                "a field is its name and its path; without a path it is read under its name");
        assertEquals(new Query("erp-ping", "erp", null, "/ping", List.of()), kept.get("erp-ping"), "a get may have no field: its status is its answer");
        assertEquals("database", kept.get("orders_rows").kind());
        assertEquals("http", kept.get("erp_health").kind());

        // What a worker says of one when it describes itself: its name and what it reads; not the statement, the path, the resource or a field
        assertEquals(Runs.object("name", "erp_health", "kind", "http"), kept.get("erp_health").held());
        assertEquals(Runs.object("name", "orders_rows", "kind", "database"), kept.get("orders_rows").held());
        Queries queries = new Queries(kept, null, null, System::currentTimeMillis);
        assertEquals(List.of(Runs.object("name", "erp-ping", "kind", "http"), Runs.object("name", "erp_health", "kind", "http"),
                Runs.object("name", "orders_rows", "kind", "database")), queries.held(), "in the order of their names");
        assertEquals(false, queries.readsKfig());

        Worker worker = Worker.at("https://srun.dev/shop/prd/api").key(KEY).pool("dc1").scripts(engine("""
                queries:
                  orders_rows: { resource: db, select: "select count(*) as rows from orders" }
                """, null)).noScripts().build();
        assertEquals(List.of("orders_rows"), worker.queries());
    }

    @Test
    void aFileWithoutQueriesKeepsNone() throws IOException {
        assertEquals(Map.of(), Queries.kept(engine("", null)));
        assertEquals(Map.of(), Queries.kept(engine("queries: {}\n", null)));
        assertEquals(Map.of(), Queries.kept(IntegrationEngine.create().build()));
        assertEquals(Map.of(), Queries.kept(null), "a worker of tasks alone");
        assertEquals(List.of(), Worker.at("https://srun.dev/shop/prd/api").key(KEY).pool("dc1").scripts(engine("", null)).build().queries());
    }

    @Test
    void theQueriesAreThoseOfTheEnvironmentTheWorkerRunsIn() throws IOException {
        String queries = """
                queries:
                  orders_rows: { resource: db, select: "select count(*) as rows from orders" }
                  erp_health: { resource: erp, get: /health }
                """;
        assertEquals(List.of("erp_health", "orders_rows"), List.copyOf(Queries.kept(engine(queries, "staging")).keySet()),
                "the file's queries, on the resources of the environment chosen");

        // A resource the chosen environment lacks stops the worker there, and only there
        String shopUp = """
                queries:
                  shop_up: { resource: shop, get: /health }
                """;
        Files.writeString(folder.resolve("other.yaml"), """
                environments:
                  production:
                    resources:
                      shop: { baseUrl: "http://shop.internal" }
                  staging:
                    resources:
                      db: { type: sql }
                """ + shopUp);
        IntegrationEngine production = IntegrationEngine.fromConfig(folder.resolve("other.yaml")).environment("production").build();
        assertEquals(List.of("shop_up"), List.copyOf(Queries.kept(production).keySet()));
        IntegrationEngine staging = IntegrationEngine.fromConfig(folder.resolve("other.yaml")).environment("staging").build();
        assertEquals("The query shop_up reads the resource \"shop\", and the environment staging has none of that name; it has: db",
                assertThrows(IllegalArgumentException.class, () -> Queries.kept(staging)).getMessage());

        // An environment's own queries, beside its resources, add to the file's and replace one of the same name
        Files.writeString(folder.resolve("own.yaml"), """
                environments:
                  production:
                    resources:
                      db: { type: sql }
                      erp: { baseUrl: "http://erp.internal:9000" }
                    queries:
                      erp_health: { resource: erp, get: /health/deep }
                      orders_paid: { resource: db, select: "select count(*) as paid from orders where paid" }
                  staging:
                    resources:
                      db: { type: sql }
                      erp: { baseUrl: "http://erp.staging:9000" }
                queries:
                  erp_health: { resource: erp, get: /health }
                """);
        Map<String, Query> own = Queries.kept(IntegrationEngine.fromConfig(folder.resolve("own.yaml")).environment("production").build());
        assertEquals(List.of("erp_health", "orders_paid"), List.copyOf(own.keySet()));
        assertEquals("/health/deep", own.get("erp_health").get());
        Map<String, Query> shared = Queries.kept(IntegrationEngine.fromConfig(folder.resolve("own.yaml")).environment("staging").build());
        assertEquals(List.of("erp_health"), List.copyOf(shared.keySet()));
        assertEquals("/health", shared.get("erp_health").get());
        assertNull(shared.get("orders_paid"));
    }

    @Test
    void aQueryThatIsNotRightStopsTheWorkerAtItsStartWithOneSentenceThatNamesIt() throws IOException {
        String one = "a query reads a database with select or an HTTP service with get";
        assertEquals("The query orders_rows reads the resource \"orders\", and the environment production has none of that name; "
                + "it has: db, erp, events, shopApi", refused("""
                queries:
                  orders_rows: { resource: orders, select: "select count(*) as rows from orders" }
                """));
        assertEquals("The query orders_rows names no resource: its resource is one of the worker's configuration", refused("""
                queries:
                  orders_rows: { select: "select count(*) as rows from orders" }
                """));
        assertEquals("The query orders_rows has both a select and a get: " + one, refused("""
                queries:
                  orders_rows: { resource: db, select: "select count(*) as rows from orders", get: /health }
                """));
        assertEquals("The query orders_rows has neither a select nor a get: " + one, refused("""
                queries:
                  orders_rows: { resource: db, fields: { rows: rows } }
                """));
        assertEquals("The query queue_depth reads the resource events, a queue: a query reads a database or an HTTP service", refused("""
                queries:
                  queue_depth: { resource: events, get: /depth }
                """));
        assertEquals("The query shop_up reads the resource shopApi, a mock: a query reads a database or an HTTP service", refused("""
                queries:
                  shop_up: { resource: shopApi, get: /health }
                """));
        assertEquals("The query orders_rows has a select, and its resource erp is an HTTP service: a select reads a database", refused("""
                queries:
                  orders_rows: { resource: erp, select: "select count(*) as rows from orders" }
                """));
        assertEquals("The query erp_health has a get, and its resource db is a database: a get reads an HTTP service", refused("""
                queries:
                  erp_health: { resource: db, get: /health }
                """));

        Files.writeString(folder.resolve("bare.yaml"), """
                environments:
                  production:
                    resources:
                      bare: {}
                queries:
                  bare_up: { resource: bare, get: /health }
                """);
        assertEquals("The query bare_up reads the resource bare, which has no baseUrl: a get is a path on it",
                assertThrows(IllegalArgumentException.class,
                        () -> Queries.kept(IntegrationEngine.fromConfig(folder.resolve("bare.yaml")).build())).getMessage());

        // A bad field
        assertEquals("The query erp_health has a field \"Depth\": a field's name is 1 to 40 lowercase letters, digits and _, starting with a letter",
                refused("""
                queries:
                  erp_health: { resource: erp, get: /health, fields: { Depth: queue.depth } }
                """));
        assertEquals("The query erp_health has a field status: an answer has its own status, so no field is named status or ms", refused("""
                queries:
                  erp_health: { resource: erp, get: /health, fields: { status: queue.status } }
                """));
        assertEquals("The query erp_health has the field depth with the path \"queue..depth\": a path is keys and positions joined by dots, "
                + "like queue.depth or items.0.count", refused("""
                queries:
                  erp_health: { resource: erp, get: /health, fields: { depth: queue..depth } }
                """));
        assertEquals("The query erp_health has fields that are not names and paths, like { depth: queue.depth }", refused("""
                queries:
                  erp_health: { resource: erp, get: /health, fields: [depth] }
                """));
        StringBuilder seventeen = new StringBuilder();
        for (int i = 1; i <= 17; i++) seventeen.append(i == 1 ? "" : ", ").append("f").append(i).append(": items.").append(i);
        assertEquals("The query erp_health has 17 fields: a get has at most 16", refused("""
                queries:
                  erp_health: { resource: erp, get: /health, fields: { %s } }
                """.formatted(seventeen)));

        // The statement and the path are checked as those a task writes are
        assertEquals("The query orders_clean has a select that is not one SELECT statement: it starts with DELETE", refused("""
                queries:
                  orders_clean: { resource: db, select: "delete from orders" }
                """));
        assertEquals("The query orders_rows has a select that is not one SELECT statement: it has a ';' in it", refused("""
                queries:
                  orders_rows: { resource: db, select: "select count(*) as rows from orders; drop table orders" }
                """));
        assertEquals("The query erp_health has a get that is not a path of its service: a get starts with / and has no host and no .. in it",
                refused("""
                queries:
                  erp_health: { resource: erp, get: "http://elsewhere.example/health" }
                """));

        // How it is written
        String written = "a query has its resource and a select, or a get and its fields";
        assertEquals("A query's name is 1 to 64 lowercase letters, digits, _ and -, starting with a letter: not \"Orders rows\"", refused("""
                queries:
                  Orders rows: { resource: db, select: "select count(*) as rows from orders" }
                """));
        assertEquals("The query orders_rows is not written as a query: " + written, refused("""
                queries:
                  orders_rows: select count(*) as rows from orders
                """));
        assertEquals("The query orders_rows has \"timeout\": " + written, refused("""
                queries:
                  orders_rows: { resource: db, select: "select count(*) as rows from orders", timeout: 5 }
                """));
        assertEquals("'queries' is a map of names and queries: queries: { orders_rows: { resource: db, "
                        + "select: \"select count(*) as rows from orders\" } }",
                assertThrows(ConfigurationException.class, () -> engine("""
                        queries:
                          - orders_rows
                        """, null)).getMessage());
    }

    @Test
    void aSelectDeclaresNoFieldAndNoFieldDeclaresAType() throws IOException {
        // The columns of a select are its fields: fields beside it stop the worker, typed or not
        String none = "The query orders_rows has fields beside its select: a select declares none, its columns are its fields";
        assertEquals(none, refused("""
                queries:
                  orders_rows: { resource: db, select: "select count(*) as rows from orders", fields: { rows: number } }
                """));
        assertEquals(none, refused("""
                queries:
                  orders_rows:
                    resource: db
                    select: select count(*) as rows, max(created_at) as newest from orders
                    fields:
                      rows: number
                      newest: age
                """));
        assertEquals(none, refused("""
                queries:
                  orders_rows: { resource: db, select: "select count(*) as rows from orders", fields: [rows] }
                """));

        // Under a get a field is its name and its path: a field written with a type is no path
        assertEquals("The query erp_health has the field depth with the path {\"type\":\"number\",\"path\":\"queue.depth\"}: "
                + "a path is keys and positions joined by dots, like queue.depth or items.0.count", refused("""
                queries:
                  erp_health: { resource: erp, get: /health, fields: { depth: { type: number, path: queue.depth } } }
                """));
        assertEquals("The query erp_health has the field up with the path true: "
                + "a path is keys and positions joined by dots, like queue.depth or items.0.count", refused("""
                queries:
                  erp_health: { resource: erp, get: /health, fields: { up: true } }
                """));
        // What follows a field's name is its path, whatever the word: this one is read at "number" of the answer
        assertEquals(List.of(new Query.Field("up", "number")), Queries.kept(engine("""
                queries:
                  erp_health: { resource: erp, get: /health, fields: { up: number } }
                """, null)).get("erp_health").fields());
    }
}

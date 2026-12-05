package org.bbrun.cli;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** `bbrun worker`: where its key comes from, and what scripts may see of the machine. */
class WorkerCommandTest {

    private static final String KEY = "sk_test_0123456789abcdef";

    private static String refused(org.junit.jupiter.api.function.Executable call) {
        return assertThrows(IllegalArgumentException.class, call).getMessage();
    }

    @Test
    void theKeyComesFromTheVariableOrFromAFileOnlyItsOwnerReads(@TempDir Path folder) throws IOException {
        assertEquals(KEY, WorkerCommand.key(null, Map.of("BBRUN_WORKER_KEY", " " + KEY + "\n")));
        assertEquals("Give the worker its API key: --key-file <file>, or the environment variable BBRUN_WORKER_KEY."
                + " It is a key of the project with the grant JOBS_WORK", refused(() -> WorkerCommand.key(null, Map.of())));

        Path file = folder.resolve("worker.key");
        Files.writeString(file, KEY + "\n");
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-r--r--"));
        assertEquals(file + " holds the API key and others than its owner can read or write it: chmod 600 " + file,
                refused(() -> WorkerCommand.key(file, Map.of())));
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
        assertEquals(KEY, WorkerCommand.key(file, Map.of("BBRUN_WORKER_KEY", "another")), "the file comes first");
        assertEquals("No such key file: " + folder.resolve("missing"), refused(() -> WorkerCommand.key(folder.resolve("missing"), Map.of())));
    }

    @Test
    void scriptsReadOnlyTheVariablesNamedAndNeverTheKey() {
        Map<String, String> environment = Map.of("REGION", "eu", "BBRUN_WORKER_KEY", KEY, "COPY", "x" + KEY, "HOME", "/home/worker");
        assertEquals(Map.of(), WorkerCommand.variables(List.of(), KEY, environment));
        assertEquals(Map.of("REGION", "eu"), WorkerCommand.variables(List.of("REGION", "UNSET"), KEY, environment));
        assertEquals("--allow-env BBRUN_WORKER_KEY would let a script read the worker's API key",
                refused(() -> WorkerCommand.variables(List.of("BBRUN_WORKER_KEY"), KEY, environment)));
        assertEquals("--allow-env COPY would let a script read the worker's API key",
                refused(() -> WorkerCommand.variables(List.of("REGION", "COPY"), KEY, environment)));
    }

    @Test
    void theFolderScriptsReadHoldsNeitherTheKeyNorTheConfiguration(@TempDir Path folder) throws IOException {
        Path data = Files.createDirectory(folder.resolve("data"));
        Path key = Files.writeString(folder.resolve("worker.key"), KEY);
        Path config = Files.writeString(folder.resolve("bbrun.yaml"), "environments: {}");
        assertNull(WorkerCommand.folder(null, key, config));
        assertEquals(data.toRealPath(), WorkerCommand.folder(data, key, config));
        assertTrue(refused(() -> WorkerCommand.folder(folder, key, null)).endsWith("holds the key file: scripts would read the worker's API key"));
        assertTrue(refused(() -> WorkerCommand.folder(folder, null, config)).contains("holds bbrun.yaml: scripts would read the resources' credentials"));
        assertEquals("--allow-files: no such folder: " + folder.resolve("none"), refused(() -> WorkerCommand.folder(folder.resolve("none"), key, config)));
    }

    @Test
    void checkSaysWhatTheWorkerWouldRunWithAndNeverTheKey(@TempDir Path folder) throws IOException {
        Path config = Files.writeString(folder.resolve("bbrun.yaml"), """
                defaultEnvironment: staging
                environments:
                  staging:
                    resources:
                      shopApi: { baseUrl: "http://staging.internal:8080" }
                  production:
                    resources:
                      shopApi: { baseUrl: "http://shop.internal:8080" }
                      ledger: { baseUrl: "http://ledger.internal:9000" }
                """);
        Path key = Files.writeString(folder.resolve("worker.key"), KEY);
        Files.setPosixFilePermissions(key, PosixFilePermissions.fromString("rw-------"));

        PrintStream out = System.out;
        ByteArrayOutputStream printed = new ByteArrayOutputStream();
        System.setOut(new PrintStream(printed, true));
        int exit;
        try {
            exit = new CommandLine(new Main()).execute("worker", "https://srun.dev/shop/prd/api", "--pool", "dc1", "--name", "dc1-a",
                    "--slots", "4", "-c", config.toString(), "-e", "production", "--key-file", key.toString(), "--check");
        } finally {
            System.setOut(out);
        }
        String said = printed.toString();
        assertEquals(0, exit, said);
        assertTrue(said.contains("[dc1-a] bbrun " + Main.VERSION + ": runs of pool dc1 at https://srun.dev/shop/prd/api, 4 at a time"), said);
        assertTrue(said.contains("(production): ledger, shopApi"), said);
        assertTrue(said.contains("scripts read no files and no environment variables"), said);
        assertFalse(said.contains("kfig"), "a worker that was not given kfig's address says nothing of it");
        assertFalse(said.contains(KEY));

        assertEquals(2, new CommandLine(new Main()).execute("worker", "http://srun.example.com/shop/prd/api", "--pool", "dc1",
                "-c", config.toString(), "--key-file", key.toString(), "--check"), "the key travels over https only");
    }

    @Test
    void checkSaysWhereTheResourcesOfKfigAreRead(@TempDir Path folder) throws IOException {
        Path config = Files.writeString(folder.resolve("bbrun.yaml"), """
                environments:
                  production:
                    resources:
                      ledger: { baseUrl: "http://ledger.internal:9000" }
                """);
        Path key = Files.writeString(folder.resolve("worker.key"), KEY);
        Files.setPosixFilePermissions(key, PosixFilePermissions.fromString("rw-------"));

        PrintStream out = System.out;
        ByteArrayOutputStream printed = new ByteArrayOutputStream();
        System.setOut(new PrintStream(printed, true));
        int exit;
        try {
            exit = new CommandLine(new Main()).execute("worker", "https://srun.dev/shop/prd/api", "--pool", "dc1", "--name", "dc1-a",
                    "-c", config.toString(), "--key-file", key.toString(), "--kfig", "https://kfig.dev/shop/prd/api/", "--check");
        } finally {
            System.setOut(out);
        }
        String said = printed.toString();
        assertEquals(0, exit, said);
        List<String> lines = said.lines().map(line -> line.substring(line.indexOf("] ") + 2)).toList();
        assertEquals("resources of kfig at https://kfig.dev/shop/prd/api for the runs that name them; a database of kfig is only read", lines.get(2), said);
        assertTrue(lines.get(1).endsWith("(production): ledger"), said);
        assertEquals("scripts read no files and no environment variables", lines.get(3), said);
        assertFalse(said.contains(KEY));

        PrintStream err = System.err;
        ByteArrayOutputStream refused = new ByteArrayOutputStream();
        System.setErr(new PrintStream(refused, true));
        try {
            assertEquals(2, new CommandLine(new Main()).execute("worker", "https://srun.dev/shop/prd/api", "--pool", "dc1",
                    "-c", config.toString(), "--key-file", key.toString(), "--kfig", "http://kfig.example.com/shop/prd/api", "--check"));
        } finally {
            System.setErr(err);
        }
        assertTrue(refused.toString().contains("kfig's address must be https: the API key travels in every call"), refused.toString());
    }

    /** What `bbrun worker … --check` prints with these arguments after the address and the pool: its lines without time and name, or what it refused with. */
    private static List<String> check(int exit, String... arguments) {
        List<String> all = new java.util.ArrayList<>(List.of("worker", "https://srun.dev/shop/prd/api", "--pool", "dc1", "--name", "dc1-a"));
        all.addAll(List.of(arguments));
        all.add("--check");
        PrintStream out = System.out;
        PrintStream err = System.err;
        ByteArrayOutputStream printed = new ByteArrayOutputStream();
        ByteArrayOutputStream refused = new ByteArrayOutputStream();
        System.setOut(new PrintStream(printed, true));
        System.setErr(new PrintStream(refused, true));
        try {
            assertEquals(exit, new CommandLine(new Main()).execute(all.toArray(String[]::new)), printed + " " + refused);
        } finally {
            System.setOut(out);
            System.setErr(err);
        }
        assertFalse((printed + " " + refused).contains(KEY));
        if (exit != 0) return refused.toString().lines().toList();
        return printed.toString().lines().map(line -> line.substring(line.indexOf("] ") + 2)).toList();
    }

    @Test
    void checkListsTheQueriesTheWorkerKeepsAndSaysWhenItRunsNoScript(@TempDir Path folder) throws IOException {
        Path config = Files.writeString(folder.resolve("bbrun.yaml"), """
                defaultEnvironment: production
                environments:
                  production:
                    resources:
                      db: { type: sql, engine: postgresql, host: db.internal, database: orders, username: reader, password: "s3cret-9d1" }
                      erp: { baseUrl: "http://erp.internal:9000" }
                  staging:
                    resources:
                      db: { type: sql }
                queries:
                  orders_rows:
                    resource: db
                    select: select count(*) as rows, max(created_at) as newest from orders
                  erp_health:
                    resource: erp
                    get: /health
                    fields:
                      depth: queue.depth
                """);
        Path key = Files.writeString(folder.resolve("worker.key"), KEY);
        Files.setPosixFilePermissions(key, PosixFilePermissions.fromString("rw-------"));
        String file = config.toAbsolutePath().normalize().toString();

        assertEquals(List.of(
                "bbrun " + Main.VERSION + ": runs of pool dc1 at https://srun.dev/shop/prd/api, 2 at a time",
                "resources of " + file + " (production): db, erp",
                "queries of " + file + " (production): erp_health, orders_rows",
                "scripts read no files and no environment variables"),
                check(0, "-c", config.toString(), "--key-file", key.toString()));

        List<String> tasksOnly = check(0, "-c", config.toString(), "--key-file", key.toString(), "--no-scripts",
                "--kfig", "https://kfig.dev/shop/prd/api");
        assertEquals(List.of(
                "bbrun " + Main.VERSION + ": runs of pool dc1 at https://srun.dev/shop/prd/api, 2 at a time",
                "resources of " + file + " (production): db, erp",
                "resources of kfig at https://kfig.dev/shop/prd/api for the runs that name them; a database of kfig is only read",
                "queries of " + file + " (production): erp_health, orders_rows",
                "no scripts (--no-scripts): this worker answers tasks only (queries)"), tasksOnly);
        assertFalse(String.join(" ", tasksOnly).matches(".*(count\\(|/health|queue\\.depth|s3cret|db\\.internal).*"),
                "of a query its name: not its statement, its path, its fields or where its resource is");

        // The queries are checked against the environment the worker runs in: staging has no erp
        assertEquals(List.of("✖ The query erp_health reads the resource \"erp\", and the environment staging has none of that name; it has: db"),
                check(2, "-c", config.toString(), "-e", "staging", "--key-file", key.toString()));

        // A worker with no file of its own keeps no query
        assertEquals("no bbrun.yaml here: no resource and no query of this machine's own",
                check(0, "--key-file", key.toString(), "--no-scripts").get(1));
    }

    @Test
    void aQueryThatIsNotRightStopsTheWorkerBeforeItAsksForWork(@TempDir Path folder) throws IOException {
        Path key = Files.writeString(folder.resolve("worker.key"), KEY);
        Files.setPosixFilePermissions(key, PosixFilePermissions.fromString("rw-------"));
        String resources = """
                environments:
                  production:
                    resources:
                      db: { type: sql }
                      erp: { baseUrl: "http://erp.internal:9000" }
                """;

        Path both = Files.writeString(folder.resolve("both.yaml"), resources + """
                queries:
                  orders_rows: { resource: db, select: "select count(*) as rows from orders", get: /health }
                """);
        assertEquals(List.of("✖ The query orders_rows has both a select and a get: a query reads a database with select or an HTTP service with get"),
                check(2, "-c", both.toString(), "--key-file", key.toString()));

        Path writes = Files.writeString(folder.resolve("writes.yaml"), resources + """
                queries:
                  orders_clean: { resource: db, select: "delete from orders" }
                """);
        assertEquals(List.of("✖ The query orders_clean has a select that is not one SELECT statement: it starts with DELETE"),
                check(2, "-c", writes.toString(), "--key-file", key.toString(), "--no-scripts"));

        // A select declares no field, and no field a type: its columns are its fields
        Path typed = Files.writeString(folder.resolve("typed.yaml"), resources + """
                queries:
                  orders_rows: { resource: db, select: "select count(*) as rows from orders", fields: { rows: number } }
                """);
        assertEquals(List.of("✖ The query orders_rows has fields beside its select: a select declares none, its columns are its fields"),
                check(2, "-c", typed.toString(), "--key-file", key.toString()));

        Path list = Files.writeString(folder.resolve("list.yaml"), resources + """
                queries: [orders_rows]
                """);
        assertTrue(check(2, "-c", list.toString(), "--key-file", key.toString()).getFirst()
                .startsWith("✖ 'queries' is a map of names and queries: queries: { orders_rows: "));
    }
}

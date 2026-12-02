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
        assertFalse(said.contains(KEY));

        assertEquals(2, new CommandLine(new Main()).execute("worker", "http://srun.example.com/shop/prd/api", "--pool", "dc1",
                "-c", config.toString(), "--key-file", key.toString(), "--check"), "the key travels over https only");
    }
}

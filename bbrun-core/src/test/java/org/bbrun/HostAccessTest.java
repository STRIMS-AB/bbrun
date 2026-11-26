package org.bbrun;

import org.bbrun.interpreter.ExecutionResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** What a host lets scripts see of its machine: the values of env() and the files they read. */
public class HostAccessTest {

    /** A variable every process has, so the open engine has something to read. */
    private static final String PRESENT = System.getenv().keySet().iterator().next();

    @Test
    void byDefaultEnvReadsTheProcessEnvironment() {
        ExecutionResult result = IntegrationEngine.create().build()
                .execute("return env(\"" + PRESENT + "\")");
        assertTrue(result.isSuccess(), result.errorMessage());
        assertEquals(System.getenv(PRESENT), result.value());
    }

    @Test
    void envAnswersOnlyWhatTheHostGives() {
        IntegrationEngine engine = IntegrationEngine.create().env(Map.of("REGION", "eu-north")).build();
        ExecutionResult result = engine.execute("""
                return { "given": env("REGION"), "hosts": env("%s"), "fallback": env("%s", "none") }
                """.formatted(PRESENT, PRESENT));
        assertTrue(result.isSuccess(), result.errorMessage());
        Map<?, ?> value = (Map<?, ?>) result.value();
        assertEquals("eu-north", value.get("given"));
        assertNull(value.get("hosts"));
        assertEquals("none", value.get("fallback"));
    }

    @Test
    void anEmptyEnvLeavesNothingToRead() {
        ExecutionResult result = IntegrationEngine.create().env(Map.of()).build()
                .execute("return env(\"" + PRESENT + "\")");
        assertTrue(result.isSuccess(), result.errorMessage());
        assertNull(result.value());
    }

    @Test
    void withNoFilesEveryFileFunctionAndIncludeFail(@TempDir Path dir) throws IOException {
        Path file = Files.writeString(dir.resolve("secret.txt"), "the key");
        Files.writeString(dir.resolve("lib.bbrun"), "let x = 1\n");
        IntegrationEngine engine = IntegrationEngine.create().noFiles().build();
        for (String call : new String[] {"readText", "readJson", "readCsv", "file"}) {
            ExecutionResult result = engine.execute("return " + call + "(\"" + file + "\")");
            assertFalse(result.isSuccess(), call);
            assertTrue(result.errorMessage().contains(call + ": scripts read no files here"), result.errorMessage());
            assertFalse(result.errorMessage().contains("the key"), result.errorMessage());
        }
        ExecutionResult included = engine.execute("include \"" + dir.resolve("lib.bbrun") + "\"\nreturn x");
        assertFalse(included.isSuccess());
        assertTrue(included.errorMessage().contains("include: scripts read no files here"), included.errorMessage());
    }

    @Test
    void filesAreReadFromTheFolderAndBelow(@TempDir Path dir) throws IOException {
        Path folder = Files.createDirectories(dir.resolve("scripts"));
        Files.writeString(folder.resolve("greeting.txt"), "hello");
        Files.createDirectories(folder.resolve("data"));
        Files.writeString(folder.resolve("data/stock.json"), "{\"stock\": 12}");
        Files.writeString(folder.resolve("lib.bbrun"), "let greeting = readText(\"greeting.txt\")\n");
        IntegrationEngine engine = IntegrationEngine.create().files(folder).build();

        ExecutionResult result = engine.execute("""
                include "lib.bbrun"
                return { "text": readText("greeting.txt"), "stock": readJson("data/stock.json").stock, "lib": greeting }
                """);
        assertTrue(result.isSuccess(), result.errorMessage());
        Map<?, ?> value = (Map<?, ?>) result.value();
        assertEquals("hello", value.get("text"));
        assertEquals(12, ((Number) value.get("stock")).intValue());
        assertEquals("hello", value.get("lib"));
    }

    @Test
    void aPathOutsideTheFolderIsRefused(@TempDir Path dir) throws IOException {
        Path folder = Files.createDirectories(dir.resolve("scripts"));
        Path outside = Files.writeString(dir.resolve("worker.conf"), "key = sk_secret");
        Files.writeString(dir.resolve("outside.bbrun"), "let x = 1\n");
        IntegrationEngine engine = IntegrationEngine.create().files(folder).build();

        for (String path : new String[] {"../worker.conf", outside.toString(), "data/../../worker.conf"}) {
            ExecutionResult result = engine.execute("return readText(\"" + path + "\")");
            assertFalse(result.isSuccess(), path);
            assertTrue(result.errorMessage().contains("is outside the folder scripts read files from here"), result.errorMessage());
            assertFalse(result.errorMessage().contains("sk_secret"), result.errorMessage());
        }
        ExecutionResult included = engine.execute("include \"../outside.bbrun\"\nreturn x");
        assertFalse(included.isSuccess());
        assertTrue(included.errorMessage().contains("is outside the folder"), included.errorMessage());
    }

    @Test
    void aLinkThatLeadsOutOfTheFolderIsRefused(@TempDir Path dir) throws IOException {
        Path folder = Files.createDirectories(dir.resolve("scripts"));
        Path outside = Files.writeString(dir.resolve("worker.conf"), "key = sk_secret");
        try {
            Files.createSymbolicLink(folder.resolve("innocent.txt"), outside);
        } catch (UnsupportedOperationException | IOException e) {
            return; // no links on this file system
        }
        ExecutionResult result = IntegrationEngine.create().files(folder).build()
                .execute("return readText(\"innocent.txt\")");
        assertFalse(result.isSuccess());
        assertTrue(result.errorMessage().contains("is outside the folder"), result.errorMessage());
    }

    @Test
    void mockHandlerScriptsSeeTheSameAsTheScript() {
        IntegrationEngine engine = IntegrationEngine.create()
                .env(Map.of())
                .resource(IntegrationEngine.mockResource("shop")
                        .exprRoute(java.util.Set.of("get"), "/env", 200, "{ \"seen\": env(\"" + PRESENT + "\", \"nothing\") }"))
                .build();
        ExecutionResult result = engine.execute("""
                shop.get("/env")
                return response.body.seen
                """);
        assertTrue(result.isSuccess(), result.errorMessage());
        assertEquals("nothing", result.value());
    }
}

package org.bbrun.cli;

import org.bbrun.json.Json;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.bbrun.cli.RunCommandTest.bbrun;
import static org.junit.jupiter.api.Assertions.*;

/** `bbrun validate`, `envs`, `models`, and what `load` refuses before it sends anything. */
class CommandsTest {

    @TempDir
    Path dir;

    private Path script(String name, String text) throws IOException {
        return Files.writeString(dir.resolve(name), text);
    }

    @Test
    void validateReadsAScriptWithoutRunningIt() throws IOException {
        Path ok = script("ok.bbrun", "nosuchresource.get(\"/never-called\")\nabort \"never run\"\n");
        RunCommandTest.Ran r = bbrun("validate", ok.toString());
        assertEquals(0, r.status(), r.err());
        assertEquals("✔ Syntax valid: " + ok + "\n", r.out());
    }

    @Test
    void validateSaysTheLineOfASyntaxError() throws IOException {
        Path wrong = script("wrong.bbrun", "let a = 1\nlet = 2\n");
        RunCommandTest.Ran r = bbrun("validate", wrong.toString());
        assertEquals(1, r.status());
        assertTrue(r.err().startsWith("✖ Syntax error in " + wrong + ": Script syntax errors:\n  Line 2:4 "), r.err());
    }

    @Test
    void validateOfAFileThatIsNotThereSaysSo() {
        RunCommandTest.Ran r = bbrun("validate", dir.resolve("nope.bbrun").toString());
        assertEquals(1, r.status());
        assertEquals("Error: Script file not found: " + dir.resolve("nope.bbrun") + "\n", r.err());
    }

    @Test
    void envsListsEachEnvironmentWithItsResources() throws IOException {
        Path config = Files.writeString(dir.resolve("bbrun.yaml"), """
                defaultEnvironment: local
                environments:
                  local:
                    resources:
                      shop: { type: mock }
                      db: { type: sql }
                  staging:
                    resources:
                      shop:
                        baseUrl: "https://shop.staging.example.com"
                        auth: { type: bearer, token: "t" }
                      db:
                        type: sql
                        engine: postgresql
                        host: db.staging.example.com
                        port: 5432
                        database: shop
                """);
        RunCommandTest.Ran r = bbrun("envs", "-c", config.toString());
        assertEquals(0, r.status(), r.err());
        String out = r.out();
        assertTrue(out.startsWith("BBRun Configured Environments (2):\n"), out);
        assertTrue(out.contains("\n  • local [DEFAULT]\n      - shop (mock)\n      - db (sql)\n"), out);
        assertTrue(out.contains("\n  • staging\n"), out);
        assertTrue(out.contains("\n  • staging\n      - shop (http) -> https://shop.staging.example.com\n        auth: bearer\n"
                + "      - db (sql) -> postgresql db.staging.example.com:5432/shop\n"), "in the order of the file: " + out);
    }

    @Test
    void envsWithoutAConfigHasOnlyTheEmptyDefault() {
        RunCommandTest.Ran r = bbrun("envs");
        assertEquals(0, r.status(), r.err());
        assertTrue(r.out().startsWith("BBRun Configured Environments (1):\n\n  • default [DEFAULT]\n"), r.out());
    }

    @Test
    void modelsListsTheModelsOfTheDomainDocument() throws IOException {
        Path config = Files.writeString(dir.resolve("bbrun.yaml"), "defaultEnvironment: t\nenvironments:\n  t:\n    resources: {}\n");
        Files.writeString(dir.resolve("domain.json"), """
                {
                  "name": "shop",
                  "models": [
                    {
                      "name": "Order",
                      "properties": [
                        { "name": "id", "type": "String", "required": true, "key": true },
                        { "name": "total", "type": "Number", "required": true,
                          "rules": [ { "type": "min", "param": 0 } ] },
                        { "name": "note", "type": "String" }
                      ]
                    }
                  ]
                }
                """);
        RunCommandTest.Ran r = bbrun("models", "-c", config.toString());
        assertEquals(0, r.status(), r.err());
        String out = r.out();
        assertTrue(out.startsWith("DRef Domain Models (1):\n"), out);
        assertTrue(out.contains("\n  • Order ("), out);
        assertTrue(out.contains("      - id: String [REQUIRED]\n"), out);
        assertTrue(out.contains("      - total: Number [REQUIRED] (1 rules)\n"), out);
        assertTrue(out.contains("      - note: String\n"), out);
    }

    @Test
    void modelsWithoutADomainDocumentSaysWhereOneGoes() throws IOException {
        Path config = Files.writeString(dir.resolve("bbrun.yaml"), "defaultEnvironment: t\nenvironments:\n  t:\n    resources: {}\n");
        RunCommandTest.Ran r = bbrun("models", "-c", config.toString());
        assertEquals(0, r.status(), r.err());
        assertEquals("DRef Domain Models (0):\n  (No domain model document found: set 'domain' in bbrun.yaml or provide domain.json next to it)\n\n", r.out());
    }

    @Test
    void loadRefusesWhatItCannotRunBeforeItSendsAnything() throws IOException {
        Path s = script("buy.bbrun", "assert true\n");
        String path = s.toString();
        assertRefused("Script file not found: " + dir.resolve("nope.bbrun"), "load", dir.resolve("nope.bbrun").toString(), "-i", "1");
        assertRefused("--users must be >= 1", "load", path, "--users", "0", "-i", "1");
        assertRefused("Setup script not found: " + dir.resolve("setup.bbrun"), "load", path, "--setup", dir.resolve("setup.bbrun").toString(), "-i", "1");
        assertRefused("--rate runs steps of --step each: leave out --users, --iterations, --duration and --ramp-up",
                "load", path, "--rate", "10,20", "--users", "5");
        assertRefused("--step, --warm-up, --max-p99, --max-failed and --max-in-flight go with --rate", "load", path, "-i", "1", "--step", "10s");
        assertRefused("Invalid --duration 'soon'. Use a number of seconds or a unit suffix (ms, s, m, h), e.g. 30s or 5m.",
                "load", path, "--duration", "soon");
        assertRefused("Provide --iterations, --duration, or both to bound the load test (or --rate)", "load", path);
        assertRefused("a rate is a number of runs a second, above 0", "load", path, "--rate", "0");
    }

    private static void assertRefused(String message, String... args) {
        RunCommandTest.Ran r = bbrun(args);
        assertEquals(2, r.status(), String.join(" ", args) + ": " + r.out() + r.err());
        assertTrue(r.err().startsWith(message), String.join(" ", args) + " -> " + r.err());
    }

    @Test
    void aSmallLoadTestRunsAndWritesItsResultAsJson() throws IOException {
        Files.writeString(dir.resolve("bbrun.yaml"), """
                defaultEnvironment: t
                environments:
                  t:
                    resources:
                      shop:
                        type: mock
                        routes:
                          - method: get
                            path: /items
                            data: []
                """);
        Path s = script("browse.bbrun", "shop.get(\"/items\")\nassert response.status == 200\n");
        Path out = dir.resolve("result.json");
        RunCommandTest.Ran r = bbrun("load", s.toString(), "--users", "2", "--iterations", "6", "--no-color", "--out", out.toString());
        assertEquals(0, r.status(), r.out() + r.err());
        assertTrue(r.out().contains("  Written to " + out), r.out());
        Map<String, Object> result = Json.parseObject(Files.readString(out));
        assertFalse(result.isEmpty(), "the summary and each call's times");
    }
}

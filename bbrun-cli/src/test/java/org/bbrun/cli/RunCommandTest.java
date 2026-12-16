package org.bbrun.cli;

import org.bbrun.json.Json;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.io.PrintWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

/** `bbrun <script>` and `bbrun run`: what a run prints, its exit status, its options and where it finds its config. */
class RunCommandTest {

    @TempDir
    Path dir;

    /** What a command printed and its exit status. */
    record Ran(int status, String out, String err) {}

    static Ran bbrun(String... args) {
        PrintStream oldOut = System.out;
        PrintStream oldErr = System.err;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        PrintStream o = new PrintStream(out, true, UTF_8);
        PrintStream e = new PrintStream(err, true, UTF_8);
        System.setOut(o);
        System.setErr(e);
        try {
            int status = new CommandLine(new Main())
                    .setOut(new PrintWriter(o, true))
                    .setErr(new PrintWriter(e, true))
                    .execute(args);
            return new Ran(status, out.toString(UTF_8), err.toString(UTF_8));
        } finally {
            System.setOut(oldOut);
            System.setErr(oldErr);
        }
    }

    private Path config;
    private Path ok;
    private Path failing;

    @BeforeEach
    void project() throws IOException {
        config = Files.writeString(dir.resolve("bbrun.yaml"), """
                defaultEnvironment: dev
                environments:
                  dev:
                    resources:
                      shop:
                        type: mock
                        routes:
                          - method: get
                            path: /items
                            data: [{"id": "a"}]
                  staging:
                    resources:
                      shop:
                        type: mock
                        routes:
                          - method: get
                            path: /items
                            data: [{"id": "s"}]
                """);
        ok = Files.writeString(dir.resolve("ok.bbrun"), """
                goal "list the items"
                step "list" {
                    shop.get("/items")
                    assert response.status == 200
                }
                print "first " + response.body[0].id
                warn false : "just a warning"
                """);
        failing = Files.writeString(dir.resolve("failing.bbrun"), """
                shop.get("/items")
                assert 1 == 2 : "one is not two"
                """);
    }

    @Test
    void aScriptGivenAloneRunsAndSaysWhatItDid() {
        Ran r = bbrun(ok.toString(), "--no-color");
        assertEquals(0, r.status(), r.err());
        assertEquals("", r.err());
        String out = r.out();
        assertTrue(out.startsWith("⚡ BBRun Script Runner (Environment: dev)\n   Script: " + ok + "\n   Config: " + config + "\n"), out);
        for (String line : List.of("  goal  list the items", "  step  list", "        first a", "  ⚠ just a warning",
                "  Assertions: 1 passed, 0 failed", "  Requests:   1", "  Steps:", "  Warnings (1):", "    ⚠ just a warning")) {
            assertTrue(out.contains("\n" + line + "\n"), line + " in:\n" + out);
        }
        assertTrue(out.matches("(?s).*\n✔ SUCCESS \\(\\d+ms\\)\n.*"), out);
        assertTrue(out.matches("(?s).*\n    ✔ list \\(\\d+ms\\)\n.*"), out);
        assertFalse(out.contains("\u001B["), "--no-color: no colour codes");
        assertFalse(out.contains("call  "), "calls only with --verbose");
    }

    @Test
    void runAndTheBareScriptAreTheSame() {
        Ran bare = bbrun(ok.toString(), "--no-color");
        Ran run = bbrun("run", ok.toString(), "--no-color");
        assertEquals(bare.status(), run.status());
        assertEquals(bare.out().replaceAll("\\d+ms", "Nms"), run.out().replaceAll("\\d+ms", "Nms"));
    }

    @Test
    void aFailedScriptExitsWithOneAndSaysWhy() {
        Ran r = bbrun(failing.toString(), "--no-color");
        assertEquals(1, r.status());
        assertTrue(r.out().matches("(?s).*\n✖ FAILED \\(\\d+ms\\)\n  one is not two \\(line 2: 1 == 2\\); got 1.*"), r.out());
        assertTrue(r.out().contains("  Assertions: 0 passed, 1 failed\n"), r.out());
    }

    @Test
    void theConsoleIsColouredUnlessToldNot() {
        assertTrue(bbrun(ok.toString()).out().contains("\u001B[1m\u001B[32m✔ SUCCESS "), "bold green");
    }

    @Test
    void quietPrintsOnlyWarningsAndFailures() {
        Ran passed = bbrun(ok.toString(), "-q", "--no-color");
        assertEquals(0, passed.status());
        assertEquals("  ⚠ just a warning\n", passed.out());
        Ran failed = bbrun(failing.toString(), "--quiet", "--no-color");
        assertEquals(1, failed.status());
        assertFalse(failed.out().contains("BBRun Script Runner"));
        assertTrue(failed.out().contains("✖ FAILED"), failed.out());
    }

    @Test
    void verboseShowsEachCall() {
        Ran r = bbrun(ok.toString(), "-v", "--no-color");
        assertEquals(0, r.status());
        assertTrue(r.out().matches("(?s).*\n  call  shop\\.get /items → 200 \\(\\d+ ms\\)\n.*"), r.out());
    }

    @Test
    void jsonPrintsTheResultAndNothingElse() {
        Ran r = bbrun(ok.toString(), "--json");
        assertEquals(0, r.status());
        Map<String, Object> result = Json.parseObject(r.out());
        assertEquals(true, result.get("isSuccess"));
        assertEquals(1, ((Number) result.get("passedAssertions")).intValue());
        assertEquals(1, ((Number) result.get("requestCount")).intValue());
        assertEquals(List.of("list the items"), result.get("goals"));
        assertEquals(List.of("just a warning"), result.get("warnings"));
        assertEquals("list", ((Map<?, ?>) ((List<?>) result.get("steps")).get(0)).get("name"));
        assertFalse(result.containsKey("errorMessage"), "a field without a value is left out");

        Map<String, Object> failed = Json.parseObject(bbrun(failing.toString(), "--json").out());
        assertEquals(false, failed.get("isSuccess"));
        assertEquals("one is not two", failed.get("reason"));
    }

    @Test
    void aSuiteRunsEachScriptInNameOrderAndSumsUp() throws IOException {
        Path suite = Files.createDirectories(dir.resolve("suite"));
        Files.copy(ok, suite.resolve("a-ok.bbrun"));
        Files.copy(failing, suite.resolve("b-failing.bbrun"));
        Files.writeString(suite.resolve("_helper.bbrun"), "abort \"never run by itself\"\n");
        Files.createDirectories(suite.resolve("mocks"));
        Files.writeString(suite.resolve("mocks/handler.bbrun"), "abort \"only answers a route\"\n");

        Ran r = bbrun("run", suite.toString(), "-c", config.toString(), "--no-color");
        assertEquals(1, r.status(), "one script failed");
        String out = r.out();
        assertTrue(out.startsWith("⚡ BBRun 2 scripts (Environment: dev)\n   Config: " + config + "\n"), out);
        assertTrue(out.indexOf("▶ " + suite.resolve("a-ok.bbrun")) < out.indexOf("▶ " + suite.resolve("b-failing.bbrun")), out);
        assertTrue(out.matches("(?s).*\n  ✔ passed \\(\\d+ms, 1 assertions, 1 requests\\)\n.*"), out);
        assertTrue(out.contains("\nSummary\n"), out);
        assertTrue(out.matches("(?s).*\n  PASS " + java.util.regex.Pattern.quote(suite.resolve("a-ok.bbrun").toString()) + "  1/1 steps  \\d+ms\n.*"), out);
        assertTrue(out.contains("  FAIL " + suite.resolve("b-failing.bbrun")), out);
        assertTrue(out.contains("         one is not two (line 2: 1 == 2); got 1; last response 200 "), "its first failure: " + out);
        assertTrue(out.endsWith("✖ 1 passed, 1 failed, 2 scripts\n"), out);
        assertFalse(out.contains("never run") || out.contains("only answers"), "helpers and mock scripts are left out");

        Files.delete(suite.resolve("b-failing.bbrun"));
        Ran passed = bbrun("run", suite.toString(), "-c", config.toString(), "--no-color");
        assertEquals(0, passed.status());
        assertTrue(passed.out().endsWith("✔ 1 passed, 0 failed, 1 scripts\n"), passed.out());
    }

    @Test
    void aSuiteAsJsonIsAListOfScriptsWithTheirResults() {
        Ran r = bbrun("run", ok.toString(), failing.toString(), "--json");
        assertEquals(1, r.status());
        List<Object> results = Json.parseArray(r.out());
        assertEquals(2, results.size());
        assertEquals(ok.toString(), ((Map<?, ?>) results.get(0)).get("script"));
        assertEquals(true, ((Map<?, ?>) ((Map<?, ?>) results.get(0)).get("result")).get("isSuccess"));
        assertEquals(false, ((Map<?, ?>) ((Map<?, ?>) results.get(1)).get("result")).get("isSuccess"));
    }

    @Test
    void logDirWritesAFilePerScriptAndSaysWhere() throws IOException {
        Path logs = dir.resolve("logs");
        Ran r = bbrun(ok.toString(), "--log-dir", logs.toString(), "--no-color");
        assertEquals(0, r.status());
        List<Path> files;
        try (Stream<Path> list = Files.list(logs)) {
            files = list.toList();
        }
        assertEquals(1, files.size());
        Path log = files.get(0);
        assertTrue(log.getFileName().toString().matches("\\d{4}-\\d\\d-\\d\\d_\\d\\d-\\d\\d-\\d\\d_ok\\.log"), log.toString());
        String text = Files.readString(log);
        assertTrue(text.lines().anyMatch(l -> l.matches("\\d{4}-\\d\\d-\\d\\d \\d\\d:\\d\\d:\\d\\d\\.\\d{3} CALL +shop\\.get /items → 200 \\(\\d+ ms\\)")), text);
        assertTrue(text.lines().anyMatch(l -> l.contains(" DONE ") && l.contains("passed in")), text);
        assertTrue(r.out().contains("  log   " + log + "\n"), r.out());
    }

    @Test
    void theConfigNamesTheLogFolderAndLogDirWinsOverIt() throws IOException {
        Files.writeString(config, "logging:\n  dir: from-config\n" + Files.readString(config));
        assertEquals(0, bbrun(ok.toString(), "--no-color").status());
        assertTrue(Files.isDirectory(dir.resolve("from-config")), "relative to the config file");
        Path other = dir.resolve("other");
        assertEquals(0, bbrun(ok.toString(), "--log-dir", other.toString(), "--no-color").status());
        try (Stream<Path> list = Files.list(dir.resolve("from-config"))) {
            assertEquals(1, list.count(), "the second run wrote only to --log-dir");
        }
        assertTrue(Files.isDirectory(other));
    }

    @Test
    void envChoosesAnotherEnvironmentOfTheConfig() {
        Ran r = bbrun(ok.toString(), "-e", "staging", "--no-color");
        assertEquals(0, r.status(), r.out() + r.err());
        assertTrue(r.out().startsWith("⚡ BBRun Script Runner (Environment: staging)"), r.out());
        assertTrue(r.out().contains("        first s\n"), r.out());
        Ran unknown = bbrun(ok.toString(), "--env", "nowhere", "--no-color");
        assertEquals(1, unknown.status());
    }

    @Test
    void aScriptThatIsNotThereOrAFolderWithoutScriptsIsAnError() throws IOException {
        Ran missing = bbrun("run", dir.resolve("nope.bbrun").toString(), "--no-color");
        assertEquals(1, missing.status());
        assertEquals("Error: Script file not found: " + dir.resolve("nope.bbrun") + "\n", missing.err());
        Path empty = Files.createDirectories(dir.resolve("empty"));
        Ran none = bbrun("run", empty.toString(), "--no-color");
        assertEquals(1, none.status());
        assertEquals("Error: No .bbrun script in [" + empty + "]\n", none.err());
    }

    @Test
    void theConfigIsFoundNextToTheScriptOrInAFolderAbove() throws IOException {
        Path deep = Files.createDirectories(dir.resolve("a/b"));
        Path script = Files.copy(ok, deep.resolve("deep.bbrun"));
        Ran above = bbrun(script.toString(), "--no-color");
        assertEquals(0, above.status(), above.out());
        assertTrue(above.out().contains("   Config: " + config + "\n"), above.out());

        Path yml = Files.copy(config, dir.resolve("a/bbrun.yml"));
        assertTrue(bbrun(script.toString(), "--no-color").out().contains("   Config: " + yml + "\n"), "the nearest wins, .yml too");

        Path other = Files.createDirectories(dir.resolve("elsewhere"));
        Path json = Files.writeString(other.resolve("bbrun.json"),
                "{\"defaultEnvironment\": \"j\", \"environments\": {\"j\": {\"resources\": {\"shop\": {\"type\": \"mock\","
                        + " \"routes\": [{\"method\": \"get\", \"path\": \"/items\", \"data\": [{\"id\": \"j\"}]}]}}}}}");
        Ran explicit = bbrun(script.toString(), "-c", json.toString(), "--no-color");
        assertEquals(0, explicit.status(), explicit.out() + explicit.err());
        assertTrue(explicit.out().contains("(Environment: j)") && explicit.out().contains("        first j\n"), "-c wins: " + explicit.out());
    }

    @Test
    void withoutAConfigAScriptStillRuns() throws IOException {
        Path alone = Files.createDirectories(dir.resolve("alone"));
        Files.delete(config);
        Path script = Files.writeString(alone.resolve("plain.bbrun"), "assert 1 + 1 == 2\nprint \"no config\"\n");
        Ran r = bbrun(script.toString(), "--no-color");
        assertEquals(0, r.status(), r.out() + r.err());
        assertFalse(r.out().contains("Config:"), r.out());
        assertTrue(r.out().contains("        no config\n"), r.out());
    }

    @Disabled("run, load, envs and models ignore a -c file that does not exist and use the one they find instead; worker refuses it")
    @Test
    void aConfigNamedThatIsNotThereIsNotQuietlyReplaced() {
        Ran r = bbrun(ok.toString(), "-c", dir.resolve("missing.yaml").toString(), "--no-color");
        assertEquals(1, r.status(), r.out());
        assertTrue(r.err().contains("missing.yaml"), r.err());
    }

    @Test
    void bbrunWithNothingToRunPrintsItsUsage() {
        Ran r = bbrun();
        assertEquals(0, r.status());
        assertTrue(r.out().startsWith("Usage: bbrun "), r.out());
    }
}

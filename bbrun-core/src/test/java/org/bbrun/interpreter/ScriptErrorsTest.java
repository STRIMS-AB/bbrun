package org.bbrun.interpreter;

import org.bbrun.BBRun;
import org.bbrun.IntegrationEngine;
import org.bbrun.config.ConfigLoader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** What a wrong script is told, and where: syntax errors, includes, unknown names, and values set where they cannot go. */
class ScriptErrorsTest {

    @TempDir
    Path dir;

    private static ExecutionResult run(String script) {
        return IntegrationEngine.create().build().execute(script, Map.of(), Map.of(), ScriptOutput.NONE);
    }

    private static String failure(String script) {
        ExecutionResult r = run(script);
        assertFalse(r.isSuccess(), "should fail: " + script);
        return r.errorMessage();
    }

    private static String syntaxError(String script) {
        return assertThrows(RuntimeException.class, () -> run(script)).getMessage();
    }

    private ExecutionResult runFile(String script, List<String> lines) throws IOException {
        String yaml = "defaultEnvironment: test\nenvironments:\n  test:\n    resources:\n      shop: { type: mock }\n";
        BBRun bbrun = BBRun.builder().withConfig(ConfigLoader.parse(yaml, dir)).withEnvironment("test").build();
        Path file = dir.resolve("journey.bbrun");
        Files.writeString(file, script);
        return bbrun.execute(file, (level, message) -> lines.add(level + " " + message));
    }

    @Test
    void aSyntaxErrorSaysItsLineAndColumn() {
        String message = syntaxError("let a = 1\nlet b = (2 + \nprint a");
        assertTrue(message.startsWith("Script syntax errors:\n  Line 3:0 "), message);
    }

    @Test
    void everySyntaxErrorOfTheScriptIsListed() {
        String message = syntaxError("let = 1\nprint \"ok\"\nif {\n");
        assertTrue(message.contains("Line 1:4"), message);
        assertTrue(message.lines().filter(l -> l.startsWith("  Line ")).count() >= 2, message);
    }

    @Test
    void aBlockThatIsNotClosedIsASyntaxError() {
        String message = syntaxError("if true {\n    print \"x\"\n");
        assertTrue(message.contains("Line 3:0") && message.contains("<EOF>"), message);
    }

    @Test
    void aWordThatIsNotAStatementIsNotQuietlyIgnored() {
        assertEquals("Unknown function nosuch()", failure("nosuch(1)"));
        assertEquals("Unknown resource 'shop'. Available resources: []", failure("shop.get(\"/x\")"));
    }

    @Test
    void aMethodOnNullSaysItsLine() {
        assertEquals("No method contains() on null at line 2", failure("let name = null\nname.contains(\"a\")"));
    }

    @Test
    void anIncludeOfAFileThatIsNotThereSaysWhichAndItsLine() throws IOException {
        ExecutionResult r = runFile("let a = 1\ninclude \"_missing.bbrun\"\n", new ArrayList<>());
        assertFalse(r.isSuccess());
        assertEquals("include at line 2: no file " + dir.toAbsolutePath().resolve("_missing.bbrun"), r.errorMessage());
    }

    @Test
    void anIncludedFileWithASyntaxErrorSaysItsNameAndLine() throws IOException {
        Files.writeString(dir.resolve("_lib.bbrun"), "let ok = 1\nlet = 2\n");
        ExecutionResult r = runFile("include \"_lib.bbrun\"\n", new ArrayList<>());
        assertFalse(r.isSuccess());
        assertTrue(r.errorMessage().startsWith("include _lib.bbrun: Script syntax errors:\n  Line 2:4 "), r.errorMessage());
    }

    @Test
    void anIncludedFileIncludesRelativeToItself() throws IOException {
        Files.createDirectories(dir.resolve("_lib/deeper"));
        Files.writeString(dir.resolve("_lib/a.bbrun"), "include \"deeper/b.bbrun\"\nlet a = \"a\" + b\n");
        Files.writeString(dir.resolve("_lib/deeper/b.bbrun"), "let b = readText(\"word.txt\")\n");
        Files.writeString(dir.resolve("_lib/deeper/word.txt"), "b");
        ExecutionResult r = runFile("include \"_lib/a.bbrun\"\nassert a == \"ab\"\n", new ArrayList<>());
        assertTrue(r.isSuccess(), r.errorMessage());
    }

    @Test
    void aCleanupThatFailsAfterTheScriptFailedIsAWarning() throws IOException {
        List<String> lines = new ArrayList<>();
        ExecutionResult r = runFile("""
                cleanup { assert false : "cleanup broke" }
                assert 1 == 2 : "the script broke"
                """, lines);
        assertFalse(r.isSuccess());
        assertEquals("the script broke (line 2: 1 == 2); got 1", r.errorMessage(), "the script's own failure is the result");
        assertEquals(List.of("cleanup: cleanup broke (line 1: false)"), r.warnings());
        assertEquals(List.of("CLEAN cleanup of journey.bbrun line 1", "WARN cleanup: cleanup broke (line 1: false)",
                "ERROR the script broke (line 2: 1 == 2); got 1"), lines);
    }

    @Test
    void aSecondFailingCleanupOfAScriptThatPassedIsAWarning() throws IOException {
        List<String> lines = new ArrayList<>();
        ExecutionResult r = runFile("""
                cleanup { abort "first registered" }
                cleanup { abort "last registered" }
                """, lines);
        assertFalse(r.isSuccess());
        assertEquals("cleanup: Aborted at line 2: last registered", r.errorMessage(), "the first to fail, the last registered");
        assertEquals(List.of("cleanup: Aborted at line 1: first registered"), r.warnings());
    }

    @Test
    void aCleanupSeesTheVariablesOfItsRegistrationAndNoLaterOnes() throws IOException {
        List<String> lines = new ArrayList<>();
        ExecutionResult r = runFile("""
                cleanup { print "late is ${late}" }
                let late = "set"
                """, lines);
        assertTrue(r.isSuccess(), r.errorMessage());
        assertTrue(lines.contains("INFO late is "), lines.toString());
    }

    @Test
    void settingAFieldOfSomethingThatIsNotAnObjectSaysWhatItIs() {
        assertEquals("Line 2: n.x = ...: n is a number, not an object", failure("let n = 1\nn.x = 2"));
        assertEquals("Line 2: s[0] = ...: s is a string, not an object or a list", failure("let s = \"abc\"\ns[0] = \"x\""));
        assertEquals("Line 2: o.a.b = ...: o.a is a number, not an object", failure("let o = {\"a\": 1}\no.a.b = 2"));
        assertEquals("Line 2: o.a[0]: a number has no items", failure("let o = {\"a\": 1}\no.a[0].b = 2"));
        assertEquals("Line 2: o.a.b: a number has no fields", failure("let o = {\"a\": 1}\no.a.b.c = 2"));
    }

    @Test
    void aListsIndexIsAWholeNumber() {
        assertEquals("Line 2: l[0.5] = ...: a list's index is a whole number, not 0.5", failure("let l = [1]\nl[0.5] = 2"));
        assertEquals("Line 2: l[\"a\"] = ...: a list's index is a whole number, not a", failure("let l = [1]\nl[\"a\"] = 2"));
    }

    @Test
    void anObjectsKeyMayBeSetByIndex() {
        ExecutionResult r = run("let o = {}\no[\"k\"] = 1\no[\"a b\"] = 2\nreturn o");
        assertTrue(r.isSuccess(), r.errorMessage());
        assertEquals(Map.of("k", 1L, "a b", 2L), r.value());
    }

    @Test
    void whatTheHostGaveCannotChangeAndTheErrorSaysToCopyIt() {
        ExecutionResult r = IntegrationEngine.create().build().execute("""
                request.path.id = "other"
                """, Map.of("path", Map.of("id", "o1")), Map.of(), ScriptOutput.NONE);
        assertFalse(r.isSuccess());
        assertEquals("Line 1: request.path.id = ...: request.path cannot change (make a copy: + {} for an object, + [] for a list)",
                r.errorMessage());

        ExecutionResult copied = IntegrationEngine.create().build().execute("""
                let path = request.path + {}
                path.id = "other"
                request.extra = 1
                return [path.id, request.path.id, request.extra]
                """, Map.of("path", Map.of("id", "o1")), Map.of(), ScriptOutput.NONE);
        assertTrue(copied.isSuccess(), copied.errorMessage());
        assertEquals(List.of("other", "o1", 1L), copied.value(), "request itself is the script's own copy");
    }

    @Test
    void respondIsOnlyForMockHandlerScripts() {
        assertEquals("'respond' can only be used inside a mock handler script", failure("respond(200, {})"));
    }

    @Test
    void aStringWhoseDollarBraceIsNotClosedIsASyntaxErrorThatNamesTheFix() {
        // "${env("X")}" ends the string at the inner quote: it was a wrong value and a stray name
        String message = syntaxError("let org = \"${env(\"STRIMS_ORG\")}\"\nprint org");
        assertTrue(message.contains("Line 1:10 the ${ of \"${env(\" is not closed"), message);
        assertTrue(message.contains("single quotes (\"${env('NAME')}\")"), message);
    }

    @Test
    void aDollarBraceWrittenAsTextOrClosedIsNoError() {
        List<String> lines = new ArrayList<>();
        ExecutionResult r = IntegrationEngine.create().build().execute(
                "let id = 7\nprint \"\\${ and ${id} and ${'}'}\"", Map.of(), Map.of(), (level, message) -> lines.add(message));
        assertTrue(r.isSuccess(), r.errorMessage());
        assertTrue(lines.contains("${ and 7 and }"), lines.toString());
    }

    @Test
    void aTernaryIsToldToBeAnIf() {
        String message = syntaxError("let x = true ? 1 : 2");
        assertTrue(message.contains("(there is no a ? b : c: write if/else)"), message);
    }
}

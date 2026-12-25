package org.bbrun.interpreter;

import org.bbrun.IntegrationEngine;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** Values as the reference writes them: literals, escapes, ${...}, members and indexes, and the methods of strings. */
class StringsAndValuesTest {

    private static ExecutionResult run(String script, List<String> lines) {
        return IntegrationEngine.create().build().execute(script, Map.of(), Map.of(), (level, message) -> lines.add(level + " " + message));
    }

    private static ExecutionResult run(String script) {
        return run(script, new ArrayList<>());
    }

    private static void passes(String script) {
        ExecutionResult r = run(script);
        assertTrue(r.isSuccess(), r.errorMessage());
    }

    private static Object value(String script) {
        ExecutionResult r = run(script);
        assertTrue(r.isSuccess(), r.errorMessage());
        return r.value();
    }

    private static String failure(String script) {
        ExecutionResult r = run(script);
        assertFalse(r.isSuccess(), "should fail: " + script);
        return r.errorMessage();
    }

    @Test
    void stringsAreDoubleOrSingleQuoted() {
        passes("""
                assert "text" == 'text'
                assert 'say "hi"' == "say \\"hi\\""
                assert "it's" == 'it\\'s'
                """);
    }

    @Test
    void escapesAreResolved() {
        assertEquals("a\nb\tc\rd\"e'f\\g", value("return \"a\\nb\\tc\\rd\\\"e\\'f\\\\g\""));
        assertEquals(3L, ((Number) value("return \"a\\tb\".length")).longValue(), "\\t is one character");
        assertEquals("a\\qb", value("return \"a\\qb\""), "another escape stays as written");
    }

    @Test
    void aDollarBraceBehindABackslashStaysAsItIs() {
        assertEquals("${id} is 7", value("let id = 7\nreturn \"\\${id} is ${id}\""));
    }

    @Test
    void anExpressionInsideAStringIsWrittenAsItsValue() {
        assertEquals("text|3|2.5|true||[1,\"a\"]|{\"k\":1}", value("""
                let o = {"k": 1}
                return "${'text'}|${1 + 2}|${2.5}|${true}|${null}|${[1, 'a']}|${o}"
                """));
    }

    @Test
    void aDollarBraceThatIsNeverClosedIsASyntaxError() {
        // It hid "${env("X")}", which ends the string at the inner quote; text writes \${
        RuntimeException e = assertThrows(RuntimeException.class, () -> value("return \"a ${b\""));
        assertTrue(e.getMessage().contains("the ${ of \"a ${b\" is not closed"), e.getMessage());
        assertEquals("a ${b", value("return \"a \\${b\""));
    }

    @Test
    void anEmptyDollarBraceSaysWhatGoesInside() {
        assertEquals("${}: write an expression inside, like ${order.id}", failure("return \"a ${} b\""));
    }

    @Test
    void commentsSemicolonsAndTrailingCommas() {
        assertEquals(List.of(3L, List.of(1L, 2L), Map.of("a", 1L)), value("""
                // a line comment
                /* a block comment
                   over two lines */
                let a = 1; let b = 2;   // semicolons are optional
                return [a + b, [1, 2,], {"a": 1,},]
                """));
    }

    @Test
    void anObjectKeyInQuotesIsAStringLikeAnyOther() {
        // The key was taken as it was written: an object with the key x-h${i}
        assertEquals(Map.of("x-h2", 7L, "a\"b", 1L, "${id}", 2L), value("""
                let i = 2
                return {"x-h${i}": 7, "a\\"b": 1, "\\${id}": 2}
                """));
    }

    @Test
    void anObjectKeyMayBeANameOrAReservedWord() {
        assertEquals(Map.of("to", "ops@example.com", "subject", "x", "status", 1L, "get", true), value("""
                return { to: "ops@example.com", subject: "x", status: 1, get: true }
                """));
        passes("let email = {\"to\": \"a\"}\nassert email.to == \"a\" : \"a member may be a reserved word\"");
    }

    @Test
    void membersAndIndexesReadObjectsListsAndStrings() {
        passes("""
                let employees = [{"name": "Ana"}, {"name": "Bo"}]
                assert employees.length == 2
                assert employees.size == 2
                assert employees[1].name == "Bo"
                assert employees[5] == null : "an index out of range is null"
                assert employees[0].missing == null : "a missing key is null"
                assert {"the key": 1}["the key"] == 1
                assert "hello".length == 5
                """);
    }

    @Test
    void theMethodsOfAString() {
        passes("""
                assert "HELLO".toLowerCase() == "hello"
                assert "hello".toUpperCase() == "HELLO"
                assert "  x  ".trim() == "x"
                assert "hello".length() == 5
                assert "sk_dev_1".startsWith("sk_")
                assert "report.csv".endsWith(".csv")
                assert not "report.csv".endsWith(".json")
                assert "order-17".contains("17")
                assert "abcabc".indexOf("c") == 2
                assert "abc".indexOf("z") == -1
                assert "a-b-c".replace("-", "+") == "a+b+c"
                assert "a,b,,c".split(",") == ["a", "b", "", "c"]
                assert "a.b".split(".") == ["a", "b"] : "the separator is plain text, not a pattern"
                assert "abcdef".substring(2) == "cdef"
                assert "abcdef".substring(1, 3) == "bc"
                """);
    }

    @Test
    void anotherMethodOfAStringIsAnError() {
        assertEquals("No method reverse() on a string at line 2", failure("let s = \"abc\"\ns.reverse()"));
    }

    @Test
    void aStringMethodWithoutItsArgumentSaysSo() {
        assertEquals("startsWith() needs 1 argument(s)", failure("return \"abc\".startsWith()"));
        assertEquals("replace() needs 2 argument(s)", failure("return \"abc\".replace(\"a\")"));
    }

    @Test
    void aMethodOnAnotherValueNamesTheValue() {
        assertEquals("No method foo() on a number at line 1", failure("return 3.foo()"));
        assertEquals("No method foo() on an object at line 1", failure("return {\"a\": 1}.foo()"));
        assertEquals("No method foo() on a boolean at line 1", failure("return true.foo()"));
    }

    @Test
    void aListMethodTakesOneArgument() {
        assertEquals("contains() on a list takes one argument, not 2 (line 1)", failure("return [1].contains(1, 2)"));
    }

    @Test
    void printWritesTextAsItIsAndOtherValuesAsJson() {
        List<String> lines = new ArrayList<>();
        ExecutionResult r = run("""
                print "plain"
                print 2.5
                print true
                print {"a": [1, "b"]}
                print null
                """, lines);
        assertTrue(r.isSuccess(), r.errorMessage());
        assertEquals(List.of("INFO plain", "INFO 2.5", "INFO true", "INFO {\"a\":[1,\"b\"]}", "INFO null"), lines.subList(0, 5));
    }
}

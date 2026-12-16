package org.bbrun.interpreter;

import org.bbrun.IntegrationEngine;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** Loops, conditions, functions, status and header, warn and print: the statements of the reference. */
class StatementsTest {

    private static ExecutionResult run(String script, List<String> lines) {
        return IntegrationEngine.create().build().execute(script, Map.of(), Map.of(), (level, message) -> lines.add(level + " " + message));
    }

    private static ExecutionResult run(String script) {
        return run(script, new ArrayList<>());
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
    void forEachOverAnObjectGoesOverItsValues() {
        assertEquals(List.of(1L, 2L), value("""
                let seen = []
                for v in {"a": 1, "b": 2} {
                    seen = seen + [v]
                }
                return seen
                """));
    }

    @Test
    void aRangeIsInclusiveAndItsEndsAreExpressions() {
        assertEquals(true, value("""
                let n = 2
                let seen = []
                for i in n..n + 2 {
                    seen = seen + [i]
                }
                return seen == [2, 3, 4]
                """));
        assertEquals(List.of(), value("""
                let seen = []
                for i in 3..1 {
                    seen = seen + [i]
                }
                return seen
                """), "a range that ends before it starts runs nothing");
    }

    @Test
    void theLoopVariableStaysAfterTheLoop() {
        assertEquals("c", value("""
                for letter in ["a", "b", "c"] {
                    let last = letter
                }
                assert last == letter
                return letter
                """));
    }

    @Test
    void breakLeavesOnlyTheInnermostLoop() {
        assertEquals(List.of(11L, 21L, 31L), value("""
                let seen = []
                for i in 1..3 {
                    for j in 1..3 {
                        if j == 2 {
                            break
                        }
                        seen = seen + [i * 10 + j]
                    }
                }
                return seen
                """));
    }

    @Test
    void aLetInALoopKeepsWhatItFound() {
        assertEquals(Map.of("email", "ana@example.com", "n", 2L), value("""
                let users = [{"email": "bo@example.com", "n": 1}, {"email": "ana@example.com", "n": 2}, {"email": "cy@example.com", "n": 3}]
                let found = null
                for user in users {
                    if user.email == "ana@example.com" {
                        let found = user
                        break
                    }
                }
                return found
                """));
    }

    @Test
    void aConditionTakesAnyValueByItsTruthiness() {
        assertEquals("has items", value("""
                let items = ["a"]
                if items {
                    return "has items"
                }
                return "empty"
                """));
        assertEquals("else", value("if \"\" { return \"then\" } else { return \"else\" }"));
    }

    @Test
    void statusTakesANumberAndHeaderANamedValue() {
        ExecutionResult r = run("""
                status(201)
                header("Location", "/orders/" + 7)
                header("X-Empty", null)
                return {"id": 7}
                """);
        assertTrue(r.isSuccess(), r.errorMessage());
        assertEquals(201, r.statusCode());
        assertEquals(Map.of("Location", "/orders/7", "X-Empty", ""), r.responseHeaders());
        assertEquals("'status' expects a number at line 2", failure("let x = 1\nstatus(\"created\")"));
        assertEquals("'header' name must not be null at line 1", failure("header(null, \"x\")"));
    }

    @Test
    void theLastStatusSetIsTheOneTheHostGets() {
        ExecutionResult r = run("status(200)\nstatus(404)\nreturn null");
        assertTrue(r.isSuccess(), r.errorMessage());
        assertEquals(404, r.statusCode());
        assertNull(r.value());
    }

    @Test
    void aWarnWithoutAMessageSaysItsLine() {
        List<String> lines = new ArrayList<>();
        ExecutionResult r = run("let n = 1\nwarn n > 5", lines);
        assertTrue(r.isSuccess(), r.errorMessage());
        assertEquals(List.of("Warning condition failed at line 2"), r.warnings());
        assertEquals("WARN Warning condition failed at line 2", lines.get(0));
    }

    @Test
    void aWarnThatHoldsSaysNothing() {
        ExecutionResult r = run("warn 1 < 5 : \"never\"");
        assertTrue(r.isSuccess(), r.errorMessage());
        assertEquals(List.of(), r.warnings());
    }

    @Test
    void aMessageThatCannotBeEvaluatedSaysSoAndTheAssertionStillFails() {
        assertEquals("(the message could not be evaluated: Unknown function nosuch()) (line 1: false)",
                failure("assert false : nosuch()"));
        List<String> lines = new ArrayList<>();
        assertTrue(run("warn false : nosuch()", lines).isSuccess());
        assertEquals("WARN (the message could not be evaluated: Unknown function nosuch())", lines.get(0));
    }

    @Test
    void assertionsAreCounted() {
        ExecutionResult r = run("assert 1 == 1\nassert true\nassert \"x\"\nwarn false");
        assertTrue(r.isSuccess(), r.errorMessage());
        assertEquals(3, r.passedAssertions());
        assertEquals(0, r.failedAssertions());
        ExecutionResult failed = run("assert 1 == 1\nassert 1 == 2");
        assertEquals(1, failed.passedAssertions());
        assertEquals(1, failed.failedAssertions());
    }

    @Test
    void aFailedComparisonSaysBothSidesWhenTheRightIsNotALiteral() {
        assertEquals("Assertion failed (line 3: a == b); got 1 against 2", failure("let a = 1\nlet b = 2\nassert a == b"));
        assertEquals("Assertion failed (line 1: \"x\" == \"y\"); got \"x\"", failure("assert \"x\" == \"y\""));
    }

    @Test
    void aFunctionOfTheScriptWinsOverABuiltIn() {
        assertEquals("mine", value("""
                function uuid() {
                    return "mine"
                }
                return uuid()
                """));
    }

    @Test
    void aFunctionThatNamesAParameterTwiceIsRefusedWhenTheScriptIsRead() {
        RuntimeException e = assertThrows(RuntimeException.class, () -> run("function f(a, a) {\n return a\n}"));
        assertEquals("Line 1: function f names the parameter a twice", e.getMessage());
    }

    @Test
    void aFunctionChangesTheObjectsItIsGiven() {
        assertEquals(Map.of("status", "paid"), value("""
                function pay(order) {
                    order.status = "paid"
                }
                let order = {"status": "new"}
                pay(order)
                return order
                """));
    }

    @Test
    void aFunctionRunsStepsAndAssertionsAsTheScriptDoes() {
        ExecutionResult r = run("""
                function check(n) {
                    step "checking ${n}" {
                        assert n > 0 : "n must be positive"
                    }
                    return n * 2
                }
                assert check(2) == 4
                check(-1)
                """);
        assertFalse(r.isSuccess());
        assertEquals("Step \"checking -1\" failed: n must be positive (line 3: n > 0); got -1", r.errorMessage());
        assertEquals(List.of("checking 2", "checking -1"), r.steps().stream().map(StepResult::name).toList());
    }

    @Test
    void aReturnInsideAStepEndsTheScriptAndTheStepPassed() {
        ExecutionResult r = run("""
                step "answer" {
                    return {"done": true}
                }
                step "never" { abort "not reached" }
                """);
        assertTrue(r.isSuccess(), r.errorMessage());
        assertEquals(Map.of("done", true), r.value());
        assertEquals(1, r.steps().size());
        assertTrue(r.steps().get(0).passed());
    }

    @Test
    void aGoalIsAnExpression() {
        ExecutionResult r = run("let who = \"Ana\"\ngoal \"${who} buys a mug\"\ngoal \"and finds it again\"");
        assertEquals(List.of("Ana buys a mug", "and finds it again"), r.goals());
    }

    @Test
    void abortWithAnEmptyReasonSaysOnlyItsLine() {
        assertEquals("Aborted at line 1", failure("abort \"\""));
        assertEquals("Aborted at line 2", failure("let reason = null\nabort reason"));
    }
}

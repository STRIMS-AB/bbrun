package org.bbrun.interpreter;

import org.bbrun.IntegrationEngine;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** The operators of the reference: arithmetic, comparison, equality, contains, not/and/or, truthiness and precedence. */
class OperatorsTest {

    private static ExecutionResult run(String script) {
        return IntegrationEngine.create().build().execute(script, Map.of(), Map.of(), ScriptOutput.NONE);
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

    @Test
    void wholeNumbersStayWholeAndAFractionMakesADouble() {
        passes("""
                assert 2 + 3 == 5
                assert 7 - 10 == -3
                assert 4 * 5 == 20
                assert 1.5 + 1 == 2.5
                assert 2.5 * 2 == 5
                assert 3.5 - 0.5 == 3
                """);
        assertEquals(List.of(5L, 2.5, 20L, 5.0), value("return [2 + 3, 1.5 + 1, 4 * 5, 2.5 * 2]"));
    }

    @Test
    void divisionIsAlwaysADouble() {
        assertEquals(2.5, value("return 5 / 2"), "5 / 2 is 2.5, as the reference says");
        assertEquals(2.0, value("return 4 / 2"));
        passes("assert 5 / 2 == 2.5\nassert 9 / 3 == 3");
    }

    @Test
    void minusTimesAndDividedByTakeNumbersOnly() {
        // They answered null, and the script went on: a line further failed, far from the cause
        assertEquals("- subtracts numbers, not an object and an object", failure("let without = {\"a\": 1, \"b\": 2} - {\"b\": null}"));
        assertEquals("- subtracts numbers, not null and long", failure("let body = {}\nreturn body.total - 1"));
        assertEquals("* multiplies numbers, not string and long", failure("return \"ab\" * 3"));
        assertEquals("/ divides numbers, not a list and long", failure("return [4] / 2"));
        assertEquals("- subtracts numbers, not long and string", failure("let n = \"5\"\nreturn -n"), "-n is 0 - n");
    }

    private static String failure(String script) {
        ExecutionResult r = run(script);
        assertFalse(r.isSuccess(), () -> "it gave " + r.value());
        return r.errorMessage();
    }

    @Test
    void wholeAndFractionalNumbersAreEqualByValue() {
        passes("""
                assert 5 == 5.0
                assert 1 == 1.0
                assert [1, 2] == [1.0, 2.0] : "lists element by element"
                assert {"a": 1, "b": [2]} == {"a": 1.0, "b": [2.0]} : "objects key by key"
                assert {"a": 1} != {"a": 1, "b": 2}
                assert [1, 2] != [2, 1]
                assert "1" != 1 : "a string is not a number"
                assert null == null
                assert null != 0
                """);
    }

    @Test
    void aMinusBetweenTwoOperandsSubtractsWithOrWithoutSpaces() {
        // The lexer read "-3" of "5-3" as a negative number: the script was "5" and then "-3"
        passes("""
                assert 5-3 == 2
                let n = 5
                assert n-1 == 4
                assert n -1 == 4
                assert n - 1 == 4
                assert n- 1 == 4
                let m = n-1
                assert m == 4
                assert "${n-1}" == "4" : "inside a string as well"
                assert 1.5-0.5 == 1
                """);
    }

    @Test
    void aMinusBeforeAnOperandNegatesIt() {
        passes("""
                let n = 3
                let o = {"a": 4}
                assert -n == -3
                assert -(1 + 2) == -3
                assert -o.a == -4 : "the member is read first"
                assert 2 * -3 == -6
                assert -2 * 3 == -6
                assert [1, -2, - 3] == [1, -2, -3]
                assert {"a": -5}.a < 0
                assert [1].indexOf(9) == -1
                let seen = []
                for i in -2..0 {
                    seen = seen + [i]
                }
                assert seen == [-2, -1, 0]
                """);
        assertEquals(-1L, value("return -1"));
        assertEquals(-2.5, value("return -2.5"));
    }

    @Test
    void multiplicationBindsTighterThanAdditionAndBothGoLeftToRight() {
        passes("""
                assert 2 + 3 * 4 == 14
                assert (2 + 3) * 4 == 20
                assert 10 - 2 - 3 == 5
                assert 12 / 2 / 3 == 2
                assert 1 + 2 == 3 : "a comparison binds looser than arithmetic"
                """);
    }

    @Test
    void numbersCompareNumericallyAndStringsLexicographically() {
        passes("""
                assert 1 < 2
                assert 2 > 1
                assert 2 <= 2
                assert 3 >= 2
                assert 1.5 < 2
                assert not (2 < 1)
                assert "apple" < "banana"
                assert "b" > "a"
                assert "a" <= "a"
                assert "abc" >= "abb"
                assert "B" < "a" : "by character code: capitals first"
                """);
    }

    @Test
    void containsFindsAnElementAKeyOrAPartOfAString() {
        passes("""
                assert [1, 2] contains 2
                assert [1, 2] contains 2.0 : "by the same equality as =="
                assert [{"id": 1}] contains {"id": 1}
                assert {"a": 1} contains "a"
                assert "order-17" contains "17"
                assert not ([1, 2] contains 3)
                assert not ({"a": 1} contains "b")
                assert not ("abc" contains "z")
                """);
    }

    @Test
    void notContainsIsTheOpposite() {
        passes("""
                assert [1, 2] not contains 3
                assert {"a": 1} not contains "b"
                assert "abc" not contains "z"
                let names = ["ana", "bo"]
                assert names not contains "cy"
                """);
        assertEquals(List.of(false, false, false), value("""
                return [[1, 2] not contains 2, {"a": 1} not contains "a", "abc" not contains "b"]
                """));
    }

    @Test
    void falseNullZeroTheEmptyStringAndTheEmptyListAreFalsy() {
        assertEquals(List.of(false, false, false, false, false, false, true, true, true, true, true, true), value("""
                let seen = []
                for v in [false, null, 0, 0.0, "", [], true, 1, -1, "x", [0], {"a": 1}] {
                    if v {
                        seen = seen + [true]
                    } else {
                        seen = seen + [false]
                    }
                }
                return seen
                """));
    }

    @Test
    void anEmptyObjectIsFalsyAsAnEmptyListIs() {
        assertEquals(false, value("if {} { return true }\nreturn false"));
        assertEquals(List.of(true, false, true), value("return [not {}, not {\"a\": 1}, {} or true]"));
    }

    @Test
    void notAndAndOrUseTruthinessAndGiveBooleans() {
        assertEquals(List.of(true, false, true, false, true, false), value("""
                return [not 0, not "x", 1 and "x", 0 or "", null or 5, [] and true]
                """));
    }

    @Test
    void andBindsTighterThanOrAndNotTighterThanBoth() {
        passes("""
                assert true or false and false : "true or (false and false)"
                assert not ((true or false) and false)
                assert not 1 == 2 : "not (1 == 2)"
                assert not false and true : "(not false) and true"
                assert (not true) or true
                """);
    }

    @Test
    void plusJoinsAStringWithAnyValue() {
        passes("""
                let id = "c1"
                let count = 3
                assert "customer " + id + " has " + count + " orders" == "customer c1 has 3 orders"
                assert 1 + "x" == "1x"
                assert "is " + true == "is true"
                assert "rate " + 2.5 == "rate 2.5"
                """);
    }

    @Test
    void anObjectOrAListJoinedToAStringIsWrittenAsJson() {
        // as print and ${...} write them; it was Java's own text, {a=1}
        assertEquals("o: {\"a\":1,\"b\":[2]}", value("return \"o: \" + {\"a\": 1, \"b\": [2]}"));
        assertEquals("ids: [1,\"x\"]", value("return \"ids: \" + [1, \"x\"]"));
        assertEquals("[1] ids", value("return [1] + \" ids\""));
        passes("let o = {\"k\": \"v\"}\nassert \"${o}\" == \"\" + o");
    }
}
